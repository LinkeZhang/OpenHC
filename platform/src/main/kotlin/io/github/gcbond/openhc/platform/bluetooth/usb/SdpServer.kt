package io.github.gcbond.openhc.platform.bluetooth.usb

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.toHex
import java.util.UUID

/**
 * SDP 服务端：在 PSM 0x0001 上回应手机的 ServiceSearch / ServiceAttribute 请求，
 * 把本机登记的服务（FE35 控制服务、FE36 认证服务、SerialPort）报给手机。
 *
 * 为什么必须有它：HiCar 连车机前会先查 SDP 找 FE35 的服务记录，拿到 RFCOMM 通道号才建链。
 * 安卓原生栈会自动帮我们登记；这套用户态栈里就得自己写记录、自己应答。
 *
 * 只实现 SDP 里手机用到的三种 PDU：ServiceSearchRequest(0x02)、ServiceAttributeRequest(0x04)、
 * ServiceSearchAttributeRequest(0x06)；不实现浏览和取消。
 */
class SdpServer(
    private val send: (ByteArray) -> Unit,
    private val log: (String) -> Unit,
    /** 每次应答时现取服务记录：服务是增量登记的，不能在构造时拍快照。 */
    private val recordsProvider: (() -> List<ServiceRecord>)? = null,
) {

    /** 一个要登记的服务记录。 */
    class ServiceRecord(
        val serviceClassUuids: List<UUID>,
        val rfcommChannel: Int,
        val name: String,
        /** 附加属性（可选），attribute id → DataElement 原始字节。 */
        val extraAttributes: Map<Int, ByteArray> = emptyMap(),
    ) {
        /**
         * 这条记录的 ServiceRecordHandle。
         *
         * 由服务通道号推出（0x00010000 + 通道号），不靠登记顺序分配：服务是增量登记的，
         * 手机可能先查到一条、过一会儿再按 handle 取属性，中间又新登记了服务，用顺序号会错位。
         */
        val handle: Int get() = 0x00010000 + rfcommChannel

        val primaryUuid: UUID get() = serviceClassUuids.first()
    }

    private val ownRecords = mutableListOf<ServiceRecord>()

    /** 当前可用的服务记录。 */
    private fun records(): List<ServiceRecord> = recordsProvider?.invoke() ?: ownRecords

    /** 登记一批服务，分配 handle。在开始应答之前调用。 */
    fun register(services: List<ServiceRecord>) {
        ownRecords.clear()
        ownRecords += services
        log("SDP 登记 ${ownRecords.size} 条服务：${ownRecords.joinToString { "${it.name}(通道 ${it.rfcommChannel})" }}")
    }

    /** 处理一条 SDP 请求 PDU（L2CAP 载荷）。 */
    fun onRequest(pdu: ByteArray) {
        if (pdu.size < 5) return
        // SDP 头：PDU ID(1) | Transaction ID(2) | Parameter Length(2)。
        // SDP 的多字节字段全部是大端（网络序），和 L2CAP 的小端不同，别混。
        val pduId = pdu[0].toInt() and 0xFF
        val transactionId = ((pdu[1].toInt() and 0xFF) shl 8) or (pdu[2].toInt() and 0xFF)
        val paramLen = ((pdu[3].toInt() and 0xFF) shl 8) or (pdu[4].toInt() and 0xFF)
        if (pdu.size < 5 + paramLen) return
        val params = pdu.copyOfRange(5, 5 + paramLen)
        try {
            when (pduId) {
                PDU_SERVICE_SEARCH_REQUEST -> onServiceSearch(transactionId, params)
                PDU_SERVICE_ATTRIBUTE_REQUEST -> onServiceAttribute(transactionId, params)
                PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST -> onServiceSearchAttribute(transactionId, params)
                else -> {
                    log("SDP 未处理的 PDU 0x%02X".format(pduId))
                    sendError(pduId, transactionId, ERROR_INVALID_PDU, 0)
                }
            }
        } catch (e: MalformedMessageException) {
            log("SDP 请求解析失败：${e.message}")
        }
    }

    // ---------------------------------------------------------------- 请求处理

    private fun onServiceSearch(transactionId: Int, p: ByteArray) {
        val r = DataElement.Reader(p)
        // ServiceSearchPattern：一个 DATA 元素，里面是一串 UUID。
        val pattern = r.readElement()
        val patternUuids = uuidsOf(pattern)
        r.skip(2) // MaximumServiceRecordCount
        r.skip(1) // ContinuationState 长度（通常 0）

        val matched = records().filter { rec -> patternUuids.any { rec.serviceClassUuids.contains(it) } }
        val ids = matched.map { it.handle }

        // ServiceSearchResponse = TotalCount(2) | CurrentCount(2) | 句柄列表(每项 4 字节裸值) | ContinuationState
        val body = java.io.ByteArrayOutputStream()
        body.write(u16(ids.size))
        body.write(u16(ids.size))
        for (id in ids) body.write(u32(id))
        body.write(0) // ContinuationState：空
        sendResponse(PDU_SERVICE_SEARCH_RESPONSE, transactionId, body.toByteArray())
        log("SDP ServiceSearch：查 $patternUuids，命中 ${ids.size} 条")
    }

    private fun onServiceAttribute(transactionId: Int, p: ByteArray) {
        val r = DataElement.Reader(p)
        val handle = r.u32().toInt()
        r.skip(2) // MaximumAttributeByteCount
        val idList = r.readElement()
        r.skip(1) // ContinuationState 长度（通常 0）
        val wanted = attributeIdsOf(idList)

        val rec = records().firstOrNull { it.handle == handle }
        if (rec == null) {
            sendError(PDU_SERVICE_ATTRIBUTE_RESPONSE, transactionId, ERROR_INVALID_RECORD_HANDLE, 0)
            return
        }
        val attrBytes = buildAttributeList(rec, wanted)
        val body = java.io.ByteArrayOutputStream()
        body.write(u16(attrBytes.size)) // AttributeListByteCount：裸 2 字节
        body.write(attrBytes)
        body.write(0) // ContinuationState
        sendResponse(PDU_SERVICE_ATTRIBUTE_RESPONSE, transactionId, body.toByteArray())
    }

    private fun onServiceSearchAttribute(transactionId: Int, p: ByteArray) {
        val r = DataElement.Reader(p)
        val pattern = r.readElement()
        val patternUuids = uuidsOf(pattern)
        r.skip(2) // MaximumAttributeByteCount
        val idList = r.readElement()
        r.skip(1) // ContinuationState 长度

        val wanted = attributeIdsOf(idList)
        val matched = records().filter { rec -> patternUuids.any { rec.serviceClassUuids.contains(it) } }
        // AttributeLists：SEQUENCE of SEQUENCE(attributes)
        val lists = DataElement.Writer()
        lists.startSequence()
        for (rec in matched) {
            lists.raw(buildAttributeList(rec, wanted))
        }
        lists.endSequence()
        val listBytes = lists.toByteArray()
        val body = java.io.ByteArrayOutputStream()
        body.write(u16(listBytes.size)) // AttributeListsByteCount：裸 2 字节
        body.write(listBytes)
        body.write(0) // ContinuationState
        sendResponse(PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE, transactionId, body.toByteArray())
        log(
            "SDP ServiceSearchAttribute：查 $patternUuids，命中 ${matched.size} 条，" +
                "要的属性 ${wanted.joinToString { "0x%04X".format(it) }}，" +
                "应答 ${listBytes.size} 字节：${listBytes.toHex()}",
        )
    }

    // ---------------------------------------------------------------- 属性组装

    private fun buildAttributeList(rec: ServiceRecord, wanted: List<Int>): ByteArray {
        val w = DataElement.Writer()
        w.startSequence()
        for (id in wanted) {
            val value = attributeValue(rec, id) ?: continue
            w.u16(id)
            w.raw(value)
        }
        w.endSequence()
        return w.toByteArray()
    }

    /** 按属性 id 产出 DataElement 编码的值；没有返回 null。 */
    private fun attributeValue(rec: ServiceRecord, id: Int): ByteArray? {
        val w = DataElement.Writer()
        when (id) {
            0x0000 -> w.u32(rec.handle.toLong()) // ServiceRecordHandle
            0x0001 -> { // ServiceClassIDList
                w.startSequence()
                for (u in rec.serviceClassUuids) w.uuid(u)
                w.endSequence()
            }
            0x0004 -> { // ProtocolDescriptorList：L2CAP + RFCOMM(channel)
                w.startSequence()
                // L2CAP
                w.startSequence()
                w.uuid(UUID_L2CAP)
                w.endSequence()
                // RFCOMM
                w.startSequence()
                w.uuid(UUID_RFCOMM)
                w.u8(rec.rfcommChannel)
                w.endSequence()
                w.endSequence()
            }
            0x0005 -> { // BrowseGroupList
                w.startSequence()
                w.uuid(UUID_PUBLIC_BROWSE_GROUP)
                w.endSequence()
            }
            0x0009 -> { // BluetoothProfileDescriptorList
                w.startSequence()
                w.startSequence()
                w.uuid(rec.primaryUuid)
                w.u16(0x0102)
                w.endSequence()
                w.endSequence()
            }
            0x0100 -> w.text(rec.name) // ServiceName
            else -> rec.extraAttributes[id]?.let { w.raw(it) }
        }
        return if (w.size == 0) null else w.toByteArray()
    }

    // ---------------------------------------------------------------- 工具

    private fun u16(v: Int): ByteArray =
        byteArrayOf(((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    private fun u32(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte(),
    )

    private fun sendResponse(pduId: Int, transactionId: Int, params: ByteArray) {
        val out = ByteArray(5 + params.size)
        out[0] = pduId.toByte()
        // Transaction ID 与 Parameter Length 都是大端。
        out[1] = ((transactionId ushr 8) and 0xFF).toByte()
        out[2] = (transactionId and 0xFF).toByte()
        out[3] = ((params.size ushr 8) and 0xFF).toByte()
        out[4] = (params.size and 0xFF).toByte()
        System.arraycopy(params, 0, out, 5, params.size)
        send(out)
    }

    private fun sendError(pduId: Int, transactionId: Int, code: Int, info: Int) {
        // 错误码与附加信息也是大端。
        val params = byteArrayOf(
            ((code ushr 8) and 0xFF).toByte(), (code and 0xFF).toByte(),
            ((info ushr 8) and 0xFF).toByte(), (info and 0xFF).toByte(),
        )
        sendResponse(pduId, transactionId, params)
    }

    /** 从一个 DATA 元素里取出所有 UUID。 */
    private fun uuidsOf(element: DataElement): List<UUID> = element.asUuidList()

    /** 从 AttributeIDList 里取出要的属性 id（0x0000 表示全部属性）。 */
    private fun attributeIdsOf(element: DataElement): List<Int> {
        val ids = element.asUint16List()
        if (ids.isEmpty()) return ALL_ATTRIBUTE_IDS
        val out = mutableListOf<Int>()
        for (id in ids) {
            // 0x0000（16 位写法）和 0x0000FFFF（32 位写法）都表示「所有属性」。
            //
            // 华为手机实测发的是 32 位的 0x0000FFFF（AttributeIDList 里 32 位 ID 是合法形式）。
            // 之前只认 0x0000，0xFFFF 被当成一个具体属性号去找，一条都匹配不上，
            // 应答就成了空列表（`35 02 35 00`），手机拿不到 RFCOMM 通道号，于是不再往下建连接。
            if (id == 0x0000 || id == 0xFFFF) out += ALL_ATTRIBUTE_IDS else out += id
        }
        return out.distinct()
    }

    companion object {
        const val PDU_SERVICE_SEARCH_REQUEST = 0x02
        const val PDU_SERVICE_SEARCH_RESPONSE = 0x03
        const val PDU_SERVICE_ATTRIBUTE_REQUEST = 0x04
        const val PDU_SERVICE_ATTRIBUTE_RESPONSE = 0x05
        const val PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST = 0x06
        const val PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE = 0x07

        const val ERROR_INVALID_RECORD_HANDLE = 0x0002
        const val ERROR_INVALID_PDU = 0x0004

        val UUID_L2CAP: UUID = UUID.fromString("00000100-0000-1000-8000-00805F9B34FB")
        val UUID_RFCOMM: UUID = UUID.fromString("00000003-0000-1000-8000-00805F9B34FB")
        val UUID_PUBLIC_BROWSE_GROUP: UUID = UUID.fromString("00001002-0000-1000-8000-00805F9B34FB")
        val UUID_SERIAL_PORT: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        /** 「全部属性」时返回的 id 集合。 */
        val ALL_ATTRIBUTE_IDS = listOf(0x0000, 0x0001, 0x0004, 0x0005, 0x0009, 0x0100)
    }
}
