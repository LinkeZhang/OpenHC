package io.github.gcbond.openhc.platform.bluetooth.usb

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** HCI 命令/ACL/事件拼装与解析。 */
class HciCodecTest {

    @Test
    fun `命令包带指示符和长度`() {
        val p = Hci.command(Hci.CMD_RESET, ByteArray(0))
        assertContentEquals(byteArrayOf(0x01, 0x03, 0x0C, 0x00), p)
    }

    @Test
    fun `命令 opcode 低字节在前`() {
        val p = Hci.command(Hci.CMD_READ_BD_ADDR, ByteArray(0))
        assertEquals(0x09, p[1].toInt() and 0xFF)
        assertEquals(0x10, p[2].toInt() and 0xFF)
    }

    @Test
    fun `ACL 头 handle 与长度`() {
        val payload = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val p = Hci.acl(0x0042, pb = 0b10, bc = 0b00, payload)
        assertEquals(0x02, p[0].toInt())
        // handle 0x042 | pb 0b10<<12 = 0x2042，小端：42 20
        assertEquals(0x42, p[1].toInt() and 0xFF)
        assertEquals(0x20, p[2].toInt() and 0xFF)
        assertEquals(4, p[3].toInt())
        assertEquals(0, p[4].toInt())
        assertContentEquals(payload, p.copyOfRange(5, 9))
    }

    @Test
    fun `ACL 解析回原样`() {
        val payload = byteArrayOf(9, 8, 7)
        val p = Hci.acl(0x0011, pb = 0b10, bc = 0, payload)
        val acl = Hci.parseAcl(p)
        assertEquals(0x0011, acl.handle)
        assertEquals(0b10, acl.pb)
        assertContentEquals(payload, acl.payload)
    }

    @Test
    fun `事件解析`() {
        val p = byteArrayOf(0x04, 0x0E, 0x03, 0x01, 0x03, 0x0C)
        val e = Hci.parseEvent(p)
        assertEquals(Hci.EVT_COMMAND_COMPLETE, e.code)
        assertEquals(3, e.params.size)
    }

    @Test
    fun `命令完成解析`() {
        // numHciCommandPackets=1, opcode=0x0C03, status=0x00
        val params = byteArrayOf(0x01, 0x03, 0x0C, 0x00)
        val cc = Hci.parseCommandComplete(params)!!
        assertEquals(Hci.CMD_RESET, cc.opcode)
        assertEquals(0, cc.status)
    }

    @Test
    fun `地址文本与字节互转`() {
        val text = "4C:D5:77:0A:76:06"
        val bytes = Hci.addressBytes(text)!!
        assertEquals(6, bytes.size)
        assertEquals(0x06.toByte(), bytes[0]) // 小端：最低字节在前
        assertEquals(0x4C.toByte(), bytes[5])
        assertEquals(text, Hci.addressText(bytes))
    }

    @Test
    fun `地址格式不对返回 null`() {
        assertNull(Hci.addressBytes("AA:BB:CC"))
        assertNull(Hci.addressBytes("ZZ:BB:CC:DD:EE:FF"))
    }

    @Test
    fun `命令状态解析`() {
        val params = byteArrayOf(0x00, 0x01, 0x05, 0x04)
        val cs = Hci.parseCommandStatus(params)!!
        assertEquals(0, cs.status)
        assertEquals(Hci.CMD_CREATE_CONNECTION, cs.opcode)
    }
}
