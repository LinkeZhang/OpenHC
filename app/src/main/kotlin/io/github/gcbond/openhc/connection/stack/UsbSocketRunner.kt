package io.github.gcbond.openhc.connection.stack

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.session.SessionAction
import io.github.gcbond.openhc.core.session.SessionChannel
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.SessionLogic
import io.github.gcbond.openhc.core.session.SessionOutput
import io.github.gcbond.openhc.platform.net.Ethernet
import io.github.gcbond.openhc.platform.net.EthernetEndpoint
import io.github.gcbond.openhc.platform.net.Ntb16
import io.github.gcbond.openhc.platform.net.stack.UserSpaceStack
import io.github.gcbond.openhc.platform.net.tcp.TcpState
import io.github.gcbond.openhc.platform.net.tcp.TcpTuple
import io.github.gcbond.openhc.platform.net.NtbPort
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 用**用户态协议栈**执行 [SessionLogic] 给出的 I/O 动作。
 *
 * 这是 [io.github.gcbond.openhc.core.session.SocketRunner] 的替代品，对外契约一致：
 * 都吃 [SessionLogic]、都吐 [SessionEvent]、都执行 [SessionAction]。
 * 区别只在底层：
 * ```
 * SocketRunner   → java.net（要内核网络栈、要 TUN 网卡、要配 IP 的权限）
 * UsbSocketRunner → 用户态 TCP + 直接收发 USB 网卡帧（不需要任何特权）
 * ```
 * 协议层（ReceiverSession 等）**一行都不用改**。
 *
 * ## 为什么不用 TUN
 * 普通应用没有 `CAP_NET_ADMIN`，不能给网卡配 IP（`ip addr add` 被拒，rk3399 实测）。
 * `VpnService` 能绕开这个限制，但部分安卓 4 车机没有可用的 VPN 授权页或 libcore 里没有 `Os` 接口。
 * 本类彻底绕开内核网络栈：ARP 自己答、TCP 握手自己完成、数据自己搬。
 *
 * ## 数据通路
 * ```
 * USB bulk-IN → NTB 拆包 → 以太网帧 → UserSpaceStack（ARP/IPv4/TCP）
 *   → 按 id 分派 → SessionLogic.onData
 * 反方向：SessionAction.Write → UserSpaceStack → IPv4 包 → 以太网头 → NTB → USB bulk-OUT
 * ```
 *
 * ## 线程
 * - 一条**接收线程**：从 USB 读 NTB，拆出帧投递给协议线程；
 * - 一条**协议线程**：所有 [SessionLogic] 调用、协议栈推进、发包都在这里串行执行。
 *
 * 协议层因此不需要考虑并发（和 SocketRunner 一样）。
 */
class UsbSocketRunner(
    private val session: SessionLogic,
    private val events: (SessionEvent) -> Unit,
    /**
     * 已经打开的 USB 网卡链路（[NtbPort] 由 NcmUsbLink 实现）。
     * 本类接管它的收发，但不负责打开和关闭。
     */
    private val link: NtbPort,
    private val carAddress: ByteArray,
    private val options: Options = Options(),
) : Closeable {

    class Options(
        val carMac: ByteArray = EthernetEndpoint.DEFAULT_CAR_MAC,
        val readBufferBytes: Int = 64 * 1024,
        val stopGraceMillis: Long = 3_000,
        val threadName: String = "openhc-usb-stack",
        val log: (String) -> Unit = {},
        /** 没有定时任务时协议线程多久醒一次（毫秒）。 */
        val idlePollMillis: Long = 20,
        /** 主动连接的超时（毫秒）。 */
        val connectTimeoutMillis: Long = 5_000,
        /** USB 读超时（毫秒）。 */
        val usbReadTimeoutMillis: Int = 500,
        /** 连续读错多少次算链路断开。 */
        val maxConsecutiveUsbErrors: Int = 25,
        /** 单个以太网帧的上限（MTU 1500 足够，留些余量）。 */
        val maxFrameBytes: Int = 2048,
    )

    /** 一个 [SessionAction] 分配的 id 对应什么。 */
    private sealed class Resource(val id: Int) {
        /** 一条已建立的 TCP 连接（服务端 accept 的或主动 connect 的）。 */
        class Tcp(id: Int, val tuple: TcpTuple) : Resource(id)

        /** 一个监听（[SessionAction.Listen]）。 */
        class Listen(id: Int, val channel: SessionChannel, val port: Int, val acceptId: Int) : Resource(id)

        /** 一个 UDP 绑定。 */
        class Udp(id: Int, val port: Int) : Resource(id)
    }

    /** 主动连接，等协议栈把它推进到 ESTABLISHED。 */
    private class PendingConnect(val id: Int, val tuple: TcpTuple, val startedAt: Long)

    private val endpoint = EthernetEndpoint(carAddress, options.carMac)
    private val stack = UserSpaceStack(carAddress)

    private val lock = Any()
    private val resources = LinkedHashMap<Int, Resource>()
    private val pendingConnects = LinkedHashMap<Int, PendingConnect>()

    /** 出向 UDP 的目标（[SessionAction.OpenUdp] 的 remoteHost:remotePort）。 */
    private val remoteUdpTargets = HashMap<Int, Pair<String, Int>>()

    /** 收到的以太网帧（接收线程 → 协议线程）。 */
    private val inboundFrames = LinkedBlockingQueue<Frame>()

    private val running = AtomicBoolean(true)
    private val terminated = CountDownLatch(1)
    private var started = false
    private var receiveThread: Thread? = null

    @Volatile
    private var loopThread: Thread? = null

    @Volatile
    var failure: Throwable? = null
        private set

    /** 链路是不是因为 USB 出错而断了。 */
    @Volatile
    var linkLost: Boolean = false
        private set

    val isTerminated: Boolean get() = terminated.count == 0L

    private class Frame(val data: ByteArray, val length: Int)

    // 计数，排查用。
    private val framesFromPhone = AtomicLong()
    private val framesToPhone = AtomicLong()
    private val malformedNtb = AtomicLong()

    // ------------------------------------------------------------------ 生命周期

    /** 启动接收线程和协议线程。只能调用一次。 */
    fun start() {
        synchronized(lock) {
            check(!started) { "start 只能调用一次" }
            started = true
        }
        val receiver = Thread({ receiveLoop() }, "${options.threadName}-usb")
        receiver.isDaemon = true
        receiveThread = receiver
        receiver.start()

        val protocol = Thread({ runLoop() }, options.threadName)
        protocol.isDaemon = true
        loopThread = protocol
        protocol.start()
    }

    /** 请求结束会话（非阻塞）。 */
    fun stop() {
        running.set(false)
        inboundFrames.add(Frame(STOP_MARKER, 0))
    }

    fun awaitTermination(timeoutMillis: Long): Boolean = terminated.await(timeoutMillis, TimeUnit.MILLISECONDS)

    override fun close() {
        synchronized(lock) {
            if (!started) {
                started = true
                terminated.countDown()
                return
            }
        }
        stop()
        if (Thread.currentThread() === loopThread) return
        if (!awaitTermination(options.stopGraceMillis)) options.log("协议线程没有按时结束")
        receiveThread?.let { thread ->
            try {
                thread.join(options.stopGraceMillis)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    // ------------------------------------------------------------------ 接收线程

    /** 从 USB 读 NTB，拆出以太网帧投给协议线程。 */
    private fun receiveLoop() {
        val buffer = ByteArray(link.receiveSize)
        val sink = Ntb16.DatagramSink { frame, offset, length ->
            if (length <= 0) return@DatagramSink
            if (length > options.maxFrameBytes) return@DatagramSink
            framesFromPhone.incrementAndGet()
            // 复制一份投递：USB 缓冲马上会被下一次读复用。
            inboundFrames.add(Frame(frame.copyOfRange(offset, offset + length), length))
        }
        var consecutiveErrors = 0
        while (running.get()) {
            val count = try {
                link.receive(buffer, options.usbReadTimeoutMillis)
            } catch (e: Exception) {
                -1
            }
            if (count < 0) {
                consecutiveErrors++
                if (consecutiveErrors >= options.maxConsecutiveUsbErrors) {
                    linkLost = true
                    options.log("USB 读连续出错 $consecutiveErrors 次，判定链路断开")
                    running.set(false)
                    inboundFrames.add(Frame(STOP_MARKER, 0))
                    return
                }
                try {
                    Thread.sleep(20)
                } catch (e: InterruptedException) {
                    return
                }
                continue
            }
            consecutiveErrors = 0
            if (count == 0) continue
            try {
                Ntb16.parse(buffer, 0, count, sink)
            } catch (e: MalformedMessageException) {
                // 单块坏数据只丢这一块，线程必须活着，否则整条链路会静默失效。
                if (malformedNtb.incrementAndGet() == 1L) options.log("收到格式不对的 NTB：${e.message}")
            } catch (e: Exception) {
                if (malformedNtb.incrementAndGet() == 1L) options.log("解析 NTB 出错：${describe(e)}")
            }
        }
    }

    // ------------------------------------------------------------------ 协议线程

    private fun runLoop() {
        try {
            execute(session.start(now()))
            while (!session.isEnded && running.get()) {
                val frame = inboundFrames.poll(waitMillis(), TimeUnit.MILLISECONDS)
                if (!running.get() && (frame == null || frame.length == 0)) break
                if (frame != null && frame.length > 0) handleFrame(frame)
                tick()

                val due = session.nextTickAtMillis
                if (!session.isEnded && due != null && now() >= due) {
                    execute(session.onTick(now()))
                }
            }
        } catch (t: Throwable) {
            failure = t
            options.log("协议线程意外结束：${describe(t)}")
        } finally {
            running.set(false)
            terminated.countDown()
        }
    }

    private fun waitMillis(): Long {
        val sessionDue = session.nextTickAtMillis
        val stackDue = stack.nextTimeoutMillis()
        val due = listOfNotNull(sessionDue, stackDue).minOrNull() ?: return options.idlePollMillis
        return (due - now()).coerceIn(0, options.idlePollMillis)
    }

    /** 处理一个收到的以太网帧。 */
    private fun handleFrame(frame: Frame) {
        try {
            endpoint.handleFromPhone(frame.data, 0, frame.length, endpointOutput)
        } catch (e: Exception) {
            options.log("处理帧出错：${describe(e)}")
        }
        drainStack(now())
    }

    /** [EthernetEndpoint] 的处理结果去处。 */
    private val endpointOutput = object : EthernetEndpoint.Output {
        override fun sendToPhone(frame: ByteArray, offset: Int, length: Int) {
            sendEthernetFrame(frame, offset, length)
        }

        override fun deliverToTunnel(packet: ByteArray, offset: Int, length: Int) {
            // TUN 的替代品就是用户态协议栈：把 IPv4 包直接交给它。
            stack.onIpv4Packet(packet, offset, length, now())
        }
    }

    /** 协议线程每次循环：推进栈定时器、检查主动连接、搬运数据。 */
    private fun tick() {
        val nowMillis = now()
        stack.onTick(nowMillis)
        checkPendingConnects(nowMillis)
        drainStack(nowMillis)
    }

    /** 把协议栈攒下的输出全部送出去，并把收到的数据交给会话。 */
    private fun drainStack(nowMillis: Long) {
        // 1. 栈里待发的 IP 包 → 加以太网头发出去。
        for (packet in stack.takeOutboundPackets()) sendIpPacket(packet)

        // 2. 新完成的入向连接 → 通知会话"accept 到一条"。
        while (true) {
            val connection = stack.acceptTcp() ?: break
            val listener = findListenByPort(connection.tuple.localPort)
            if (listener == null) {
                options.log("accept 到连接但找不到对应监听（端口 ${connection.tuple.localPort}），丢弃")
                stack.closeTcp(connection.tuple, nowMillis)
                continue
            }
            synchronized(lock) {
                resources[listener.acceptId] = Resource.Tcp(listener.acceptId, connection.tuple)
            }
            val remote = TcpTuple.formatAddress(connection.tuple.remoteAddress)
            execute(session.onAccepted(listener.acceptId, remote, nowMillis))
        }

        // 3. 已建立连接上收到的数据 → 交给会话。
        deliverReceivedData(nowMillis)

        // 4. 栈里已关闭的连接 → 通知会话。
        for (tuple in stack.takeClosedTuples()) {
            val id = findTcpId(tuple) ?: continue
            synchronized(lock) { resources.remove(id) }
            execute(session.onClosed(id, nowMillis))
        }
    }

    /** 把各条连接上收到的数据交给会话。 */
    private fun deliverReceivedData(nowMillis: Long) {
        val tcpResources: List<Resource.Tcp> =
            synchronized(lock) { resources.values.filterIsInstance<Resource.Tcp>() }
        val buffer = ByteArray(options.readBufferBytes)
        for (resource in tcpResources) {
            val connection = stack.connectionByTuple(resource.tuple) ?: continue
            while (true) {
                val count = connection.read(buffer)
                if (count <= 0) break
                val data = if (count == buffer.size) buffer.copyOf() else buffer.copyOf(count)
                execute(session.onData(resource.id, data, 0, data.size, nowMillis))
            }
        }
    }

    /** 主动连接建立或超时。 */
    private fun checkPendingConnects(nowMillis: Long) {
        val established = ArrayList<PendingConnect>()
        for (pending in synchronized(lock) { pendingConnects.values.toList() }) {
            when (stack.stateOf(pending.tuple)) {
                TcpState.ESTABLISHED -> established.add(pending)
                null -> {
                    synchronized(lock) { pendingConnects.remove(pending.id) }
                    execute(session.onIoError(pending.id, "连接已关闭", nowMillis))
                }
                else -> if (nowMillis - pending.startedAt > options.connectTimeoutMillis) {
                    synchronized(lock) { pendingConnects.remove(pending.id) }
                    execute(session.onIoError(pending.id, "连接超时", nowMillis))
                }
            }
        }
        for (pending in established) {
            synchronized(lock) { pendingConnects.remove(pending.id) }
            execute(session.onConnected(pending.id, nowMillis))
        }
    }

    // ------------------------------------------------------------------ 发送

    /** 把一个 IPv4 包加以太网头发出去。 */
    private fun sendIpPacket(packet: ByteArray) {
        // 在包前面腾出以太网头的位置，让 EthernetEndpoint 填。
        val framed = ByteArray(Ethernet.HEADER_LENGTH + packet.size)
        System.arraycopy(packet, 0, framed, Ethernet.HEADER_LENGTH, packet.size)
        when (endpoint.wrapForPhone(framed, Ethernet.HEADER_LENGTH, packet.size)) {
            EthernetEndpoint.Outbound.WRAPPED -> {
                val length = endpoint.frameLength(framed, Ethernet.HEADER_LENGTH)
                sendEthernetFrame(framed, 0, length)
            }
            EthernetEndpoint.Outbound.NO_PHONE_YET ->
                options.log("还不知道手机的 MAC，丢弃一个出向包")
            EthernetEndpoint.Outbound.DROPPED ->
                options.log("出向包格式不对，已丢弃")
        }
    }

    /** 把一个以太网帧组成 NTB 发到 USB。 */
    private fun sendEthernetFrame(frame: ByteArray, offset: Int, length: Int) {
        if (length <= 0 || length > options.maxFrameBytes) return
        val block = ByteArray(Ntb16.blockLength(link.outLayout, length, link.zlpPacketSize))
        System.arraycopy(frame, offset, block, link.outLayout.datagramOffset, length)
        val total = link.outLayout.datagramOffset + length
        // 尾部补齐（NCM 要求 NTB 按 dwNtbOutMaxSize 对齐，Ntb16 的布局里已含 padding 字段）。
        val ok = try {
            link.send(block, total, SEND_TIMEOUT_MILLIS)
        } catch (e: Exception) {
            false
        }
        if (ok) {
            framesToPhone.incrementAndGet()
        } else {
            options.log("发帧失败（$length 字节），已丢弃")
        }
    }

    // ------------------------------------------------------------------ 动作执行

    private fun execute(outputs: List<SessionOutput>) {
        for (output in outputs) {
            when (output) {
                is SessionAction.Listen -> listen(output)
                is SessionAction.Connect -> connect(output)
                is SessionAction.Write -> write(output)
                is SessionAction.Close -> closeResource(output.id)
                is SessionAction.OpenUdp -> openUdp(output)
                is SessionAction.BindUdp -> bindUdp(output)
                is SessionAction.SendDatagram -> sendDatagram(output)
                is SessionEvent -> deliver(output)
            }
        }
    }

    private fun deliver(event: SessionEvent) {
        try {
            events(event)
        } catch (e: Exception) {
            options.log("事件回调抛出异常（${describe(e)}），已忽略")
        }
    }

    private fun listen(action: SessionAction.Listen) {
        stack.listenTcp(action.port)
        synchronized(lock) {
            resources[action.id] = Resource.Listen(action.id, action.channel, action.port, action.acceptId)
        }
        // 用户态栈的端口由我们自己定，立刻就知道实际端口。
        execute(session.onListening(action.id, action.port, now()))
    }

    private fun connect(action: SessionAction.Connect) {
        val address = ipv4ToInt(action.host)
        if (address == null) {
            execute(session.onIoError(action.id, "连接目标地址不合法：${action.host}", now()))
            return
        }
        val connection = stack.connectTcp(address, action.port, now())
        if (connection == null) {
            execute(session.onIoError(action.id, "连接 ${action.host}:${action.port} 失败：连接数已满", now()))
            return
        }
        synchronized(lock) {
            resources[action.id] = Resource.Tcp(action.id, connection.tuple)
            pendingConnects[action.id] = PendingConnect(action.id, connection.tuple, now())
        }
    }

    private fun write(action: SessionAction.Write) {
        val resource = synchronized(lock) { resources[action.id] } as? Resource.Tcp ?: return
        stack.writeTcp(resource.tuple, action.bytes, 0, action.bytes.size, now())
    }

    private fun openUdp(action: SessionAction.OpenUdp) {
        // 用户态栈统一按"绑本地端口"处理，发送时再指定目标。
        stack.bindUdp(0)
        val port = stack.boundUdpPort()
        synchronized(lock) { resources[action.id] = Resource.Udp(action.id, port) }
        remoteUdpTargets[action.id] = action.remoteHost to action.remotePort
    }

    private fun bindUdp(action: SessionAction.BindUdp) {
        stack.bindUdp(action.localPort)
        val port = stack.boundUdpPort()
        synchronized(lock) { resources[action.id] = Resource.Udp(action.id, port) }
        execute(session.onListening(action.id, port, now()))
    }

    private fun sendDatagram(action: SessionAction.SendDatagram) {
        val resource = synchronized(lock) { resources[action.id] } as? Resource.Udp ?: return
        val target = remoteUdpTargets[action.id]
        if (target == null) {
            options.log("UDP 发送缺少目标地址（id=${action.id}）")
            return
        }
        val address = ipv4ToInt(target.first) ?: return
        stack.sendUdp(address, target.second, resource.port, action.bytes)
        for (packet in stack.takeOutboundPackets()) sendIpPacket(packet)
    }

    private fun closeResource(id: Int) {
        val resource = synchronized(lock) { resources.remove(id) } ?: return
        when (resource) {
            is Resource.Listen -> stack.stopListening(resource.port)
            is Resource.Tcp -> stack.closeTcp(resource.tuple, now())
            is Resource.Udp -> Unit
        }
        synchronized(lock) { pendingConnects.remove(id) }
        remoteUdpTargets.remove(id)
    }

    // ------------------------------------------------------------------ 工具

    private fun findListenByPort(port: Int): Resource.Listen? = synchronized(lock) {
        resources.values.filterIsInstance<Resource.Listen>().firstOrNull { listen -> listen.port == port }
    }

    private fun findTcpId(tuple: TcpTuple): Int? = synchronized(lock) {
        resources.values.filterIsInstance<Resource.Tcp>().firstOrNull { tcp -> tcp.tuple == tuple }?.id
    }

    /** 把 "192.168.66.1" 转成 Int（网络序）。格式不对返回 null。 */
    private fun ipv4ToInt(host: String): Int? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        var value = 0
        for (part in parts) {
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            value = (value shl 8) or octet
        }
        return value
    }

    private fun now(): Long = System.nanoTime() / 1_000_000

    private fun describe(t: Throwable): String = "${t.javaClass.simpleName}: ${t.message}"

    companion object {
        /** 发一块 NTB 的超时（毫秒）。 */
        private const val SEND_TIMEOUT_MILLIS = 1_000

        /** 结束标记：一个长度为 0 的"帧"。 */
        private val STOP_MARKER = ByteArray(0)
    }
}
