package io.github.gcbond.openhc.platform.bluetooth.usb

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.toHex
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap

/**
 * L2CAP 层：把 ACL 分片重组成 L2CAP PDU，跑信令通道（连接/配置/断开），并为上层（SDP、RFCOMM）提供面向连接的通道。
 *
 * 只实现车机侧需要的最小集：
 * - 信令通道 CID 0x0001：Connection / Configuration / Disconnection 请求与应答
 * - 面向连接的通道：按 PSM 分配动态 CID，MTU 按需协商
 * - 不做 ERTM/流控模式（Basic 模式足够跑 SDP 和 RFCOMM）
 *
 * 线程：ACL 数据从 [HciController] 的读线程进来（[onAclData]）；上层的发送可以在任意线程（内部加锁串行）。
 */
class L2cap(
    private val hci: HciController,
    private val listener: Listener,
    private val log: (String) -> Unit,
) : Closeable {

    /** 上层回调，都在读线程上，不要阻塞。 */
    interface Listener {
        /** 一条新通道建立并配置完成。[psm] 是服务端监听的 PSM（本机发起时）或请求里的 PSM。 */
        fun onChannelOpened(channel: L2capChannel)

        /** 收到某条通道的数据（一个完整的 L2CAP PDU 载荷）。 */
        fun onChannelData(channel: L2capChannel, data: ByteArray)

        /** 通道关闭。 */
        fun onChannelClosed(channel: L2capChannel)

        /** 对端请求连一个我们没有在监听的 PSM。返回 true 表示接受（上层应已经准备好接收该通道的数据）。 */
        fun onConnectionRequest(psm: Int): Boolean
    }

    /** 一条面向连接的 L2CAP 通道。 */
    inner class L2capChannel internal constructor(
        /** 本机这条通道的 CID：收到的 PDU 里 cid 等于它就是我们这条通道。 */
        val cid: Int,
        val psm: Int,
        val handle: Int,
        /** 本机发起还是对端发起。 */
        val local: Boolean,
        /** 对端可接收的 MTU（我们发数据的上限）。 */
        @Volatile var remoteMtu: Int = DEFAULT_MTU,
        /** 我们可接收的 MTU（对端发数据的上限）。 */
        @Volatile var localMtu: Int = DEFAULT_MTU,
    ) {
        /**
         * 对端那条通道的 CID：**我们发出去的 PDU 里填它**。
         * L2CAP 的 CID 每端独立——A 发给 B 时填 B 的 CID。本机发起时由连接应答给出；对端发起时就是请求里的 scid。
         */
        @Volatile
        internal var remoteCid: Int = -1

        /** 我们发的配置请求是否已被对端应答。 */
        @Volatile
        internal var configSent = false

        /** 对端的配置请求我们是否已应答。 */
        @Volatile
        internal var configReceived = false

        @Volatile
        internal var configured = false

        @Volatile
        internal var closed = false

        /** 往这条通道发数据（自动按 [remoteMtu] 分片）。 */
        fun write(data: ByteArray): Boolean {
            if (closed || remoteCid < 0) return false
            var offset = 0
            while (offset < data.size) {
                val chunk = minOf(data.size - offset, remoteMtu)
                if (!sendPdu(handle, remoteCid, data, offset, chunk)) return false
                offset += chunk
            }
            return true
        }

        override fun toString(): String = "L2CAP cid=$cid remote=$remoteCid psm=0x%04X handle=$handle local=$local".format(psm)
    }

    private val lock = Any()

    /** 已建立的通道：cid → 通道。 */
    private val channels = ConcurrentHashMap<Int, L2capChannel>()

    /** 我们自己分配的动态 CID，从 0x0040 起。 */
    private var nextCid = 0x0040

    /** 等待配置完成的通道：cid → 通道（收到配置应答后置 configured 并回调）。 */
    private val awaitingConfig = ConcurrentHashMap<Int, L2capChannel>()

    /** 本机发起的连接请求：cid → 通道（等连接应答）。 */
    private val pendingConnect = ConcurrentHashMap<Int, L2capChannel>()

    @Volatile
    private var closed = false

    // ---------------------------------------------------------------- 收

    fun onAclData(handle: Int, pdu: ByteArray) {
        if (closed || pdu.size < 4) return
        val l2capLen = (pdu[0].toInt() and 0xFF) or ((pdu[1].toInt() and 0xFF) shl 8)
        val cid = (pdu[2].toInt() and 0xFF) or ((pdu[3].toInt() and 0xFF) shl 8)
        if (pdu.size < 4 + l2capLen) {
            log("L2CAP 长度不符：声明 $l2capLen，实际 ${pdu.size - 4}")
            return
        }
        val payload = pdu.copyOfRange(4, 4 + l2capLen)
        if (cid == CID_SIGNALING) {
            handleSignaling(handle, payload)
            return
        }
        val channel = channels[cid]
        if (channel == null) {
            // 不能静默丢弃：cid 对不上时手机可能已经发了数据，只是我们没认出来。
            log("L2CAP 收到 cid=0x%04X 的数据但本机没有这个通道，丢弃（%d 字节）：%s"
                .format(cid, payload.size, payload.toHex()))
            return
        }
        if (channel.closed) return
        try {
            listener.onChannelData(channel, payload)
        } catch (e: Exception) {
            log("通道数据回调出错：${e.message}")
        }
    }

    private fun handleSignaling(handle: Int, payload: ByteArray) {
        var offset = 0
        while (offset + 4 <= payload.size) {
            val code = payload[offset].toInt() and 0xFF
            val id = payload[offset + 1].toInt() and 0xFF
            val len = (payload[offset + 2].toInt() and 0xFF) or ((payload[offset + 3].toInt() and 0xFF) shl 8)
            val start = offset + 4
            if (start + len > payload.size) return
            val data = payload.copyOfRange(start, start + len)
            log("收到信令 0x%02X id=%d：%s".format(code, id, data.toHex()))
            try {
                when (code) {
                    SIG_CONNECTION_REQUEST -> onConnectionRequest(handle, id, data)
                    SIG_CONNECTION_RESPONSE -> onConnectionResponse(handle, id, data)
                    SIG_CONFIGURATION_REQUEST -> onConfigurationRequest(handle, id, data)
                    SIG_CONFIGURATION_RESPONSE -> onConfigurationResponse(handle, id, data)
                    SIG_DISCONNECTION_REQUEST -> onDisconnectionRequest(handle, id, data)
                    SIG_DISCONNECTION_RESPONSE -> Unit
                    SIG_ECHO_REQUEST -> onEchoRequest(handle, id, data)
                    SIG_INFORMATION_REQUEST -> onInformationRequest(handle, id, data)
                    else -> log("未处理的信令 code=0x%02X".format(code))
                }
            } catch (e: MalformedMessageException) {
                log("信令 0x%02X 解析失败：${e.message}".format(code))
            }
            offset = start + len
        }
    }

    private fun onConnectionRequest(handle: Int, id: Int, data: ByteArray) {
        if (data.size < 4) return
        val psm = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val scid = (data[2].toInt() and 0xFF) or ((data[3].toInt() and 0xFF) shl 8)
        if (!listener.onConnectionRequest(psm)) {
            log("拒绝 PSM 0x%04X 的连接请求（没有监听）".format(psm))
            sendConnectionResponse(handle, id, scid, 0x0000, RESULT_REFUSED_PSM)
            return
        }
        val cid = allocateCid()
        val channel = L2capChannel(cid, psm, handle, local = false)
        // 对端发来的 PDU 里 cid 填的是它自己的 scid，我们发出去要填这个 scid。
        channel.remoteCid = scid
        channels[cid] = channel
        awaitingConfig[cid] = channel
        sendConnectionResponse(handle, id, scid, cid, RESULT_SUCCESS)
        // 配置请求里的 DCID 是「收请求那一端的 CID」，也就是对端的 scid。
        sendConfigurationRequest(handle, scid)
        log("接受 PSM 0x%04X 的连接（对端 scid=$scid → 本机 cid=$cid）".format(psm))
    }

    private fun onConnectionResponse(handle: Int, id: Int, data: ByteArray) {
        if (data.size < 8) return
        val dcid = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val scid = (data[2].toInt() and 0xFF) or ((data[3].toInt() and 0xFF) shl 8)
        val result = (data[4].toInt() and 0xFF) or ((data[5].toInt() and 0xFF) shl 8)
        // 应答里的 SCID 是我们请求时给的源 CID（本机 cid）。
        val channel = pendingConnect.remove(scid) ?: return
        if (result != RESULT_SUCCESS) {
            log("通道 ${channel} 连接被拒（结果 0x%04X）".format(result))
            channels.remove(scid)
            listener.onChannelClosed(channel)
            return
        }
        // 对端的 dcid 才是我们发数据时的 cid：L2CAP 的 CID 每端独立。
        channel.remoteCid = dcid
        awaitingConfig[scid] = channel
        // 配置请求的 DCID 填对端 CID。
        sendConfigurationRequest(handle, dcid)
        log("通道 ${channel} 连接成功（对端 dcid=$dcid），发配置请求")
    }

    private fun onConfigurationRequest(handle: Int, id: Int, data: ByteArray) {
        if (data.size < 4) return
        val dcid = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val channel = channels[dcid] ?: run {
            sendConfigurationResponse(handle, id, dcid, 0x0002) // 无此通道
            return
        }
        // 解析选项：MTU 是 type 0x01。
        var mtu = DEFAULT_MTU
        var i = 4
        while (i + 2 <= data.size) {
            val type = data[i].toInt() and 0xFF
            val len = data[i + 1].toInt() and 0xFF
            if (i + 2 + len > data.size) break
            if (type == 0x01 && len == 2) {
                mtu = (data[i + 2].toInt() and 0xFF) or ((data[i + 3].toInt() and 0xFF) shl 8)
            }
            i += 2 + len
        }
        channel.remoteMtu = mtu.coerceAtLeast(MIN_MTU).coerceAtMost(MAX_MTU)
        // 配置应答里的 SCID 填**发起配置请求那一端**的 CID，也就是我们的对端 CID（channel.remoteCid）。
        //
        // 这条规则是拿 rk3399 自带蓝牙（BlueZ）跑通一次、抓 btsnoop 逐字节对照出来的：
        //   手机 → 车机  Config Request  DCID=0x0041(车机 CID) MTU=1024
        //   车机 → 手机  Config Response SCID=0x005c(手机 CID) result=0
        // 两个方向都遵循同一规则。之前填本机 CID（0x0041），华为手机按 SCID 找通道找不到，
        // 直接丢弃应答、也不再发自己的配置，表现就是「接受连接请求之后双方一片沉默」。
        sendConfigurationResponse(handle, id, channel.remoteCid, 0x0000)
        channel.configReceived = true
        maybeOpened(channel)
        log("通道 ${channel} 收到配置请求，对端 MTU=$mtu")
    }

    private fun onConfigurationResponse(handle: Int, id: Int, data: ByteArray) {
        if (data.size < 6) return
        // 配置应答的 SCID 是**本机**这条通道的 CID，按本机 cid 找。
        //
        // 注意两个方向不对称（btsnoop 实测，BlueZ 同此行为）：
        //   收到的 Config Response  SCID = 本机 CID（对方发应答时填的是「对端 CID」）
        //   发出的 Config Response  SCID = 对端 CID
        // 之前这里按 remoteCid 找，永远匹配不上，于是 configSent 一直是 false，
        // 通道卡在「只收到一半配置」的状态，永远不会打开。
        val scid = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val result = (data[4].toInt() and 0xFF) or ((data[5].toInt() and 0xFF) shl 8)
        val channel = channels[scid] ?: run {
            log("配置应答找不到通道（SCID=0x%04X）".format(scid))
            return
        }
        if (result != 0x0000) {
            log("通道 ${channel} 配置失败（结果 0x%04X）".format(result))
            return
        }
        // 解析对端给的 MTU。
        var i = 6
        while (i + 2 <= data.size) {
            val type = data[i].toInt() and 0xFF
            val len = data[i + 1].toInt() and 0xFF
            if (i + 2 + len > data.size) break
            if (type == 0x01 && len == 2) {
                channel.remoteMtu = ((data[i + 2].toInt() and 0xFF) or ((data[i + 3].toInt() and 0xFF) shl 8))
                    .coerceAtLeast(MIN_MTU).coerceAtMost(MAX_MTU)
            }
            i += 2 + len
        }
        channel.configSent = true
        maybeOpened(channel)
        log("通道 ${channel} 配置完成，对端 MTU=${channel.remoteMtu}")
    }

    /** 收发两个方向的配置都到位才算真正打开。只等到一边就往上抛，SDP/RFCOMM 会往一条还没配好的通道写数据。 */
    private fun maybeOpened(channel: L2capChannel) {
        if (channel.configured || channel.closed) return
        if (!channel.configSent || !channel.configReceived) return
        channel.configured = true
        awaitingConfig.remove(channel.cid)
        listener.onChannelOpened(channel)
    }

    /**
     * Echo 请求：原样回一个 Echo 应答（数据照抄）。
     *
     * 手机（尤其是华为/HiCar）在建通道前会先发 Echo 探一下对端 L2CAP 是否活着。不回的话它认为这条链路不可用，
     * 后面就不再发连接请求了——实测就是卡在「接受 PSM 0x0001 的连接」之后一动不动。
     */
    private fun onEchoRequest(handle: Int, id: Int, data: ByteArray) {
        sendSignaling(handle, SIG_ECHO_RESPONSE, data, id)
    }

    /**
     * Information 请求：回 Information Response。
     *
     * 手机问的是「你支持哪些 L2CAP 特性」，必须回，否则它不会继续建通道。
     * 应答格式：`InfoType(2 LE) | Result(2 LE) | Data(4)` —— 类型是**两字节**，之前写成了一字节 + 4 个零，
     * 手机解析失败后就不往下走了（实测卡在连接请求之后没有任何配置报文）。
     */
    private fun onInformationRequest(handle: Int, id: Int, data: ByteArray) {
        val type = if (data.size >= 2) {
            (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        } else {
            INFO_EXTENDED_FEATURES
        }
        // 应答 = InfoType(2 LE) | Result(2 LE) | Data(N)，**Data 的长度随类型变**，不是固定 4 字节。
        // 照抄 BlueZ 实测应答（btsnoop 对照）：
        //   类型 0x0002（扩展特性）→ Data 4 字节：b8 00 00 00
        //   类型 0x0003（固定通道）→ Data 8 字节：82 00 00 00 00 00 00 00
        // 之前一律回 4 个零、固定 4 字节，华为手机按类型校验长度失败，问完就不往下建通道了。
        val info = when (type) {
            INFO_EXTENDED_FEATURES -> byteArrayOf(0xb8.toByte(), 0x00, 0x00, 0x00)
            INFO_FIXED_CHANNELS -> byteArrayOf(0x82.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
            else -> ByteArray(4)
        }
        val body = ByteArray(4 + info.size)
        body[0] = (type and 0xFF).toByte()
        body[1] = ((type ushr 8) and 0xFF).toByte()
        body[2] = 0x00 // Result = Success
        body[3] = 0x00
        System.arraycopy(info, 0, body, 4, info.size)
        sendSignaling(handle, SIG_INFORMATION_RESPONSE, body, id)
        log("应答 L2CAP 信息请求（类型 0x%04X，%d 字节数据）".format(type, info.size))
    }

    private fun onDisconnectionRequest(handle: Int, id: Int, data: ByteArray) {
        if (data.size < 4) return
        val dcid = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val scid = (data[2].toInt() and 0xFF) or ((data[3].toInt() and 0xFF) shl 8)
        // 请求里 DCID 是本机 CID、SCID 是对端 CID；应答要把两个换过来。
        sendDisconnectionResponse(handle, id, scid, dcid)
        val channel = channels.remove(dcid)
        if (channel != null && !channel.closed) {
            channel.closed = true
            log("通道 ${channel} 被对端断开")
            listener.onChannelClosed(channel)
        }
    }

    // ---------------------------------------------------------------- 发

    /** 本机主动连对端的 PSM。cid 由本机分配。 */
    fun connect(handle: Int, psm: Int): L2capChannel {
        val cid = allocateCid()
        val channel = L2capChannel(cid, psm, handle, local = true)
        channels[cid] = channel
        pendingConnect[cid] = channel
        sendSignaling(
            handle,
            SIG_CONNECTION_REQUEST,
            byteArrayOf((psm and 0xFF).toByte(), ((psm ushr 8) and 0xFF).toByte(), (cid and 0xFF).toByte(), ((cid ushr 8) and 0xFF).toByte()),
        )
        log("请求连接 PSM 0x%04X（本机 cid=$cid）".format(psm))
        return channel
    }

    /** 关一条通道。 */
    fun closeChannel(channel: L2capChannel) {
        if (channel.closed) return
        channel.closed = true
        channels.remove(channel.cid)
        val remoteCid = channel.remoteCid
        if (remoteCid >= 0) {
            // Disconnection Request：DCID = 对端 CID，SCID = 本机 CID。
            sendSignaling(
                channel.handle,
                SIG_DISCONNECTION_REQUEST,
                byteArrayOf(
                    (remoteCid and 0xFF).toByte(), ((remoteCid ushr 8) and 0xFF).toByte(),
                    (channel.cid and 0xFF).toByte(), ((channel.cid ushr 8) and 0xFF).toByte(),
                ),
            )
        }
    }

    private fun sendConfigurationRequest(handle: Int, cid: Int) {
        // 选项：MTU(type 0x01, len 2) = 我们可接收的 MTU。
        val opt = byteArrayOf(
            0x01, 0x02,
            (LOCAL_MTU and 0xFF).toByte(), ((LOCAL_MTU ushr 8) and 0xFF).toByte(),
        )
        val body = ByteArray(4 + opt.size)
        body[0] = (cid and 0xFF).toByte()
        body[1] = ((cid ushr 8) and 0xFF).toByte()
        body[2] = 0x00 // flags
        body[3] = 0x00
        System.arraycopy(opt, 0, body, 4, opt.size)
        sendSignaling(handle, SIG_CONFIGURATION_REQUEST, body)
    }

    private fun sendConfigurationResponse(handle: Int, id: Int, cid: Int, result: Int) {
        val body = byteArrayOf(
            (cid and 0xFF).toByte(), ((cid ushr 8) and 0xFF).toByte(),
            0x00, 0x00,
            (result and 0xFF).toByte(), ((result ushr 8) and 0xFF).toByte(),
        )
        sendSignaling(handle, SIG_CONFIGURATION_RESPONSE, body, id)
    }

    private fun sendConnectionResponse(handle: Int, id: Int, scid: Int, dcid: Int, result: Int) {
        val body = byteArrayOf(
            (dcid and 0xFF).toByte(), ((dcid ushr 8) and 0xFF).toByte(),
            (scid and 0xFF).toByte(), ((scid ushr 8) and 0xFF).toByte(),
            (result and 0xFF).toByte(), ((result ushr 8) and 0xFF).toByte(),
            0x00, 0x00, // status
        )
        sendSignaling(handle, SIG_CONNECTION_RESPONSE, body, id)
    }

    private fun sendDisconnectionResponse(handle: Int, id: Int, dcid: Int, scid: Int) {
        val body = byteArrayOf(
            (dcid and 0xFF).toByte(), ((dcid ushr 8) and 0xFF).toByte(),
            (scid and 0xFF).toByte(), ((scid ushr 8) and 0xFF).toByte(),
        )
        sendSignaling(handle, SIG_DISCONNECTION_RESPONSE, body, id)
    }

    private var signalId = 1

    private fun sendSignaling(handle: Int, code: Int, body: ByteArray, id: Int = -1) {
        val cmdId = if (id >= 0) id else synchronized(lock) { (signalId++ and 0xFF).let { if (it == 0) 1 else it } }
        val out = ByteArray(4 + body.size)
        out[0] = code.toByte()
        out[1] = cmdId.toByte()
        out[2] = (body.size and 0xFF).toByte()
        out[3] = ((body.size ushr 8) and 0xFF).toByte()
        System.arraycopy(body, 0, out, 4, body.size)
        log("发出信令 0x%02X id=$cmdId：%s".format(code, body.toHex()))
        sendPdu(handle, CID_SIGNALING, out, 0, out.size)
    }

    /** 发一条 L2CAP PDU：`len(2) | cid(2) | payload`。 */
    private fun sendPdu(handle: Int, cid: Int, payload: ByteArray, offset: Int, length: Int): Boolean {
        if (closed) return false
        val pdu = ByteArray(4 + length)
        pdu[0] = (length and 0xFF).toByte()
        pdu[1] = ((length ushr 8) and 0xFF).toByte()
        pdu[2] = (cid and 0xFF).toByte()
        pdu[3] = ((cid ushr 8) and 0xFF).toByte()
        System.arraycopy(payload, offset, pdu, 4, length)
        hci.sendAcl(handle, pdu)
        return true
    }

    private fun allocateCid(): Int = synchronized(lock) {
        while (channels.containsKey(nextCid)) nextCid++
        val cid = nextCid
        nextCid++
        if (nextCid > 0xFFFF) nextCid = 0x0040
        cid
    }

    override fun close() {
        closed = true
        for (ch in channels.values) {
            ch.closed = true
        }
        channels.clear()
        awaitingConfig.clear()
        pendingConnect.clear()
    }

    companion object {
        const val CID_SIGNALING = 0x0001

        const val SIG_CONNECTION_REQUEST = 0x02
        const val SIG_CONNECTION_RESPONSE = 0x03
        const val SIG_CONFIGURATION_REQUEST = 0x04
        const val SIG_CONFIGURATION_RESPONSE = 0x05
        const val SIG_DISCONNECTION_REQUEST = 0x06
        const val SIG_DISCONNECTION_RESPONSE = 0x07
        const val SIG_ECHO_REQUEST = 0x08
        const val SIG_ECHO_RESPONSE = 0x09
        const val SIG_INFORMATION_REQUEST = 0x0A
        const val SIG_INFORMATION_RESPONSE = 0x0B

        const val INFO_EXTENDED_FEATURES = 0x0002
        const val INFO_FIXED_CHANNELS = 0x0003

        const val RESULT_SUCCESS = 0x0000
        const val RESULT_REFUSED_PSM = 0x0002

        const val DEFAULT_MTU = 672
        const val MIN_MTU = 48
        const val MAX_MTU = 1500
        const val LOCAL_MTU = 1500

        const val PSM_SDP = 0x0001
        const val PSM_RFCOMM = 0x0003
    }
}
