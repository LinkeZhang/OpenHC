package io.github.gcbond.openhc.platform.bluetooth.usb

import android.os.SystemClock
import io.github.gcbond.openhc.core.common.toHex
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap

/**
 * HCI 主机控制器：初始化适配器、处理命令应答与异步事件、管理配对和 ACL 连接。
 *
 * 这一层对上是「拿字节、给字节」：ACL 载荷（L2CAP PDU）经 [Listener.onAclData] 交出去，
 * 上层要发数据调 [sendAcl]。L2CAP/RFCOMM/SDP 都在它上面。
 *
 * 命令用「同步等应答」的方式：发命令后阻塞等对应 opcode 的命令完成/状态事件，带超时。
 * 因为所有 HCI 命令都在同一个锁里串行发，不会互相踩。异步事件（连接请求、PIN 请求等）在读线程上处理。
 *
 * 线程：读线程是 [UsbHciTransport] 的两个；命令等待在调用方线程上。
 */
class HciController(
    private val transport: UsbHciTransport,
    private val listener: Listener,
    private val log: (String) -> Unit,
) : UsbHciTransport.Sink, Closeable {

    /** 上层的回调。ACL 相关都在读线程上调用，不要阻塞。 */
    interface Listener {
        /** 收到一条完整的 ACL 载荷（L2CAP PDU），[handle] 是连接句柄。 */
        fun onAclData(handle: Int, payload: ByteArray)

        /** ACL 连接建立（对端连上来了或本机连上了对端）。 */
        fun onAclConnected(handle: Int, address: String)

        /** ACL 连接断开。 */
        fun onAclDisconnected(handle: Int, reason: Int)

        /** 需要 PIN 码（老式配对）。返回要回给对端的 PIN；返回 null 表示拒绝。 */
        fun onPinCodeRequest(address: String): ByteArray?

        /** 链路密钥请求：返回已有密钥；返回 null 让控制器重新配对。 */
        fun onLinkKeyRequest(address: String): ByteArray?

        /** 收到新的链路密钥（配对成功）。 */
        fun onLinkKeyCreated(address: String, key: ByteArray)

        /** 简单配对（SSP）完成。 */
        fun onSimplePairingComplete(address: String, status: Int)

        /**
         * 认证失败（EVT 0x06 状态非 0）。
         *
         * 最常见的是 0x05 Authentication Failure：两边链路密钥不一致（手机侧删过配对，
         * 或我们存的密钥过期）。此时链路一直停在明文，手机拿到 SDP 结果就断链，
         * 表现是「扫码连不上 / 连上了马上断」。上层应据此清掉本地失效密钥。
         */
        fun onAuthenticationFailed(address: String, status: Int) {}

        /**
         * 链路加密状态变化。
         *
         * 华为 HiCar 只在**加密链路**上才发 nearby 握手数据。明文链路上 RFCOMM 能建起来、
         * PN/SABM/MSC 全部正常应答，但应用层一个字节都不发，表现就是「连上了却永远收到 0 字节」。
         * 拿系统蓝牙做对照时日志明确写着「加密=true」，而用户态栈一直是「不加密链路」。
         *
         * [authenticated] 来自事件里 enable 字段的 bit1：0x02 = 加密且**已认证**，0x01 = 只加密。
         * 华为 HiCar 的数据通道要求已认证链路（实测原生两条成功路径都是 0x02）。
         */
        fun onEncryptionChange(handle: Int, enabled: Boolean, authenticated: Boolean = false) {}
    }

    private val commandLock = Any()

    /** 等待中的命令：opcode → 结果槽。 */
    private val pending = ConcurrentHashMap<Int, ResultSlot>()

    /**
     * 读事件的那个线程。事件回调里发的命令不能同步等应答（应答也由这个线程读），否则必然超时。
     * 见 [command]。
     */
    @Volatile
    private var eventThread: Thread? = null

    @Volatile
    private var closed = false

    @Volatile
    var localAddress: String = ""
        private set

    /** 控制器报的单个 ACL 包最大载荷（[readBufferSize] 读到），决定 [sendAcl] 的分片大小。 */
    @Volatile
    private var controllerAclMtu: Int = 64

    /**
     * 按 dongle 型号覆盖 ACL 分片上限。
     *
     * 正品 CSR8510 A10 自报 310，但实测手机 HiCar 的 0x8003 只有按 679 分两包才收得下；
     * 这个覆盖由 UsbBluetoothHub 按 VID/PID 设置，其他 dongle 保持自报值。
     */
    @Volatile
    var aclChunkOverride: Int? = null

    /** 给 RFCOMM 层判断「这一帧是否会跨 ACL 分片」。 */
    val aclMtu: Int get() = controllerAclMtu

    /** 控制器能同时容纳的未完成 ACL 包数。 */
    @Volatile
    private var controllerAclPkts: Int = 1

    /**
     * 累计收到的 Number_Of_Completed_Packets（0x13）事件数。
     *
     * 排查用：控制器收到我们写的 ACL 并真正发出去之后，会回这个事件把配额还回来。
     * 如果发了很多 ACL 但这里一直不涨，说明包根本没进控制器的发送队列（USB 层没送进去）。
     * 注意它不是一一对应的——原生日志里 136 个 ACL 只回了 74 个 0x13，且常常滞后几个包，
     * 所以只能看「有没有涨」，不能拿「数量相等」当判据。
     */
    @Volatile
    var completedPacketEvents: Int = 0
        private set

    /** 累计发出的 ACL 包数（按 HCI 分片计）。 */
    @Volatile
    var sentAclPackets: Int = 0
        private set

    /** 句柄 → 对端地址。 */
    private val handleAddress = ConcurrentHashMap<Int, String>()

    /**
     * ACL 分片重组缓冲：句柄 → 已收到的载荷。
     *
     * 一个 L2CAP PDU 可能被控制器拆成好几个 ACL 包（PB=10 首包，PB=01 续包）发上来，
     * 不重组直接当整包交给 L2CAP，长度字段一定对不上，SDP/RFCOMM 全废。
     */
    private val aclBuffers = ConcurrentHashMap<Int, java.io.ByteArrayOutputStream>()

    private class ResultSlot {
        @Volatile
        var params: ByteArray? = null

        /** 命令状态事件里的 status（命令完成事件没有它，留 -1）。 */
        @Volatile
        var status: Int = -1

        /** 这次应答是「命令状态」而不是「命令完成」。 */
        @Volatile
        var fromStatus = false

        /** 这条命令是不是「状态成功即完成」（如 Create Connection、Disconnect），不等后面的完成事件。 */
        @Volatile
        var expectComplete = true

        val lock = Object()
    }

    // ---------------------------------------------------------------- 初始化

    /**
     * 初始化控制器到「可被连接」状态：复位、读地址、设名字/类别、开可连接可发现、开 SSP。
     * 返回本机蓝牙地址；失败抛 [IOException]。
     */
    fun initialize(localName: String, classOfDevice: Int): String {
        transport.start()

        reset()
        val bdAddr = readBdAddr()
        localAddress = bdAddr
        log("USB 蓝牙就绪，本机地址 $bdAddr")

        // 事件掩码：把连接、配对、名称请求这些事件打开。
        writeEventMask()
        // 读控制器自己的 ACL 缓冲能力（规范里初始化必做的一步）。
        // 不读的话我们不知道控制器能同时收几个 ACL 包，发多了会被静默丢弃——
        // 而且拿不到 aclMtu，也就不知道单包能塞多大。
        readBufferSize()
        // 主机缓冲：给控制器上报我们的 ACL 接收能力，太小会限制吞吐。
        hostBufferSize()
        writeLocalName(localName)
        writeClassOfDevice(classOfDevice)
        // 可连接 + 可发现（Page Scan + Inquiry Scan 都开）。
        writeScanEnable(0x03)
        // 开 SSP 并给 IO 能力：车机没有输入输出，用 NoInputNoOutput → Just Works，免 PIN。
        writeSimplePairingMode(true)
        // 【375 的教训】这里曾经发过 0x0C6D 想开 Secure Connections，完全是错的：
        //   1) 0x0C6D 根本不是 SC Host Support，而是 Write_LE_Host_Support；
        //   2) 参数还得是 2 字节 01 01，375 只发了 1 字节 01，长度都不合法；
        //   3) 真正的 SC Host Support 是 0x0C7A，而 CSR8510 是 BT 4.0，压根不支持 SC。
        // 结果就是控制器状态被写乱，手机连上来后连认证都不发起（375 实测：无 0x17/0x16/0x31）。
        // 原生 rk3399 内置芯片发的是 0x0C6D 020101，那是 LE Host Support，跟 SC 无关。
        // 这里什么都不发，保持 372 的行为。
        writeIoCapability()
        // Authentication_Enable = 0。
        //
        // 【MITM 确认实验结论】临时改成 1 后：手机直接走 legacy PIN（0x16）→ 30 秒 LMP
        // 超时失败（0x22），连 SSP/0x18 都没出现；而保持 0 时走 SSP 但 Link Key Type 只报
        // 0x04（Just Works，未认证）。这颗 CSR8510 无论 0/1 都拿不到 authenticated(0x05)，
        // 属固件限制，要 MITM 只能换 dongle。故保持 0（回到能扫码的状态）。
        command(Hci.CMD_WRITE_AUTHENTICATION_ENABLE, byteArrayOf(0x00))

        log("USB 蓝牙已进入可连接状态（名称「$localName」，类别 0x%06X）".format(classOfDevice))
        return bdAddr
    }

    private fun reset() {
        // 有些控制器上电后第一条 Reset 会超时（内部固件还在起），重试两次基本都能过。
        var last: Hci.CommandComplete? = null
        for (attempt in 1..3) {
            last = command(Hci.CMD_RESET)
            if (last?.status == Hci.STATUS_SUCCESS) return
            log("HCI Reset 第 $attempt 次失败（状态 ${last?.status}），重试")
            try {
                Thread.sleep(300)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        throw java.io.IOException(
            "HCI Reset 失败（状态 ${last?.status}）。" +
                "如果这是 MTK/Realtek 芯片（很多小厂 dongle 是），它可能需要先下载固件才能用，" +
                "这种 dongle 在本车机上跑不起来；换一个免固件的（例如 CSR8510 A10）通常就能过。",
        )
    }

    private fun readBdAddr(): String {
        val r = command(Hci.CMD_READ_BD_ADDR) ?: throw java.io.IOException("读蓝牙地址超时")
        if (r.status != Hci.STATUS_SUCCESS || r.returnParams.size < 7) {
            throw java.io.IOException("读蓝牙地址失败（状态 ${r.status}）")
        }
        return Hci.addressText(r.returnParams, 1)
    }

    private fun writeEventMask() {
        // 事件掩码（8 字节）—— 逐字节对齐金标准 rk_native2.cfa rec836：`ffffffffffffbf3d`。
        // 之前是 `ffffffffff9f7b00`，关掉了 0x2D/0x2E/0x32(IO Capability Response)/0x37/
        // 0x38~0x3D 这一整片事件。其中 0x32 是 SSP 协商的中间结果，缺了它我们就看不到
        // 手机到底接受了哪种 IO 能力组合，排查时全靠猜。
        val mask = byteArrayOf(
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xBF.toByte(), 0x3D,
        )
        command(Hci.CMD_SET_EVENT_MASK, mask)
    }

    /**
     * 读控制器的 ACL 缓冲能力（HCI `Read_Buffer_Size`，0x1005）。
     *
     * 返回：ACL_MTU(2) | SCO_MTU(1) | ACL_Max_Pkts(2) | SCO_Max_Pkts(2)。
     * 其中 ACL_MTU 是**单个 ACL 包能装的最大载荷**，超过就得在 HCI 层分片；
     * ACL_Max_Pkts 是控制器能同时容纳几个未完成的 ACL 包。
     *
     * 这个值直接决定 [sendAcl] 的分片大小：之前写死 1021，如果控制器只支持更小的包，
     * 超长包会被控制器**静默丢弃**（bulkTransfer 照样返回成功，但收不到 Number_Of_Completed_Packets 事件），
     * 表现就是「连上了、命令都正常，但我们发的 L2CAP 应答手机永远收不到，3 秒后被断开」。
     */
    private fun readBufferSize() {
        val r = command(Hci.CMD_READ_BUFFER_SIZE) ?: run {
            log("读控制器缓冲能力超时，按保守值 64 字节分片")
            return
        }
        if (r.status != Hci.STATUS_SUCCESS || r.returnParams.size < 7) {
            log("读控制器缓冲能力失败（状态 ${r.status}），按保守值 64 字节分片")
            return
        }
        val p = r.returnParams
        val aclMtu = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0xFF) shl 8)
        val aclPkts = (p[4].toInt() and 0xFF) or ((p[5].toInt() and 0xFF) shl 8)
        if (aclMtu > 0) controllerAclMtu = aclMtu
        if (aclPkts > 0) controllerAclPkts = aclPkts
        log("控制器 ACL 缓冲：单包最大 $aclMtu 字节，可同时容纳 $aclPkts 个包")
    }

    private fun hostBufferSize() {
        // aclMtu(2) | scoMtu(1) | aclMaxPkt(2) | scoMaxPkt(2)
        val p = byteArrayOf(
            0x00, 0x08, // ACL MTU 2048
            0xFF.toByte(), // SCO MTU 255
            0x20, 0x00, // ACL 包数 32
            0x08, 0x00, // SCO 包数 8
        )
        command(Hci.CMD_HOST_BUFFER_SIZE, p)
    }

    private fun writeLocalName(name: String) {
        val bytes = ByteArray(248)
        val src = name.toByteArray(Charsets.UTF_8)
        System.arraycopy(src, 0, bytes, 0, minOf(src.size, 248))
        command(Hci.CMD_WRITE_LOCAL_NAME, bytes)
    }


    private fun writeClassOfDevice(cod: Int) {
        command(Hci.CMD_WRITE_CLASS_OF_DEVICE, byteArrayOf((cod and 0xFF).toByte(), ((cod ushr 8) and 0xFF).toByte(), ((cod ushr 16) and 0xFF).toByte()))
    }

    private fun writeScanEnable(mode: Int) {
        command(Hci.CMD_WRITE_SCAN_ENABLE, byteArrayOf(mode.toByte()))
    }

    private fun writeSimplePairingMode(enable: Boolean) {
        command(Hci.CMD_WRITE_SIMPLE_PAIRING_MODE, byteArrayOf(if (enable) 1 else 0))
    }

    private fun writeIoCapability() {
        // IO Capability Request Reply 需要先收到请求；这里改的是本机默认 IO 能力，
        // 用 Write Simple Pairing Debug Mode 不对，正确做法是在 IO Capability Request 事件里回。
        // 所以这里不发命令，实际 IO 能力在事件处理里给。留空函数保持结构清晰。
    }

    // ---------------------------------------------------------------- 连接

    /** 主动连对端。成功由 [Listener.onAclConnected] 通知；这里只发命令。 */
    fun createConnection(address: String) {
        val addr = Hci.addressBytes(address) ?: throw IllegalArgumentException("地址不对：$address")
        // bdaddr(6) | pktType(2) | pageScanRepMode(1) | reserved(1) | clockOffset(2) | allowRoleSwitch(1)
        val p = ByteArray(13)
        System.arraycopy(addr, 0, p, 0, 6)
        p[6] = 0x18 // DM1/DH1/DM3/DH5
        p[7] = 0x00
        p[8] = 0x01 // R1
        p[10] = 0x00
        p[11] = 0x00
        p[12] = 0x01 // 允许角色切换
        command(Hci.CMD_CREATE_CONNECTION, p, expectComplete = false)
    }

    /** 接受对端的连接请求。 */
    fun acceptConnection(address: String, role: Int = 0x01) {
        val addr = Hci.addressBytes(address) ?: return
        command(Hci.CMD_ACCEPT_CONNECTION_REQUEST, byteArrayOf(addr[0], addr[1], addr[2], addr[3], addr[4], addr[5], role.toByte()), expectComplete = false)
    }

    fun rejectConnection(address: String, reason: Int) {
        val addr = Hci.addressBytes(address) ?: return
        command(Hci.CMD_REJECT_CONNECTION_REQUEST, byteArrayOf(addr[0], addr[1], addr[2], addr[3], addr[4], addr[5], reason.toByte()))
    }

    /** 断开一条 ACL 连接。 */
    fun disconnect(handle: Int, reason: Int = Hci.REASON_LOCAL_HOST_TERMINATED) {
        command(Hci.CMD_DISCONNECT, byteArrayOf((handle and 0xFF).toByte(), ((handle ushr 8) and 0xFF).toByte(), reason.toByte()), expectComplete = false)
    }

    /**
     * 读对端支持的特性（LMP features）。
     *
     * ACL 连上后必须先做这一步，再发起认证。控制器要知道对端支持 Secure Simple Pairing
     * 才会走 SSP；不知道就会退化到 legacy PIN 配对，而 HiCar 不接受 PIN 配对。
     */
    fun readRemoteSupportedFeatures(handle: Int) {
        command(
            Hci.CMD_READ_REMOTE_SUPPORTED_FEATURES,
            byteArrayOf((handle and 0xFF).toByte(), ((handle ushr 8) and 0xFF).toByte()),
            expectComplete = false,
        )
    }

    /**
     * 对一条 ACL 发起认证（配对）。
     *
     * 对端（手机）不认识本机地址时不会主动发起认证，必须由我们请求。
     * 配对成功后控制器会回 Authentication Complete，我们随即开加密。
     */
    fun requestAuthentication(handle: Int) {
        command(
            Hci.CMD_AUTHENTICATION_REQUESTED,
            byteArrayOf((handle and 0xFF).toByte(), ((handle ushr 8) and 0xFF).toByte()),
            expectComplete = false,
        )
        log("请求认证（句柄 $handle）")
    }

    /** 开启链路加密。认证通过后必须调用，否则手机不在链路上发数据。 */
    fun enableEncryption(handle: Int) {
        command(
            Hci.CMD_SET_CONNECTION_ENCRYPTION,
            byteArrayOf(
                (handle and 0xFF).toByte(),
                ((handle ushr 8) and 0xFF).toByte(),
                0x01, // enable
            ),
            expectComplete = false,
        )
        log("请求开启链路加密（句柄 $handle）")
    }

    /**
     * 让控制器忘掉某个对端的链路密钥。
     *
     * 认证返回 0x05 说明两边密钥不一致，光删我们自己的不够——控制器内部也存了一份，
     * 不删的话下次连接它还是拿旧的去认证。
     */
    fun deleteStoredLinkKey(address: String) {
        val addr = Hci.addressBytes(address) ?: return
        // 参数：BD_ADDR(6) + Delete_All(1)，0x00 = 只删这一个地址。
        command(Hci.CMD_DELETE_STORED_LINK_KEY, addr + byteArrayOf(0x00))
        log("让控制器删掉链路密钥：$address")
    }


    /** 发 ACL 数据（[payload] 是 L2CAP PDU）。自动按控制器的最大载荷分片。 */
    fun sendAcl(handle: Int, payload: ByteArray) {
        if (closed) return
        // 【390】回到尊重控制器自报 MTU（679），并在分片之间留出间隔。
        //
        // 389 把 ≤1021 的 PDU 一律单包发出，实测：0x8001 的 999 字节 bulkTransfer
        // 返回 1003「成功」，但手机 0.26 秒后就重发 SABM 重建链路 —— 包根本没到对端。
        // 388 把它拆成 683+324 时手机能正常收下并回 0x0002。
        // 结论：CSR8510 确实发不出超过自报 MTU 的包，bulkTransfer 返回成功是假象。
        //
        // 但拆包也不是都成：0x8001（999 字节，拆 679+320）手机收下了，
        // 0x8003（757 字节，拆 679+78）手机 9.5 秒零字节、链路进 Sniff 后 DISC。
        // 手机若收到并解密失败，会回 inform(errorCode)；它什么都没回，
        // 加上链路闲置进 Sniff，说明包压根没到对端。
        // 两次的差别在时序：0x8001 发送前链路空闲；0x8003 是在**刚收完手机 1007 字节**
        // 之后 115ms 就连发两个 OUT 分片。CSR8510 在 USB 上的收发并行能力弱，
        // 接收方向还在吐数据时，OUT 突发会被丢掉。
        // 现在每个分片之间留 [ACL_FRAGMENT_GAP_MS] 的间隔，让控制器把接收方向先排空。
        // 【394 已回退】曾把分片上限抬到至少 760（ACL_SINGLE_FRAME_MIN，已删），
        // 让 0x8003（757）单包发出。但 394~397 四次实测 Mate 40 全部卡在配对阶段
        // （0x17 → 0x16 → 30 秒 0x22），这个改动一次都没被验证到。
        // 现在回到 393 的行为：完全尊重控制器自报 MTU；CSR8510 A10 由 profile 覆盖 679。
        val chunkMax = (aclChunkOverride ?: controllerAclMtu).coerceIn(27, ACL_CHUNK_BYTES)
        if (aclChunkOverride != null) log("CSR8510 A10 兼容：ACL 分片上限 $chunkMax（控制器自报 $controllerAclMtu）")

        // 【393 的「末片过短就均匀分片」和 392 的「大帧前等接收静默」都已回退】
        // 393 实测无效：均匀分片后手机仍然零响应，说明末片长度不是根因。
        // 现在回到 383 的行为：只按控制器自报 MTU 切分片，分片之间留一个间隔。
        var offset = 0
        var written = 0
        while (offset < payload.size) {
            val chunk = minOf(chunkMax, payload.size - offset)
            // 第一片 PB=10（首包），后续 PB=01（续包）；BC=00 指向同一连接。
            val pb = if (offset == 0) 0b10 else 0b01
            val packet = Hci.acl(handle, pb, 0b00, payload, offset, chunk)
            if (!transport.write(packet)) {
                log("ACL 写失败（句柄 $handle，偏移 $offset）")
                return
            }
            sentAclPackets++
            written++
            offset += chunk
            if (offset < payload.size) {
                try {
                    Thread.sleep(ACL_FRAGMENT_GAP_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
        log("发出 ACL %d 字节（句柄 %d，分片上限 %d，共 %d 包）".format(payload.size, handle, chunkMax, written))
        scheduleAclDeliveryCheck(written)
    }


    /**
     * 发出 ACL 后开一个 3 秒的观察窗口，看控制器有没有回 0x13 把配额还回来。
     *
     * 这是排查「包到底发出去没有」最直接的应用层手段（设备上抓不到 USB 层时用）：
     * - 窗口内 0x13 涨了 → 包进了控制器、确实发出去了，问题在对端或更上层；
     * - 窗口内一个都没涨 → 包在 USB 层就没进去，bulkTransfer 返回成功是假象。
     *
     * 用一条独立的守护线程做，避免阻塞调用方（sendAcl 常在事件读线程上被调用）。
     */
    private fun scheduleAclDeliveryCheck(packetCount: Int) {
        val beforeEvents = completedPacketEvents
        val beforeSent = sentAclPackets
        Thread({
            try {
                Thread.sleep(ACL_DELIVERY_CHECK_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return@Thread
            }
            val deltaEvents = completedPacketEvents - beforeEvents
            val deltaSent = sentAclPackets - beforeSent
            if (deltaEvents > 0) {
                log(
                    "ACL 投递自检：这 $ACL_DELIVERY_CHECK_MS ms 内又发了 $deltaSent 包，" +
                        "控制器归还了 $deltaEvents 次配额 → 包已进入控制器",
                )
            } else {
                log(
                    "ACL 投递自检：这 $ACL_DELIVERY_CHECK_MS ms 内发了 $deltaSent 包，" +
                        "控制器一次配额都没归还 → 包没进入控制器发送队列（bulkTransfer 返回成功但实际未送达）",
                )
            }
        }, "OpenHC-AclCheck").apply { isDaemon = true }.start()
    }

    // ---------------------------------------------------------------- 命令

    /**
     * 告诉控制器「这个句柄上我又处理完了一个 ACL 包」。
     *
     * 主机会给控制器一个 ACL 包配额（[hostBufferSize] 里报的那个），用掉一个就得还一个。
     * 不还的话控制器发满配额就不再发数据了——表现是「连上了但收不到任何 SDP/RFCOMM 应答」。
     * 每次收包都还，等于不限额（车机侧流量很小，够用）。
     */
    private fun noteCompletedPacket(handle: Int) {
        // 参数：numHandles(1)=1 | handle(2) | completedPackets(2)=1。五个字节，少一个控制器会报参数错。
        val p = byteArrayOf(
            0x01,
            (handle and 0xFF).toByte(), ((handle ushr 8) and 0xFF).toByte(),
            0x01, 0x00,
        )
        // 这条命令没有命令完成事件，不能走同步等待，直接写。
        transport.write(Hci.command(Hci.CMD_HOST_NUMBER_OF_COMPLETED_PACKETS, p))
    }

    /** 发一条命令并同步等应答（命令完成或命令状态）。超时或关闭返回 null。 */
    private fun command(opcode: Int, params: ByteArray = ByteArray(0), expectComplete: Boolean = true): Hci.CommandComplete? {
        if (closed) return null
        // 【死锁防线】在事件读线程上不能同步等应答：应答事件正是由这个线程读的，等下去永远等不到，
        // 只能超时。连接请求（要回 accept）、PIN 码请求、IO 能力请求、用户确认这些都在事件线程里回调，
        // 之前就是这样一条条超时（0x0409 / 0x040C / 0x040D 全部「等应答超时」），手机寻呼超时连不上。
        // 这些命令本身只需要「发出去」，状态由后续事件（连接完成/配对完成）体现，所以直接写、不等。
        if (Thread.currentThread() === eventThread) {
            if (!transport.write(Hci.command(opcode, params))) {
                log("命令 0x%04X 写失败".format(opcode))
                return null
            }
            return Hci.CommandComplete(opcode, byteArrayOf(0x00))
        }
        val slot = ResultSlot()
        slot.expectComplete = expectComplete
        pending[opcode] = slot
        val packet = Hci.command(opcode, params)
        if (!transport.write(packet)) {
            pending.remove(opcode)
            log("命令 0x%04X 写失败".format(opcode))
            return null
        }
        val deadline = SystemClock.elapsedRealtime() + COMMAND_TIMEOUT_MS
        synchronized(slot.lock) {
            while (slot.params == null) {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0 || closed) {
                    pending.remove(opcode)
                    log("命令 0x%04X 等应答超时".format(opcode))
                    return null
                }
                try {
                    slot.lock.wait(minOf(left, 100))
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    pending.remove(opcode)
                    return null
                }
            }
        }
        pending.remove(opcode)
        val raw = slot.params ?: return null
        if (slot.fromStatus) {
            // 命令状态事件：只有 status。拼成 `status | opcode(2)` 让调用方统一取 status。
            return Hci.CommandComplete(opcode, byteArrayOf(slot.status.toByte()))
        }
        return Hci.parseCommandComplete(raw)
    }

    // ---------------------------------------------------------------- 收包

    override fun onEvent(packet: ByteArray) {
        eventThread = Thread.currentThread()
        val event = try {
            Hci.parseEvent(packet)
        } catch (e: Exception) {
            log("事件包解析失败：${e.message}")
            return
        }
        try {
            handleEvent(event)
        } catch (e: Exception) {
            log("处理事件 0x%02X 出错：${e.javaClass.simpleName}: ${e.message}".format(event.code))
        }
    }

    private fun handleEvent(event: Hci.EventPacket) {
        // 排查用：每个事件的码都记一笔（HCI 事件很稀，不会刷屏），连不上时能看清走到哪一步。
        log("HCI 事件 0x%02X（%d 字节）：%s".format(event.code, event.params.size, event.params.toHex()))
        when (event.code) {
            Hci.EVT_COMMAND_COMPLETE -> {
                val cc = Hci.parseCommandComplete(event.params) ?: return
                pending[cc.opcode]?.let { slot ->
                    synchronized(slot.lock) {
                        slot.params = event.params
                        slot.fromStatus = false
                        slot.lock.notifyAll()
                    }
                }
            }
            Hci.EVT_COMMAND_STATUS -> {
                val cs = Hci.parseCommandStatus(event.params) ?: return
                val slot = pending[cs.opcode] ?: return
                // 有些命令只有命令状态事件、没有后续的命令完成事件（Create Connection、Disconnect、
                // Accept Connection Request 等）；这类命令收到状态就算有结果。其余命令状态成功时
                // 还要继续等后面的命令完成事件。
                if (cs.status != Hci.STATUS_SUCCESS || !slot.expectComplete) {
                    synchronized(slot.lock) {
                        slot.params = event.params
                        slot.status = cs.status
                        slot.fromStatus = true
                        slot.lock.notifyAll()
                    }
                }
            }
            Hci.EVT_NUMBER_OF_COMPLETED_PACKETS -> {
                completedPacketEvents++
                // 解析出还回来的包数，便于和发出的数量对照。
                var granted = 0
                var i = 1 // 首字节是「有几组」，每组 4 字节：handle(2) + count(2)
                while (i + 4 <= event.params.size) {
                    granted += (event.params[i + 2].toInt() and 0xFF) or
                        ((event.params[i + 3].toInt() and 0xFF) shl 8)
                    i += 4
                }
                log(
                    "控制器归还 ACL 配额 %d 个（累计事件 %d 次，已发 ACL %d 包）".format(
                        granted, completedPacketEvents, sentAclPackets,
                    ),
                )
            }
            Hci.EVT_CONNECTION_COMPLETE -> onConnectionComplete(event.params)
            Hci.EVT_CONNECTION_REQUEST -> onConnectionRequest(event.params)
            Hci.EVT_DISCONNECTION_COMPLETE -> onDisconnectionComplete(event.params)
            Hci.EVT_PIN_CODE_REQUEST -> onPinCodeRequest(event.params)
            Hci.EVT_LINK_KEY_REQUEST -> onLinkKeyRequest(event.params)
            Hci.EVT_LINK_KEY_NOTIFICATION -> onLinkKeyNotification(event.params)
            Hci.EVT_IO_CAPABILITY_REQUEST -> onIoCapabilityRequest(event.params)
            Hci.EVT_IO_CAPABILITY_RESPONSE -> onIoCapabilityResponse(event.params)
            Hci.EVT_USER_CONFIRMATION_REQUEST -> onUserConfirmationRequest(event.params)
            Hci.EVT_USER_PASSKEY_REQUEST -> onUserPasskeyRequest(event.params)
            Hci.EVT_USER_PASSKEY_NOTIFICATION -> onUserPasskeyNotification(event.params)
            Hci.EVT_SIMPLE_PAIRING_COMPLETE -> onSimplePairingComplete(event.params)
            Hci.EVT_READ_REMOTE_FEATURES_COMPLETE -> onRemoteFeaturesComplete(event.params)
            Hci.EVT_AUTH_COMPLETE -> onAuthComplete(event.params)
            Hci.EVT_ENCRYPTION_CHANGE -> onEncryptionChange(event.params)
            Hci.EVT_MODE_CHANGE -> onModeChange(event.params)
            else -> Unit
        }
    }

    /**
     * 链路模式变化：一旦进 Sniff 就立刻退出来。
     *
     * 【383 的根因】dongle 每次连上、认证三轮跑完、0x8003 刚发出去，就收到
     * `00 80 00 02 1e 03`（curr_mode = 0x02 Sniff），然后手机 9 秒零字节直接 DISC。
     * 三份金标准（rk_native2 / rk_sys / tnt_ok）全程 0 次 Mode Change —— 原生蓝牙
     * 从不让链路休眠，所以 HiCar 的数据通道协商能正常发出去。
     *
     * 参数：status(1) | handle(2) | curr_mode(1) | interval(2)。
     * curr_mode：0x00 = Active，0x01 = Hold，0x02 = Sniff。
     * 收到 Sniff 必须发 Exit Sniff Mode(0x0404) 把链路拉回 Active。
     */
    private fun onModeChange(p: ByteArray) {
        if (p.size < 4) return
        val status = p[0].toInt() and 0xFF
        val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0xFF) shl 8)
        val mode = p[3].toInt() and 0xFF
        val name = when (mode) {
            0x00 -> "Active"
            0x01 -> "Hold"
            0x02 -> "Sniff"
            else -> "0x%02X".format(mode)
        }
        log("链路模式变化：句柄 $handle → $name（状态 $status）")
        if (status == Hci.STATUS_SUCCESS && mode == 0x02) {
            exitSniff(handle)
            log("链路进了 Sniff，发 Exit Sniff Mode 把链路拉回 Active（否则数据发不出去）")
        }
    }

    /**
     * 读到对端支持的特性。
     *
     * 【关键】必须在这一步之后才发起认证。控制器只有先知道对端支持 Secure Simple Pairing
     * （LMP features bit 51），才会走 SSP 协商；否则会退化成 legacy PIN 码配对，
     * 而 HiCar 不接受 PIN 配对（实测事件链会直接给 PIN Code Request，然后配对失败）。
     *
     * 原生车机就是这么做的（金标准 btsnoop）：
     *   CMD 0x041B Read Remote Supported Features
     *   EVT 0x0B   features = bffe4ffedbff5b87   ← bit51=1，SSP 支持
     *   CMD 0x040B Link Key Request Reply
     */
    private fun onRemoteFeaturesComplete(p: ByteArray) {
        if (p.size < 11) return
        val status = p[0].toInt() and 0xFF
        val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0xFF) shl 8)
        if (status != Hci.STATUS_SUCCESS) {
            log("读对端特性失败（句柄 $handle，状态 0x%02X）".format(status))
            return
        }
        // features 是小端 8 字节，从 p[3] 开始。
        var features = 0L
        for (i in 0 until 8) features = features or ((p[3 + i].toLong() and 0xFF) shl (i * 8))
        val ssp = (features ushr 51) and 1L == 1L
        log(
            "对端特性：%016X，安全简单配对=%s".format(
                features, if (ssp) "支持" else "不支持（会退化到 PIN 配对）",
            ),
        )
        // 【不要在这里发 0x0411】
        // 认证由手机用 EVT 0x17 发起；我们只在兜底超时后才补一次（见 UsbBluetoothStack）。
        //
        // 【375 的教训】这里曾经跟着 TNT go 发 Read_Remote_Extended_Features(0x041C)。
        // 但 TNT go 用的是内置芯片（支持扩展特性，回 000b0001020f...），
        // 我们的 dongle 是 CSR8510（BT 4.0），压根不支持这条命令，
        // 实测回的是全 0 的 EVT 0x23（00800000000000000000000000），
        // 等于告诉控制器「对端没有任何扩展能力」，反而干扰了后续协商。已删除。
    }

    /** 读对端扩展特性（0x041C）。当前未使用：CSR8510 不支持，见上面的说明。 */
    @Suppress("unused")
    private fun readRemoteExtendedFeatures(handle: Int, address: String) {
        val addr = Hci.addressBytes(address) ?: return
        // 参数：handle(2) + page_number(1)，page 1 = 扩展特性第一页。
        command(
            Hci.CMD_READ_REMOTE_EXTENDED_FEATURES,
            byteArrayOf((handle and 0xFF).toByte(), ((handle ushr 8) and 0xFF).toByte(), 0x01),
        )
    }

    /**
     * 认证完成。
     *
     * 认证成功只是「双方确认过身份」，链路仍未加密。必须再发 Set_Connection_Encryption
     * 才会真正加密，之后才收得到 Encryption Change(enabled=1)。
     */
    private fun onAuthComplete(p: ByteArray) {
        // Authentication_Complete 的参数只有 3 字节：status(1) + handle(2)。
        // 之前误写成 p.size < 4，导致这条事件被整条丢弃、永远不会开加密。
        if (p.size < 3) return
        val status = p[0].toInt() and 0xFF
        val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0xFF) shl 8)
        val address = handleAddress[handle]
        log("认证完成：${address ?: "句柄 $handle"}（状态 0x%02X）".format(status))
        if (status != Hci.STATUS_SUCCESS) {
            log("认证失败（状态 0x%02X），不再尝试加密".format(status))
            // 通知上层清掉失效密钥，否则每次重连都会重复失败。
            if (address != null) listener.onAuthenticationFailed(address, status)
            return
        }
        // 认证通过后立刻开加密（原生车机就是这么做的：0x0411 → 0x040B → 0x0413 → EVT 0x08）。
        enableEncryption(handle)
    }

    private fun onEncryptionChange(p: ByteArray) {
        if (p.size < 4) return
        val status = p[0].toInt() and 0xFF
        val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0xFF) shl 8)
        // enable 字段是位图：bit0 = 已加密，bit1 = 已认证（链路密钥是 authenticated 类型）。
        val raw = p[3].toInt() and 0xFF
        val enabled = raw and 0x01 != 0
        val authenticated = raw and 0x02 != 0
        log(
            "链路加密：${handleAddress[handle] ?: "句柄 $handle"} %s（状态 0x%02X，加密类型 0x%02X → %s）".format(
                if (enabled) "已开启" else "已关闭", status, raw,
                when {
                    !enabled -> "明文"
                    authenticated -> "加密且已认证"
                    else -> "只加密未认证"
                },
            ),
        )
        listener.onEncryptionChange(handle, enabled && status == Hci.STATUS_SUCCESS, authenticated)
    }

    private fun onConnectionComplete(p: ByteArray) {
        if (p.size < 11) return
        val status = p[0].toInt() and 0xFF
        val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0xFF) shl 8)
        val address = Hci.addressText(p, 3)
        if (status != Hci.STATUS_SUCCESS) {
            log("连接 $address 失败（状态 0x%02X）".format(status))
            listener.onAclConnected(-1, address)
            return
        }
        handleAddress[handle] = address
        log("ACL 连接建立：$address（句柄 $handle）")
        // 【防止链路进 Sniff】连上就先退一次 Sniff。dongle 会在认证结束后把链路切进 Sniff，
        // 导致 HiCar 的数据通道协商发不出去（383 实测：0x8003 之后 9 秒零字节直接 DISC）。
        // 后续每次收到 Mode Change → Sniff 事件还会再退（见 onModeChange）。
        exitSniff(handle)
        // 再把 Link Policy 写成 0，从根上禁止进 Sniff。22:38 成功扫码的调试包就有这一步；
        // 只靠被动 Exit Sniff 时，CSR8510 可能不报 Mode Change 就切 Sniff，手机建 RFCOMM 会放弃。
        disableSniff(handle)

        listener.onAclConnected(handle, address)
    }

    /** 发 Exit Sniff Mode(0x0404) 把链路拉回 Active。 */
    private fun exitSniff(handle: Int) {
        command(
            Hci.CMD_EXIT_SNIFF_MODE,
            byteArrayOf((handle and 0xFF).toByte(), ((handle ushr 8) and 0xFF).toByte()),
            expectComplete = false,
        )
    }

    /** 写 Link Policy Settings = 0：禁止 Sniff/Hold/Park，让链路保持 Active。 */
    private fun disableSniff(handle: Int) {
        command(
            Hci.CMD_WRITE_LINK_POLICY_SETTINGS,
            byteArrayOf(
                (handle and 0xFF).toByte(),
                ((handle ushr 8) and 0xFF).toByte(),
                0x00,
                0x00,
            ),
            expectComplete = false,
        )
    }


    private fun onConnectionRequest(p: ByteArray) {
        val address = Hci.addressText(p, 0)
        val cod = (p[6].toInt() and 0xFF) or ((p[7].toInt() and 0xFF) shl 8) or ((p[8].toInt() and 0xFF) shl 16)
        log("对端请求连接：$address（类别 0x%06X），接受".format(cod))
        acceptConnection(address)
    }

    private fun onDisconnectionComplete(p: ByteArray) {
        if (p.size < 4) return
        val status = p[0].toInt() and 0xFF
        val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0xFF) shl 8)
        val reason = p[3].toInt() and 0xFF
        if (status != Hci.STATUS_SUCCESS) return
        val address = handleAddress.remove(handle)
        log("ACL 断开：${address ?: "?"}（句柄 $handle，原因 0x%02X）".format(reason))
        listener.onAclDisconnected(handle, reason)
    }

    private fun onPinCodeRequest(p: ByteArray) {
        val address = Hci.addressText(p, 0)
        val pin = listener.onPinCodeRequest(address)
        val addr = Hci.addressBytes(address) ?: return
        if (pin == null) {
            command(Hci.CMD_PIN_CODE_REQUEST_NEGATIVE_REPLY, addr)
        } else {
            command(Hci.CMD_PIN_CODE_REQUEST_REPLY, addr + byteArrayOf(pin.size.toByte()) + pin)
        }
    }

    private fun onLinkKeyRequest(p: ByteArray) {
        val address = Hci.addressText(p, 0)
        val key = listener.onLinkKeyRequest(address)
        val addr = Hci.addressBytes(address) ?: return
        if (key == null) {
            command(Hci.CMD_LINK_KEY_REQUEST_NEGATIVE_REPLY, addr)
        } else {
            command(Hci.CMD_LINK_KEY_REQUEST_REPLY, addr + key)
        }
    }

    private fun onLinkKeyNotification(p: ByteArray) {
        if (p.size < 22) return
        val address = Hci.addressText(p, 0)
        val key = p.copyOfRange(6, 22)
        log("收到链路密钥：$address")
        listener.onLinkKeyCreated(address, key)
    }

    private fun onIoCapabilityRequest(p: ByteArray) {
        val address = Hci.addressText(p, 0)
        val addr = Hci.addressBytes(address) ?: return
        // 回 DisplayYesNo + MITM（bit1），保持 382 的行为。
        //
        // 【383 第一版踩的坑】本来想退回 NoInputNoOutput 免掉手机确认框，结果直接死锁：
        // 手机认为「上次就是 Just Works」，于是反复发 EVT 0x17 要旧密钥；我们本地没有真密钥
        // 只能回占位密钥；控制器拿占位密钥去认证 → 0x05 失败 → 手机再要一次 → 无限循环。
        // 383 日志里 21:18:08 和 21:18:15 两轮完全一样，全程没有 0x31/0x32/0x33/0x36，
        // 手机连配对流程都不肯进，比 382 还退一步。
        //
        // 关键：回 DisplayYesNo + MITM 不是为了「拿到已认证密钥」（382 已证明 CSR8510 固件
        // 不报认证位，这条路是死的），而是为了**让手机愿意重新配对**：
        // 认证要求变了，手机才会放弃旧密钥、走完整 SSP 生成新密钥。
        // 没有这一步，首次配对（本地无密钥）就永远卡在占位密钥死循环里。
        command(Hci.CMD_IO_CAPABILITY_REQUEST_REPLY, addr + byteArrayOf(0x01, 0x00, 0x02))
        log("回应 IO 能力请求：$address（DisplayYesNo + MITM(bit1) → 促使手机重新配对）")
    }

    private fun onUserConfirmationRequest(p: ByteArray) {
        val address = Hci.addressText(p, 0)
        val addr = Hci.addressBytes(address) ?: return
        // Numeric Comparison：手机上会弹出 6 位数字，用户确认即可。
        // 车机上没有输入设备，这里自动确认（连接码本身已在二维码里校验过身份）。
        command(Hci.CMD_USER_CONFIRMATION_REQUEST_REPLY, addr)
        log("自动确认配对数字：$address")
    }

    /**
     * 对端的 IO 能力应答（0x32）。
     *
     * 这只是「对端告诉我们它有什么能力」，不需要回任何命令，但不处理会让日志里看不出
     * 配对到底走到哪一步 —— 调试时这行日志是判断「SSP 是否真的开始了」的关键。
     */
    private fun onIoCapabilityResponse(p: ByteArray) {
        if (p.size < 8) return
        val address = Hci.addressText(p, 0)
        val io = p[6].toInt() and 0xFF
        val oob = p[7].toInt() and 0xFF
        val auth = if (p.size > 8) p[8].toInt() and 0xFF else 0
        val ioName = when (io) {
            0x00 -> "DisplayOnly"
            0x01 -> "DisplayYesNo"
            0x02 -> "KeyboardOnly"
            0x03 -> "NoInputNoOutput"
            0x04 -> "KeyboardDisplay"
            else -> "0x%02X".format(io)
        }
        log("对端 IO 能力：$address 能力=$ioName OOB=$oob 认证要求=$auth")
    }

    /**
     * 对端要求输入 passkey（0x34）。
     *
     * 我们没有键盘，回 0 表示「用 Just Works 的默认值」。不回的话控制器会一直等，
     * 配对超时后链路就停在明文状态。
     */
    private fun onUserPasskeyRequest(p: ByteArray) {
        val address = Hci.addressText(p, 0)
        val addr = Hci.addressBytes(address) ?: return
        command(
            Hci.CMD_USER_PASSKEY_REQUEST_REPLY,
            addr + byteArrayOf(0x00, 0x00, 0x00, 0x00),
        )
        log("回应 passkey 请求：$address（回 000000）")
    }

    /** 对端展示 passkey（0x3B），只是通知，无需回应。 */
    private fun onUserPasskeyNotification(p: ByteArray) {
        if (p.size < 10) return
        val address = Hci.addressText(p, 0)
        val passkey = ((p[6].toInt() and 0xFF) or ((p[7].toInt() and 0xFF) shl 8) or
            ((p[8].toInt() and 0xFF) shl 16) or ((p[9].toInt() and 0xFF) shl 24))
        log("对端显示配对码：$address passkey=$passkey")
    }

    private fun onSimplePairingComplete(p: ByteArray) {
        if (p.size < 7) return
        val status = p[0].toInt() and 0xFF
        val address = Hci.addressText(p, 1)
        log("简单配对完成：$address（状态 0x%02X）".format(status))
        listener.onSimplePairingComplete(address, status)
    }

    override fun onAcl(packet: ByteArray) {
        val acl = try {
            Hci.parseAcl(packet)
        } catch (e: Exception) {
            log("ACL 包解析失败：${e.message}")
            return
        }
        // PB 位：0b10 = 首包（L2CAP PDU 的开始），0b01 = 续包。
        noteCompletedPacket(acl.handle)
        if (acl.pb == 0b10) {
            val buf = java.io.ByteArrayOutputStream(acl.payload.size * 2)
            buf.write(acl.payload)
            aclBuffers[acl.handle] = buf
        } else if (acl.pb == 0b01) {
            val buf = aclBuffers[acl.handle]
            if (buf == null) {
                log("收到句柄 ${acl.handle} 的续包但没有首包，丢弃")
                return
            }
            buf.write(acl.payload)
        } else {
            // 0b00 = 不分片（PB 在 ACL 里只用于分片标志），当作完整 PDU。
            listener.onAclData(acl.handle, acl.payload)
            return
        }
        val buf = aclBuffers[acl.handle] ?: return
        // L2CAP 头 4 字节里有长度：凑够就能交出整包，一条 ACL 上可能连续塞了多个 PDU。
        val all = buf.toByteArray()
        var pos = 0
        while (all.size - pos >= 4) {
            val len = (all[pos].toInt() and 0xFF) or ((all[pos + 1].toInt() and 0xFF) shl 8)
            val total = 4 + len
            if (all.size - pos < total) break
            listener.onAclData(acl.handle, all.copyOfRange(pos, pos + total))
            pos += total
        }
        if (pos >= all.size) {
            aclBuffers.remove(acl.handle)
        } else if (pos > 0) {
            val rest = all.copyOfRange(pos, all.size)
            buf.reset()
            buf.write(rest)
        }
    }

    override fun onTransportError(message: String) {
        if (closed) return
        log(message)
    }

    override fun close() {
        closed = true
        // 叫醒所有还在等应答的命令。
        for (slot in pending.values) {
            synchronized(slot.lock) { slot.lock.notifyAll() }
        }
        pending.clear()
        transport.close()
    }

    companion object {
        const val COMMAND_TIMEOUT_MS = 3_000L

        /** 单片 ACL 载荷上限，留足余量（多数控制器支持 1021，保守取 1021）。 */
        const val ACL_CHUNK_BYTES = 1021

        /**
         * 【394】分片上限的下限值。
         *
         * 0x8003 的 HCI ACL 长度是 757 字节，必须单包发出才能让手机继续（AOSP 成功会话已证明）。
         * 但 0x8001 的 999 字节必须继续分片（389 证明单发会让手机 0.26 秒重发 SABM）。
         * 760 正好落在两者之间：757 ≤ 760 单包，999 > 760 分片。
         */
        /**
         * 同一 L2CAP PDU 的相邻 ACL 分片之间的间隔（毫秒）。
         *
         * CSR8510 的 USB 收发并行能力很弱：刚收完对端一大段数据就立刻连发两个 OUT 分片，
         * 后面的分片会被控制器丢掉（bulkTransfer 照样返回成功）。0x8003 的 757 字节
         * 拆 679+78 就是这么丢的 —— 手机 9.5 秒零字节、链路进 Sniff 后 DISC。
         */
        const val ACL_FRAGMENT_GAP_MS = 15L

        /** 发出 ACL 后观察控制器是否归还配额的窗口长度。 */
        const val ACL_DELIVERY_CHECK_MS = 3000L
    }
}
