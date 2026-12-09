package io.github.gcbond.openhc.platform.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.platform.net.NtbOutLayout
import io.github.gcbond.openhc.platform.net.NtbPort
import io.github.gcbond.openhc.platform.net.NtbPortError
import java.io.Closeable
import java.io.IOException

/**
 * 抢下手机的 USB 网卡接口，用两个批量端点收发 NTB。
 *
 * 车机内核里如果有 CDC NCM 驱动，手机一切过来它就会先绑上；强占（`claimInterface(…, true)`）会把它踢开，
 * 普通应用就能做到（实测）。关闭后内核驱动可以重新绑上。
 *
 * 关闭前要先停掉所有在用 [receive] / [send] 的线程（见 [io.github.gcbond.openhc.platform.net.NcmDataPath.stop]）。
 */
internal class NcmUsbLink private constructor(
    private val connection: UsbDeviceConnection,
    private val controlInterface: UsbInterface,
    private val dataInterface: UsbInterface,
    private val bulkIn: UsbEndpoint,
    private val bulkOut: UsbEndpoint,
    override val receiveSize: Int,
    override val outLayout: NtbOutLayout,
    override val maxOutBlockLength: Int,
    override val zlpPacketSize: Int,
    /** 数据口带端点那个备用设置的编号；[reclaim] 之后要重新切回去。 */
    private val dataAlternateSetting: Int = 1,
    /** 手机报的 NTB 参数；取不到时为 null（用了默认值）。 */
    val parameters: NtbParameters?,
) : NtbPort, NtbPortError, Closeable {

    private var closed = false

    /**
     * 最近一次 [receive] 的原始返回值和耗时，排查用。
     *
     * `bulkTransfer` 的失败只有 -1，看不出是「超时」还是「真出错」（设备拔了、接口被内核驱动抢回去）。
     * 耗时能区分（见 [receive]），但查日志时还得知道到底是不是异常抛出来的，所以留一份现场。
     */
    @Volatile
    override var lastError: String? = null
        private set

    override fun receive(buffer: ByteArray, timeoutMs: Int): Int {
        val startedAt = SystemClock.elapsedRealtime()
        val n = try {
            connection.bulkTransfer(bulkIn, buffer, minOf(receiveSize, buffer.size), timeoutMs)
        } catch (e: RuntimeException) {
            lastError = "bulkTransfer 抛异常：${e.javaClass.simpleName}: ${e.message}"
            return -1
        }
        if (n >= 0) {
            lastError = null
            return n
        }
        // bulkTransfer 超时和出错都返回 -1，只能看耗时区分：设备拔掉、权限没了时会立刻返回。
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        return if (elapsed >= timeoutMs / 2) {
            lastError = null
            0
        } else {
            lastError = "bulkTransfer 返回 -1，只用了 ${elapsed}ms（超时是 ${timeoutMs}ms）"
            -1
        }
    }

    override fun send(buffer: ByteArray, length: Int, timeoutMs: Int): Boolean = try {
        connection.bulkTransfer(bulkOut, buffer, length, timeoutMs) == length
    } catch (e: RuntimeException) {
        false
    }

    /**
     * 把接口重新抢回来。
     *
     * 车机上如果装了系统级投屏应用（`sharedUserId=android.uid.system` 那种），它不需要 USB 授权就能
     * 直接操作 usbfs，能在我们收发期间把 NCM 数据口抢走。表现就是 `bulkTransfer` 一直失败，
     * 但设备和权限其实都还在。这里先释放再重新 claim，抢得回来就能接着收发。
     *
     * 不重设 alternate setting：抢回去的通常是数据口本身，备用设置由 USB 栈保持。
     * 失败（返回 false）说明设备真没了或被更强势的进程占着，交给上层当断链处理。
     */
    @Synchronized
    override fun reclaim(): Boolean {
        if (closed) return false
        return try {
            connection.releaseInterface(dataInterface)
            connection.releaseInterface(controlInterface)
            val control = connection.claimInterface(controlInterface, true)
            val data = connection.claimInterface(dataInterface, true)
            if (!control || !data) {
                lastError = "重新抢占 NCM 接口失败（控制口 $control，数据口 $data）"
                false
            } else {
                // 重新 claim 会把接口的备用设置复位到 0，那正是「没有端点」的那个设置，必须再切回去，
                // 否则抢回来也收不到数据（和 open 里那次切换是同一件事）。
                if (!setInterfaceCompat(connection, dataInterface, dataAlternateSetting)) {
                    lastError = "接口抢回来了，但数据口切不回备用 $dataAlternateSetting"
                    return false
                }
                val readBack = getInterfaceCompat(connection, dataInterface.id)
                if (readBack >= 0 && readBack != dataAlternateSetting) {
                    lastError = "接口抢回来了，但数据口备用设置没生效：设成 $dataAlternateSetting，读回 $readBack"
                    return false
                }
                // 端点 HALT 也要清：抢接口时如果对方正在传输，端点会被置成 HALT，
                // 之后每次 bulkTransfer 都立刻返回 -1（0ms），光把接口 claim 回来是不够的。
                // 实测（2026-12-02 日志）reclaim 成功但读仍是 0ms -1，就是这个原因。
                val inCleared = clearHaltCompat(connection, bulkIn.address)
                val outCleared = clearHaltCompat(connection, bulkOut.address)
                if (!inCleared || !outCleared) {
                    lastError = "接口抢回来了，但端点 HALT 清不掉（IN $inCleared，OUT $outCleared）"
                    return false
                }
                // 抢回来也要真读一次验证：claim 返回 true 不代表接口真归我们（安卓 4.4 车机实测），
                // 早先这里只要 claim 成功就报「已重新抢回来」，日志漂亮但读还是 0ms -1。
                probeReadable(connection, bulkIn)?.let { why ->
                    lastError = "接口抢回来了但数据口仍不可用：$why"
                    return false
                }
                lastError = "接口曾被别的进程抢走，已重新抢占并清掉端点 HALT"
                true
            }
        } catch (e: RuntimeException) {
            lastError = "重新抢占接口抛异常：${e.javaClass.simpleName}: ${e.message}"
            false
        }
    }

    /** 释放接口并关闭连接。可重复调用。 */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            connection.releaseInterface(dataInterface)
            connection.releaseInterface(controlInterface)
        } catch (e: RuntimeException) {
            // 设备已拔出时释放会失败，照样关连接。
        }
        connection.close()
    }

    companion object {
        /** USB 标准请求 SET_INTERFACE：bmRequestType 0x01（标准、接口、出）、bRequest 0x0B。 */
        private const val SET_INTERFACE_REQUEST_TYPE = 0x01
        private const val SET_INTERFACE_REQUEST = 0x0B

        /** USB 标准请求 CLEAR_FEATURE(ENDPOINT_HALT)：bmRequestType 0x02（标准、端点、出）、bRequest 0x01、wValue 0。 */
        private const val CLEAR_FEATURE_REQUEST_TYPE = 0x02
        private const val CLEAR_FEATURE_ENDPOINT_HALT = 0x01
        private const val ENDPOINT_HALT_FEATURE = 0x0000

        /**
         * 清掉端点的 HALT（STALL）状态。
         *
         * 为什么必须有：端点一旦 HALT，之后每一次 `bulkTransfer` 都会**立刻**返回 -1（耗时 0ms，
         * 而不是等满超时）。日志上就是「读返回 -1，只用了 0ms」连刷，怎么重试都没用。
         *
         * 谁会把端点弄 HALT：喵驾这类系统级应用（`sharedUserId=android.uid.system`）不经 USB 授权直接操作
         * usbfs，在我们收发期间抢走接口；如果它抢的时候传输正进行到一半，端点就被置成 HALT。
         * 我们把接口 claim 回来（[reclaim]）时，接口归属恢复了，**但端点状态还是 HALT**——所以光 reclaim 不够。
         *
         * 安卓没有公开的 clearHalt API（`UsbDeviceConnection` 只有 bulkTransfer/controlTransfer），
         * 只能用标准请求 CLEAR_FEATURE 走 controlTransfer。
         */
        private fun clearHaltCompat(connection: UsbDeviceConnection, endpointAddress: Int): Boolean = try {
            connection.controlTransfer(
                CLEAR_FEATURE_REQUEST_TYPE,
                CLEAR_FEATURE_ENDPOINT_HALT,
                ENDPOINT_HALT_FEATURE,
                endpointAddress,
                null,
                0,
                CONTROL_TIMEOUT_MS,
            ) >= 0
        } catch (e: RuntimeException) {
            false
        }
        private const val CONTROL_TIMEOUT_MS = 1000
        private const val NOTIFICATION_TIMEOUT_MS = 300
        private const val DEFAULT_ZLP_PACKET_SIZE = 512

        /** 等接口稳定的采样：连续 [STABLE_SAMPLES] 次指纹不变才算稳，最多等 [STABLE_MAX_WAIT_MS]。 */
        private const val STABLE_SAMPLES = 2
        private const val STABLE_SAMPLE_GAP_MS = 300L
        private const val STABLE_MAX_WAIT_MS = 3_000L

        /** 抢接口失败时的重试次数与间隔。手机重新枚举期间抢不到是常态，隔一会儿就能抢到。 */
        private const val CLAIM_ATTEMPTS = 3
        private const val CLAIM_RETRY_DELAY_MS = 400L

        /** 探测数据端点：读不到数据但耗满超时算正常；立刻失败就是接口没抢到。 */
        private const val PROBE_READ_SIZE = 512
        private const val PROBE_TIMEOUT_MS = 200

        /**
         * 把接口切到指定备用设置。
         *
         * `UsbDeviceConnection.setInterface` 是 API 21 才有，而且它自己按 `getAlternateSetting` 取号；
         * 安卓 4.1～4.4 上用 USB 规范里的标准请求 `SET_INTERFACE`（bmRequestType=0x01 出、bRequest=0x0B）
         * 走 `controlTransfer`，备用设置号由调用方从描述符里数出来传进来。
         *
         * **不能把备用设置号写死成 0**：NCM 数据口的备用 0 是没有端点的那个设置，切过去之后
         * bulkTransfer 每次都会立刻返回 -1，数据面一帧也收不到（4.2 车机上实测）。
         */
        private fun setInterfaceCompat(
            connection: android.hardware.usb.UsbDeviceConnection,
            iface: android.hardware.usb.UsbInterface,
            alternateSetting: Int,
        ): Boolean {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                return connection.setInterface(iface)
            }
            return try {
                val n = connection.controlTransfer(
                    SET_INTERFACE_REQUEST_TYPE, SET_INTERFACE_REQUEST, alternateSetting, iface.id,
                    null, 0, CONTROL_TIMEOUT_MS,
                )
                n >= 0
            } catch (e: RuntimeException) {
                false
            }
        }


        /** USB 标准请求 GET_INTERFACE：bmRequestType 0x81（标准、接口、入）、bRequest 0x0A，返回当前备用设置号。 */
        private const val GET_INTERFACE_REQUEST_TYPE = 0x81
        private const val GET_INTERFACE_REQUEST = 0x0A

        /**
         * 读回接口当前的备用设置号（标准请求 GET_INTERFACE）。读不到返回 -1。
         *
         * 安卓没有公开 API（`UsbInterface.getAlternateSetting` 读的是描述符，不是设备状态），只能走控制传输。
         */
        private fun getInterfaceCompat(connection: UsbDeviceConnection, interfaceId: Int): Int = try {
            val buffer = ByteArray(1)
            val n = connection.controlTransfer(
                GET_INTERFACE_REQUEST_TYPE, GET_INTERFACE_REQUEST, 0, interfaceId,
                buffer, 1, CONTROL_TIMEOUT_MS,
            )
            if (n >= 1) buffer[0].toInt() and 0xFF else -1
        } catch (e: RuntimeException) {
            -1
        }

        /**
         * 探一次数据口能不能真读到东西，用来验证接口是不是真归我们。
         *
         * 判据只看**耗时**：`bulkTransfer` 失败（-1）只用了不到超时的一半时间就是硬错误（接口不在我们手里、
         * 端点 HALT、设备不响应）；耗满超时说明端点可用、只是手机暂时没发数据，这是正常的。
         * 万一真读到数据（这个阶段手机还没开始发包，概率极低），直接丢掉并记一笔——会话还没开始，不影响协议。
         *
         * @return null 表示可用；否则是失败原因。
         */
        private fun probeReadable(connection: UsbDeviceConnection, endpoint: UsbEndpoint): String? {
            val startedAt = SystemClock.elapsedRealtime()
            val n = try {
                connection.bulkTransfer(endpoint, ByteArray(PROBE_READ_SIZE), PROBE_READ_SIZE, PROBE_TIMEOUT_MS)
            } catch (e: RuntimeException) {
                return "探测读数据口抛异常：${e.javaClass.simpleName}: ${e.message}"
            }
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            if (n >= 0) return null
            return if (elapsed >= PROBE_TIMEOUT_MS / 2) {
                null
            } else {
                "探测读数据口立刻失败（返回 $n，只用了 ${elapsed}ms），接口没真抢到"
            }
        }

        /**
         * 打开切成 USB 网卡的手机：先等接口枚举稳 → 强占控制口和数据口并校验确实抢到 →
         * 读 NTB 参数 → 数据口切到备用 0（NCM 功能复位）→ 需要时压低手机的 NTB 上限 →
         * 切到带端点的备用设置 → 清端点 HALT → 探测一次数据端点能不能读 → 读掉一条连接通知。
         * 任何一步失败都关掉连接，等一下重试；几次都不成才抛 [IOException]，消息说明是哪一步。
         *
         * 为什么要等接口稳定：手机切模式后 USB 描述符会在几百毫秒到几秒内反复变（重新枚举），
         * 抢得太早会抢到半成品接口。实测（安卓 4.4 车机）app 报「网卡就绪」时接口还没交给 usbfs。
         *
         * 为什么 claim 成功还要校验：安卓 4.4 车机上实测 `claimInterface(…, true)` 返回 true，
         * 但接口其实还被内核驱动（`cdc_ncm` / `usb-storage`）持着，之后每一次 `bulkTransfer` 都立刻返回 -1
         * （0ms，不是超时），日志上就是「USB 读返回 -1，只用了 0ms」连刷。所以抢完必须用真实传输验证。
         *
         * @param log 记录过程的回调（不含设备标识）。
         */
        fun open(usbManager: UsbManager, device: UsbDevice, sdkInt: Int, log: (String) -> Unit): NcmUsbLink {
            var current = waitUntilStable(usbManager, device, log)
                ?: throw IOException("等接口稳定时手机不见了（已拔出或重新枚举）")
            var lastFailure: String? = null
            for (attempt in 1..CLAIM_ATTEMPTS) {
                try {
                    return openOnce(usbManager, current, sdkInt, log)
                } catch (e: IOException) {
                    lastFailure = e.message ?: "打开 USB 网卡失败"
                    if (attempt >= CLAIM_ATTEMPTS) break
                    log("打开 USB 网卡第 $attempt 次没成功（$lastFailure），${CLAIM_RETRY_DELAY_MS}ms 后重试")
                    SystemClock.sleep(CLAIM_RETRY_DELAY_MS)
                    current = waitUntilStable(usbManager, current, log)
                        ?: throw IOException("等接口稳定时手机不见了（已拔出或重新枚举）")
                }
            }
            throw IOException(lastFailure ?: "打开 USB 网卡失败")
        }

        /**
         * 等手机的 USB 描述符稳定下来：连续 [STABLE_SAMPLES] 次采样（间隔 [STABLE_SAMPLE_GAP_MS]）指纹不变才算稳。
         * 手机不见了（拔掉或重新枚举后换了个设备名）时返回 null，调用方按「手机没了」处理。
         *
         * 等不到稳定也不硬失败：最多等 [STABLE_MAX_WAIT_MS]，超时就记一笔照常往下走，
         * 反正后面 claim 之后还有真实传输校验，抢不到会重试。
         */
        private fun waitUntilStable(usbManager: UsbManager, device: UsbDevice, log: (String) -> Unit): UsbDevice? {
            var current = device
            var previous = signature(current)
            var stable = 1
            val deadline = SystemClock.elapsedRealtime() + STABLE_MAX_WAIT_MS
            while (stable < STABLE_SAMPLES && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(STABLE_SAMPLE_GAP_MS)
                val latest = refind(usbManager, current) ?: return null
                val sig = signature(latest)
                if (sig == previous) {
                    stable++
                } else {
                    log("手机的 USB 接口还在变（正在重新枚举），继续等稳定")
                    previous = sig
                    stable = 1
                }
                current = latest
            }
            if (stable < STABLE_SAMPLES) log("等接口稳定超时（${STABLE_MAX_WAIT_MS}ms），照常尝试")
            return current
        }

        /** 按设备名找；重新枚举换了设备名时退回「同厂商同产品号、现在处于 NCM 状态」的那台。 */
        private fun refind(usbManager: UsbManager, device: UsbDevice): UsbDevice? = try {
            val list = usbManager.deviceList.values.toList()
            list.firstOrNull { it.deviceName == device.deviceName }
                ?: list.firstOrNull {
                    it.vendorId == device.vendorId &&
                        it.productId == device.productId &&
                        UsbDescriber.phoneMode(it) == PhoneUsbMode.NCM
                }
        } catch (e: RuntimeException) {
            null
        }

        /** 描述符指纹：设备名、厂商/产品号、每个接口的 接口号/类/子类/备用设置/端点数。重新枚举或切模式时会变。 */
        private fun signature(device: UsbDevice): String {
            val d = UsbDescriber.describe(device)
            val sb = StringBuilder(64)
            sb.append(device.deviceName).append('|').append(d.vendorId).append(':').append(d.productId)
            for (i in d.interfaces) {
                sb.append('|').append(i.id).append('/').append(i.interfaceClass).append('/')
                    .append(i.interfaceSubclass).append('#').append(i.alternateSetting)
                    .append(':').append(i.endpoints.size)
            }
            return sb.toString()
        }

        /** 真正打开一次。失败时关掉连接并抛 [IOException]，由 [open] 决定要不要重试。 */
        private fun openOnce(usbManager: UsbManager, device: UsbDevice, sdkInt: Int, log: (String) -> Unit): NcmUsbLink {
            val selection = NcmInterfaces.select(UsbDescriber.describe(device))
                ?: throw IOException("没找到 NCM 控制口或带批量端点的数据口")
            val control = device.getInterface(selection.control.index)
            val dataActive = device.getInterface(selection.dataActive.index)
            val dataIdle = selection.dataIdle?.let { device.getInterface(it.index) }
            val bulkIn = dataActive.getEndpoint(selection.bulkIn.index)
            val bulkOut = dataActive.getEndpoint(selection.bulkOut.index)
            val notification = selection.notification?.let { control.getEndpoint(it.index) }

            val connection = try {
                usbManager.openDevice(device)
            } catch (e: RuntimeException) {
                null
            } ?: throw IOException("打开设备失败（没有授权或已拔出）")
            try {
                if (!connection.claimInterface(control, true) || !connection.claimInterface(dataActive, true)) {
                    throw IOException("抢占 NCM 接口失败")
                }
                // claim 返回 true 不等于真抢到了（安卓 4.4 车机实测：接口还被 cdc_ncm / usb-storage 持着，
                // claim 照样返回 true，之后 bulkTransfer 全部 0ms -1）。用一次控制传输验证：能读到 NTB 参数说明
                // 控制口确实归我们；读不到就在 open 阶段失败重试，而不是等数据面刷一堆 -1 才判死。
                val parameters = readNtbParameters(connection, control.id, log)
                // 备用设置号一律从描述符里拿（见 UsbDescriber.describe）：低版本没有 getAlternateSetting，
                // 早先写死成 0，会把数据口切到没有端点的那个设置，之后读一直是 -1。
                val activeAlternate = selection.dataActive.alternateSetting
                if (dataIdle != null) {
                    val idleAlternate = selection.dataIdle.alternateSetting
                    if (!setInterfaceCompat(connection, dataIdle, idleAlternate)) {
                        log("数据口切到备用 $idleAlternate 失败，继续")
                    }
                }
                val plan = CdcNcm.receivePlan(parameters?.ntbInMaxSize, sdkInt)
                plan.setInputSize?.let { size ->
                    // 规范要求数据口在备用 0 时才能改 NTB 输入上限。
                    val payload = CdcNcm.encodeNtbInputSize(size)
                    val n = connection.controlTransfer(
                        CdcNcm.REQUEST_TYPE_OUT, CdcNcm.SET_NTB_INPUT_SIZE, 0, control.id,
                        payload, payload.size, CONTROL_TIMEOUT_MS,
                    )
                    log(
                        if (n == payload.size) "已把手机的 NTB 上限压到 $size 字节（系统单次传输上限）"
                        else "压低手机 NTB 上限失败（返回 $n），超过 $size 字节的块会被截断丢弃",
                    )
                }
                if (!setInterfaceCompat(connection, dataActive, activeAlternate)) {
                    throw IOException("数据口切到备用 $activeAlternate 失败")
                }
                // 取证：SET_INTERFACE 在旧内核上可能只到了设备端、主机侧端点没激活，之后 bulkTransfer 一律立刻 -1。
                // 用标准请求 GET_INTERFACE（bmRequestType 0x81、bRequest 0x0A）读回设备端记录的备用设置，
                // 读回值对不上就说明这次切换没生效，直接当失败，别等探测。
                val readBack = getInterfaceCompat(connection, dataActive.id)
                if (readBack >= 0 && readBack != activeAlternate) {
                    throw IOException("数据口备用设置没生效：设成 $activeAlternate，读回 $readBack")
                }
                log("数据口备用 $activeAlternate（读回 ${if (readBack < 0) "失败" else readBack.toString()}）")
                // 端点可能是 HALT 状态进来的：上一个持有者（喵驾这类系统级应用）被我们踢开时，
                // 如果它正在传输，端点就留在 HALT，之后每次 bulkTransfer 都立刻返回 -1（0ms，不是超时）。
                // 实测日志里「读返回 -1，只用了 1ms」从第 1 次就是这个样子，所以 open 阶段必须清一次。
                val inCleared = clearHaltCompat(connection, bulkIn.address)
                val outCleared = clearHaltCompat(connection, bulkOut.address)
                if (!inCleared || !outCleared) {
                    log("端点 HALT 清不掉（IN $inCleared，OUT $outCleared），继续试")
                }
                // 最后一道校验：数据端点必须真能读。claim 成功 + HALT 清掉都不够，
                // 接口还在内核驱动手里时这里会立刻失败，正好在 open 阶段就发现并重试。
                probeReadable(connection, bulkIn)?.let { throw IOException(it) }
                notification?.let {
                    // 手机切好后会在通知端点上报连接状态与速率；读掉一条，与实测通过的做法一致。读不到也不要紧。
                    connection.bulkTransfer(it, ByteArray(16), 16, NOTIFICATION_TIMEOUT_MS)
                }
                val layout = parameters
                    ?.takeIf { NtbOutLayout.isValid(it.outDivisor, it.outAlignment) }
                    ?.let { NtbOutLayout.of(it.outDivisor, it.outPayloadRemainder, it.outAlignment) }
                    ?: NtbOutLayout.DEFAULT
                val maxOut = parameters?.ntbOutMaxSize
                    ?.coerceIn(CdcNcm.MIN_NTB_SIZE.toLong(), 0xFFFFL)
                    ?.toInt()
                    ?: CdcNcm.MIN_NTB_SIZE
                val zlp = bulkOut.maxPacketSize.takeIf { it > 0 } ?: DEFAULT_ZLP_PACKET_SIZE
                log(
                    "USB 网卡就绪：每次接收 ${plan.receiveSize} 字节，出向上限 $maxOut 字节，$layout，" +
                        "数据口备用 $activeAlternate，端点包长 IN ${bulkIn.maxPacketSize} / OUT ${bulkOut.maxPacketSize}",
                )
                return NcmUsbLink(
                    connection, control, dataActive, bulkIn, bulkOut,
                    plan.receiveSize, layout, maxOut, zlp, activeAlternate, parameters,
                )
            } catch (e: IOException) {
                closeQuietly(connection, control, dataActive)
                throw e
            } catch (e: RuntimeException) {
                closeQuietly(connection, control, dataActive)
                throw IOException("打开 USB 网卡出错: ${e.javaClass.simpleName}", e)
            }
        }

        private fun readNtbParameters(connection: UsbDeviceConnection, controlId: Int, log: (String) -> Unit): NtbParameters? {
            val buffer = ByteArray(CdcNcm.NTB_PARAMETERS_LENGTH)
            val n = connection.controlTransfer(
                CdcNcm.REQUEST_TYPE_IN, CdcNcm.GET_NTB_PARAMETERS, 0, controlId,
                buffer, buffer.size, CONTROL_TIMEOUT_MS,
            )
            // 控制传输直接失败：接口还在内核驱动手里（或者设备已经不响应）。这里必须当失败，
            // 不能像解析失败那样退化成默认值——默认值能跑，但接口不是我们的，数据面一定读不到。
            if (n < 0) throw IOException("控制口读不到 NTB 参数（返回 $n），接口可能还被内核驱动占着")
            val parameters = try {
                NtbParameters.parse(buffer, maxOf(n, 0))
            } catch (e: MalformedMessageException) {
                log("读 NTB 参数失败（返回 $n），用默认值")
                return null
            }
            log(
                "NTB 参数：格式 0x${Integer.toHexString(parameters.formatsSupported)}，" +
                    "入向上限 ${parameters.ntbInMaxSize}，出向上限 ${parameters.ntbOutMaxSize}，" +
                    "出向对齐 ${parameters.outDivisor}/${parameters.outPayloadRemainder}/${parameters.outAlignment}",
            )
            if (!parameters.supportsNtb16) log("手机说不支持 NTB16，照常按 NTB16 收发")
            return parameters
        }

        private fun closeQuietly(connection: UsbDeviceConnection, vararg interfaces: UsbInterface) {
            try {
                for (iface in interfaces) connection.releaseInterface(iface)
            } catch (e: RuntimeException) {
                // 照样关连接。
            }
            connection.close()
        }
    }
}
