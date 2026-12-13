package io.github.gcbond.openhc.wireless

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import io.github.gcbond.openhc.platform.bluetooth.RfcommEndpoint
import io.github.gcbond.openhc.platform.bluetooth.RfcommClient
import io.github.gcbond.openhc.platform.bluetooth.RfcommEvents
import io.github.gcbond.openhc.platform.bluetooth.usb.UsbBluetoothStack
import io.github.gcbond.openhc.platform.bluetooth.usb.UsbHciTransport
import io.github.gcbond.openhc.settings.AppLog
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 外挂 USB 蓝牙的中枢：一个 USB dongle 只有一条 ACL 链路，无线会话却要开多个服务监听（FE35 控制、FE36 认证），
 * 所以这里把多个 [UsbRfcommEndpoint] 复用到同一个 [UsbBluetoothStack] 上。
 *
 * 进程内唯一（由 [WirelessController] 按需创建和持有）。同一时刻只服务一次无线连接：
 * 连接开始前 [start]，结束时 [stop]。
 *
 * 为什么需要它：安卓 4.4 车机内核没有蓝牙子系统，系统的 `BluetoothAdapter` 不可用；
 * 这里用应用自己驱动的 USB 蓝牙 dongle 顶替（见 [UsbBluetoothStack]）。
 */
internal class UsbBluetoothHub(
    private val context: Context,
    private val log: (String) -> Unit,
) {

    private val lock = Any()

    @Volatile
    private var stack: UsbBluetoothStack? = null

    /** 服务 UUID → 监听它的 endpoint。 */
    private val endpoints = ConcurrentHashMap<UUID, UsbRfcommEndpoint>()

    /** 服务 UUID → 服务通道号（SDP 登记顺序决定，从 1 起）。 */
    private val uuidChannels = ConcurrentHashMap<UUID, Int>()

    /** 已经通知「就绪」的回调（设备打开、SDP 登记完之后）。 */
    private val readyCallbacks = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    private var ready = false

    @Volatile
    var localAddress: String = ""
        private set

    /**
     * 本次连接的 6 位连接码，作为 legacy 配对时的 PIN 用。
     *
     * Mate 40 这类手机不主动发起 SSP，控制器会退化成 legacy PIN 配对（EVT 0x16），
     * 手机期待输入的 PIN 就是扫码拿到的连接码。会话层在 PairingReady 时设进来。
     */
    var pairingPin: String?
        get() = stack?.pairingPin
        set(value) {
            stack?.pairingPin = value
        }

    @Volatile
    private var lastError: String? = null

    /** 找车机上插着的蓝牙 dongle；没有返回 null。 */
    fun findDongle(): UsbDevice? {
        val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        return usb.deviceList.values.firstOrNull { UsbHciTransport.findHciInterface(it) != null }
    }

    /** 弹 USB 授权框，授权后重新走 start。 */
    private fun requestPermissionThen(
        usb: UsbManager,
        device: UsbDevice,
        onReady: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val action = context.packageName + ".openhc.USB_BT_PERMISSION"
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                try {
                    context.unregisterReceiver(this)
                } catch (e: Exception) {
                    // 忽略
                }
                if (intent?.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) == true) {
                    start(device, emptyList(), onReady, onError)
                } else {
                    onError("USB 蓝牙授权被拒绝")
                }
            }
        }
        val filter = android.content.IntentFilter(action)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        val flags = if (android.os.Build.VERSION.SDK_INT >= 31) {
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE
        } else {
            android.app.PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = android.app.PendingIntent.getBroadcast(
            context, 0, android.content.Intent(action).setPackage(context.packageName), flags,
        )
        log("请求 USB 蓝牙授权")
        usb.requestPermission(device, pi)
    }

    /**
     * 用 [device] 启动蓝牙栈（要求已拿到 USB 授权）。[services] 是要登记的服务（UUID + 名字）。
     * 栈在后台初始化，就绪后 [onReady] 会被调用（如果已经就绪则立即调用）。
     */
    fun start(device: UsbDevice, services: List<UsbBluetoothStack.ServiceSpec>, onReady: () -> Unit, onError: (String) -> Unit) {
        synchronized(lock) {
            if (stack != null) {
                if (ready) onReady() else readyCallbacks += onReady
                return
            }
            val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            if (usb == null) {
                onError("没有 USB 服务")
                return
            }
            if (!usb.hasPermission(device)) {
                // 弹系统授权框，结果回来再启动。
                requestPermissionThen(usb, device, onReady, onError)
                return
            }
            val s = UsbBluetoothStack(usb, device, LOCAL_NAME, LinkKeyPrefs(context)) { msg -> log(msg) }
            // 通道号必须和手机预期一致，否则手机建完一条通道就不再往下走。
            //
            // 实测（两条成功路径，通道号完全相同）：
            //   原生 rk3399 系统蓝牙（rk_native2.cfa）：FE35 控制服务 → 通道 4，FE36 认证服务 → 通道 7
            //   377 走系统蓝牙（nat2.txt）：FE35 → 通道 4，FE36 → 通道 7
            //   外挂 dongle（377/378）：按登记顺序 1 / 2 → 认证通过后手机 9 秒零字节直接 DISC
            // 手机对这两个服务用的通道号是固定的，SDP 里报别的号（哪怕报 3 条）它也不认。
            for (spec in services) {
                s.serviceNames[spec.uuid] = spec.name
                if (!uuidChannels.containsKey(spec.uuid)) {
                    uuidChannels[spec.uuid] = PREFERRED_CHANNELS[spec.uuid] ?: nextFreeChannel()
                }
            }
            stack = s
            readyCallbacks += onReady
            val events = object : UsbBluetoothStack.Events {
                override fun onReady(localAddress: String) {
                    this@UsbBluetoothHub.localAddress = localAddress
                    ready = true
                    log("USB 蓝牙就绪，本机地址 $localAddress")
                    // 登记服务，进入等手机连的状态（此时 serviceNames 可能还空，后续 endpoint() 会增量补）。
                    s.listen(uuidChannels.toMap())
                    // 通知已登记的 endpoint：通道号已定，可以报给监听方了。
                    for (ep in endpoints.values) ep.onStackReady()
                    val cbs = readyCallbacks.toList()
                    readyCallbacks.clear()
                    for (cb in cbs) {
                        try {
                            cb()
                        } catch (e: Exception) {
                            log("就绪回调出错：${e.message}")
                        }
                    }
                }

                override fun onPeerConnected(address: String) {
                    log("手机蓝牙连上来了：${mask(address)}")
                    for (ep in endpoints.values) ep.onPeerConnected(address)
                }

                override fun onChannelOpened(channel: Int, uuid: UUID?) {
                    if (uuid != null) endpoints[uuid]?.onChannelOpened(channel)
                }

                override fun onChannelData(channel: Int, data: ByteArray) {
                    for (ep in endpoints.values) if (ep.channel == channel) ep.onChannelData(data)
                }

                override fun onChannelClosed(channel: Int) {
                    for (ep in endpoints.values) if (ep.channel == channel) ep.onChannelClosed()
                }

                override fun onError(message: String) {
                    lastError = message
                    log("USB 蓝牙：$message")
                    for (ep in endpoints.values) ep.onStackError(message)
                }
            }
            s.open(events)
        }
    }

    /** 要登记的服务（UUID → 名字），endpoint() 会往里加。 */
    private val serviceNames = ConcurrentHashMap<UUID, String>()

    /** 栈是否已经在跑（启动过、还没停）。 */
    val running: Boolean get() = stack != null

    /**
     * 登记一个监听 FE35/FE36 的 endpoint；重复登记同一个 UUID 返回已有实例。
     * 首次登记时按 [PREFERRED_CHANNELS] 分配通道号（没有偏好才挑空号），并增量登记到栈的 SDP。
     */
    fun endpoint(uuid: UUID, serviceName: String): UsbRfcommEndpoint = synchronized(lock) {
        serviceNames[uuid] = serviceName
        val ep = endpoints.getOrPut(uuid) { UsbRfcommEndpoint(uuid, serviceName, this) }
        if (!uuidChannels.containsKey(uuid)) {
            val ch = PREFERRED_CHANNELS[uuid]?.takeIf { !uuidChannels.containsValue(it) } ?: nextFreeChannel()
            uuidChannels[uuid] = ch
            // 栈已在跑：把这条服务增量登记进 SDP，手机才查得到。
            stack?.listen(mapOf(uuid to ch))
            // 已就绪则把通道号报给 endpoint。
            if (ready) ep.onStackReady()
        }
        ep
    }

    /** 1..30 里没被占用的最小通道号。 */
    private fun nextFreeChannel(): Int {
        val used = uuidChannels.values.toSet()
        var ch = 1
        while (ch in used) ch++
        return ch
    }

    /** 这个 UUID 的服务通道号；还没分配返回 0。 */
    fun channelOf(uuid: UUID): Int = uuidChannels[uuid] ?: 0

    internal fun write(channel: Int, data: ByteArray) {
        stack?.write(channel, data)
    }

    internal fun closeChannel(channel: Int) {
        stack?.closeChannel(channel)
    }

    internal fun stackReady(): Boolean = ready

    /** 客户端（车机主动连）那条连接对应的 endpoint，按地址记。 */
    private val clients = ConcurrentHashMap<String, UsbRfcommClient>()

    /** 让栈去连对端手机，连上后按 [uuid] 查 SDP、建 RFCOMM。 */
    internal fun connect(address: String, uuid: UUID) {
        stack?.connect(address, uuid)
    }

    internal fun registerClient(address: String, client: UsbRfcommClient) {
        clients[address] = client
    }

    internal fun writeClient(address: String, data: ByteArray) {
        stack?.writeClient(data)
    }

    internal fun closeClient(address: String) {
        clients.remove(address)
        stack?.closeClient()
    }

    fun stop() {
        synchronized(lock) {
            ready = false
            readyCallbacks.clear()
            endpoints.clear()
            stack?.close()
            stack = null
            localAddress = ""
        }
    }

    private fun mask(address: String): String =
        if (address.length >= 5) address.substring(0, 5) + ":…" else address

    internal companion object {
        const val LOCAL_NAME = "OpenHC"

        /**
         * 服务 UUID → 固定通道号。
         *
         * 依据两条实测成功路径（原生 rk3399 系统蓝牙、377 走系统蓝牙），它们都是 FE35 → 4、FE36 → 7。
         * 外挂 dongle 原来按登记顺序给 1 / 2，手机认证通过后就不再往下走（9 秒零字节直接 DISC）。
         */
        private val PREFERRED_CHANNELS: Map<UUID, Int> = mapOf(
            UUID.fromString("0000FE35-0000-1000-8000-00805F9B34FB") to 4,
            UUID.fromString("0000FE36-0000-1000-8000-00805F9B34FB") to 7,
        )
    }
}

/**
 * 把 [UsbBluetoothHub] 的一条服务通道包装成 [RfcommEndpoint]，让无线会话的代码不用关心底层是系统蓝牙还是 USB 蓝牙。
 *
 * 行为和 [io.github.gcbond.openhc.platform.bluetooth.RfcommServer] 对齐：
 * `start()` → 栈就绪后 `onListening(channel)` → 手机连上 `onAccepted` → `onData`… → `onClosed`。
 */
internal class UsbRfcommEndpoint(
    private val uuid: UUID,
    private val serviceName: String,
    private val hub: UsbBluetoothHub,
) : RfcommEndpoint {

    private var events: RfcommEvents? = null

    /** 栈分配的服务通道号（SDP 登记顺序决定）。 */
    @Volatile
    var channel: Int = 0
        private set

    @Volatile
    private var accepted = false

    /**
     * 监听已关：不再接受新连接。**必须和连接关闭分开记**。
     *
     * [io.github.gcbond.openhc.wireless.WirelessPlatformExecutor] 把「监听」和「它接受的那条连接」
     * 记在同一个 [UsbRfcommEndpoint] 对象上（`listeners[id]` 与 `connections[acceptId]` 是同一个实例），
     * 而无线会话在认证子通道连上后马上 `close(authListener)` + `close(controlListener)` 撤掉两条监听。
     * 若监听关闭就把整个对象标成 closed，正在跑的控制通道会跟着哑掉：手机后续发来的 nearby 数据被
     * [onChannelData] 丢掉、我们的应答被 [write] 丢掉。
     *
     * 金标准（TNT go 系统蓝牙，btsnoop 491 条记录）印证了控制通道必须活着：
     * 认证通道（DLCI 16）跑完 HiChain 三轮之后，控制通道（DLCI 14）还在继续交换 nearby 帧
     * （第 471~477 条），最后才由手机依次 DISC 掉两条 DLC 和复用器。
     */
    @Volatile
    private var listenerClosed = false

    /** 连接已关：读写都不再放行。 */
    @Volatile
    private var closed = false

    fun bind(events: RfcommEvents) {
        this.events = events
    }

    override fun start() {
        val ev = events ?: return
        if (listenerClosed || closed) return
        if (hub.stackReady()) {
            // 通道号已由 hub 按登记顺序分配好，直接报出去（手机靠它建 RFCOMM）。
            channel = hub.channelOf(uuid)
            ev.onListening(channel)
        }
        // 未就绪时什么都不做：hub 就绪后由 onReady 推过来（见 hub 的 onReady → endpoint.onStackReady）。
    }

    /** 栈刚就绪（hub 调）：把通道号报给监听方。 */
    fun onStackReady() {
        if (listenerClosed || closed) return
        val ev = events ?: return
        if (channel == 0) channel = hub.channelOf(uuid)
        if (channel != 0) ev.onListening(channel)
    }

    override fun write(bytes: ByteArray) {
        if (closed || channel == 0) return
        hub.write(channel, bytes)
    }

    override fun closeListener() {
        // 栈的 SDP 记录是整批登记的，单个 endpoint 关闭不撤 SDP；只标记不再接受新连接。
        // 已经接受的那条连接继续可用（见 [listenerClosed] 的说明）。
        listenerClosed = true
    }

    override fun closeConnection() {
        closed = true
        if (channel != 0) hub.closeChannel(channel)
        accepted = false
    }

    // ---------------------------------------------------------------- hub 回调

    fun onPeerConnected(address: String) {
        // 手机连上来的消息在通道建立之前就到；真正的 onAccepted 在 onChannelOpened 之后。
    }

    fun onChannelOpened(ch: Int) {
        channel = ch
        if (closed) return
        val ev = events ?: return
        if (!accepted) {
            accepted = true
            ev.onAccepted("")
        }
    }

    fun onChannelData(data: ByteArray) {
        if (closed) return
        events?.onData(data)
    }

    fun onChannelClosed() {
        if (closed) return
        events?.onClosed()
    }

    fun onStackError(message: String) {
        if (closed) return
        events?.onConnectionError(message)
    }
}

/**
 * 用外挂 USB 蓝牙做「车机主动连手机」的 RFCOMM 客户端，包装成 [RfcommEndpoint]。
 *
 * 和 [io.github.gcbond.openhc.platform.bluetooth.RfcommClient] 对齐：`start()` 后由栈去连，
 * 连上回调 `onConnected`，数据 `onData`…，断开 `onClosed`。
 *
 * 说明：这套栈的「主动连」只支持按 UUID 查 SDP（不按固定通道号直连）。车机回连手机的场景手机侧
 * 一般都登记了 SDP，够用；真遇到按通道号直连才行的手机，后续在栈里补按通道号建 RFCOMM 即可。
 */
internal class UsbRfcommClient(
    private val hub: UsbBluetoothHub,
    private val address: String,
    private val uuid: UUID,
    private val events: RfcommClient.Events,
    private val threadName: String,
) : RfcommEndpoint {

    @Volatile
    private var closed = false

    @Volatile
    private var connected = false

    override fun start() {
        if (closed) return
        if (!hub.stackReady()) {
            events.onConnectFailed("USB 蓝牙还没就绪")
            return
        }
        hub.connect(address, uuid)
    }

    override fun write(bytes: ByteArray) {
        if (closed || !connected) return
        // 客户端用的通道号由 SDP 查询结果决定，栈内部处理；这里交给 hub 按地址写。
        hub.writeClient(address, bytes)
    }

    override fun closeListener() = Unit

    override fun closeConnection() {
        closed = true
        hub.closeClient(address)
    }

    /** hub 回调：连上了。 */
    fun onConnected() {
        if (closed) return
        connected = true
        events.onConnected()
    }

    fun onData(data: ByteArray) {
        if (closed) return
        events.onData(data)
    }

    fun onClosed() {
        if (closed) return
        connected = false
        events.onClosed()
    }

    fun onError(message: String) {
        if (closed) return
        if (connected) events.onConnectionError(message) else events.onConnectFailed(message)
    }
}

/**
 * 把链路密钥存到 SharedPreferences，让配对结果跨进程重启有效。
 *
 * 【为什么必须持久化】对照系统蓝牙成功会话（TNT go，安卓 9，btsnoop 金标准）：
 * 手机之所以发 `EVT 0x17 Link Key Request` 而不是重新配对，是因为对端在
 * `bt_config.conf` 里存着这台手机的 link key。有密钥时控制器直接走
 * 「回 0x040B → 自己加密」的快速路径，全程无 PIN/SSP 交互。
 *
 * 我们的用户态栈原来把密钥放在内存 map 里，进程重启就丢，于是每次都是全新配对，
 * 每次都被推进 legacy PIN 分支，永远拿不到加密链路。
 */
internal class LinkKeyPrefs(private val context: Context) : UsbBluetoothStack.LinkKeyStore {

    private val prefs by lazy {
        context.applicationContext.getSharedPreferences("usb_bt_link_keys", Context.MODE_PRIVATE)
    }

    override fun load(address: String): ByteArray? {
        val text = prefs.getString(key(address), null) ?: return null
        return hexToBytes(text)
    }

    override fun save(address: String, key: ByteArray) {
        prefs.edit().putString(key(address), bytesToHex(key)).apply()
    }

    override fun remove(address: String) {
        prefs.edit().remove(key(address)).apply()
    }

    private fun key(address: String) = "lk:" + address.uppercase()

    private fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private fun hexToBytes(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            val hi = hexValue(text[i * 2]) ?: return null
            val lo = hexValue(text[i * 2 + 1]) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hexValue(c: Char): Int? = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> null
    }

    private companion object {
        const val HEX = "0123456789ABCDEF"
    }
}
