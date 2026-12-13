package io.github.gcbond.openhc.platform.bluetooth.usb

import io.github.gcbond.openhc.core.common.MalformedMessageException
import java.util.UUID

/**
 * 蓝牙 SDP 的 Data Element 编解码。
 *
 * 每个元素是 `typeDescriptor(1) | sizeIndicator 或 length | 数据`。
 * typeDescriptor 高 5 位是类型、低 3 位是长度指示；长度指示 0～4 表示后面数据长度是 1/2/4/8/16 字节的整数，
 * 5 表示再跟一个 8 位长度、6 表示 16 位长度、7 表示 32 位长度。
 *
 * 只实现 SDP 用得到的类型：nil、无符号整数、有符号整数、UUID、文本串、布尔、序列（SEQUENCE）。
 */
class DataElement(
    val type: Int,
    val value: Any?,
    /** 序列类型时是子元素列表。 */
    val children: List<DataElement> = emptyList(),
) {

    fun asUuidList(): List<UUID> {
        val out = mutableListOf<UUID>()
        collectUuids(this, out)
        return out
    }

    fun asUint16List(): List<Int> {
        val out = mutableListOf<Int>()
        collectUint16(this, out)
        return out
    }

    private fun collectUuids(e: DataElement, out: MutableList<UUID>) {
        when (e.type) {
            TYPE_UUID -> (e.value as? UUID)?.let { out += it }
            TYPE_SEQUENCE -> e.children.forEach { collectUuids(it, out) }
        }
    }

    private fun collectUint16(e: DataElement, out: MutableList<Int>) {
        when (e.type) {
            TYPE_UINT -> (e.value as? Long)?.let { out += it.toInt() }
            TYPE_SEQUENCE -> e.children.forEach { collectUint16(it, out) }
        }
    }

    /** 顺序读 DataElement。 */
    class Reader(private val data: ByteArray, private var pos: Int = 0) {

        fun readElement(): DataElement {
            if (pos >= data.size) throw MalformedMessageException("DataElement 越界")
            val header = data[pos].toInt() and 0xFF
            pos++
            val type = header ushr 3
            val sizeIndex = header and 0x07
            val length = when (sizeIndex) {
                0 -> 1
                1 -> 2
                2 -> 4
                3 -> 8
                4 -> 16
                5 -> { val v = data[pos].toInt() and 0xFF; pos++; v }
                6 -> { val v = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF); pos += 2; v }
                7 -> {
                    val v = ((data[pos].toInt() and 0xFF) shl 24) or ((data[pos + 1].toInt() and 0xFF) shl 16) or
                        ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
                    pos += 4; v
                }
                else -> throw MalformedMessageException("未知长度指示 $sizeIndex")
            }
            if (pos + length > data.size) throw MalformedMessageException("DataElement 长度 $length 越界")
            val body = data.copyOfRange(pos, pos + length)
            pos += length
            return decode(type, body)
        }

        fun u32(): Long {
            if (pos + 4 > data.size) throw MalformedMessageException("u32 越界")
            val v = ((data[pos].toLong() and 0xFF) shl 24) or ((data[pos + 1].toLong() and 0xFF) shl 16) or
                ((data[pos + 2].toLong() and 0xFF) shl 8) or (data[pos + 3].toLong() and 0xFF)
            pos += 4
            return v
        }

        fun skip(n: Int) {
            if (pos + n > data.size) throw MalformedMessageException("skip 越界")
            pos += n
        }

        private fun decode(type: Int, body: ByteArray): DataElement = when (type) {
            TYPE_UINT -> DataElement(TYPE_UINT, uintValue(body))
            TYPE_INT -> DataElement(TYPE_INT, uintValue(body))
            TYPE_UUID -> DataElement(TYPE_UUID, uuidValue(body))
            TYPE_TEXT -> DataElement(TYPE_TEXT, String(body, Charsets.UTF_8))
            TYPE_BOOL -> DataElement(TYPE_BOOL, body.firstOrNull()?.toInt() != 0)
            TYPE_SEQUENCE, TYPE_ALTERNATIVE -> {
                val children = mutableListOf<DataElement>()
                val sub = Reader(body)
                while (sub.pos < body.size) children += sub.readElement()
                DataElement(type, null, children)
            }
            else -> DataElement(type, body)
        }

        private fun uintValue(body: ByteArray): Long {
            var v = 0L
            for (b in body) v = (v shl 8) or (b.toLong() and 0xFF)
            return v
        }

        private fun uuidValue(body: ByteArray): UUID? = when (body.size) {
            2 -> {
                val v = ((body[0].toLong() and 0xFF) shl 8) or (body[1].toLong() and 0xFF)
                UUID.fromString("0000%04x-0000-1000-8000-00805F9B34FB".format(v))
            }
            4 -> {
                val v = ((body[0].toLong() and 0xFF) shl 24) or ((body[1].toLong() and 0xFF) shl 16) or
                    ((body[2].toLong() and 0xFF) shl 8) or (body[3].toLong() and 0xFF)
                UUID.fromString("0000%04x-0000-1000-8000-00805F9B34FB".format(v))
            }
            16 -> {
                var msb = 0L
                var lsb = 0L
                for (i in 0 until 8) msb = (msb shl 8) or (body[i].toLong() and 0xFF)
                for (i in 8 until 16) lsb = (lsb shl 8) or (body[i].toLong() and 0xFF)
                UUID(msb, lsb)
            }
            else -> null
        }
    }

    /**
     * 顺序写 DataElement。用栈式构建：`startSequence` 压一层，`endSequence` 把这一层的内容包成 SEQUENCE，
     * 长度在包装时一次算准，不需要回填，嵌套多少层都不会错。
     */
    class Writer {
        /** 当前层已写好的字节。栈顶是最内层。 */
        private val stack = ArrayDeque<java.io.ByteArrayOutputStream>().apply { addLast(java.io.ByteArrayOutputStream()) }

        private val out: java.io.ByteArrayOutputStream get() = stack.last()

        val size: Int get() = out.size()

        fun u8(v: Int): Writer = apply {
            out.write(TYPE_UINT shl 3 or 0)
            out.write(v and 0xFF)
        }

        fun u16(v: Int): Writer = apply {
            out.write(TYPE_UINT shl 3 or 1)
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }

        fun u32(v: Long): Writer = apply {
            out.write(TYPE_UINT shl 3 or 2)
            out.write(((v ushr 24) and 0xFF).toInt())
            out.write(((v ushr 16) and 0xFF).toInt())
            out.write(((v ushr 8) and 0xFF).toInt())
            out.write((v and 0xFF).toInt())
        }

        fun uuid(u: UUID): Writer = apply {
            // 短 UUID 用 2 字节（基地址形式），DataElement 头 = 类型 3 左移 3 | 长度指示 1 = 0x19。
            //
            // 两个坑都踩过：
            // 1) UUID.toString() 返回**小写**，与大写字面量比较永远不相等 → 短 UUID 被写成 128 位；
            // 2) 长度指示写成 0 表示「1 字节」，但实际写了 2 字节 → 解码端只读 1 字节，后面全错位。
            // 原生车机的正确形态是 `19 01 00`（L2CAP PSM 0x0100）。
            val text = u.toString()
            if (text.startsWith("0000") && text.substring(8).equals("-0000-1000-8000-00805F9B34FB", ignoreCase = true)) {
                val short = text.substring(4, 8).toInt(16)
                out.write(TYPE_UUID shl 3 or 1)
                out.write((short ushr 8) and 0xFF)
                out.write(short and 0xFF)
            } else {
                out.write(TYPE_UUID shl 3 or 4)
                val msb = u.mostSignificantBits
                val lsb = u.leastSignificantBits
                for (i in 7 downTo 0) out.write(((msb ushr (i * 8)) and 0xFF).toInt())
                for (i in 7 downTo 0) out.write(((lsb ushr (i * 8)) and 0xFF).toInt())
            }
        }

        fun text(s: String): Writer = apply {
            val bytes = s.toByteArray(Charsets.UTF_8)
            writeHeader(TYPE_TEXT, bytes.size)
            out.write(bytes)
        }

        fun bool(v: Boolean): Writer = apply {
            out.write(TYPE_BOOL shl 3 or 0)
            out.write(if (v) 1 else 0)
        }

        /** 开一层新序列。 */
        fun startSequence(): Writer = apply { stack.addLast(java.io.ByteArrayOutputStream()) }

        /** 收一层：把这一层的内容包成 SEQUENCE 写进上一层。 */
        fun endSequence(): Writer = apply {
            require(stack.size > 1) { "endSequence 没有对应的 startSequence" }
            val body = stack.removeLast().toByteArray()
            writeHeader(TYPE_SEQUENCE, body.size)
            out.write(body)
        }

        /** 直接拼入已编码的字节。 */
        fun raw(bytes: ByteArray): Writer = apply { out.write(bytes) }

        fun toByteArray(): ByteArray {
            require(stack.size == 1) { "还有 ${stack.size - 1} 层序列没 endSequence" }
            return out.toByteArray()
        }

        private fun writeHeader(type: Int, len: Int) {
            when {
                len <= 0xFF -> {
                    out.write(type shl 3 or 5)
                    out.write(len)
                }
                len <= 0xFFFF -> {
                    out.write(type shl 3 or 6)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
                else -> {
                    out.write(type shl 3 or 7)
                    out.write((len ushr 24) and 0xFF)
                    out.write((len ushr 16) and 0xFF)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
            }
        }
    }

    companion object {
        const val TYPE_NIL = 0
        const val TYPE_UINT = 1
        const val TYPE_INT = 2
        const val TYPE_UUID = 3
        const val TYPE_TEXT = 4
        const val TYPE_BOOL = 5
        const val TYPE_SEQUENCE = 6
        const val TYPE_ALTERNATIVE = 7
    }
}
