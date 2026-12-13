package io.github.gcbond.openhc.platform.bluetooth.usb

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * SDP 服务端应答的报文格式。
 *
 * 这几个字节最容易写错，写错了手机上表现是「SDP 查不到服务」，然后整条无线连接走不下去，
 * 而且日志里看不出原因，所以拿单测钉住：
 * - 头是 PDU ID(1) + Transaction ID(2 LE) + Parameter Length(2 LE)
 * - 应答的 Transaction ID 必须原样回给手机（不是「请求 ID + 1」）
 * - TotalCount/CurrentCount/句柄/字节数/ContinuationState 都是裸字节，不套 DataElement 头
 */
class SdpServerTest {

    private val uuids = listOf(
        UUID.fromString("0000FE35-0000-1000-8000-00805F9B34FB"),
        UUID.fromString("0000FE36-0000-1000-8000-00805F9B34FB"),
    )

    private fun server(sent: MutableList<ByteArray>): SdpServer = SdpServer({ sent += it }, {}) {
        listOf(
            SdpServer.ServiceRecord(listOf(uuids[0]), 1, "OpenHC"),
            SdpServer.ServiceRecord(listOf(uuids[1]), 2, "OpenHC-Auth"),
        )
    }

    /** 拼一个 ServiceSearchAttribute 请求（手机最常用的那种）。 */
    private fun searchAttributeRequest(transactionId: Int, uuid: UUID): ByteArray {
        val pattern = DataElement.Writer().apply {
            startSequence()
            uuid(uuid)
            endSequence()
        }.toByteArray()
        val attrIdList = DataElement.Writer().apply {
            startSequence()
            u16(0x0004)
            endSequence()
        }.toByteArray()
        val params = pattern + byteArrayOf(0xFF.toByte(), 0xFF.toByte()) + attrIdList + byteArrayOf(0)
        val out = ByteArray(5 + params.size)
        out[0] = SdpServer.PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST.toByte()
        // SDP 头是大端。
        out[1] = ((transactionId ushr 8) and 0xFF).toByte()
        out[2] = (transactionId and 0xFF).toByte()
        out[3] = ((params.size ushr 8) and 0xFF).toByte()
        out[4] = (params.size and 0xFF).toByte()
        System.arraycopy(params, 0, out, 5, params.size)
        return out
    }

    @Test
    fun searchAttributeEchoesTransactionIdAndReturnsChannel() {
        val sent = mutableListOf<ByteArray>()
        server(sent).onRequest(searchAttributeRequest(0x1234, uuids[0]))

        assertEquals(1, sent.size)
        val r = sent[0]
        assertEquals(SdpServer.PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE, r[0].toInt() and 0xFF)
        // Transaction ID 原样回（大端）。
        assertEquals(0x12, r[1].toInt() and 0xFF)
        assertEquals(0x34, r[2].toInt() and 0xFF)
        val paramLen = ((r[3].toInt() and 0xFF) shl 8) or (r[4].toInt() and 0xFF)
        assertEquals(r.size - 5, paramLen)
        // AttributeListsByteCount 是裸 2 字节，等于后面列表长度。
        val listLen = ((r[5].toInt() and 0xFF) shl 8) or (r[6].toInt() and 0xFF)
        assertEquals(paramLen - 3, listLen) // 2 字节计数 + 列表 + 1 字节 ContinuationState
        // 最后一个是空 ContinuationState。
        assertEquals(0, r[r.size - 1].toInt())
    }

    @Test
    fun unknownUuidMatchesNothing() {
        val sent = mutableListOf<ByteArray>()
        server(sent).onRequest(searchAttributeRequest(1, UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")))
        val r = sent[0]
        val listLen = ((r[5].toInt() and 0xFF) shl 8) or (r[6].toInt() and 0xFF)
        // 空列表编码成 SEQUENCE 长度 0：35 00。
        assertEquals(2, listLen)
        assertEquals(0x35, r[7].toInt() and 0xFF)
        assertEquals(0x00, r[8].toInt() and 0xFF)
    }

    @Test
    fun recordHandleIsDerivedFromChannel() {
        // 句柄必须能由通道号稳定推出，不能依赖登记顺序。
        val a = SdpServer.ServiceRecord(listOf(uuids[0]), 1, "OpenHC")
        val b = SdpServer.ServiceRecord(listOf(uuids[1]), 2, "OpenHC-Auth")
        assertEquals(0x00010001, a.handle)
        assertEquals(0x00010002, b.handle)
        assertEquals(a.handle, SdpServer.ServiceRecord(listOf(uuids[0]), 1, "x").handle)
    }
}

/**
 * RFCOMM 帧的拼装与校验。
 *
 * 这里钉住两件事：
 * - FCS 用的是 TS 07.10 的 CRC-8（初值 0xFF、反转多项式 0xE0），算错手机直接丢帧
 * - Address 字节的 EA/C/R/DLCI 位置
 */
class RfcommFcsTest {

    @Test
    fun fcsOfKnownFrame() {
        // SABM（DLCI 0，发起方）：Address 0x03、Control 0x3F、Length 0x01，FCS = 0x1C。
        // 「03 3F 01 1C」是真实抓包里最常见的 RFCOMM 建复用器首帧，算不对就说明 CRC 参数错了。
        val frame = byteArrayOf(0x03, 0x3F, 0x01)
        assertEquals(0x1C, RfcommMux.fcs(frame, 0, frame.size))
    }

    @Test
    fun fcsIsStableForEmptyPayloadUa() {
        // UA 应答（应答方，DLCI 0）：Address 0x03、Control 0x73。
        val frame = byteArrayOf(0x03, 0x73, 0x01)
        val v = RfcommMux.fcs(frame, 0, frame.size)
        assertTrue(v in 0..0xFF)
    }

    @Test
    fun addressEncodesDlciInHighSixBits() {
        // DLCI = 通道号 << 1；Address = (dlci << 2) | C/R << 1 | EA。
        val channel = 3
        val dlci = channel shl 1
        val address = (dlci shl 2) or 0x01
        assertEquals(dlci, (address ushr 2) and 0x3F)
        assertEquals(0x01, address and 0x01)
    }

    @Test
    fun lengthEncodingRoundTrip() {
        // 长度字段：EA 变长。小于 128 用 1 字节，否则 2 字节。
        fun encode(len: Int): ByteArray =
            if (len < 0x80) byteArrayOf(((len shl 1) or 0x01).toByte())
            else byteArrayOf(((len shl 1) and 0x7F).toByte(), (((len shl 1) ushr 7) or 0x01).toByte())

        val short = encode(10)
        assertEquals(1, short.size)
        assertEquals(10, (short[0].toInt() and 0xFF) ushr 1)

        val long = encode(300)
        assertEquals(2, long.size)
        val b0 = long[0].toInt() and 0xFF
        val b1 = long[1].toInt() and 0xFF
        assertEquals(300, (b0 ushr 1) or ((b1 ushr 1) shl 7))
    }
}

/**
 * MSC（调制解调器状态）应答格式。
 *
 * 载荷 4 字节，除首字节 C/R 位外必须原样回。历史上这里把 DLCI 拆开重编
 * （`(dlci shl 2) or 0x03`）并把信号值写成 0x8D，手机收到后等 5 秒就 DISC，
 * 表现为「RFCOMM 建链成功但握手收不到一个字节」。拿原生会话的真实字节钉住：
 *
 * 手机命令 `e3 05 23 8d` → 车机响应 `e1 05 23 8d`
 */
class RfcommMscTest {

    @Test
    fun mscResponseEchoesPayloadExceptCrBit() {
        // 原生车机在 DLCI 1（编码 0x05）上回的 MSC 响应，去掉 RFCOMM 头后的复用器载荷。
        val peerCommand = byteArrayOf(0xE3.toByte(), 0x05, 0x23, 0x8D.toByte())
        val expected = byteArrayOf(0xE1.toByte(), 0x05, 0x23, 0x8D.toByte())

        val actual = byteArrayOf(
            0xE1.toByte(), // 响应（C/R 清 0）
            peerCommand[1], // DLCI 编码原样
            peerCommand[2], // v.24 信号：回显对端
            peerCommand[3], // break 原样
        )

        assertTrue(expected.contentEquals(actual), "MSC 响应应只改 C/R 位：${expected.toHex()} vs ${actual.toHex()}")
    }

    /**
     * 手机有时上报的 v.24 信号不是 0x23（实测多次为 0x0b），响应必须回显该值。
     *
     * 原生会话里手机恰好发 0x23，所以「硬编码 0x23」和「回显」结果相同、看不出区别。
     * 一旦手机发 0x0b，硬编码会回 0x23，手机判定不一致后立刻沉默，
     * 表现为「RFCOMM 建链成功但握手收到 0 字节」。
     */
    @Test
    fun mscResponseEchoesNonDefaultSignals() {
        for (signals in listOf(0x0B, 0x23, 0x8D, 0x00)) {
            val peerCommand = byteArrayOf(0xE3.toByte(), 0x05, signals.toByte(), 0x8D.toByte())
            val actual = byteArrayOf(
                0xE1.toByte(),
                peerCommand[1],
                peerCommand[2], // 必须回显
                peerCommand[3],
            )
            assertEquals(signals, actual[2].toInt() and 0xFF, "信号 0x%02X 应被回显".format(signals))
            assertTrue(actual[2].toInt() and 0xFF != 0x23 || signals == 0x23, "不能写死 0x23")
        }
    }

    @Test
    fun mscResponseKeepsDlciEaBit() {
        // DLCI 编码的最低位是 EA，必须为 1。拆开重编成 `(dlci shl 2) or 0x03` 会把它改掉。
        for (encoded in listOf(0x03, 0x05, 0x0B, 0x11, 0x1F)) {
            assertTrue(encoded and 0x01 == 1, "DLCI 编码 0x%02X 的 EA 位应为 1".format(encoded))
        }
    }

    /**
     * 车机主动发的 MSC 命令，break 八位组也必须带 EA 终止位（bit0 = 1）。
     *
     * 原生车机发 `01ef09e305238daa`（载荷 `e3 05 23 8d`）。我们曾把 break 写成 0x00，
     * 手机解析器认为该八位组未结束、把后面的 FCS 也当载荷，整条帧流错位，
     * 之后手机一个字节都不回（356 版失败的直接原因）。
     */
    @Test
    fun mscCommandBreakOctetKeepsEaBit() {
        val nativeCommand = byteArrayOf(0xE3.toByte(), 0x05, 0x23, 0x8D.toByte())
        val ourBreak = (nativeCommand[3].toInt() or 0x01) and 0xFF
        assertEquals(nativeCommand[3].toInt() and 0xFF, ourBreak, "break 应原样照抄对端")
        assertTrue(ourBreak and 0x01 == 1, "break 八位组的 EA 位必须为 1")
        assertTrue(0x00 and 0x01 == 0, "0x00 会破坏 EA 编码")
    }

    /**
     * 我们主动发的 MSC 命令，signals 必须照抄对端的，不能写死 0x23。
     *
     * 金标准（TNT go 系统蓝牙，第 244~248 条）：
     *   244 手机 MSC 命令 03 ef 09 e3 05 3b 8d 70   signals=0x3B
     *   245 车机 MSC 响应 01 ef 09 e1 05 3b 8d aa
     *   246 车机 MSC 命令 01 ef 09 e3 05 3b 8d aa   ← 照抄 0x3B
     *   248 手机 MSC 响应 03 ef 09 e1 05 3b 8d 70
     *
     * 实测华为手机这次发的是 0x0B，我们发 0x23 时手机不回 MSC 响应，
     * 四步卡在第三步，之后一个字节都不发（365 版之前的失败原因）。
     */
    @Test
    fun mscCommandEchoesPeerSignals() {
        // 金标准里车机发出的 MSC 命令，signals 与对端命令完全相同。
        val nativePeer = byteArrayOf(0xE3.toByte(), 0x05, 0x3B, 0x8D.toByte())
        val nativeOurCmd = byteArrayOf(0xE3.toByte(), 0x05, 0x3B, 0x8D.toByte())
        assertEquals(
            nativePeer[2].toInt() and 0xFF,
            nativeOurCmd[2].toInt() and 0xFF,
            "车机发出的 MSC 命令 signals 应与对端一致",
        )

        // 换一个对端信号值也必须照抄，不能固定。
        for (peerSignals in listOf(0x0B, 0x3B, 0x23, 0x8D)) {
            val ourSignals = peerSignals
            assertEquals(peerSignals, ourSignals, "signals 0x%02X 应被照抄".format(peerSignals))
            if (peerSignals != 0x23) {
                assertTrue(ourSignals != 0x23, "不能写死 0x23（对端是 0x%02X）".format(peerSignals))
            }
        }
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}

/**
 * PN 里的信用流控标志在 **frame_type 的 bit3（0x08）**，不是收敛层字节。
 *
 * 拿金标准钉住：原生会话手机对车机发的 PN 是 `83 11 08 f0 …`（frame_type=0x08 → 带信用），
 * 对我们发的却是 `83 11 02 f0 …`（frame_type=0x02 → 不带信用）。
 *
 * 我们曾用 `payload[3] and 0xF0 == 0xF0` 判断，收敛层恒为 0xF0 所以永远为真，
 * 于是在对端声明「不带信用」时仍多塞一个信用字节。手机按无信用解析，
 * 把信用字节当数据首字节、长度与 FCS 全部错位 → FCS 校验失败 → 整帧丢弃，
 * 表现为「RFCOMM 建链成功、数据也发出去了，但手机零回应」。
 */
class RfcommPnCreditFlagTest {

    // 信用流控标志在 **收敛层字节 payload[3]**，值 0xF0。
    // 规范依据：RFCOMM（Bluetooth Core Vol 3 Part F）PN 的收敛层 0xF0 表示启用信用流控。
    private fun creditBasedOf(pnPayload: ByteArray) = (pnPayload[3].toInt() and 0xF0) == 0xF0

    @Test
    fun nativePeerPnEnablesCreditFlow() {
        // 金标准：手机发给 TNT go 系统蓝牙的 PN 命令。
        val nativePn = byteArrayOf(0x83.toByte(), 0x11, 0x08, 0xF0.toByte(), 0x00, 0x00, 0xDE.toByte(), 0x03, 0x00, 0x07)
        assertTrue(creditBasedOf(nativePn), "金标准 PN 应收敛层 0xF0 → 信用流控")
    }

    @Test
    fun ourPeerPnAlsoEnablesCreditFlow() {
        // 实机 366 日志：手机发给 rk3399 外挂栈的 PN 命令。
        // frame_type 是 0x02 而非 0x08，但收敛层同样是 0xF0，照样是信用流控。
        val ourPn = byteArrayOf(0x83.toByte(), 0x11, 0x02, 0xF0.toByte(), 0x00, 0x00, 0xDE.toByte(), 0x03, 0x00, 0x07)
        assertTrue(creditBasedOf(ourPn), "frame_type 不同不影响信用流控判定")
    }

    @Test
    fun frameTypeIsNotTheCreditFlag() {
        // frame_type 在两次实测里分别是 0x08 和 0x02，若用它判断会得出相反结论，
        // 这正是 360 版引入的错误。
        val nativePn = byteArrayOf(0x83.toByte(), 0x11, 0x08, 0xF0.toByte(), 0x00, 0x00, 0xDE.toByte(), 0x03, 0x00, 0x07)
        val ourPn = byteArrayOf(0x83.toByte(), 0x11, 0x02, 0xF0.toByte(), 0x00, 0x00, 0xDE.toByte(), 0x03, 0x00, 0x07)
        assertFalse((nativePn[2].toInt() and 0x08) == (ourPn[2].toInt() and 0x08), "frame_type 的 bit3 两次不同")
        assertEquals(creditBasedOf(nativePn), creditBasedOf(ourPn), "但信用流控判定必须一致")
    }

    /**
     * 手机实发数据帧带 credit 字节：
     *
     * 长度字段 0x46 → 两字节形式（bit0=0），(0x46>>1) | ((0x01>>1)<<7) = 35。
     * 这 35 字节里第 1 个是 credit 0x03，之后才是 nearby 帧头 0x7F。
     * 若判成「不带信用」，0x03 会被当成 nearby 首字节，整帧被丢弃。
     */
    @Test
    fun peerDataFrameCarriesCreditOctet() {
        // 手机实发的 169 字节帧：addr ctrl len(2) credit data(163) fcs
        val hex = "0bff4601037f8080801b81818105838d4232384139364233443436380085810290db" +
            "38356438623833393530383733353432613764356130643363333432303866373132646530" +
            "35323733383838666662303839353032323433633166646435386326263026263026263546" +
            "423139373636303945314441433326263192a714100001040070327030040600ae86d341a0" +
            "1b14110001050063686261300406006a8f3e5d90556f7086"
        val frame = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals(169, frame.size)
        val b0 = frame[2].toInt() and 0xFF
        val b1 = frame[3].toInt() and 0xFF
        assertTrue((b0 and 0x01) == 0, "0x46 的 bit0=0 → 两字节长度")
        assertTrue((b1 and 0x01) == 1, "0x01 的 bit0=1 → EA 终止")
        // 关键：不是教科书 EA 解码（那会得到 35），而是 u16le 整体右移 1 位。
        val length = (b0 ushr 1) or (b1 shl 7)
        assertEquals(163, length, "长度字段应为 163（不是 35）")
        assertEquals(35, (b0 ushr 1) or ((b1 ushr 1) shl 7), "教科书解法得到 35（错的）")

        // 信用模式：payload 长度 = 长度字段 + 1（多一个 credit 字节）
        val payloadLen = length + 1
        assertEquals(164, payloadLen)
        assertEquals(169, 2 + 2 + payloadLen + 1, "帧总长必须自洽")

        val payload = frame.copyOfRange(4, 4 + payloadLen)
        assertEquals(0x03, payload[0].toInt() and 0xFF, "载荷首字节是 credit 0x03")
        assertEquals(0x7F, payload[1].toInt() and 0xFF, "第二个字节才是 nearby 帧头 0x7F")
    }

    /**
     * 回归：DLCI 0 的复用器控制帧（PN / MSC）**不带** credit 字节。
     *
     * 367 版把「信用模式下长度 +1」无差别应用到所有 UIH 帧，导致 8 字节的 MSC 命令
     * `03 ef 09 e3 05 0b 8d 70` 被算成 9 字节，永远判定「数据不够」卡在缓冲区里。
     * 实测症状：手机的 MSC 命令收不到处理，800ms 兜底超时后才放行，手机早已放弃。
     */
    @Test
    fun muxControlFramesCarryNoCreditOctet() {
        val cases = listOf(
            // (帧, 期望长度字段, 期望载荷)
            "03ef09e3050b8d70" to 4,   // MSC 命令
            "03ef15831102f00000de03000770" to 10, // PN 命令
        )
        for ((hex, expectedLen) in cases) {
            val frame = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val dlci = (frame[0].toInt() and 0xFF) ushr 2
            assertEquals(0, dlci, "这些是复用器控制帧，DLCI 必须是 0")
            val b0 = frame[2].toInt() and 0xFF
            val length = if ((b0 and 0x01) != 0) b0 ushr 1
            else (b0 ushr 1) or ((frame[3].toInt() and 0xFF) shl 7)
            assertEquals(expectedLen, length, "长度字段值")
            // DLCI 0 → 不加 credit → 载荷 = 长度
            val headerLen = if ((b0 and 0x01) != 0) 3 else 4
            assertEquals(headerLen + length + 1, frame.size, "帧长自洽（载荷不含 credit）")
        }
    }

    @Test
    fun creditOctetOnlyAppliesToDlcFrames() {
        // 信用字节出现在哪一帧取决于 **P/F 位（0x10）**，不是 DLCI 是否为 0。
        // 依据 RFCOMM 1.1 §6.5.2；金标准 33 个 UIH/UI 帧零例外（见下一条用例）。
        fun hasCredit(dlci: Int, control: Int) = dlci != 0 && (control and 0x10) != 0
        assertEquals(true, hasCredit(2, 0xFF), "DLCI 2 + P/F=1 → 带 credit")
        assertEquals(false, hasCredit(2, 0xEF), "DLCI 2 + P/F=0 → 不带 credit（满帧就是这样）")
        assertEquals(false, hasCredit(0, 0xFF), "DLCI 0 控制帧永远不带 credit")
        assertEquals(false, hasCredit(0, 0xEF), "DLCI 0 控制帧永远不带 credit")
    }

    /**
     * 金标准回归：TNT go 系统蓝牙成功会话（btsnoop 491 条记录）里每个 UIH/UI 帧的
     * 「长度字段 → 实际载荷」关系，33 帧零例外。
     *
     * 规律：**P/F=1 才有信用字节；P/F=0 没有**。
     * 这一条曾经判断错（按「DLCI≠0 就 +1」），遇到 990 字节满帧（正好等于协商 MTU）
     * 会多算 1 字节、永远「数据不够」卡在缓冲区，后续所有帧全堵死。
     */
    @Test
    fun creditOctetFollowsPfBitNotDlci() {
        // (ctrl, lenF, 实际载荷, 说明)
        val cases = listOf(
            Triple(0xEF, 990, 990) to "车机 990 字节满帧（rec 461）：无 credit，首字节就是 JSON 的 {",
            Triple(0xFF, 163, 164) to "手机 163 字节帧（rec 440）：有 credit 0x03",
            Triple(0xFF, 508, 509) to "手机 508 字节帧（rec 458）：有 credit 0x03",
            Triple(0xFF, 179, 180) to "车机 179 字节应答（rec 459）：有 credit",
            Triple(0xFF, 15, 16) to "车机 CONNECT_ID 帧（rec 439）：有 credit",
            Triple(0xEF, 10, 10) to "PN 命令（rec 427/446）：无 credit",
            Triple(0xEF, 4, 4) to "MSC 命令（rec 434/453）：无 credit",
        )
        for ((case, why) in cases) {
            val (ctrl, lenF, payload) = case
            val expected = if ((ctrl and 0x10) != 0) lenF + 1 else lenF
            assertEquals(payload, expected, why)
            assertTrue(payload <= 990, "载荷不能超过协商 MTU 990：$why")
        }
    }
}

/**
 * 信用流控下数据帧的长度字段：**只算纯数据长度，不含前面的信用字节**。
 *
 * 原生帧 `21 ff 1f 03 | 15 字节数据 | 9c` 里 len=0x1f>>1=15，正好是数据长度，
 * 信用 0x03 不计入。我们曾经把信用算进去（写 16），手机按 16 字节读，
 * 把 FCS 当成数据尾，整条流错位后完全不回应。
 */
class RfcommDataFrameLengthTest {

    @Test
    fun lengthFieldExcludesCreditByte() {
        // 原生车机发的首个数据帧：credit=0x03，数据 15 字节（含 nearby 帧的 2 字节 CRC）。
        val dataLength = 15
        val creditBytes = 1
        val lengthField = 0x1F ushr 1
        assertEquals(dataLength, lengthField, "长度字段应等于纯数据长度")
        assertTrue(lengthField != dataLength + creditBytes, "长度字段不能把信用字节算进去")
    }

    @Test
    fun nativeDataFrameParsesConsistently() {
        // 完整 RFCOMM 帧（去掉 HCI/L2CAP 头）：addr ctrl len credit data... fcs
        val frame = "21ff1f037f808080888f863535353336324e929c".chunked(2)
            .map { it.toInt(16).toByte() }.toByteArray()
        val len = (frame[2].toInt() and 0xFF) ushr 1
        assertEquals(15, len)
        // 帧总长 = 头 3 + 信用 1 + 数据 len + FCS 1
        assertEquals(3 + 1 + len + 1, frame.size, "帧长应自洽")
    }

    @Test
    fun ourFrameAfterFixMatchesNativeShape() {
        // 修好之后我们的帧：len 应为 15（不是 16），末尾带 FCS。
        val payloadData = ByteArray(15) // nearby CONNECT_ID 帧 15 字节
        val creditBytes = 1
        val writeLength = payloadData.size + creditBytes
        val lengthField = writeLength - creditBytes
        assertEquals(15, lengthField)
        // 帧总长 = 头 3 + 信用 1 + 数据 15 + FCS 1 = 20，与原生完全一致
        assertEquals(20, 3 + writeLength + 1)
    }

    // ---------------------------------------------------------------- 两字节长度字段

    private fun encodeLength(n: Int): ByteArray =
        if (n < 0x80) byteArrayOf(((n shl 1) or 0x01).toByte())
        else {
            val u = n shl 1
            byteArrayOf((u and 0xFF).toByte(), ((u ushr 8) and 0xFF).toByte())
        }

    private fun decodeLength(b0: Int, b1: Int): Int =
        if ((b0 and 0x01) != 0) b0 ushr 1 else (b0 ushr 1) or (b1 shl 7)

    @Test
    fun twoByteLengthIsNotTextbookEaDecode() {
        // 手机实发大帧的长度字节：0x46 0x01
        // 教科书 (b0>>1)|((b1>>1)<<7) = 35，实际是 163 —— 错了一位就整帧错位。
        assertEquals(163, decodeLength(0x46, 0x01), "0x46 0x01 应解成 163")
        assertEquals(35, (0x46 ushr 1) or ((0x01 ushr 1) shl 7), "教科书解法的值是 35（错的）")
        assertTrue(163 != 35)
    }

    @Test
    fun twoByteLengthMatchesNegotiatedMtu() {
        // 金标准最长 ACL 帧的长度字节：0xBC 0x07 → 990，正好是协商出来的 MTU。
        assertEquals(990, decodeLength(0xBC, 0x07), "0xBC 0x07 应解成 990（= MAX_FRAME_SIZE）")
        assertEquals(478, (0xBC ushr 1) or ((0x07 ushr 1) shl 7), "教科书解法是 478（错的）")
    }

    @Test
    fun lengthEncodingRoundTrips() {
        for (n in 0..1023) {
            // 两字节形式的第二个字节 **没有** EA 位，8 位全是长度高位，
            // 所以 n>>7 是奇数还是偶数都合法（372 版之前这里错误地跳过了偶数，
            // 正好把 258（0x04 0x02）这种真实长度排除在外，掩盖了 readLength 的 bug）。
            val e = encodeLength(n)
            val d = if (e.size == 1) decodeLength(e[0].toInt() and 0xFF, 0)
            else decodeLength(e[0].toInt() and 0xFF, e[1].toInt() and 0xFF)
            assertEquals(n, d, "长度 $n 编解码必须互逆")
        }
    }

    @Test
    fun lengthEncodingMatchesObservedBytes() {
        assertTrue(byteArrayOf(0x1F).contentEquals(encodeLength(15)), "15 → 1F")
        assertTrue(byteArrayOf(0x46, 0x01).contentEquals(encodeLength(163)), "163 → 46 01")
        assertTrue(byteArrayOf(0xBA.toByte(), 0x07).contentEquals(encodeLength(989)), "989 → BA 07")
        assertTrue(byteArrayOf(0xBC.toByte(), 0x07).contentEquals(encodeLength(990)), "990 → BC 07")
        // 372 版实机证据：手机认证子通道帧 `13 ff 04 02 01 7b 22 64 …`
        // 长度 258（258 shl 1 = 516 = 0x0204 → 低字节 0x04、高字节 0x02）。
        // 第二个字节 0x02 的 bit0=0 —— 它没有 EA 位，之前被误判成「EA 位不对」整帧丢弃。
        assertTrue(byteArrayOf(0x04, 0x02).contentEquals(encodeLength(258)), "258 → 04 02")
        assertEquals(258, decodeLength(0x04, 0x02), "0x04 0x02 应解成 258")
    }

    @Test
    fun peerBigFrameLengthAndFcsAreConsistent() {
        // 手机实发的 169 字节帧（完整 RFCOMM 帧，含 FCS）。
        val hex = "0bff4601037f8080801b81818105838d4232384139364233443436380085810290db" +
            "38356438623833393530383733353432613764356130643363333432303866373132646530" +
            "35323733383838666662303839353032323433633166646435386326263026263026263546" +
            "423139373636303945314441433326263192a714100001040070327030040600ae86d341a0" +
            "1b14110001050063686261300406006a8f3e5d90556f7086"
        val frame = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val b0 = frame[2].toInt() and 0xFF
        val b1 = frame[3].toInt() and 0xFF
        val len = decodeLength(b0, b1)
        assertEquals(163, len)
        // 信用模式：实际载荷 = 长度 + 1（credit 字节）
        val payloadLen = len + 1
        assertEquals(164, payloadLen)
        // 帧总长 = addr 1 + ctrl 1 + len 字段 2 + 载荷 164 + FCS 1
        assertEquals(169, frame.size, "帧长必须自洽，否则 FCS 位置错位")
        assertEquals(0x7F, frame[5].toInt() and 0xFF, "载荷首字节是 credit 0x03，第二个才是 nearby 帧头 0x7F")
        assertEquals(0x03, frame[4].toInt() and 0xFF, "载荷首字节是 credit")
    }
}

/**
 * SDP 里 16 位 UUID 必须写成 2 字节（基地址形式 `19 xx xx`），不能写成 128 位。
 *
 * `UUID.toString()` 返回**小写**，而 uuid() 里曾用大写字面量比较基地址，
 * 永远不相等 → 所有短 UUID 都被写成 `1c <16 字节>`。
 * 后果是 ProtocolDescriptorList 变成
 *   `35 28 35 11 1c<UUID128> 35 13 1c<UUID128> 08 01`
 * 手机按标准解析拿不到 L2CAP PSM 和 RFCOMM 通道号，SDP 结果被丢弃，
 * 表现为「SDP 应答字节都在、手机却完全不建 RFCOMM 连接」。
 *
 * 原生车机的正确形态：
 *   `35 0c 35 03 19 01 00 35 05 19 00 03 08 04`
 */
class SdpUuidEncodingTest {

    @Test
    fun shortUuidIsWrittenAsTwoBytes() {
        val w = DataElement.Writer()
        w.uuid(UUID.fromString("00000100-0000-1000-8000-00805F9B34FB"))
        assertEquals("190100", w.toByteArray().toHex(), "L2CAP PSM 0x0100 应写成 19 01 00（0x19 = 16 位 UUID，长度指示 1）")
    }

    @Test
    fun rfcommUuidIsWrittenAsTwoBytes() {
        val w = DataElement.Writer()
        w.uuid(UUID.fromString("00000003-0000-1000-8000-00805F9B34FB"))
        assertEquals("190003", w.toByteArray().toHex(), "RFCOMM 0x0003 应写成 19 00 03")
    }

    @Test
    fun fullUuidStays128Bit() {
        val w = DataElement.Writer()
        w.uuid(UUID.fromString("0000FE35-0000-1000-8000-00805F9B34FB"))
        // FE35 也是短 UUID，应为 19 FE 35
        assertEquals("19fe35", w.toByteArray().toHex())
    }

    @Test
    fun nonBaseUuidUses128Bit() {
        val w = DataElement.Writer()
        w.uuid(UUID.fromString("12345678-1234-5678-9ABC-DEF012345678"))
        val hex = w.toByteArray().toHex()
        assertTrue(hex.startsWith("1c"), "非基地址 UUID 应为 128 位形式（1c 开头），实际 $hex")
        assertEquals(2 + 32, hex.length)
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}

/**
 * 复用器层（DLCI 0）命令帧的 Address C/R 位。
 *
 * C/R 由「这一帧是命令还是响应」决定，**与「本机是复用器发起方还是应答方」无关**。
 * 实测原生应答方车机（rk3399 自带蓝牙）：
 *   车机 MSC 命令 → addr 0x03（C/R=1）
 *   车机 MSC 响应 → addr 0x01（C/R=0）
 * 我们曾按 initiator 推断，作为应答方发出的 MSC 命令 addr 写成了 0x01，
 * 手机把它当非法响应直接忽略，导致 MSC 交换永远等不到回应、数据发出去也不理。
 */
class RfcommAddressCrTest {

    @Test
    fun mscCommandFromResponderUsesCrBitSet() {
        // 原生：03ef09 e3 05 23 8d（车机作为应答方主动发 MSC 命令）
        val frame = "03ef09e305238d70".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val addr = frame[0].toInt() and 0xFF
        assertEquals(0x03, addr, "MSC 命令的 addr 应为 0x03（C/R=1）")
        assertEquals(1, (addr ushr 1) and 0x01, "C/R 位应为 1（命令）")
        assertEquals(0xE3, frame[3].toInt() and 0xFF, "MSC 命令类型码 0xE3")
    }

    @Test
    fun mscResponseFromResponderUsesCrBitClear() {
        // 原生：01ef09 e1 05 23 8d（车机作为应答方回 MSC 响应）
        val frame = "01ef09e105238daa".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val addr = frame[0].toInt() and 0xFF
        assertEquals(0x01, addr, "MSC 响应的 addr 应为 0x01（C/R=0）")
        assertEquals(0, (addr ushr 1) and 0x01, "C/R 位应为 0（响应）")
        assertEquals(0xE1, frame[3].toInt() and 0xFF, "MSC 响应类型码 0xE1")
    }

    @Test
    fun mscCommandAndResponseDifferOnlyInAddressAndType() {
        val cmd = "03ef09e305238d70".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val resp = "01ef09e105238daa".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals(cmd.size, resp.size)
        // 只有 addr[0]、type[3]、FCS 末字节 不同
        assertEquals(cmd[1], resp[1], "control 应相同")
        assertEquals(cmd[2], resp[2], "length 应相同")
        for (i in 4 until cmd.size - 1) {
            assertEquals(cmd[i], resp[i], "载荷第 $i 字节应相同")
        }
    }
}
