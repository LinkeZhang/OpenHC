package io.github.gcbond.openhc.platform.bluetooth.usb

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.toHex

/**
 * HCI 常量、包的拼装与解析。
 *
 * 这一层只做「字节 ↔ 结构」，不碰 USB、不碰线程，方便单测。
 * 术语按蓝牙核心规范：命令（host → controller）、事件（controller → host）、ACL 数据（双向）。
 */
object Hci {

    // ---------------------------------------------------------------- 包指示符

    /** USB 传输层在每种包前面加的一个字节，标明包类型。 */
    const val PKT_COMMAND = 0x01
    const val PKT_ACL = 0x02
    const val PKT_SCO = 0x03
    const val PKT_EVENT = 0x04

    // ---------------------------------------------------------------- 事件码

    const val EVT_INQUIRY_COMPLETE = 0x01
    const val EVT_INQUIRY_RESULT = 0x02
    const val EVT_CONNECTION_COMPLETE = 0x03
    const val EVT_CONNECTION_REQUEST = 0x04
    const val EVT_DISCONNECTION_COMPLETE = 0x05
    const val EVT_AUTH_COMPLETE = 0x06
    const val EVT_REMOTE_NAME_REQ_COMPLETE = 0x07
    const val EVT_ENCRYPTION_CHANGE = 0x08
    const val EVT_READ_REMOTE_FEATURES_COMPLETE = 0x0B
    const val EVT_READ_REMOTE_VERSION_COMPLETE = 0x0C
    const val EVT_COMMAND_COMPLETE = 0x0E
    const val EVT_COMMAND_STATUS = 0x0F
    const val EVT_NUMBER_OF_COMPLETED_PACKETS = 0x13
    /**
     * 链路模式变化（Mode Change）。
     *
     * 【383 的根因】事件参数 = status(1) | handle(2) | curr_mode(1) | interval(2)。
     * 实测 dongle 每次连上、认证三轮跑完、0x8003 发出去之后，紧接着就来一条
     * `00 80 00 02 1e 03`（curr_mode=0x02 = Sniff），之后手机 9 秒一个字节都不发、直接 DISC。
     * 三份金标准（rk_native2 / rk_sys / tnt_ok）**全程 0 次**这条事件——原生蓝牙从不让链路进 Sniff。
     * 所以收到 Sniff 必须立刻发 Exit Sniff Mode(0x0404) 把链路拉回 Active，
     * 否则 HiCar 的数据通道协商永远发不出去。
     */
    const val EVT_MODE_CHANGE = 0x14
    const val EVT_PIN_CODE_REQUEST = 0x16
    const val EVT_LINK_KEY_REQUEST = 0x17
    const val EVT_LINK_KEY_NOTIFICATION = 0x18
    const val EVT_MAX_SLOTS_CHANGE = 0x1B
    const val EVT_PAGE_SCAN_REPETITION_MODE_CHANGE = 0x20
    const val EVT_IO_CAPABILITY_REQUEST = 0x31
    const val EVT_IO_CAPABILITY_RESPONSE = 0x32
    const val EVT_USER_CONFIRMATION_REQUEST = 0x33
    const val EVT_USER_PASSKEY_REQUEST = 0x34
    const val EVT_SIMPLE_PAIRING_COMPLETE = 0x36
    const val EVT_LINK_SUPERVISION_TIMEOUT_CHANGED = 0x38
    const val EVT_ENHANCED_FLUSH_COMPLETE = 0x39
    const val EVT_USER_PASSKEY_NOTIFICATION = 0x3B
    const val EVT_KEYPRESS_NOTIFICATION = 0x3C
    const val EVT_LE_META = 0x3E

    // ---------------------------------------------------------------- 常用命令

    /** OGF 0x03（控制器与基带）。 */
    const val CMD_SET_EVENT_MASK = 0x0C01
    const val CMD_RESET = 0x0C03
    const val CMD_WRITE_LOCAL_NAME = 0x0C13
    const val CMD_WRITE_PAGE_TIMEOUT = 0x0C18
    const val CMD_WRITE_SCAN_ENABLE = 0x0C1A
    const val CMD_WRITE_CLASS_OF_DEVICE = 0x0C24
    const val CMD_WRITE_AUTHENTICATION_ENABLE = 0x0C20
    /**
     * 删掉控制器自己存的链路密钥。
     *
     * 手机侧删了配对记录、或两边密钥不一致时，认证会以 0x05（Authentication Failure）失败，
     * 链路永远停在明文，手机拿到 SDP 结果就断链。这时必须让控制器也忘掉旧密钥，
     * 下次连接才会走完整的 SSP 重新配对。
     */
    const val CMD_DELETE_STORED_LINK_KEY = 0x0C12
    const val CMD_WRITE_SIMPLE_PAIRING_MODE = 0x0C56
    /**
     * Write_LE_Host_Support。
     *
     * 【注意】0x0C6D 是 LE Host Support，不是 Secure Connections Host Support
     * （后者是 0x0C7A）。参数是 2 字节：LE_Supported_Host(1) + Unused(1)。
     * 原生 rk3399 抓包里是 `0x0c6d 020101`，即 (1,1)。
     * 375 曾把它当成 SC Host Support 且只发 1 字节参数，属于用错，已不再调用。
     */
    const val CMD_WRITE_LE_HOST_SUPPORT = 0x0C6D
    const val CMD_WRITE_INQUIRY_SCAN_ACTIVITY = 0x0C1E
    const val CMD_WRITE_PAGE_SCAN_ACTIVITY = 0x0C1C
    const val CMD_HOST_BUFFER_SIZE = 0x0C33
    /** 主机告知控制器「这些 ACL 包我处理完了」，不清空控制器侧缓冲会把它卡死。 */
    const val CMD_HOST_NUMBER_OF_COMPLETED_PACKETS = 0x0C35

    /** OGF 0x01（链路控制）。 */
    const val CMD_CREATE_CONNECTION = 0x0405
    const val CMD_DISCONNECT = 0x0406
    const val CMD_ACCEPT_CONNECTION_REQUEST = 0x0409
    const val CMD_REJECT_CONNECTION_REQUEST = 0x040A
    const val CMD_LINK_KEY_REQUEST_REPLY = 0x040B
    const val CMD_LINK_KEY_REQUEST_NEGATIVE_REPLY = 0x040C
    const val CMD_PIN_CODE_REQUEST_REPLY = 0x040D
    const val CMD_PIN_CODE_REQUEST_NEGATIVE_REPLY = 0x040E
    const val CMD_AUTHENTICATION_REQUESTED = 0x0411
    /** 退出 Sniff 模式：参数只有 handle(2)。见 [EVT_MODE_CHANGE] 的说明。 */
    const val CMD_EXIT_SNIFF_MODE = 0x0404

    /**
     * 写链路策略（Write Link Policy Settings）：参数 = handle(2) + policy(2，0x0000 = 全部禁止)。
     *
     * 22:38 成功的调试包里有这一步：ACL 建立后主动禁用 Sniff/Hold/Park，让链路保持 Active。
     * 只靠「收到 Mode Change(0x14) 再 Exit Sniff」不够——CSR8510 有时不报 0x14 就切进 Sniff，
     * 手机随后发起 RFCOMM 连接会连不进来（表现：SDP 查到 FE35 后直接放弃、不建 RFCOMM）。
     */
    const val CMD_WRITE_LINK_POLICY_SETTINGS = 0x0C0D
    const val CMD_SET_CONNECTION_ENCRYPTION = 0x0413
    const val CMD_READ_REMOTE_SUPPORTED_FEATURES = 0x041B
    /**
     * 读对端扩展特性（Extended Features）。
     *
     * TNT go 的成功会话里发了这条（rec 192/326）。不发的话控制器拿不到对端完整的
     * LMP 能力集，认证时就会退化成 legacy PIN 配对（实测 Mate 40 收到 EVT 0x16），
     * 而 HiCar 不接受 PIN，最后 LMP 超时（状态 0x22）。
     */
    const val CMD_READ_REMOTE_EXTENDED_FEATURES = 0x041C
    const val CMD_IO_CAPABILITY_REQUEST_REPLY = 0x042B
    const val CMD_USER_CONFIRMATION_REQUEST_REPLY = 0x042C
    const val CMD_USER_CONFIRMATION_REQUEST_NEGATIVE_REPLY = 0x042D
    const val CMD_USER_PASSKEY_REQUEST_REPLY = 0x042E
    const val CMD_USER_PASSKEY_REQUEST_NEGATIVE_REPLY = 0x042F

    /** OGF 0x04（信息）。 */
    const val CMD_READ_LOCAL_VERSION = 0x1001
    const val CMD_READ_BUFFER_SIZE = 0x1005
    const val CMD_READ_BD_ADDR = 0x1009

    // ---------------------------------------------------------------- 状态码

    const val STATUS_SUCCESS = 0x00
    const val STATUS_PAGE_TIMEOUT = 0x04
    const val STATUS_AUTHENTICATION_FAILURE = 0x05
    const val STATUS_PIN_MISSING = 0x06
    const val STATUS_MEMORY_CAPACITY_EXCEEDED = 0x07
    const val STATUS_CONNECTION_TIMEOUT = 0x08
    const val STATUS_MAX_CONNECTIONS = 0x09
    const val STATUS_COMMAND_DISALLOWED = 0x0C
    const val STATUS_REPEATED_ATTEMPTS = 0x17

    /** 断开原因：正常挂断。 */
    const val REASON_REMOTE_USER_TERMINATED = 0x13
    /** 断开原因：本机主动。 */
    const val REASON_LOCAL_HOST_TERMINATED = 0x16

    // ---------------------------------------------------------------- 命令拼装

    /**
     * 拼一条命令包（**带** USB 包指示符 0x01）：`01 | opcode(2 LE) | plen(1) | params`。
     * opcode 的低 10 位是 OCF、高 6 位是 OGF。
     */
    fun command(opcode: Int, params: ByteArray): ByteArray {
        require(params.size <= 0xFF) { "命令参数最多 255 字节：${params.size}" }
        val out = ByteArray(4 + params.size)
        out[0] = PKT_COMMAND.toByte()
        out[1] = (opcode and 0xFF).toByte()
        out[2] = ((opcode ushr 8) and 0xFF).toByte()
        out[3] = params.size.toByte()
        System.arraycopy(params, 0, out, 4, params.size)
        return out
    }

    /** 拼一条 ACL 数据包（**带** 0x02）：`02 | handle(12)PB(2)BC(2) (2 LE) | dlen(2 LE) | data`。 */
    fun acl(handle: Int, pb: Int, bc: Int, data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray {
        require(handle in 0..0x0FFF) { "连接句柄 12 位：$handle" }
        require(pb in 0..3 && bc in 0..3) { "PB/BC 各 2 位：pb=$pb bc=$bc" }
        require(length <= 0xFFFF) { "ACL 载荷最多 65535 字节：$length" }
        val out = ByteArray(5 + length)
        out[0] = PKT_ACL.toByte()
        val h = handle or (pb shl 12) or (bc shl 14)
        out[1] = (h and 0xFF).toByte()
        out[2] = ((h ushr 8) and 0xFF).toByte()
        out[3] = (length and 0xFF).toByte()
        out[4] = ((length ushr 8) and 0xFF).toByte()
        System.arraycopy(data, offset, out, 5, length)
        return out
    }

    /** 一条从控制器收到的 ACL 包（已去掉 0x02 指示符）。 */
    class AclPacket(val handle: Int, val pb: Int, val bc: Int, val payload: ByteArray)

    /** 解析 USB 读上来的 ACL 包；格式不对抛 [MalformedMessageException]。 */
    fun parseAcl(packet: ByteArray): AclPacket {
        if (packet.size < 5) throw MalformedMessageException("ACL 包头不够 5 字节：${packet.size}")
        val h = (packet[1].toInt() and 0xFF) or ((packet[2].toInt() and 0xFF) shl 8)
        val dlen = (packet[3].toInt() and 0xFF) or ((packet[4].toInt() and 0xFF) shl 8)
        if (packet.size < 5 + dlen) {
            throw MalformedMessageException("ACL 声明的长度 $dlen 超过实际 ${packet.size - 5}")
        }
        return AclPacket(
            handle = h and 0x0FFF,
            pb = (h ushr 12) and 0x03,
            bc = (h ushr 14) and 0x03,
            payload = packet.copyOfRange(5, 5 + dlen),
        )
    }

    /** 一条从控制器收到的事件（已去掉 0x04 指示符）。 */
    class EventPacket(val code: Int, val params: ByteArray) {
        override fun toString(): String = "事件 0x%02X(%d 字节)".format(code, params.size)
    }

    /**
     * 这个字节是不是一个合法的事件码。
     *
     * 用途：有些 dongle 的中断 IN 不给 0x04 指示符，需要判断首字节到底是「指示符」还是「事件码」。
     * 光看「首字节 == 0x04」不够——连接请求事件（EVT_CONNECTION_REQUEST）的事件码本身就是 0x04。
     */
    fun isEventCode(code: Int): Boolean = code in EVENT_CODES

    /** 规范里定义的事件码集合（用于判断首字节到底是「指示符」还是「事件码」）。 */
    private val EVENT_CODES: Set<Int> = setOf(
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A,
        0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x12, 0x13, 0x14,
        0x15, 0x16, 0x17, 0x18, 0x19, 0x1A, 0x1B, 0x1C, 0x1D, 0x1E,
        0x1F, 0x20, 0x21, 0x22, 0x23, 0x24, 0x2C, 0x2D, 0x2E, 0x2F,
        0x30, 0x31, 0x32, 0x33, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39,
        0x3A, 0x3B, 0x3C, 0x3D, 0x3E,
    )

    /** 解析 USB 读上来的事件包；格式不对抛 [MalformedMessageException]。 */
    fun parseEvent(packet: ByteArray): EventPacket {
        if (packet.size < 3) throw MalformedMessageException("事件头不够 3 字节：${packet.size}")
        val plen = packet[2].toInt() and 0xFF
        if (packet.size < 3 + plen) {
            throw MalformedMessageException("事件声明长度 $plen 超过实际 ${packet.size - 3}")
        }
        return EventPacket(packet[1].toInt() and 0xFF, packet.copyOfRange(3, 3 + plen))
    }

    /** 命令完成事件的内容：`numHciCommandPackets(1) | opcode(2 LE) | returnParams...`。 */
    class CommandComplete(val opcode: Int, val returnParams: ByteArray) {
        /** 返回参数的第一字节是状态码（大多数命令如此）。 */
        val status: Int get() = returnParams.firstOrNull()?.toInt()?.and(0xFF) ?: -1
    }

    fun parseCommandComplete(params: ByteArray): CommandComplete? {
        if (params.size < 3) return null
        val opcode = (params[1].toInt() and 0xFF) or ((params[2].toInt() and 0xFF) shl 8)
        return CommandComplete(opcode, params.copyOfRange(3, params.size))
    }

    /** 命令状态事件：`status(1) | numHciCommandPackets(1) | opcode(2 LE)`。 */
    class CommandStatus(val status: Int, val opcode: Int)

    fun parseCommandStatus(params: ByteArray): CommandStatus? {
        if (params.size < 4) return null
        val opcode = (params[2].toInt() and 0xFF) or ((params[3].toInt() and 0xFF) shl 8)
        return CommandStatus(params[0].toInt() and 0xFF, opcode)
    }

    // ---------------------------------------------------------------- 地址

    /** 把 6 字节（小端，蓝牙惯例）转成 `AA:BB:CC:DD:EE:FF`。 */
    fun addressText(raw: ByteArray, offset: Int = 0): String {
        if (raw.size < offset + 6) return ""
        val sb = StringBuilder(17)
        for (i in 5 downTo 0) {
            val v = raw[offset + i].toInt() and 0xFF
            if (sb.isNotEmpty()) sb.append(':')
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    /** 把 `AA:BB:CC:DD:EE:FF` 转成 6 字节小端；格式不对返回 null。 */
    fun addressBytes(text: String): ByteArray? {
        val parts = text.trim().split(':', '-')
        if (parts.size != 6) return null
        val out = ByteArray(6)
        for (i in 0 until 6) {
            val v = parts[5 - i].toIntOrNull(16) ?: return null
            if (v !in 0..0xFF) return null
            out[i] = v.toByte()
        }
        return out
    }

    private val HEX = "0123456789ABCDEF".toCharArray()

    /** 打日志用的简短十六进制。 */
    fun hex(data: ByteArray, max: Int = 32): String =
        if (data.size <= max) data.toHex() else data.copyOf(max).toHex() + "…(${data.size})"
}
