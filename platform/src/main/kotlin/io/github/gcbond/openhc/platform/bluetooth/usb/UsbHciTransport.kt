package io.github.gcbond.openhc.platform.bluetooth.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import io.github.gcbond.openhc.core.common.toHex
import java.io.Closeable
import java.io.IOException

/**
 * 通过 `UsbManager` 直接驱动一个 USB 蓝牙适配器（HCI over USB），完全不依赖安卓的蓝牙子系统。
 *
 * 为什么需要它：安卓 4.4 车机内核 `# CONFIG_BT is not set`，内核里根本没有蓝牙子系统，
 * 既没有 `btusb` 驱动接管 dongle，也没有 `AF_BLUETOOTH` socket，`BluetoothAdapter` 全程不可用。
 * 唯一的路是应用自己把 dongle 的 USB 端点抢下来，在用户态跑 HCI。
 *
 * 端点布局按蓝牙 HCI USB 传输规范（接口类 0xE0 / 子类 0x01 / 协议 0x01）：
 * - 中断 IN：事件（controller → host）
 * - 批量 IN：ACL 数据（controller → host）
 * - 批量 OUT：命令和 ACL 数据（host → controller）
 *
 * 线程：两个读线程（事件、ACL）在 [start] 之后各自循环 `bulkTransfer`，收到的包交给 [sink]。
 * 写用 [write] 加锁直接发，调用方要保证不并发写同一端点（本类内部串行化）。
 *
 * 关闭：先置关闭标记再 release 接口，读线程随之从 `bulkTransfer` 出错退出，不再回调。
 */
class UsbHciTransport(
    private val connection: UsbDeviceConnection,
    private val hciInterface: UsbInterface,
    private val eventEndpoint: UsbEndpoint,
    private val aclInEndpoint: UsbEndpoint,
    private val aclOutEndpoint: UsbEndpoint,
    private val sink: Sink,
    private val log: (String) -> Unit,
) : Closeable {

    /** 收包回调。都在读线程上调用，不要阻塞。 */
    interface Sink {
        /** 一个事件包（已去掉 0x04 指示符）。 */
        fun onEvent(packet: ByteArray)

        /** 一个 ACL 包（已去掉 0x02 指示符）。 */
        fun onAcl(packet: ByteArray)

        /** 读线程因为非本机关闭的原因退出。 */
        fun onTransportError(message: String)
    }

    private val writeLock = Any()

    @Volatile
    private var closed = false

    @Volatile
    private var started = false

    /** 最近一次写的耗时，排查 OUT 端点拥塞用。 */
    @Volatile
    var lastWriteMillis: Long = 0
        private set

    fun start() {
        if (started) return
        started = true
        daemon("OpenHC-HciEvent") { readLoop(eventEndpoint, EVENT_BUFFER_BYTES, isEvent = true) }
        daemon("OpenHC-HciAcl") { readLoop(aclInEndpoint, ACL_BUFFER_BYTES, isEvent = false) }    }

    /**
     * 发一个包（[Hci.command] / [Hci.acl] 造出来的、带 USB 指示符的完整字节）。
     * 返回是否整包写出；已关闭时返回 false。
     *
     * HCI over USB 的三类包走三条不同的路，**都不带指示符**（USB 层靠端点区分类型）：
     * - 命令（0x01）：控制传输 `bmRequestType=0x20 bRequest=0x00`，数据 = opcode(2 LE)|plen|params。
     *   指示符由 bRequest 这个 class 请求表达。Linux 的 `btusb` 就是这么发的。
     * - ACL（0x02）：批量 OUT 端点，数据 = 裸 ACL 包（首字节是句柄低字节）。
     * - 事件（0x04）：只从控制器发往主机，走中断 IN，我们不发送。
     *
     * 这两个指示符在收发两个方向都必须剥掉。曾经踩过两次：
     * ① 命令塞进批量 OUT（连指示符一起）→ dongle 收到垃圾，一条事件都不回，HCI Reset 永远超时；
     * ② ACL 带 0x02 发出去 → dongle 把 0x02 当句柄低字节，整包丢弃，手机永远收不到 L2CAP 应答。
     */
    fun write(packet: ByteArray): Boolean {
        if (closed) return false
        if (packet.isEmpty()) return false
        val startedAt = SystemClock.elapsedRealtime()
        val ok = try {
            synchronized(writeLock) {
                if (closed) return false
                when (packet[0].toInt()) {
                    Hci.PKT_COMMAND -> writeCommand(packet)
                    else -> writeBulk(packet)
                }
            }
        } catch (e: RuntimeException) {
            log("HCI 写失败（${e.javaClass.simpleName}: ${e.message}）")
            return false
        }
        lastWriteMillis = SystemClock.elapsedRealtime() - startedAt
        return ok
    }

    /** 命令走控制端点：去掉 0x01 指示符，剩下的是 opcode(2 LE) | plen(1) | params。 */
    private fun writeCommand(packet: ByteArray): Boolean {
        val body = packet.copyOfRange(1, packet.size)
        // bmRequestType=0x20（class，host→device，指向设备）、bRequest=0x00（HCI 命令）。
        // wValue/wIndex 都是 0：wIndex 是 HCI 命令的「操作码低字节所在」的约定位，规范里写 0 即可。
        val n = connection.controlTransfer(
            REQ_TYPE_HCI_COMMAND,
            REQ_HCI_COMMAND,
            0x0000,
            0x0000,
            body,
            body.size,
            WRITE_TIMEOUT_MS,
        )
        if (n != body.size) {
            log("HCI 命令控制传输失败：写了 $n / ${body.size} 字节（操作码 0x%04X）".format(
                (body[0].toInt() and 0xFF) or ((body[1].toInt() and 0xFF) shl 8),
            ))
            return false
        }
        return true
    }

    /**
     * ACL 走批量 OUT 端点。
     *
     * **必须去掉 0x02 指示符**：USB 传输层用「哪个端点」来区分包类型，端点里传的是裸 HCI ACL 包，
     * 第一个字节就是连接句柄的低字节。实测这颗 CSR8510A10 收上来的 ACL 就是裸包
     * （`80 20 0a 00 ...` → 句柄 0x080、PB=10），收发对称，发出去也必须裸包。
     *
     * 之前把 `Hci.acl()` 造的整包（带 0x02）直接丢给 bulkTransfer，dongle 会把 0x02 当成句柄低字节，
     * 整个包解析错乱、直接丢弃。表现极具迷惑性：连接、配对、SDP 信息请求都正常，
     * 但手机永远收不到我们的 L2CAP 应答，于是每隔 3 秒重发一次 Connection Request，永远卡在配置之前。
     */
    private fun writeBulk(packet: ByteArray): Boolean {
        val body = if (packet[0].toInt() == Hci.PKT_ACL) packet.copyOfRange(1, packet.size) else packet
        val n = connection.bulkTransfer(aclOutEndpoint, body, body.size, WRITE_TIMEOUT_MS)
        // 返回值是最硬的证据：-1 表示传输失败（超时/STALL/端点异常），等于长度才算真写出去。
        log(
            "批量 OUT（端点 0x%02X）返回 %d / %d 字节：%s".format(
                aclOutEndpoint.address, n, body.size, body.toHex(),
            ),
        )
        if (n != body.size) {
            log("HCI 批量写不完整：写了 $n / ${body.size} 字节")
            return false
        }
        return true
    }

    /** 把事件和 ACL 两个端点的 HALT 清掉：上次异常退出可能留下 HALT，之后每次传输都立刻返回 -1。 */
    fun clearHalts() {
        for (ep in listOf(eventEndpoint, aclInEndpoint, aclOutEndpoint)) {
            try {
                // CLEAR_FEATURE(ENDPOINT_HALT)：bmRequestType 0x02、bRequest 0x01、wValue 0、wIndex 端点地址。
                connection.controlTransfer(0x02, 0x01, 0x0000, ep.address, null, 0, 500)
            } catch (e: RuntimeException) {
                log("清端点 HALT 失败（端点 0x%02X）：${e.message}".format(ep.address))
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        // release 接口会让卡在 bulkTransfer 上的读线程返回错误，从而退出循环。
        try {
            connection.releaseInterface(hciInterface)
        } catch (e: RuntimeException) {
            log("释放 HCI 接口出错：${e.message}")
        }
    }

    private fun readLoop(endpoint: UsbEndpoint, bufferSize: Int, isEvent: Boolean) {
        val buffer = ByteArray(bufferSize)
        val name = if (isEvent) "事件" else "ACL"
        var loggedRaw = false
        while (!closed) {
            val n = try {
                connection.bulkTransfer(endpoint, buffer, buffer.size, READ_TIMEOUT_MS)
            } catch (e: RuntimeException) {
                if (!closed) sink.onTransportError("读${name}出错（${e.javaClass.simpleName}: ${e.message}）")
                return
            }
            if (closed) return
            if (n < 0) {
                // 超时（读不到东西）是正常的，继续等；真正出错（设备拔了）会很快连续返回。
                continue
            }
            if (n == 0) continue
            val raw = buffer.copyOf(n)
            if (!loggedRaw) {
                loggedRaw = true
                log("${name}端点首包（$n 字节）：${raw.toHex()}")
            } else {
                // 首包之后也要留痕：排查「手机到底有没有回数据」时，没有这条日志就无法区分
                // 「手机一个字节都没发」和「发了但被上层某层丢掉了」。
                log("${name}端点收到（$n 字节）：${raw.toHex()}")
            }
            val packet = if (isEvent) withEventIndicator(raw) else withAclIndicator(raw)
            try {
                if (isEvent) sink.onEvent(packet) else sink.onAcl(packet)
            } catch (e: Exception) {
                log("处理${name}包出错：${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /**
     * 事件包统一成「带 0x04 指示符」的形态。
     *
     * 指示符不是每颗芯片都给：规范要求带，但实测 CSR8510A10 的中断 IN 直接给事件码
     * （第一个字节就是 0x0E = 命令完成）。
     *
     * 不能只看首字节是不是 0x04 —— **连接请求事件（EVT_CONNECTION_REQUEST）的事件码本身就是 0x04**，
     * 那样会把手机发来的连接请求当成「已带指示符」，从错误位置读长度后整包丢弃，表现就是手机寻呼超时、一直连不上。
     * 这里用**长度自洽**判断：不带指示符时总长应为 `2 + raw[1]`，带指示符时总长应为 `3 + raw[2]`。
     * 先按「不带」试（本栈面对的就是这种 dongle），不自洽才认为是带指示符的。
     */
    private fun withEventIndicator(raw: ByteArray): ByteArray {
        val plainFits = raw.size >= 2 && (raw[1].toInt() and 0xFF) + 2 == raw.size
        return if (plainFits) byteArrayOf(Hci.PKT_EVENT.toByte()) + raw else raw
    }

    /** ACL 包统一成「带 0x02 指示符」的形态；同样用长度自洽判断（不带时 dlen + 4 == 长度，带时 dlen + 5）。 */
    private fun withAclIndicator(raw: ByteArray): ByteArray {
        val plainFits = raw.size >= 4 &&
            (((raw[2].toInt() and 0xFF) or ((raw[3].toInt() and 0xFF) shl 8)) + 4 == raw.size)
        return if (plainFits) byteArrayOf(Hci.PKT_ACL.toByte()) + raw else raw
    }

    private fun daemon(name: String, body: () -> Unit) {
        val t = Thread(body, name)
        t.isDaemon = true
        t.start()
    }

    companion object {
        const val READ_TIMEOUT_MS = 500
        const val WRITE_TIMEOUT_MS = 2_000
        const val EVENT_BUFFER_BYTES = 260
        const val ACL_BUFFER_BYTES = 4096

        /** HCI USB 接口的三个判别值。 */
        const val CLASS_WIRELESS = UsbConstants.USB_CLASS_WIRELESS_CONTROLLER
        const val SUBCLASS_RF = 0x01
        const val PROTOCOL_BLUETOOTH = 0x01

        /** 发 HCI 命令的控制请求：bmRequestType=0x20（class，host→device）、bRequest=0x00。 */
        const val REQ_TYPE_HCI_COMMAND = 0x20
        const val REQ_HCI_COMMAND = 0x00

        /** 在 [device] 里找 HCI 接口；没有返回 null。 */
        fun findHciInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == CLASS_WIRELESS &&
                    iface.interfaceSubclass == SUBCLASS_RF &&
                    iface.interfaceProtocol == PROTOCOL_BLUETOOTH
                ) {
                    return iface
                }
            }
            return null
        }

        /**
         * 打开 [device] 的 HCI 传输。要求已经拿到 USB 授权（[UsbManager.hasPermission]）。
         * 找不到接口、抢不到接口、端点不全时抛 [IOException]。
         */
        fun open(
            usbManager: UsbManager,
            device: UsbDevice,
            sink: Sink,
            log: (String) -> Unit,
        ): UsbHciTransport {
            val iface = findHciInterface(device) ?: throw IOException("这个 USB 设备不是蓝牙适配器（没有 HCI 接口）")
            val connection = usbManager.openDevice(device) ?: throw IOException("打不开 USB 设备（没有授权？）")
            if (!connection.claimInterface(iface, true)) {
                connection.close()
                throw IOException("抢不到 HCI 接口（可能被内核驱动或其他应用占着）")
            }
            var event: UsbEndpoint? = null
            var aclIn: UsbEndpoint? = null
            var aclOut: UsbEndpoint? = null
            for (i in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(i)
                when {
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_INT && ep.direction == UsbConstants.USB_DIR_IN -> event = ep
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN -> aclIn = ep
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_OUT -> aclOut = ep
                }
            }
            if (event == null || aclIn == null || aclOut == null) {
                connection.releaseInterface(iface)
                connection.close()
                throw IOException(
                    "HCI 端点不全（中断IN=${event != null}，批量IN=${aclIn != null}，批量OUT=${aclOut != null}）",
                )
            }
            val transport = UsbHciTransport(connection, iface, event, aclIn, aclOut, sink, log)
            transport.clearHalts()
            log(
                "HCI 接口就绪：中断IN=0x%02X(%d) 批量IN=0x%02X(%d) 批量OUT=0x%02X(%d)，命令走控制端点".format(
                    event.address, event.maxPacketSize,
                    aclIn.address, aclIn.maxPacketSize,
                    aclOut.address, aclOut.maxPacketSize,
                ),
            )
            return transport
        }
    }
}
