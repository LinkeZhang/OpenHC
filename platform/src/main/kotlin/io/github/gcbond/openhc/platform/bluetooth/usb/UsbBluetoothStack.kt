package io.github.gcbond.openhc.platform.bluetooth.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 用户态蓝牙栈：把 HCI / L2CAP / SDP / RFCOMM 串起来，对外提供「登记服务并监听」「连对端服务」两件事。
 *
 * 用在安卓 4.4 这类内核没有蓝牙子系统的车机上——系统 `BluetoothAdapter` 完全不可用，
 * 应用自己驱动一个 USB 蓝牙 dongle。
 *
 * 生命周期：[open] 打开 dongle 并初始化到可连接状态；之后 [listen] 登记服务、等手机连；
 * 或 [connect] 主动连手机。用完 [close]。
 *
 * 线程：所有回调都在读线程上，不要阻塞；内部状态用锁保护。
 */
class UsbBluetoothStack(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val localName: String,
    private val keyStore: LinkKeyStore? = null,
    private val log: (String) -> Unit,
) : Closeable {

    /**
     * 首次配对时车机屏幕上显示的 6 位连接码。
     *
     * 【为什么必须用连接码当 PIN】Mate 40 这类手机不主动发起 SSP，控制器会退化成
     * legacy PIN 配对（实测事件链：0x17 Link Key Request → 回「没有」→ 0x16 PIN Code Request）。
     * 此时手机期待输入的 PIN 就是扫码拿到的连接码，不是 "000000"。
     * 之前写死 "000000"，Mate 40 不认，静默等到 LMP 超时（状态 0x22）。
     *
     * 会话层每次连接生成新的连接码，所以这里用可写属性，由上层在启动时设置。
     */
    @Volatile
    var pairingPin: String? = null

    /**
     * 链路密钥的持久化存储。
     *
     * 【为什么必须要持久化】对照系统蓝牙的成功会话（TNT go，安卓 9，btsnoop 金标准）：
     * 手机之所以发 `EVT 0x17 Link Key Request` 而不是重新配对，是因为对端（TNT go）
     * 在 `bt_config.conf` 里存着这台手机的 link key。有了密钥，控制器会直接走
     * 「回 0x040B → 控制器自己加密」的快速路径，全程不需要 PIN/SSP 交互。
     *
     * 我们的用户态栈原来把密钥放在内存 ConcurrentHashMap 里，进程一重启就丢，
     * 于是每次连接都是全新配对，每次都被推进 legacy PIN 分支，永远拿不到加密链路。
     *
     * platform 模块不依赖 Context，所以这里只留一个接口，由 app 层用
     * SharedPreferences 实现。
     */
    interface LinkKeyStore {
        /** 取已存的密钥；没有就返回 null。 */
        fun load(address: String): ByteArray?

        /** 存下新协商出的密钥。 */
        fun save(address: String, key: ByteArray)

        /**
         * 删掉某个对端的密钥。
         *
         * 认证失败（0x05）说明两边密钥不一致，必须把本地这份也删掉，
         * 否则每次重连都会拿同一个坏密钥去认证，永远失败。
         */
        fun remove(address: String) {}
    }

    /** 上层要监听的服务：一个 UUID + 服务名。 */
    class ServiceSpec(val uuid: UUID, val name: String)

    /** 收到连接后的回调。 */
    interface Events {
        /** 有手机连上来，[address] 是对端地址。 */
        fun onPeerConnected(address: String)

        /** 服务已就绪（SDP 登记完、RFCOMM 在听）。 */
        fun onReady(localAddress: String)

        /** 某条数据链路建立（[channel] 是服务通道号）。 */
        fun onChannelOpened(channel: Int, uuid: UUID?)

        /** 收到数据。 */
        fun onChannelData(channel: Int, data: ByteArray)

        /** 通道关闭。 */
        fun onChannelClosed(channel: Int)

        /** 致命错误。 */
        fun onError(message: String)
    }

    private val lock = Any()

    private var transport: UsbHciTransport? = null
    private var hci: HciController? = null
    private var l2cap: L2cap? = null
    private val sdpServers = ConcurrentHashMap<Int, SdpServer>() // cid → sdp（每条 SDP 通道一个）

    /** RFCOMM PSM 上的复用器：一个 ACL 连接一个。 */
    private var mux: RfcommMux? = null

    /** 服务通道号 → 服务 UUID（监听侧）。 */
    private val channelToUuid = ConcurrentHashMap<Int, UUID>()

    /** 服务 UUID → 服务通道号（监听侧）。 */
    private val uuidToChannel = ConcurrentHashMap<UUID, Int>()

    /** 已建立的 DLCI → 服务通道号。 */
    private val dlciToChannel = ConcurrentHashMap<Int, Int>()

    /**
     * 别名通道 → 主通道。
     *
     * 【为什么需要别名通道】原生车机（rk_native2.cfa rec1043）给手机回的 SDP 应答里有 **3 条 FE35 记录**，
     * 服务通道号 11 / 12 / 13；TNT go 系统蓝牙只有 1 条也能跑通，所以这条差异长期没被发现。
     *
     * 外挂 dongle 路径的实测（l377c.txt）：0x8003 认证应答发出去之后，手机整整 9 秒零字节，
     * 然后直接 DISC 掉控制通道；而原生/系统蓝牙路径在同一步之后手机会立刻在**第二条 FE35 通道**
     * 上发 `7f84`（外层类型 4）开始协商 WiFi 数据通道（rk_native2.cfa rec1106）。
     *
     * 也就是说：手机要开第二条 FE35 连接来做数据通道协商，SDP 只报 1 条 FE35 时它找不到可用通道，
     * 于是放弃。这里把多出来的 FE35 记录登记成「别名通道」，建立后统一映射回主通道，
     * 数据仍然交给同一个控制通道 endpoint 处理。
     */
    private val aliasToChannel = ConcurrentHashMap<Int, Int>()

    /** 服务通道号 → 最近一次从它收到数据的 DLCI（同一条服务可能有多条 DLCI）。 */
    private val lastDlciByChannel = ConcurrentHashMap<Int, Int>()

    @Volatile
    private var closed = false

    @Volatile
    var localAddress: String = ""
        private set

    /** ACL 连接句柄。 */
    @Volatile
    private var aclHandle = -1

    /** 当前 ACL 对端地址，加密事件里要用来作废未认证密钥。 */
    private var lastPeerAddress: String? = null

    /** 链路是否已加密。兜底定时器据此判断要不要补发认证。 */
    @Volatile
    private var encryptionDone = false

    /**
     * 已配对的链路密钥缓存：地址 → 密钥。
     *
     * 内存里这一份是热缓存；[keyStore] 非空时还会落到持久化存储，跨进程重启有效。
     */
    private val linkKeys = ConcurrentHashMap<String, ByteArray>()

    // ---------------------------------------------------------------- 打开

    /** 打开 dongle 并初始化。成功后 [events].onReady 会被调用。 */
    fun open(events: Events) {
        stackEvents = events
        val sink = object : UsbHciTransport.Sink {
            override fun onEvent(packet: ByteArray) = hci?.onEvent(packet) ?: Unit
            override fun onAcl(packet: ByteArray) = hci?.onAcl(packet) ?: Unit
            override fun onTransportError(message: String) = events.onError(message)
        }
        val t = try {
            UsbHciTransport.open(usbManager, device, sink, log)
        } catch (e: Exception) {
            events.onError("打开 USB 蓝牙失败：${e.message}")
            return
        }
        transport = t
        val controller = HciController(t, ControllerListener(events), log)
        hci = controller
        val l2 = L2cap(controller, L2capListener(events), log)
        l2cap = l2

        // HCI 初始化要放在独立线程，避免阻塞调用方（命令同步等应答）。
        daemon("OpenHC-UsbBtInit") {
            try {
                val addr = controller.initialize(localName, CLASS_OF_DEVICE)
                localAddress = addr
                events.onReady(addr)
            } catch (e: Exception) {
                if (!closed) events.onError("初始化 USB 蓝牙失败：${e.message}")
            }
        }
    }

    // ---------------------------------------------------------------- 监听（服务端）

    /**
     * 登记服务并进入「等手机连」状态。服务通道号由调用方按 [channels] 给出（UUID → 通道号），
     * 保证和调用方（hub / endpoint）记的号一致——SDP 报给手机的通道号必须等于 RFCOMM 实际用的号。
     */
    fun listen(channels: Map<UUID, Int>) {
        for ((uuid, ch) in channels) {
            if (ch !in 1..30) continue
            uuidToChannel[uuid] = ch
            channelToUuid[ch] = uuid
            // 这个通道号原来被当成控制服务的别名：现在有真正的服务要用，撤掉别名。
            aliasToChannel.remove(ch)
        }
        log("USB 蓝牙登记监听：${channels.entries.joinToString { "${serviceName(it.key)}→通道 ${it.value}" }}")
    }

    // ---------------------------------------------------------------- 连接（客户端）

    /** 主动连对端（车机回连手机）。连上后按 [uuid] 查 SDP 拿通道号、建 RFCOMM。 */
    fun connect(address: String, uuid: UUID) {
        val h = hci ?: return
        pendingConnectAddress = address
        pendingConnectUuid = uuid
        pendingClientUuid = uuid
        log("USB 蓝牙去连 $address（找 $uuid）")
        h.createConnection(address)
    }

    @Volatile
    private var pendingConnectAddress: String? = null

    @Volatile
    private var pendingConnectUuid: UUID? = null

    // ---------------------------------------------------------------- 数据发送

    /** 客户端（车机主动连）已建好的 RFCOMM 通道号；没有为 -1。 */
    @Volatile
    private var clientChannel = -1

    /** 客户端写数据。 */
    fun writeClient(data: ByteArray) {
        val ch = clientChannel
        if (ch < 0) return
        write(ch, data)
    }

    /** 客户端断开。 */
    fun closeClient() {
        val ch = clientChannel
        if (ch >= 0) closeChannel(ch)
        clientChannel = -1
    }

    /** 往某个服务通道写数据。 */
    fun write(channel: Int, data: ByteArray) {
        val dlci = pickDlci(channel) ?: return
        mux?.write(dlci, data)
    }

    /**
     * 挑一条属于 [channel] 的 DLCI 来发数据。
     *
     * 控制服务现在有 3 条 FE35 记录，手机可能同时建起两条 DLCI（原生就是这样：一条跑认证消息、
     * 一条跑 WiFi 数据通道协商）。优先用「最近一次从它收到数据」的那条，保证应答回到手机刚用的通道上；
     * 没收到过数据时退回第一条。
     */
    private fun pickDlci(channel: Int): Int? {
        val preferred = lastDlciByChannel[channel]
        if (preferred != null && dlciToChannel[preferred] == channel) return preferred
        return dlciToChannel.entries.firstOrNull { it.value == channel }?.key
    }

    /** 关某个服务通道。 */
    fun closeChannel(channel: Int) {
        val dlci = pickDlci(channel) ?: return
        mux?.closeDlc(dlci)
        dlciToChannel.remove(dlci)
        lastDlciByChannel.remove(channel)
    }

    // ---------------------------------------------------------------- 控制器回调

    private inner class ControllerListener(private val events: Events) : HciController.Listener {
        override fun onAclData(handle: Int, payload: ByteArray) {
            l2cap?.onAclData(handle, payload)
        }

        override fun onAclConnected(handle: Int, address: String) {
            if (handle < 0) {
                events.onError("连不上手机 $address")
                return
            }
            aclHandle = handle
            lastPeerAddress = address
            events.onPeerConnected(address)
            // 连上后**先不**主动发 Authentication Requested(0x0411)，等手机自己发起；
            // 但 3 秒内没动静就补一次（见 scheduleEncryptionFallback）。
            //
            // 为什么不一上来就发：手机会用 EVT 0x17 主动要密钥（本地有密钥时），
            // 这时候直接回 0x040B 走最快路径。一上来就 0x0411 反而可能抢跑。
            // 但也不能完全不发——375 试过纯被动，结果手机压根不发起认证，直接断链。
            //
            // 策略：
            //  - 手机主动发 0x17：回 0x040B（有密钥）或 Negative Reply（无密钥，进 SSP/PIN）。
            //  - 3 秒无动静：补 0x0411 推动认证。
            // 加密完成后（EVT 0x08）手机才会在链路上发 nearby 数据。
            log("已连上 $address，等手机发起认证/加密")
            // 照金标准做：连上先读对端特性（第 183 条 CMD 0x041B）。
            // 这一步本身不发认证，只是让控制器拿到 LMP features，后续手机发
            // EVT 0x17 时控制器才知道对端支持 SSP 还是只能走 legacy PIN。
            hci?.readRemoteSupportedFeatures(handle)
            // 兜底：3 秒内链路还没加密，说明手机没主动发起，这时候才补一次 0x0411。
            // 首次配对场景下手机可能不会自己发 0x17，需要我们从这一侧推动。
            scheduleEncryptionFallback(handle, address)
            // 本机主动连的情况：连上后要主动开 SDP 查服务。
            val target = pendingConnectAddress
            if (target != null && target == address) {
                val uuid = pendingConnectUuid
                pendingConnectAddress = null
                pendingConnectUuid = null
                if (uuid != null) startClientLookup(handle, uuid)
            }
        }

        override fun onEncryptionChange(handle: Int, enabled: Boolean, authenticated: Boolean) {
            if (enabled) encryptionDone = true
            log(
                when {
                    !enabled -> "链路加密被关闭：手机可能不再发数据"
                    authenticated -> "链路已加密且已认证（事件 0x08 报 0x02）"
                    else -> "链路已加密（事件 0x08 只报 0x01，dongle 固件不置认证位，属正常）"
                },
            )
            // 【381 的「未认证就作废密钥」已在 383 撤掉】
            //
            // 381 当时的推理是：0x08 报 0x01 说明密钥未认证，删掉它下次就会走完整 SSP 拿到 0x02。
            // 382 实测证伪了这条：SSP 完整走通（0x32→0x33→0x36），0x08 依然是 01。
            // 也就是说 CSR8510 固件根本不报认证位，删密钥除了让每次连接都重新配一遍，没有任何收益。
            //
            // 金标准 rk_native2.cfa 走的是完全相反的路：手机发 0x17 要密钥时，车机直接回
            // 持久化密钥（CMD 0x040B），控制器拿它加密，0x08 就报 02，全程不做 SSP。
            // 所以正确做法是「尽量复用密钥」，而不是「见到 01 就删」。
            // 密钥真正失效时（手机侧删了配对记录），控制器会回认证失败 0x05，
            // 那条路径由 onAuthenticationComplete 负责清密钥，不需要在这里提前删。
        }

        override fun onAclDisconnected(handle: Int, reason: Int) {
            if (handle == aclHandle) aclHandle = -1
            mux = null
            dlciToChannel.clear()
            lastDlciByChannel.clear()
            sdpServers.clear()
            clientChannel = -1
            pendingClientRfcomm.clear()
            clientSdpPending.clear()
            clientSdpBuffers.clear()
            log("ACL 链路断开（句柄 $handle，原因 0x%02X）".format(reason))
            // 断开不一定是致命错误：手机自己断掉、超时都会走到这里。先让已建立的通道各自报关闭，
            // 上层据此决定要不要重连；不要当成「栈挂了」。
            for (ch in channelToUuid.keys.toList()) {
                events.onChannelClosed(ch)
            }
        }

        override fun onPinCodeRequest(address: String): ByteArray? {
            // legacy 配对（控制器退化到 PIN 分支）时要回的 PIN。
            //
            // 【必须是扫码拿到的 6 位连接码】华为 HiCar 的扫码配对把连接码当 PIN 用。
            // Mate 40 不主动发起 SSP，控制器就走 legacy 分支（实测 EVT 0x16），
            // 回 "000000" 手机不认，静默到 LMP 超时（状态 0x22）。
            // 连接码由上层在每次连接开始时设进 [pairingPin]。
            val pin = pairingPin
            if (pin != null && pin.length == 6) {
                log("手机要 PIN 码（legacy 配对），回连接码（${pin.length} 位）")
                return pin.toByteArray()
            }
            // 没有连接码时才用兜底 PIN。长度必须 6 位：华为 HiCar 只接受 6 位，
            // 回 4 位会让手机立刻终止配对。
            log("手机要 PIN 码（legacy 配对），但没有连接码，回兜底 000000")
            return "000000".toByteArray()
        }

        override fun onLinkKeyRequest(address: String): ByteArray? {
            val cached = linkKeys[address]
            if (cached != null) return cached
            val stored = keyStore?.load(address)
            if (stored != null) {
                linkKeys[address] = stored
                log("用持久化的链路密钥回手机：$address（${stored.size} 字节）")
                return stored
            }
            // 【383 的死锁】首次配对、本地没有密钥时，回占位密钥会无限循环：
            //   手机发 0x17 要密钥 → 我们回占位密钥 → 控制器拿它认证 → 0x05 失败
            //   → 手机再发 0x17 → 又回占位密钥 → …… 全程没有任何 SSP 事件（0x31/0x32/0x33/0x36）。
            // 383 日志里 21:18:08 和 21:18:15 两轮一模一样，手机连配对流程都不肯进。
            //
            // 372 当时能靠占位密钥走通，是因为它持久化里**本来存着一条过期密钥**：
            // 手机侧也有对应记录，收到后做认证、失败，才愿意重新配对。
            // 而 383 是彻底干净的环境（我们删过密钥），手机认为「这台设备从没配过」，
            // 占位密钥它根本不认，于是死循环。
            //
            // 正确做法：本地确实没有密钥时回 Negative Reply（0x040C），明确告诉手机
            // 「我没有，请你发起配对」。控制器收到这个应答才会进入 SSP。
            // 376 当时回 Negative Reply 走到 legacy PIN（EVT 0x16）是因为当时 IO 能力
            // 配的是 NoInputNoOutput 且没要求 MITM，SSP 被判定不可用才退化。
            // 现在 IO 能力回 DisplayYesNo + MITM，SSP 可用，Negative Reply 会正常进 SSP。
            log("手机要链路密钥，本地没有：$address → 回 Negative Reply，请手机发起完整配对")
            return null
        }

        override fun onLinkKeyCreated(address: String, key: ByteArray) {
            linkKeys[address] = key
            keyStore?.save(address, key)
            log("记下链路密钥：$address（${key.size} 字节，已持久化=${keyStore != null}）")
        }

        override fun onSimplePairingComplete(address: String, status: Int) {
            log("配对完成：$address 状态 0x%02X".format(status))
        }

        /**
         * 认证失败：本地密钥和手机侧对不上。
         *
         * 【为什么必须删密钥】手机侧删过配对记录、或我们存的密钥来自另一次配对时，
         * 手机发 EVT 0x17 要密钥，我们回旧密钥，控制器认证就返回 0x05，
         * 链路永远停在明文 —— 手机拿到 SDP 结果后直接断链，表现就是扫码连不上。
         * 删掉本地密钥 + 让控制器也忘掉，下次连接才能走完整 SSP 重新配对。
         */
        override fun onAuthenticationFailed(address: String, status: Int) {
            val had = linkKeys.remove(address)
            keyStore?.remove(address)
            log(
                "认证失败（状态 0x%02X）：清掉本地链路密钥 $address（内存里有=%s），下次重连走完整配对"
                    .format(status, had != null),
            )
            hci?.deleteStoredLinkKey(address)
            // 不主动断链：手机拿完 SDP 结果本来就会断（实测 21:56:58 自己发 L2CAP Disconnect），
            // 这里主动断反而会触发上层自动重连风暴。清掉密钥后，下一次连接自然会走完整配对。
        }
    }

    // ---------------------------------------------------------------- L2CAP 回调

    private inner class L2capListener(private val events: Events) : L2cap.Listener {
        override fun onConnectionRequest(psm: Int): Boolean = when (psm) {
            L2cap.PSM_SDP -> true
            L2cap.PSM_RFCOMM -> true
            else -> false
        }

        override fun onChannelOpened(channel: L2cap.L2capChannel) {
            when (channel.psm) {
                L2cap.PSM_SDP -> {
                    val pendingUuid = clientSdpPending[channel.cid]
                    if (pendingUuid != null) sendClientSdpQuery(channel, pendingUuid) else openSdp(channel)
                }
                L2cap.PSM_RFCOMM -> {
                    val sc = pendingClientRfcomm.remove(channel.cid)
                    if (sc != null) startClientRfcomm(channel, sc) else openRfcomm(channel, events)
                }
                else -> log("未处理的 PSM 0x%04X".format(channel.psm))
            }
        }

        override fun onChannelData(channel: L2cap.L2capChannel, data: ByteArray) {
            when (channel.psm) {
                L2cap.PSM_SDP -> {
                    // 服务端 SDP 或客户端 SDP 查询应答，二者其一。
                    val server = sdpServers[channel.cid]
                    if (server != null) server.onRequest(data) else onClientSdpData(channel, data)
                }
                L2cap.PSM_RFCOMM -> mux?.onL2capData(data)
            }
        }

        override fun onChannelClosed(channel: L2cap.L2capChannel) {
            sdpServers.remove(channel.cid)
            if (channel.psm == L2cap.PSM_RFCOMM) {
                mux = null
                dlciToChannel.clear()
            }
        }
    }

    private fun openSdp(channel: L2cap.L2capChannel) {
        // 服务记录每次应答时现取（recordsProvider）：手机连上来的顺序不确定，
        // FE36 认证服务常常是在 FE35 通道建立之后才登记进来的，拍快照会让它查不到。
        val server = SdpServer({ pdu -> channel.write(pdu) }, log) {
            val specs = mutableListOf<SdpServer.ServiceRecord>()
            for ((uuid, ch) in uuidToChannel.entries) {
                specs += SdpServer.ServiceRecord(listOf(uuid), ch, serviceName(uuid))
                // 控制服务（FE35）额外报 2 条同 UUID、不同通道号的记录，对齐原生车机的 3 条。
                // 手机靠第二条 FE35 连接发起 WiFi 数据通道协商（见 aliasToChannel 的说明）。
                if (uuid == UUID_CONTROL) {
                    for (alias in aliasChannelsOf(ch)) {
                        specs += SdpServer.ServiceRecord(listOf(uuid), alias, serviceName(uuid))
                    }
                }
            }
            // 不再额外报 SerialPort：它的通道号复用控制通道，handle 会和 FE35 那条撞车
            // （handle = 0x00010000 + 通道号），原生车机也只报 FE35，没有这条。
            specs
        }
        server.register(emptyList())
        sdpServers[channel.cid] = server
        log(
            "SDP 通道就绪（cid ${channel.cid}），当前登记 ${uuidToChannel.size} 条服务" +
                "，控制服务别名通道 ${aliasToChannel.entries.joinToString { "${it.key}→${it.value}" }}",
        )
    }

    /**
     * 给控制通道 [main] 配两个别名通道号（1..30 里没被占用的最小两个），并登记映射。
     *
     * 幂等：同一主通道反复调用返回同一批别名。
     */
    private fun aliasChannelsOf(main: Int): List<Int> {
        synchronized(aliasToChannel) {
            val existing = aliasToChannel.entries.filter { it.value == main }.map { it.key }.sorted()
            if (existing.size >= ALIAS_PER_CONTROL) return existing.take(ALIAS_PER_CONTROL)
            val result = existing.toMutableList()
            // 别名通道号优先照抄原生车机（rk_native2.cfa 报的是 11/12/13），
            // 这样 DLCI 也落在原生用的那一段（22/24/26），手机侧不会遇到不常见的通道号。
            // 11/12 被占用时再从高位往下找空号。
            for (preferred in ALIAS_PREFERRED) {
                if (result.size >= ALIAS_PER_CONTROL) break
                if (preferred == main) continue
                if (channelToUuid.containsKey(preferred) || aliasToChannel.containsKey(preferred)) continue
                aliasToChannel[preferred] = main
                result += preferred
            }
            var candidate = 30
            while (result.size < ALIAS_PER_CONTROL && candidate >= 1) {
                val used = channelToUuid.containsKey(candidate) ||
                    aliasToChannel.containsKey(candidate) || candidate == main
                if (!used) {
                    aliasToChannel[candidate] = main
                    result += candidate
                }
                candidate--
            }
            return result.sorted()
        }
    }

    private fun serviceName(uuid: UUID): String = serviceNames[uuid] ?: "OpenHC"

    /** 服务名表（供 SDP 的 ServiceName 属性用）。 */
    val serviceNames = ConcurrentHashMap<UUID, String>()

    private fun openRfcomm(channel: L2cap.L2capChannel, events: Events) {
        // 对端（手机）是发起方。
        val m = RfcommMux(channel, initiator = false, MuxListener(events), log)
        mux = m
        log("RFCOMM 通道就绪（cid ${channel.cid}），等手机建复用器")
    }

    private inner class MuxListener(private val events: Events) : RfcommMux.Listener {
        override fun onMuxEstablished() {
            log("RFCOMM 复用器已建立")
            // 诊断：5 秒后打一次已建 DLCI 清单。
            // 金标准（rk_native2.cfa）里手机会在认证之前就建起第二条 FE35 通道（DLCI 8），
            // 认证完立刻在那条上发 7f84 协商 WiFi 数据通道。我们这边如果 5 秒后只有一条 DLCI，
            // 就说明手机根本没打算开第二条 —— 问题在 SDP 报的服务记录，不在后面的协议。
            daemon("OpenHC-UsbBtDlcDump") {
                try {
                    Thread.sleep(DLCI_DUMP_DELAY_MS)
                } catch (_: InterruptedException) {
                    return@daemon
                }
                log(
                    "诊断：复用器建立 ${DLCI_DUMP_DELAY_MS}ms 后已建 DLCI " +
                        dlciToChannel.entries.joinToString { "${it.key}→通道 ${it.value}" } +
                        "；别名 ${aliasToChannel.entries.joinToString { "${it.key}→${it.value}" }}",
                )
            }
        }

        override fun onDlcEstablished(dlci: Int) {
            val raw = dlci ushr 1
            // 别名通道（SDP 里多报的那几条 FE35）统一映射回主控制通道：
            // 上层只认一个控制通道 endpoint，两条 DLCI 的数据都交给它。
            val channel = aliasToChannel[raw] ?: raw
            val uuid = channelToUuid[channel]
            dlciToChannel[dlci] = channel
            log(
                "RFCOMM 数据链路：DLCI $dlci → 服务通道 $channel${if (raw != channel) "（别名自 $raw）" else ""}" +
                    (if (uuid != null) "（$uuid）" else ""),
            )
            events.onChannelOpened(channel, uuid)
        }

        override fun onDlcData(dlci: Int, data: ByteArray) {
            val channel = dlciToChannel[dlci] ?: (dlci ushr 1)
            // 记下这条通道最近一次是从哪个 DLCI 收的：同一条服务通道可能有多条 DLCI
            // （控制服务报了 3 条 FE35），应答必须回到手机刚才用的那条上。
            lastDlciByChannel[channel] = dlci
            events.onChannelData(channel, data)
        }

        override fun onDlcClosed(dlci: Int, reason: Int) {
            val channel = dlciToChannel.remove(dlci) ?: (dlci ushr 1)
            events.onChannelClosed(channel)
        }

        override fun onMuxClosed() = log("RFCOMM 复用器关闭")
    }

    // ---------------------------------------------------------------- 客户端查服务

    /**
     * 加密兜底：连上后 6 秒链路还没加密，才补一次 Authentication Requested(0x0411)。
     *
     * 【为什么改成 6 秒（395）】394 起 `Write Authentication Enable` 已改成 1，
     * 认证由**控制器自己**在链路建立后发起。Host 再抢着发 0x0411 会和控制器打架：
     * 394 实测 Mate 40 就是被 Host 的 0x0411 推着走，直接退化到 legacy PIN 分支，
     * 然后卡在「等用户输 PIN」30 秒超时（状态 0x22）。
     * 所以兜底时间从 3 秒放宽到 6 秒，先让控制器自己走 SSP；6 秒还没加密说明控制器
     * 没主动发起（对端不配合），这时 Host 再补一发推动。
     *
     * 【为什么必须保留 0x0411】375 把它删掉改成纯被动等待，结果直接倒退：
     * 手机连 0x17 都不发，12 秒后 ACL 断开（0x13），比 372 的「认证三轮全通」差一整层。
     *
     * 原生 rk3399 系统蓝牙（rk_sys.cfa rec951）在读完特性后明确发了 0x0411：
     *   rec920  CMD 0x041B ReadRemoteFeatures
     *   rec929  CMD 0x041C ReadRemoteExtFeat page1
     *   rec951  CMD 0x0411 Auth_Requested handle 0x0c00
     *   rec955  CMD 0x040B LinkKeyReply  ← 本地有密钥，直接回，控制器自己加密
     * 说明 0x0411 本身没错，它只是「推动认证」，具体走 SSP 还是 PIN 由控制器按
     * 对端特性和本地密钥决定。
     */
    private fun scheduleEncryptionFallback(handle: Int, address: String) {
        Thread {
            try {
                Thread.sleep(ENCRYPTION_FALLBACK_MS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (encryptionDone || aclHandle != handle) return@Thread
            log("链路 ${ENCRYPTION_FALLBACK_MS}ms 还没加密：补发 Authentication Requested(0x0411)")
            hci?.requestAuthentication(handle)
        }.apply {
            name = "OpenHC-UsbBtEncFallback"
            isDaemon = true
            start()
        }
    }

    /** 客户端 SDP 查询：cid → 要查的 uuid。 */
    private val clientSdpPending = ConcurrentHashMap<Int, UUID>()

    /** 客户端 SDP 应答缓冲：cid → 已收到的字节。 */
    private val clientSdpBuffers = ConcurrentHashMap<Int, java.io.ByteArrayOutputStream>()

    private fun startClientLookup(handle: Int, uuid: UUID) {
        val l2 = l2cap ?: return
        val sdpChannel = l2.connect(handle, L2cap.PSM_SDP)
        clientSdpPending[sdpChannel.cid] = uuid
        clientSdpBuffers[sdpChannel.cid] = java.io.ByteArrayOutputStream()
    }

    /** 客户端 SDP 通道配置完成后发 ServiceSearchAttribute，查 RFCOMM 通道号。 */
    private fun sendClientSdpQuery(channel: L2cap.L2capChannel, uuid: UUID) {
        val w = DataElement.Writer()
        // ServiceSearchPattern：SEQUENCE { UUID }
        w.startSequence()
        w.uuid(uuid)
        w.endSequence()
        val pattern = w.toByteArray()
        // AttributeIDList：只要 0x0004（ProtocolDescriptorList）。
        val attrW = DataElement.Writer()
        attrW.startSequence()
        attrW.u16(0x0004)
        attrW.endSequence()
        val attrList = attrW.toByteArray()

        val params = java.io.ByteArrayOutputStream()
        params.write(pattern)
        params.write(0xFF); params.write(0xFF) // MaximumAttributeByteCount（够大）
        params.write(attrList)
        params.write(0) // ContinuationState 长度
        val p = params.toByteArray()
        val pdu = ByteArray(5 + p.size)
        pdu[0] = SdpServer.PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST.toByte()
        pdu[1] = (p.size and 0xFF).toByte()
        pdu[2] = ((p.size ushr 8) and 0xFF).toByte()
        pdu[3] = 0
        pdu[4] = 0
        System.arraycopy(p, 0, pdu, 5, p.size)
        channel.write(pdu)
        log("客户端 SDP 查 $uuid 的通道号")
    }

    /** 处理客户端 SDP 应答，解析出 RFCOMM 通道号。 */
    private fun onClientSdpData(channel: L2cap.L2capChannel, data: ByteArray) {
        val buf = clientSdpBuffers[channel.cid] ?: return
        buf.write(data)
        val all = buf.toByteArray()
        if (all.size < 5) return
        val pduId = all[0].toInt() and 0xFF
        if (pduId != SdpServer.PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST + 1 &&
            pduId != SdpServer.PDU_SERVICE_ATTRIBUTE_REQUEST + 1
        ) return
        val plen = (all[1].toInt() and 0xFF) or ((all[2].toInt() and 0xFF) shl 8)
        if (all.size < 5 + plen) return
        val params = all.copyOfRange(5, 5 + plen)
        val channelNo = parseRfcommChannel(params)
        val uuid = clientSdpPending.remove(channel.cid)
        clientSdpBuffers.remove(channel.cid)
        if (channelNo != null) {
            log("SDP 查到通道号 $channelNo，建 RFCOMM")
            // 关掉 SDP 通道，建 RFCOMM。
            l2cap?.closeChannel(channel)
            clientChannel = channelNo
            openClientRfcomm(channel.handle, channelNo)
        } else {
            log("SDP 应答里没找到 RFCOMM 通道号")
            stackEvents?.onChannelClosed(clientServiceChannel)
        }
    }

    /** 从 ServiceAttribute 应答里解析 ProtocolDescriptorList 的 RFCOMM 通道号。 */
    private fun parseRfcommChannel(params: ByteArray): Int? {
        // params: byteCount(2) | attributeList(SEQUENCE of SEQUENCE of {id, value}) | continuationState
        try {
            val r = DataElement.Reader(params, 2)
            val list = r.readElement()
            // list 是 SEQUENCE of (SEQUENCE of attributes)，每个 attr 是 SEQUENCE{ uint16 id, value }
            for (attrSeq in list.children) {
                val kids = attrSeq.children
                if (kids.size >= 2) {
                    val id = (kids[0].value as? Long)?.toInt()
                    if (id == 0x0004) {
                        // value 是 ProtocolDescriptorList：SEQUENCE{ SEQUENCE{L2CAP}, SEQUENCE{RFCOMM, channel} }
                        val pdl = kids[1]
                        for (proto in pdl.children) {
                            val hasRfcomm = proto.children.any {
                                it.type == DataElement.TYPE_UUID && it.value.toString().startsWith("00000003")
                            }
                            if (hasRfcomm) {
                                val ch = proto.children.lastOrNull()?.let { (it.value as? Long)?.toInt() }
                                if (ch != null) return ch
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            log("解析 SDP 应答出错：${e.message}")
        }
        return null
    }

    /** 客户端建 RFCOMM：复用器 + PN + SABM。 */
    private fun openClientRfcomm(handle: Int, serviceChannel: Int) {
        val l2 = l2cap ?: return
        val rfcommL2 = l2.connect(handle, L2cap.PSM_RFCOMM)
        pendingClientRfcomm[rfcommL2.cid] = serviceChannel
    }

    /** 客户端 RFCOMM 通道建立后：建复用器、协商、SABM。 */
    private fun startClientRfcomm(channel: L2cap.L2capChannel, serviceChannel: Int) {
        val m = RfcommMux(channel, initiator = true, ClientMuxListener(serviceChannel), log)
        mux = m
        clientServiceChannel = serviceChannel
        m.openMux()
    }

    private val pendingClientRfcomm = ConcurrentHashMap<Int, Int>()
    private var clientServiceChannel = -1

    private inner class ClientMuxListener(private val serviceChannel: Int) : RfcommMux.Listener {
        private var negotiated = false
        override fun onMuxEstablished() {
            val dlci = serviceChannel shl 1
            mux?.negotiate(dlci)
            negotiated = true
        }
        override fun onDlcEstablished(dlci: Int) {
            clientChannel = dlci ushr 1
            // 和监听侧共用一套 DLCI→通道映射，write() 才能找到这条链路。
            dlciToChannel[dlci] = dlci ushr 1
            log("客户端 RFCOMM 链路建立（DLCI $dlci，通道 ${dlci ushr 1}）")
            stackEvents?.onChannelOpened(dlci ushr 1, pendingClientUuid)
        }
        override fun onDlcData(dlci: Int, data: ByteArray) {
            stackEvents?.onChannelData(dlci ushr 1, data)
        }
        override fun onDlcClosed(dlci: Int, reason: Int) {
            dlciToChannel.remove(dlci)
            stackEvents?.onChannelClosed(dlci ushr 1)
        }
        override fun onMuxClosed() = log("客户端 RFCOMM 复用器关闭")
    }

    @Volatile
    private var pendingClientUuid: UUID? = null

    /** 上层事件回调（客户端路径用）。 */
    @Volatile
    private var stackEvents: Events? = null

    override fun close() {
        if (closed) return
        closed = true
        try {
            mux?.closeMux()
        } catch (e: Exception) {
            // 忽略
        }
        l2cap?.close()
        hci?.close()
        transport?.close()
        transport = null
        hci = null
        l2cap = null
    }

    private fun daemon(name: String, body: () -> Unit) {
        val t = Thread(body, name)
        t.isDaemon = true
        t.start()
    }

    companion object {
        /**
         * 服务类别：音频/视频类设备（车机）。
         *
         * 383 对齐金标准 rk_native2.cfa rec846 的 `CMD 0x0C24 params=10011a`：
         * 原生报的是 0x1A0110（小端 10 01 1a）。0x10 是「音频/视频」主设备类的
         * 车载音频子类，0x1A 是「车载」Major Service。之前我们用 0x200404（Major=0x04
         * 音频/视频，Minor=0x04 车载），Major Service 位不同，手机侧看到的设备类型
         * 和原生不一致——HiCar 会按 CoD 判断对端是不是车机。
         */
        const val CLASS_OF_DEVICE = 0x1A0110

        /** 连上后多久链路还没加密就补发一次认证请求。 */
        private const val ENCRYPTION_FALLBACK_MS = 3000L

        /** 蓝牙控制服务（HiCar 的 FE35）。SDP 里要多报几条，手机才找得到第二条连接。 */
        val UUID_CONTROL: UUID = UUID.fromString("0000FE35-0000-1000-8000-00805F9B34FB")

        /** 控制服务在 SDP 里额外报的别名通道条数（原生车机报 3 条，我们 1 主 + 2 别名）。 */
        private const val ALIAS_PER_CONTROL = 2

        /** 别名通道的优先取值，照抄原生车机的 FE35 记录（通道 11/12/13）。 */
        private val ALIAS_PREFERRED = intArrayOf(12, 13, 11)

        /** 复用器建立后多久打一次已建 DLCI 清单（诊断用）。 */
        private const val DLCI_DUMP_DELAY_MS = 5000L
    }
}
