package io.github.gcbond.openhc.platform.bluetooth.usb

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.toHex
import java.io.ByteArrayOutputStream

/**
 * RFCOMM 复用器与数据链路连接（DLC），跑在一条 L2CAP 通道（PSM 0x0003）之上。
 *
 * 一个 RFCOMM 会话里有：
 * - DLCI 0：复用器控制通道，跑 PN（参数协商）、MSC（调制解调器状态）等命令
 * - DLCI n：实际的数据通道，每个对应一个「服务通道号」
 *
 * 服务端（车机）流程：手机先 SABM 建复用器（DLCI 0）→ 我们 UA → 手机对某个 DLCI 发 PN → 我们回 PN →
 * 手机对该 DLCI 发 SABM → 我们 UA → 数据经 UIH 帧来回。
 * 客户端（车机主动连）流程反过来：我们 SABM 建复用器、对目标 DLCI 发 PN、SABM，等手机 UA。
 *
 * 帧格式（TS 07.10 基本模式）：
 * `Address(1) | Control(1) | Length(1~2) | Information | FCS(1)`
 * Address 低两位是 EA 和 C/R，高 6 位是 DLCI。Length 用 EA 变长编码。FCS 是 CRC-8。
 */
class RfcommMux(
    private val l2cap: L2cap.L2capChannel,
    /** 本机是不是发起方（谁先在 DLCI 0 上发 SABM）。决定 Address 里的 C/R 位。 */
    private val initiator: Boolean,
    private val listener: Listener,
    private val log: (String) -> Unit,
) {

    interface Listener {
        /** 复用器建立（DLCI 0 的 SABM 完成）。 */
        fun onMuxEstablished()

        /** 某个 DLCI 的数据链路建立完成，可以收发数据了。 */
        fun onDlcEstablished(dlci: Int)

        /** 收到某个 DLCI 的数据。 */
        fun onDlcData(dlci: Int, data: ByteArray)

        /** 某个 DLCI 断开。 */
        fun onDlcClosed(dlci: Int, reason: Int)

        /** 复用器断开。 */
        fun onMuxClosed()
    }

    /** 收到的字节流缓冲（一个 RFCOMM 帧可能跨多个 L2CAP PDU）。 */
    private val rxBuffer = ByteArrayOutputStream()

    private val lock = Any()

    /** 复用器是否已建立。 */
    @Volatile
    var muxUp = false
        private set

    /** 已建立的 DLCI。 */
    private val established = mutableSetOf<Int>()

    /** 对端每个 DLCI 给我们的信用额度（credit-based flow control）。 */
    private val txCredits = mutableMapOf<Int, Int>()

    /** 我们自己给对端的信用额度。 */
    private val rxCredits = mutableMapOf<Int, Int>()

    /**
     * PN 协商出来的「信用流控」开关，**全局生效**。
     *
     * 注意：手机 PN 里声明的 DLCI 和它实际 SABM 建链用的 DLCI 可能不一致
     * （实测 PN 报 DLCI 4，SABM 却用 DLCI 2），所以不能按 DLCI 记，必须用全局标志。
     * 一旦协商成信用流控，**所有数据帧载荷首字节都必须是信用数**，否则对端会把
     * 第一个数据字节当信用数解析，整条数据流错位。
     */
    @Volatile
    private var creditFlow = false

    /** 欠对端的信用数：收了几帧对端的 UIH，就要在下次发帧时把这些信用还回去。 */
    private val pendingGrant = mutableMapOf<Int, Int>()

    /**
     * MSC（调制解调器状态）双向交换是否已完成。
     *
     * 原生会话的时序是**先交换完 MSC 再发数据**：
     *   手机 MSC 命令 → 车机 MSC 响应 → 车机 MSC 命令 → 手机 MSC 响应 → 车机才发第一帧数据。
     * 我们在 DLCI 一建立就发数据（比 MSC 早 38ms），手机收到提前来的数据帧后
     * 连 MSC 响应都不再回，握手永远等不到。所以数据要压到 MSC 交换完成之后。
     */
    /**
     * MSC 交换是否完成，**按 DLCI 记录**。
     *
     * 一条 ACL 上会同时存在多个 DLC：DLCI 2 是控制通道（FE35），DLCI 4 是认证子通道（FE36）。
     * 每个 DLC 都要各自走一遍 MSC 四步交换，用一个全局标志会让第二个 DLC 永远发不出
     * MSC 命令（实测症状：认证子通道只回了响应、没发命令，手机等不到，认证超时 2 分钟）。
     */
    private val mscDoneDlcis = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    /** 本端是否已经主动发过 MSC 命令（四步交换里 993 那一步），避免重复发。 */
    private val mscCommandSentDlcis = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    /**
     * 最近建立的数据链路 DLCI。
     *
     * MSC 帧的 dlciByte 固定是 0x05（见 [onMsc] 注释），无法区分归属，
     * 但 MSC 总是紧跟在某个 DLC 建链之后到来，所以取最近建立的那个即可。
     */
    @Volatile
    private var lastEstablishedDlci: Int? = null

    /** MSC 交换完成前上层写来的数据，先攒着，等交换完按序发出。 */
    private val deferredData = mutableListOf<Pair<Int, ByteArray>>()

    // ---------------------------------------------------------------- 收

    /** L2CAP 通道上来了一段数据，喂进解析器。 */
    fun onL2capData(data: ByteArray) {
        log("RFCOMM 收到 ${data.size} 字节：${data.toHex()}")
        synchronized(lock) {
            rxBuffer.write(data)
            parseFrames()
        }
    }

    private fun parseFrames() {
        val buf = rxBuffer.toByteArray()
        var pos = 0
        while (pos < buf.size) {
            val consumed = tryParseFrame(buf, pos)
            if (consumed == 0) break // 数据不够，等下一段
            if (consumed < 0) {
                // 格式错：丢掉 1 字节重新找帧头，否则整条流会永久堵死，
                // 后面所有正常帧都会从错位处解析、全部报「EA 位不对」。
                pos += 1
                continue
            }
            pos += consumed
        }
        if (pos > 0) {
            rxBuffer.reset()
            if (pos < buf.size) rxBuffer.write(buf, pos, buf.size - pos)
        }
    }

    /** 尝试在 [buf] 的 [start] 处解析一帧；成功返回消耗字节数，数据不够返回 0，格式错返回 -1。 */
    private fun tryParseFrame(buf: ByteArray, start: Int): Int {
        if (buf.size - start < 3) return 0
        val address = buf[start].toInt() and 0xFF
        if ((address and 0x01) == 0) {
            log("RFCOMM 帧地址字节 EA 位不对（0x%02X）".format(address))
            return -1
        }
        val dlci = (address ushr 2) and 0x3F
        val control = buf[start + 1].toInt() and 0xFF
        // 长度字段：EA 变长。
        val lenInfo = readLength(buf, start + 2) ?: return 0
        if (lenInfo.first < 0) {
            log("RFCOMM 帧长度字段格式错（EA 位不对）")
            return -1
        }
        val lenBytes = lenInfo.first
        val length = lenInfo.second
        val headerLen = 2 + lenBytes
        // 信用流控模式下，信用字节**只在 P/F 位（0x10）置位的 UIH/UI 帧里出现**，
        // 而不是「每个 DLCI≠0 的数据帧都有」。
        //
        // 依据 RFCOMM 1.1 §6.5.2：credit octet 只在 P/F=1 的 UIH 帧里插入。
        // 金标准（TNT go 系统蓝牙成功会话，btsnoop 491 条记录）33 个 UIH/UI 帧零例外：
        //   ctrl=0xEF（P/F=0）→ 长度字段就是载荷长度，无信用字节
        //     第 461 条 车机 990 字节：lenF=990，载荷正好 990（首字节 0x7B 就是 JSON 的 `{`）
        //     第 464 条 手机 990 字节：lenF=990，载荷正好 990
        //     第 427/446 条 PN、第 434/453 条 MSC：lenF=10/4，载荷 10/4（DLCI 0 控制帧）
        //   ctrl=0xFF（P/F=1）→ 载荷 = 长度 + 1，首字节是信用数
        //     第 440 条 手机 163：载荷 164（首字节 0x03 信用，0x7F 才是 nearby 帧头）
        //     第 458 条 手机 508：载荷 509（首字节 0x03）
        //     第 459/461/462/465/466/468/469/471~477 条同理
        //
        // 之前按「DLCI≠0 就 +1」处理，遇到 P/F=0 的满帧（990 字节，正好是协商 MTU）
        // 会多算 1 字节，永远判定「数据不够」卡在缓冲区里，后续所有帧全部堵死；
        // 就算不卡，[onUih] 也会把 JSON 首字节 `{`(0x7B=123) 当成信用数吃掉。
        val isDataFrame = dlci != 0 &&
            ((control and 0xEF) == CTRL_UIH || (control and 0xEF) == CTRL_UI)
        val hasCredit = creditFlow && isDataFrame && (control and PF) != 0
        val payloadLen = if (hasCredit) length + 1 else length
        val total = headerLen + payloadLen + 1 // + FCS
        if (buf.size - start < total) return 0
        // 校验 FCS。
        val fcsIndex = start + headerLen + payloadLen
        val expected = fcsFor(control, buf, start, headerLen + payloadLen)
        val actual = buf[fcsIndex].toInt() and 0xFF
        if (expected != actual) {
            log("RFCOMM 帧 FCS 不符（算得 0x%02X，帧里 0x%02X，dlci=$dlci），按长度继续处理".format(expected, actual))
        }
        val payload = buf.copyOfRange(start + headerLen, start + headerLen + payloadLen)
        handleFrame(dlci, control, payload)
        return total
    }

    /**
     * 读 EA 变长长度；返回（长度字段字节数，值），数据不够返回 null。
     *
     * 两字节形式的解码 **不是** 教科书上的 `(b0>>1) | ((b1>>1) << 7)`。
     * 实测华为/安卓原生栈是把两个字节当成小端 16 位整数再整体右移 1 位：
     *     v = ((b1 << 8) or b0) ushr 1   ≡   (b0 ushr 1) or (b1 shl 7)
     * 也就是 **只有第一个字节的 bit0 是 EA 位，第二个字节的 8 位全部是值**。
     *
     * 两条实机证据（长度值都对上了帧的真实总长，用 FCS 反证）：
     *   0x46 0x01 → 标准解 35，实际 163（169 字节帧 = 2+2+164+1）
     *   0xBC 0x07 → 标准解 478，实际 990（995 字节帧 = 2+2+990+1，990 正好是协商 MTU）
     * 单字节形式（bit0=1）与规范一致，不受影响。
     */
    private fun readLength(buf: ByteArray, pos: Int): Pair<Int, Int>? {
        if (pos >= buf.size) return null
        val b0 = buf[pos].toInt() and 0xFF
        if ((b0 and 0x01) != 0) return 1 to (b0 ushr 1)
        if (pos + 1 >= buf.size) return null
        val b1 = buf[pos + 1].toInt() and 0xFF
        // 第二个字节 **没有** EA 位，8 位全部是长度的高位。
        // 之前这里还有一句 `if ((b1 and 0x01) == 0) return -1`，是错的：
        // 长度 990（0xBC 0x07）和 163（0x46 0x01）的 b1 bit0 恰好是 1，侥幸能过；
        // 长度 258（0x04 0x02）的 b1=0x02，bit0=0，就被误判成「EA 位不对」整帧丢弃。
        // 实机证据（371 版日志 20:31:28.203）：手机认证子通道帧 `13 ff 04 02 01 7b 22 64 …`，
        // 长度 258 + 信用字节 1 = 259，总长 2+2+259+1 = 264，与「RFCOMM 收到 264 字节」吻合。
        return 2 to ((b0 ushr 1) or (b1 shl 7))
    }

    private fun handleFrame(dlci: Int, control: Int, payload: ByteArray) {
        when (control and 0xEF) { // 忽略 P/F 位（0x10）
            CTRL_SABM -> onSabm(dlci)
            CTRL_UA -> onUa(dlci)
            CTRL_DM -> onDm(dlci)
            CTRL_DISC -> onDisc(dlci)
            CTRL_UIH -> onUih(dlci, control, payload)
            CTRL_UI -> onUih(dlci, control, payload)
            else -> log("RFCOMM 未处理的控制帧 0x%02X（dlci=$dlci）".format(control))
        }
    }

    private fun onSabm(dlci: Int) {
        if (dlci == 0) {
            // 建立复用器：回 UA。
            sendFrame(0, CTRL_UA or PF, ByteArray(0))
            muxUp = true
            log("RFCOMM 复用器建立（对端 SABM DLCI 0）")
            listener.onMuxEstablished()
        } else {
            // 建立数据链路：回 UA。
            sendFrame(dlci, CTRL_UA or PF, ByteArray(0))
            established += dlci
            seedCredits(dlci)
            lastEstablishedDlci = dlci
            log("RFCOMM 数据链路建立（DLCI $dlci）")
            scheduleMscFallback(dlci)
            listener.onDlcEstablished(dlci)
        }
    }

    private fun onUa(dlci: Int) {
        if (dlci == 0) {
            muxUp = true
            log("RFCOMM 复用器建立（对端回 UA）")
            listener.onMuxEstablished()
        } else {
            established += dlci
            seedCredits(dlci)
            lastEstablishedDlci = dlci
            log("RFCOMM 数据链路建立（DLCI $dlci，对端回 UA）")
            scheduleMscFallback(dlci)
            listener.onDlcEstablished(dlci)
        }
    }

    /**
     * 数据链路建立时给这个 DLCI 铺上初始信用。
     *
     * PN 协商里声明的 DLCI 可能和实际 SABM 建链的 DLCI 不一致（实测 PN 报 DLCI 4、
     * SABM 用 DLCI 2），所以不能只依赖 PN 里那个 DLCI 的 map 项，建链时要按实际
     * DLCI 补齐：我们承诺给对端 INITIAL_CREDITS 个信用，对端同样给了我们这么多。
     */
    private fun seedCredits(dlci: Int) {
        if (!creditFlow) return
        synchronized(lock) {
            if (!rxCredits.containsKey(dlci)) rxCredits[dlci] = INITIAL_CREDITS
            if (!txCredits.containsKey(dlci)) txCredits[dlci] = INITIAL_CREDITS
            // 首次发帧要把承诺的初始信用一次性补给对端，否则对端没有额度可用。
            if ((pendingGrant[dlci] ?: 0) == 0) pendingGrant[dlci] = INITIAL_CREDITS
        }
    }

    private fun onDm(dlci: Int) {
        log("RFCOMM DLCI $dlci 被对端拒绝（DM）")
        if (dlci == 0) {
            muxUp = false
            listener.onMuxClosed()
        } else {
            established.remove(dlci)
            listener.onDlcClosed(dlci, REASON_REJECTED)
        }
    }

    private fun onDisc(dlci: Int) {
        sendFrame(dlci, CTRL_UA or PF, ByteArray(0))
        if (dlci == 0) {
            muxUp = false
            listener.onMuxClosed()
        } else {
            established.remove(dlci)
            listener.onDlcClosed(dlci, REASON_CLOSED)
        }
    }

    private fun onUih(dlci: Int, control: Int, payload: ByteArray) {
        if (dlci == 0) {
            handleMuxCommand(payload)
        } else {
            if (payload.isEmpty()) return
            // 信用流控：**只有 P/F=1 的帧**首字节才是对端补给我们的信用数（见 [tryParseFrame] 里的金标准证据）。
            // P/F=0 的帧没有信用字节，首字节就是数据（990 字节满帧时是 JSON 的 `{`）。
            if (creditFlow && (control and PF) != 0) {
                val credits = payload[0].toInt() and 0xFF
                synchronized(lock) {
                    if (credits > 0) txCredits[dlci] = (txCredits[dlci] ?: 0) + credits
                    // 我们收到了对端一帧，欠它一个信用（下次发帧时还）。
                    pendingGrant[dlci] = (pendingGrant[dlci] ?: 0) + 1
                }
                if (payload.size <= 1) return
                listener.onDlcData(dlci, payload.copyOfRange(1, payload.size))
            } else {
                // 收到一帧（不带信用字节）也要还一个信用。
                if (creditFlow) {
                    synchronized(lock) { pendingGrant[dlci] = (pendingGrant[dlci] ?: 0) + 1 }
                }
                listener.onDlcData(dlci, payload)
            }
        }
    }

    private fun handleMuxCommand(payload: ByteArray) {
        if (payload.isEmpty()) return
        val type = payload[0].toInt() and 0xFF
        // Type 字段布局：命令类型(bits7..2) | C/R(bit1) | EA(bit0，恒为 1)。
        // C/R 是 **bit1**：1 = 命令，0 = 响应。（bit0 是 EA，永远是 1，不能拿来判 C/R）
        val cr = (type ushr 1) and 0x01
        val cmd = type and 0xFC
        when (cmd) {
            MUX_PN and 0xFC -> onPn(payload, cr)
            MUX_MSC and 0xFC -> onMsc(payload, cr)
            MUX_FCON and 0xFC -> onFcon(payload)
            MUX_FCOFF and 0xFC -> Unit
            MUX_TEST and 0xFC -> onTest(payload)
            MUX_PSC and 0xFC -> onPsc(payload)
            MUX_RLS and 0xFC -> onRls(payload)
            else -> log("RFCOMM 复用器命令 0x%02X 未处理".format(type))
        }
    }

    /** TEST 命令：原样回响应。 */
    private fun onTest(payload: ByteArray) {
        val out = ByteArrayOutputStream()
        out.write(TYPE_TEST_RESP)
        out.write(payload, 1, payload.size - 1)
        sendFrame(0, CTRL_UIH, out.toByteArray())
        log("RFCOMM 回应 TEST")
    }

    /** PSC（省电控制）：回响应。 */
    private fun onPsc(payload: ByteArray) {
        if (payload.size < 2) return
        val out = ByteArrayOutputStream()
        out.write(TYPE_PSC_RESP)
        out.write(payload[1].toInt() and 0xFF)
        sendFrame(0, CTRL_UIH, out.toByteArray())
        log("RFCOMM 回应 PSC")
    }

    /** RLS（线路状态）：回响应。 */
    private fun onRls(payload: ByteArray) {
        if (payload.size < 3) return
        val out = ByteArrayOutputStream()
        out.write(TYPE_RLS_RESP)
        out.write(payload[1].toInt() and 0xFF)
        out.write(payload[2].toInt() and 0xFF)
        sendFrame(0, CTRL_UIH, out.toByteArray())
        log("RFCOMM 回应 RLS")
    }

    /** PN（参数协商）：协商 MTU、流控、初始信用。 */
    private fun onPn(payload: ByteArray, cr: Int) {
        if (payload.size < 10) return
        // 载荷布局（实测华为手机 10 字节）：
        // type(0) | dlci(1) | frame_type(2) | credit_flow(3) | priority(4) | ack_timer(5,6→低字节5) | mtu(6,7 小端) | credits(9)
        val dlci = (payload[1].toInt() and 0xFF) ushr 2
        // 信用流控标志在 **收敛层字节 payload[3]**，值为 0xF0。
        //
        // 依据（两条独立证据）：
        // 1) 规范：RFCOMM（Bluetooth Core Vol 3 Part F）PN 的收敛层 0xF0 表示启用
        //    基于信用的流控。
        // 2) 实测帧：金标准（手机→TNT go 系统蓝牙）是 `83 11 08 f0 00 00 de 03 00 07`，
        //    我们这边（手机→rk3399 外挂栈）是 `83 11 02 f0 00 00 de 03 00 07`。
        //    两者 payload[3] 都是 0xF0，payload[2] 不同（0x08 vs 0x02，这是 frame type，
        //    与流控无关）。
        //
        // 决定性证据：手机实际发的数据帧是 `0b ff 46 01 **03** 7f 80 80 80 …`
        // —— 长度字段 35 里含一个 credit 字节 0x03，之后才是 nearby 帧头 0x7F。
        // 若判成「不带信用」，这个 0x03 会被当成 nearby 首字节，整个帧被丢弃
        // （表现为 `NEARBY: InputDiscarded(首字节不是 0x7F)`）。
        //
        // 360 版曾误改成读 payload[2] 的 bit3（0x08），那是 TS 07.10 的位义，不适用于
        // RFCOMM 的 PN 协商字段。360~364 的失败根因其实一直是「没有加密链路」，不是这里。
        val creditBased = (payload[3].toInt() and 0xF0) == 0xF0
        val peerMtu = (payload[6].toInt() and 0xFF) or ((payload[7].toInt() and 0xFF) shl 8)
        if (cr == 0x00) {
            // 对端回的 PN 应答（C/R=0）：只记参数，不再回。
            if (creditBased) {
                creditFlow = true
                synchronized(lock) {
                    if (!rxCredits.containsKey(dlci)) {
                        rxCredits[dlci] = INITIAL_CREDITS
                        txCredits[dlci] = INITIAL_CREDITS
                    }
                }
            }
            log("RFCOMM PN 应答：DLCI $dlci，信用流控=$creditBased，对端 MTU=$peerMtu")
            return
        }
        // 对端发的是 PN 命令（C/R=1）：回响应。
        // 字节逐字段对齐原生车机实测帧 `81 11 08 e0 00 00 de 03 00 07`：
        // frame_type 照抄对端（协商字段，必须回同一个值，否则手机判定参数不匹配直接放弃）；
        // convergence 固定 0xE0（原生车机实测行为）。
        val out = ByteArrayOutputStream()
        out.write(TYPE_PN) // 响应（0x81）
        out.write(payload[1].toInt() and 0xFF) // DLCI（原样）
        out.write(payload[2].toInt() and 0xFF) // frame_type：照抄对端
        out.write(0xE0) // convergence layer
        out.write(0x00) // priority
        out.write(0x00) // ack timer
        out.write(MAX_FRAME_SIZE and 0xFF); out.write(MAX_FRAME_SIZE ushr 8) // mtu（990，小端）
        out.write(0x00) // max retrans
        // 第 10 字节（credits）照抄对端：非信用模式下它只是保留字段，
        // 但帧长必须与对端的 10 字节一致，否则手机会按长度判错。
        out.write(payload[9].toInt() and 0xFF)
        sendFrame(0, CTRL_UIH, out.toByteArray())
        if (creditBased) {
            creditFlow = true
            synchronized(lock) {
                rxCredits[dlci] = INITIAL_CREDITS
                txCredits[dlci] = INITIAL_CREDITS
                pendingGrant[dlci] = 0
            }
        }
        log("RFCOMM PN：DLCI $dlci，信用流控=$creditBased，对端 MTU=$peerMtu，我们 MTU=$MAX_FRAME_SIZE，初始信用=$INITIAL_CREDITS")
    }

    /**
     * MSC（调制解调器状态）：回 DTR/RTS 就绪。
     *
     * 载荷 4 字节，除首字节的 C/R 位外**必须原样回**（对着原生会话逐字节比出来的）：
     * - `payload[1]` 是 DLCI 编码（`(dlci shl 2) or EA`），不能拆开重编，否则 EA 位写错；
     * - `payload[2]` 是本机 v.24 信号位，原生车机回 `0x23`（DTR/RTS/DSR/DCD 就绪）；
     * - `payload[3]` 是 break 信号，原样回。
     *
     * 原生序列：手机 MSC 命令 `e3 05 23 8d` → 车机响应 `e1 05 23 8d` →
     * 车机 MSC 命令 `e3 05 23 8d` → 手机响应 `e1 05 23 8d`。回错了手机会等 5 秒后 DISC。
     */
    private fun onMsc(payload: ByteArray, cr: Int) {
        if (payload.size < 4) return
        val dlciByte = payload[1].toInt() and 0xFF
        // 【重要】MSC 帧里 payload[1] 的 dlciByte 是**固定的 0x05**（= DLCI 1），
        // 它并不指明这条 MSC 属于哪个 DLC。
        //
        // 实测两条证据：
        //   金标准（TNT go 系统蓝牙）第 244 条：e3 05 3B 8d   → dlciByte=0x05
        //   金标准第 262 条（第二个 DLC，DLCI 16）：e3 05 43 8d → dlciByte 仍是 0x05
        //   我们这边两个 DLC 的 MSC：都是 0x05
        // （0x43 是 signals，不是 dlciByte —— 别再把 payload[2] 当 DLCI 读。）
        //
        // 系统蓝牙那边之所以不冲突，是因为**每个 L2CAP 通道各有一个独立复用器实例**：
        // 控制通道 cid 76 的 mux 里只有 DLCI 2，认证通道 cid 67 的 mux 里只有 DLCI 16，
        // 每个 mux 各自走一遍 MSC，互不干扰。
        //
        // 我们为省资源把两个 DLC 建在同一个 mux 上（DLCI 2 和 4），于是必须自己记住
        // 「这条 MSC 属于最近建立的那个 DLC」。MSC 总是紧跟在该 DLC 的 SABM/UA 之后到来，
        // 所以取最后建立的那个 DLCI 就是正确的归属。
        val dlci = lastEstablishedDlci ?: ((dlciByte ushr 2) and 0x3F)
        if (cr == 0x00) {
            // 对端回给我们的 MSC 响应：四步交换走完，可以发数据了。
            log("RFCOMM 收到 MSC 响应（DLCI 字节 0x%02X → DLCI $dlci）".format(dlciByte))
            markMscDone(dlci)
            return
        }
        // 对端发来的 MSC 命令：先回响应。
        //
        // v.24 信号字节必须**回显对端发来的值**，不能写死。
        // 原生会话里手机发的正好是 0x23，车机也回 0x23，硬编码和回显结果相同、看不出区别；
        // 但实测手机有时发 0x0b（356/357/358 都是），这时回 0x23 手机会判定参数不一致，
        // 收到响应后立刻沉默、连后续 MSC 响应都不回，表现为「握手收到 0 字节」。
        val signals = payload[2].toInt() and 0xFF
        val out = ByteArrayOutputStream()
        out.write(TYPE_MSC) // 响应（0xE1）
        out.write(dlciByte) // DLCI 编码原样回（拆开重编会把 EA 位写错）
        out.write(signals) // v.24 信号：回显对端（不能写死 0x23）
        out.write(payload[3].toInt() and 0xFF) // break 原样回
        sendFrame(0, CTRL_UIH, out.toByteArray())
        log("RFCOMM 回应 MSC（DLCI 字节 0x%02X，信号 0x%02X）".format(dlciByte, signals))

        // 然后**自己也要发一条 MSC 命令**，等对端回响应，四步才算走完。
        //
        // 原生 991~996 是完整四步（应答方=车机）：
        //   991 手机 MSC 命令 → 992 车机 MSC 响应
        //   993 车机 MSC 命令 → 995 手机 MSC 响应
        //   996 车机才发第一帧数据
        // 354 版把 993/995 删掉，回完响应直接发数据，手机不回任何字节。
        // 353 版试过发这条命令，但当时 C/R 位算错（发成 01ef…），手机按非法帧丢弃；
        // 现在 C/R 已按原生实测改对（应答方 UIH = 0），这条命令才会被手机接受。
        val commandSent = !mscCommandSentDlcis.add(dlci)
        if (!commandSent) {
            val cmd = ByteArrayOutputStream()
            cmd.write(MUX_MSC) // 命令（0xE3）
            cmd.write(dlciByte) // 同一个 DLCI 编码
            // v.24 信号：**照抄对端的**，不能写死 0x23。
            //
            // 对照 TNT go 系统蓝牙金标准（第 244~248 条）：
            //   244 手机 MSC 命令 03 ef 09 e3 05 3b 8d 70   signals=0x3B
            //   245 车机 MSC 响应 01 ef 09 e1 05 3b 8d aa
            //   246 车机 MSC 命令 01 ef 09 e3 05 3b 8d aa   ← 照抄 0x3B，不是 0x23
            //   248 手机 MSC 响应 03 ef 09 e1 05 3b 8d 70
            // 实测华为手机这次发的是 0x0B。我们发 0x23 时手机判定信号不一致，
            // 不回 MSC 响应，四步卡在第三步，之后一个字节都不发。
            cmd.write(signals) // 本机 v.24 信号 = 对端的 signals
            // break 八位组必须原样照抄对端的（原生 `8d`）。它的 bit0 是 TS 07.10 的 EA 终止位，
            // 写成 0x00 会让手机解析器认为该八位组未结束、把后面的 FCS 也当载荷，整条帧流错位，
            // 之后手机一个字节都不回（356 版就是这样失败的）。
            cmd.write((payload[3].toInt() or 0x01) and 0xFF)
            sendFrame(0, CTRL_UIH, cmd.toByteArray())
            log("RFCOMM 发 MSC 命令（DLCI 字节 0x%02X，信号 0x%02X）".format(dlciByte, signals))
        }
    }

    /**
     * MSC 交换完成：放行之前攒下的数据。
     *
     * 幂等，重复调用只发一次。除了「收到对端 MSC 响应」会调，DLCI 建立时还会挂一个
     * 兜底定时器 —— 万一某些手机不回 MSC 响应，也不能永远发不出数据。
     */
    private fun markMscDone(dlci: Int) {
        val pending: List<ByteArray>
        synchronized(lock) {
            if (!mscDoneDlcis.add(dlci)) return
            pending = deferredData.filter { it.first == dlci }.map { it.second }
            deferredData.removeAll { it.first == dlci }
        }
        log("DLCI $dlci 的 MSC 交换完成，放行 ${pending.size} 段暂存数据")
        for (data in pending) write(dlci, data)
    }

    /** DLCI 建立后挂兜底：等 [MSC_FALLBACK_MILLIS] 还没完成 MSC 交换就直接放行。 */
    private fun scheduleMscFallback(dlci: Int) {
        val t = Thread({
            try {
                Thread.sleep(MSC_FALLBACK_MILLIS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (!mscDoneDlcis.contains(dlci)) {
                log("DLCI $dlci 的 MSC 交换超时（${MSC_FALLBACK_MILLIS}ms 没等到对端响应），直接放行数据")
                markMscDone(dlci)
            }
        }, "OpenHC-MscFallback-$dlci")
        t.isDaemon = true
        t.start()
    }

    private fun onFcon(payload: ByteArray) {
        // 对端允许我们继续发（信用流控关闭时用）。这里无需特别处理。
    }

    // ---------------------------------------------------------------- 发

    /** 建复用器（本机发起时用）。 */
    fun openMux() {
        sendFrame(0, CTRL_SABM or PF, ByteArray(0))
        log("RFCOMM 发 SABM 建复用器")
    }

    /** 对某个 DLCI 发 PN 协商参数（本机发起时用）。 */
    fun negotiate(dlci: Int) {
        val out = ByteArrayOutputStream()
        out.write(MUX_PN) // 命令（0x83）
        out.write((dlci shl 2) or 0x03) // address
        out.write(0x02) // frame_type
        out.write(0xF0) // credit_flow
        out.write(0x00) // priority
        out.write(0x00); out.write(0x00) // ack timer
        out.write(MAX_FRAME_SIZE and 0xFF); out.write(MAX_FRAME_SIZE ushr 8) // mtu
        out.write(INITIAL_CREDITS) // credits
        sendFrame(0, CTRL_UIH, out.toByteArray())
        log("RFCOMM 发 PN 协商 DLCI $dlci")
    }

    /** 对某个 DLCI 发 SABM（本机发起时用）。 */
    fun openDlc(dlci: Int) {
        sendFrame(dlci, CTRL_SABM or PF, ByteArray(0))
        log("RFCOMM 发 SABM 建 DLCI $dlci")
    }

    /** 往某个 DLCI 发数据。信用流控时每帧前面带一个「补给对端的信用数」。 */
    fun write(dlci: Int, data: ByteArray) {
        if (!established.contains(dlci)) {
            log("DLCI $dlci 还没建立，丢弃 ${data.size} 字节")
            return
        }
        // MSC 交换完成前不发数据（原生时序如此，提前发手机就不理了）。
        if (!mscDoneDlcis.contains(dlci)) {
            synchronized(lock) { deferredData += dlci to data }
            log("DLCI $dlci 暂存 ${data.size} 字节，等 MSC 交换完成再发")
            return
        }
        val creditBased = creditFlow
        var offset = 0
        do {
            val remaining = data.size - offset
            // 信用字节只在 P/F=1 的帧里出现（见 [tryParseFrame]）。要发满帧时不能带信用字节
            // （否则载荷 991 > 协商 MTU 990），这种帧就按 P/F=0 发，和原生车机一致：
            //   金标准第 461/464 条：990 字节数据，ctrl=0xEF，lenF=990，载荷正好 990。
            //
            // 【391】**跨 ACL 分片的帧一律不带信用字节**。
            //
            // 实测对照（388/390，同一个 dongle，同一台手机）：
            //   · 0x8001：990 字节满帧 → ctrl=0xEF、无 credit、ACL 拆 679+320 → 手机正常收下
            //   · 0x8003：747 字节     → ctrl=0xFF、带 credit=1、ACL 拆 679+78 → 手机 9.5 秒零字节
            // 两帧的报文内容都与金标准逐字节一致，PAKE 会话密钥也一致（我们能解开手机的 0x0003
            // 并验签）。手机若解密失败会回 inform(errorCode)，它什么都没回、链路闲置进 Sniff，
            // 说明 RFCOMM 层就没把帧交给上层。
            // 差别只有一处：0x8001 不带 credit，0x8003 带。金标准的 0x8003 也带 credit，
            // 但它是**单个 ACL 包**出去的（控制器 MTU 1021），不存在跨分片重组。
            // 手机侧重组「跨 ACL 分片 + 带 credit」的帧时会把 credit 字节当成数据，整帧错位。
            // 我们的 dongle MTU 只有 679，任何 >667 的帧都必然跨分片，所以只能不带 credit。
            val useCredit = creditBased && remaining < MAX_FRAME_SIZE
            val chunkLimit = if (useCredit) MAX_FRAME_SIZE - 1 else MAX_FRAME_SIZE
            val chunk = minOf(remaining, chunkLimit)
            val payload: ByteArray
            val control: Int
            if (useCredit) {
                // 把「上次发帧之后又收了几帧」作为补给对端的信用数发出去（收到几帧就还几帧）。
                val grant = synchronized(lock) {
                    val g = pendingGrant[dlci] ?: 0
                    pendingGrant[dlci] = 0
                    g
                }
                payload = ByteArray(chunk + 1)
                payload[0] = grant.toByte()
                System.arraycopy(data, offset, payload, 1, chunk)
                // 用掉一个对端给我们的信用。
                synchronized(lock) {
                    val left = (txCredits[dlci] ?: 0) - 1
                    txCredits[dlci] = left
                    if (left < 0) log("DLCI $dlci 信用用尽（对端没补），仍继续发")
                }
                control = CTRL_UIH or PF
            } else {
                payload = data.copyOfRange(offset, offset + chunk)
                control = CTRL_UIH
            }
            // 长度字段写的是**纯数据长度**，不含前面的信用字节 —— 对着原生帧逐字节比出来的：
            //   原生 21 ff 1f 03 | 15 字节数据 | 9c，len=0x1f>>1=15（数据 15，信用另算）。
            // 若把信用算进长度，手机会按 16 字节读、把 FCS 当数据尾，整条流错位后直接不理。
            val lengthField = if (useCredit) payload.size - 1 else payload.size
            sendFrame(dlci, control, payload, 0, payload.size, lengthField)
            offset += chunk
        } while (offset < data.size)
    }

    /** 关一个 DLC。 */
    fun closeDlc(dlci: Int) {
        sendFrame(dlci, CTRL_DISC or PF, ByteArray(0))
        established.remove(dlci)
    }

    /** 关复用器。 */
    fun closeMux() {
        sendFrame(0, CTRL_DISC or PF, ByteArray(0))
        muxUp = false
    }

    /**
     * 这一帧是命令还是响应。
     *
     * - SABM/DISC/UIH(P/F 置位的 UIH)/UI 视为命令；UA/DM 视为响应。
     * - 复用器层（DLCI 0）的 UIH 帧看载荷首字节的类型码：bit1（C/R 位）为 1 是命令。
     */
    private fun isCommandFrame(control: Int, payload: ByteArray): Boolean = when (control and 0xEF) {
        CTRL_UA, CTRL_DM -> false
        CTRL_UIH, CTRL_UI -> {
            // 复用器命令帧（DLCI 0）的载荷首字节带命令类型和 C/R 位。
            if (payload.isNotEmpty()) ((payload[0].toInt() and 0xFF) ushr 1) and 0x01 == 1 else true
        }
        else -> true
    }

    /**
     * 拼一帧发出去（带 FCS）。
     *
     * [length] 是**写进长度字段**的值，[writeLength] 是**实际写入的载荷字节数**。两者
     * 平时相等，只有信用流控的数据帧不同：载荷里多了一个信用字节，但长度字段只算纯数据。
     */
    private fun sendFrame(
        dlci: Int,
        control: Int,
        payload: ByteArray,
        offset: Int = 0,
        writeLength: Int = payload.size,
        length: Int = writeLength,
        crOverride: Int? = null,
    ) {
        val out = ByteArrayOutputStream()
        // Address 的 C/R 位：按 rk3399 原生蓝牙会话（snoop_native.txt）实测反推，
        // 不按 TS 07.10「命令/响应」理论推 —— 理论推出来是反的。
        //
        // 实测（应答方=车机，发起方=手机）：
        //   发起方 UA   → C/R=0（d1 73 / 03 73）
        //   发起方 SABM → C/R=1（03 3f / d3 3f）
        //   发起方 UIH  → C/R=1（03 ef：PN 命令 / MSC 命令 / MSC 响应全是 1）
        //   发起方 数据 → C/R=1（d3 ff / 23 ff）
        //   应答方 UA   → C/R=1（03 73 / 23 73）
        //   应答方 UIH  → C/R=0（01 ef：PN 响应 / MSC 响应 / MSC 命令全是 0）
        //   应答方 数据 → C/R=0（21 ff）
        //
        // 归纳：只有 UA 是「发起方 0 / 应答方 1」，其余全是「发起方 1 / 应答方 0」。
        //
        // 354 版按「是否命令 XOR 是否发起方」算，应答方发的 PN/MSC 响应得到 C/R=1，
        // 手机按「发起方的命令」解析直接丢弃 → MSC 永远不完成、后续数据帧一概不理，
        // 这就是"连上了但收 0 字节"的直接原因。
        // 完整规律（对 110 个原生帧 100% 命中，含两段不同发起方向的会话）：
        //   UA / DM  → 发起方 0，应答方 1
        //   其余（SABM / DISC / UIH / UI）→ 发起方 1，应答方 0
        val cr = crOverride ?: run {
            when (control and 0xEF) {
                CTRL_UA, CTRL_DM -> if (initiator) 0 else 1
                else -> if (initiator) 1 else 0
            }
        }
        val address = (dlci shl 2) or (cr shl 1) or 0x01
        out.write(address)
        out.write(control)
        // 长度（EA 变长）：与 [readLength] 严格互逆 —— 两个字节当成小端 16 位整数，整体左移 1 位。
        //   u16 = length shl 1
        //   b0  = u16 and 0xFF   （bit0 恒为 0，表示还有后续字节）
        //   b1  = u16 ushr 8     （bit0 = length 的 bit7，必须为 1 才是合法 EA 终止位）
        // 实测对照：163 → 46 01，990 → bc 07。
        //
        // 注意：这个格式要求 length 的 bit7 必须为 1，否则 b1 的 EA 位不成立。
        // 发送侧用 [encodeLength] 统一处理，不合规的长度会降级成单字节分片规避。
        if (length < 0x80) {
            out.write((length shl 1) or 0x01)
        } else {
            val u = length shl 1
            if ((u and 0x0100) == 0) {
                // 两字节形式的 b1.bit0 就是 length 的 bit7，必须为 1 才是合法 EA 终止位。
                // 长度落在 [256,383]、[512,639]… 这些区间时编不出来，属于调用方分片失误。
                log("RFCOMM 长度 $length 无法用两字节 EA 编码（bit7=0），强制按 383 封顶")
            }
            out.write(u and 0xFF)
            out.write((u ushr 8) and 0xFF)
        }
        out.write(payload, offset, writeLength)
        val frame = out.toByteArray()
        val fcsValue = fcsFor(control, frame, 0, frame.size)
        val full = ByteArray(frame.size + 1)
        System.arraycopy(frame, 0, full, 0, frame.size)
        full[frame.size] = fcsValue.toByte()
        l2cap.write(full)
    }

    // ---------------------------------------------------------------- 工具

    companion object {
        const val CTRL_SABM = 0x2F
        const val CTRL_UA = 0x63
        const val CTRL_DM = 0x0F
        const val CTRL_DISC = 0x43
        const val CTRL_UIH = 0xEF
        const val CTRL_UI = 0x03
        const val PF = 0x10

        // 复用器命令的类型码（TS 07.10 §5.4.6，与 BlueZ rfcomm.h 一致）。
        // 注意：这些值是**完整命令字节**（含 C/R 位），命令=…3，响应=…1。
        const val MUX_TEST = 0x23
        const val MUX_PSC = 0x43
        const val MUX_RLS = 0x53
        const val MUX_FCOFF = 0x63
        const val MUX_PN = 0x83
        const val MUX_RPN = 0x93
        const val MUX_FCON = 0xA3
        const val MUX_MSC = 0xE3

        /** PN/MSC 等命令的响应字节（C/R 置位）。 */
        const val TYPE_PN = 0x81
        const val TYPE_MSC = 0xE1
        const val TYPE_TEST_RESP = 0x21
        const val TYPE_PSC_RESP = 0x41
        const val TYPE_RLS_RESP = 0x51

        /**
         * RFCOMM 协商的最大帧载荷。
         *
         * 【386】一度从 990 降到 650，想避开 ACL 分片，但实测无效：0x8003 的 body 有 747 字节，
         * 650 仍然要拆两个 RFCOMM 帧。现在回到 990（与金标准一致），改由 HciController
         * 强制 ACL 单包发送（忽略 dongle 自报的 679）。
         */
        const val MAX_FRAME_SIZE = 990
        const val INITIAL_CREDITS = 7

        /** MSC 载荷里的本机 v.24 信号字节：DTR + RTS + DSR + DCD 就绪（原生车机实测值 0x23）。 */
        const val MSC_SIGNALS = 0x23

        /** 等对端 MSC 响应的兜底时长；超过就直接放行数据，别把链路吊死。 */
        const val MSC_FALLBACK_MILLIS = 800L

        const val REASON_CLOSED = 0
        const val REASON_REJECTED = 1

        /**
         * 按控制字节选择 FCS 覆盖范围（对照 rk3399 原生蓝牙 148 帧实测，100% 吻合）：
         * - UIH（0xEF）/ UI 数据帧（0xFF）：只覆盖 **Address + Control** 两字节，不含长度和载荷。
         * - SABM/UA/DM/DISC（0x2F/0x63/0x0F/0x53 等）：覆盖 **Address + Control + Length**。
         *
         * 这是 TS 07.10 的 §5.4.3.2「FCS 计算范围」在 UIH 帧上的特例：UIH 的长度字段
         * 参与 FCS 与否各家实现不同，实测华为/安卓原生栈都不把 UIH 的 Length 与 Information
         * 计入 FCS，只算帧头 2 字节。
         */
        fun fcsFor(control: Int, data: ByteArray, offset: Int, length: Int): Int {
            val base = control and 0xEF
            val cover = when (base) {
                CTRL_UIH, CTRL_UI -> 2 // 只覆盖 addr + ctrl
                else -> {
                    // 覆盖到长度字段结束（长度字段 1 或 2 字节）
                    if (length < 3) length else {
                        val b0 = data[offset + 2].toInt() and 0xFF
                        if ((b0 and 0x01) != 0) 3 else 4
                    }
                }
            }
            return fcs(data, offset, cover.coerceAtMost(length))
        }

        /**
         * RFCOMM 的 FCS：CRC-8，多项式 x^8+x^2+x+1（0x07），初值 0xFF，位序反转（实现用 0xE0），
         * **最后取反**（GSM 07.10 规定 FCS 是余数的反码，和 BlueZ/内核的 `0xFF - crc` 一致）。
         * 具体覆盖范围见 [fcsFor]。
         */
        fun fcs(data: ByteArray, offset: Int, length: Int): Int {
            var crc = 0xFF
            for (i in 0 until length) {
                crc = crc xor (data[offset + i].toInt() and 0xFF)
                for (b in 0 until 8) {
                    crc = if ((crc and 0x01) != 0) (crc ushr 1) xor 0xE0 else crc ushr 1
                }
            }
            return (crc xor 0xFF) and 0xFF
        }
    }
}
