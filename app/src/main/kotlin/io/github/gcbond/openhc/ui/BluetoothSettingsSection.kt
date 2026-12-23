package io.github.gcbond.openhc.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.BluetoothAddressCandidate
import io.github.gcbond.openhc.connection.BluetoothAddressPolicy
import io.github.gcbond.openhc.connection.BluetoothSource
import io.github.gcbond.openhc.settings.AppSettings

/**
 * 「连接方式」组里的车机蓝牙地址：一行「车机蓝牙地址 [当前地址 ›]」，说明里写来源；点它在下面展开手动填写（保存、清除）。
 * 没取到地址时一进来就是展开的。
 */
@Composable
internal fun BluetoothAddressSection(
    settings: AppSettings,
    systemBluetoothAddress: String?,
    onReadCandidates: () -> List<BluetoothAddressCandidate>,
) {
    var savedManual by remember { mutableStateOf(settings.manualBluetoothAddress) }
    var manualText by remember { mutableStateOf(savedManual ?: "") }
    var systemAddress by remember { mutableStateOf(systemBluetoothAddress) }
    val current = BluetoothAddressPolicy.choose(systemAddress, savedManual)
    var editing by rememberSaveable { mutableStateOf(current.source == BluetoothSource.UNAVAILABLE) }
    // 点「自动读取」之后的结果：读到的全部候选值，以及是读到了还是没读到。
    var readResult by remember { mutableStateOf<ReadResult?>(null) }
    var candidates by remember { mutableStateOf<List<BluetoothAddressCandidate>>(emptyList()) }

    val address = current.address
    ValueRow(
        title = stringResource(R.string.settings_bt),
        summary = stringResource(R.string.settings_bt_summary),
        value = address ?: stringResource(R.string.settings_bt_value_missing),
        description = when (current.source) {
            BluetoothSource.SYSTEM_PROPERTY -> stringResource(R.string.settings_bt_current_property, address ?: "")
            BluetoothSource.MANUAL -> stringResource(R.string.settings_bt_current_manual, address ?: "")
            BluetoothSource.UNAVAILABLE -> stringResource(R.string.settings_bt_current_unavailable)
        } + "\n" + stringResource(R.string.settings_bt_hint),
        valueColor = if (address == null) Palette.Warn else Palette.Text,
        monospace = address != null,
    ) { editing = !editing }
    if (!editing) return

    GroupRow(spacing = 8.dp) {
        val normalized = BluetoothAddressPolicy.normalize(manualText)
        val invalid = manualText.isNotBlank() && normalized == null
        OutlinedTextField(
            value = manualText,
            onValueChange = { manualText = it },
            label = { Text(stringResource(R.string.settings_bt_manual_label)) },
            isError = invalid,
            supportingText = if (invalid) {
                { Text(stringResource(R.string.settings_bt_invalid)) }
            } else {
                null
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionButton(
                stringResource(R.string.action_save),
                onClick = {
                    settings.manualBluetoothAddress = normalized
                    savedManual = normalized
                    manualText = normalized ?: ""
                },
                kind = ActionKind.PRIMARY,
                enabled = normalized != null && normalized != savedManual,
            )
            ActionButton(
                stringResource(R.string.action_clear),
                onClick = {
                    settings.manualBluetoothAddress = null
                    savedManual = null
                    manualText = ""
                },
                enabled = savedManual != null,
            )
        }
        // 从系统读一次：把读到的所有候选值都列出来，车主对着「关于本机」挑正确的那个。
        // 只给一个值是不够的——厂商属性里可能存着别的设备的地址，猜错时反而更难查。
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionButton(
                stringResource(R.string.action_read_bt_address),
                onClick = {
                    val found = onReadCandidates()
                    candidates = found
                    val usable = found.filter { it.usable }
                    systemAddress = usable.firstOrNull()?.address
                    readResult = if (found.isEmpty()) {
                        ReadResult.NotFound
                    } else {
                        // 只有一个可用值时直接填进去，省一次点击；多个时让车主自己挑。
                        if (usable.size == 1) manualText = usable.first().address
                        ReadResult.Found
                    }
                },
            )
        }
        when (readResult) {
            ReadResult.NotFound -> Text(
                stringResource(R.string.settings_bt_read_not_found),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Warn,
            )
            ReadResult.Found -> {
                Text(
                    stringResource(R.string.settings_bt_read_verify),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Warn,
                )
                for (candidate in candidates) {
                    val selected = candidate.usable && BluetoothAddressPolicy.normalize(manualText) == candidate.address
                    val label = when {
                        !candidate.usable -> R.string.settings_bt_candidate_unusable
                        selected -> R.string.settings_bt_candidate_selected
                        else -> R.string.settings_bt_candidate
                    }
                    Text(
                        stringResource(label, candidate.address, candidate.source),
                        style = MaterialTheme.typography.bodySmall,
                        color = when {
                            !candidate.usable -> Palette.Muted
                            selected -> Palette.On
                            else -> Palette.Text
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            // 不可用的值（占位值、格式不对）只展示不填，免得填进去又被判无效。
                            .clickable(enabled = candidate.usable) { manualText = candidate.address }
                            .padding(vertical = 4.dp),
                    )
                }
            }
            null -> Unit
        }
    }
}

/** 点「自动读取」的结果。 */
private sealed class ReadResult {
    object Found : ReadResult()
    object NotFound : ReadResult()
}
/**
 * 「蓝牙选项」整组：蓝牙适配器（本机/外置）二选一，按选择展示对应功能。
 *
 * - 本机（车机）蓝牙：车机蓝牙地址、蓝牙自检、车机主动回连、补全手机蓝牙配对；
 * - 外置（USB）蓝牙：状态、初始化/停止、名称、可被发现、已配对设备、控制器信息。
 *
 * 外置蓝牙由 [io.github.gcbond.openhc.usb.UsbBluetooth] 驱动插在 USB 口上的 CSR8510 类接收器，
 * 完全绕开系统的 BluetoothAdapter（系统蓝牙是厂商私有的、应用层开不了 RFCOMM 监听时用这条）。
 *
 * [external] 用本地状态而不是直接读 settings：切到外置要立即出下面的面板，不能等退出设置重进。
 */
@Composable
internal fun BluetoothAdapterSection(
    settings: AppSettings,
    systemBluetoothAddress: String?,
    onReadCandidates: () -> List<BluetoothAddressCandidate>,
    onReconnectPhone: (String) -> Unit,
) {
    val context = LocalContext.current
    val usb = io.github.gcbond.openhc.usb.UsbBluetooth
    // 操作后重画：UsbBluetooth 是普通 object，没有可观察状态。
    var tick by remember { mutableStateOf(0) }
    var external by remember { mutableStateOf(settings.externalBluetooth) }
    val running = usb.isReady()

    ChoiceRow(
        title = "蓝牙适配器",
        options = listOf("本机（车机）蓝牙", "外置（USB）蓝牙"),
        selected = if (external) 1 else 0,
        description = "默认用本机（车机）蓝牙。系统蓝牙用不了时（如车机内核没有蓝牙），" +
            "OpenHC 自己驱动插在 USB 口上的接收器。切换后重新点「开始连接」生效。",
        onSelect = { index ->
            val useUsb = index == 1
            if (useUsb != external) {
                // 先改本地状态，界面立即切过去；再落设置、启停外置栈。
                external = useUsb
                settings.externalBluetooth = useUsb
                // 两颗控制器地址和配对关系都不同：清掉旧通道的连接记录，信任库按手机身份保留。
                usb.forgetSavedConnections(context)
                if (useUsb) {
                    usb.enable(context) { ok ->
                        if (!ok) android.widget.Toast.makeText(context, usb.status, android.widget.Toast.LENGTH_LONG).show()
                        tick++
                    }
                } else {
                    usb.stop()
                }
                tick++
            }
        },
    )

    if (!external) {
        BluetoothAddressSection(settings, systemBluetoothAddress, onReadCandidates)
        BluetoothSelfTestRow()
        ReconnectPhoneRow(onReconnectPhone)
        LePairingSetting()
        return
    }
    // 读到 tick 只为让 Compose 在操作后重组。
    @Suppress("UNUSED_VARIABLE")
    val redraw = tick

    val status = if (usb.busy) "正在初始化…" else usb.status
    GroupRow(spacing = 6.dp) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "外置（USB）蓝牙状态",
                    style = UiType.rowTitle(LocalCompact.current),
                    color = Palette.Text,
                )
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (running) Palette.On else Palette.Warn,
                )
                if (!running) {
                    Text(
                        "还未就绪，当前仍走本机蓝牙",
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.Muted,
                    )
                }
            }
            ActionButton(
                text = if (running) "停止" else "初始化",
                kind = if (running) ActionKind.DANGER else ActionKind.PRIMARY,
                enabled = !usb.busy,
                onClick = {
                    if (running) {
                        usb.stop()
                    } else {
                        usb.enable(context) { ok ->
                            if (!ok) android.widget.Toast.makeText(context, usb.status, android.widget.Toast.LENGTH_LONG).show()
                            tick++
                        }
                    }
                    tick++
                },
            )
            ActionButton(text = "刷新", onClick = { tick++ })
        }
    }
    if (!running) return

    // 外置接收器的蓝牙名称：手机蓝牙设置里看到的就是它，广播/二维码里也用这个名字。
    var nameText by remember { mutableStateOf(settings.usbBluetoothName) }
    GroupRow(spacing = 8.dp) {
        RowHeader(
            "外置（USB）蓝牙名称",
            "手机蓝牙设置里显示的名称，广播和二维码里也用它。改完需要点保存。",
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                value = nameText,
                onValueChange = { if (it.length <= 32) nameText = it },
                label = { Text("名称") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            ActionButton(
                text = "保存",
                kind = ActionKind.PRIMARY,
                enabled = nameText != settings.usbBluetoothName,
                onClick = {
                    val typed = nameText.trim()
                    settings.usbBluetoothName = typed
                    nameText = typed
                    val renamed = usb.rename(typed)
                    android.widget.Toast.makeText(
                        context,
                        if (renamed) "已改名为 ${typed.ifEmpty { "OpenHC" }}" else "改名失败（栈未就绪）",
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                    tick++
                },
            )
        }
    }

    SwitchRow(
        title = "可被附近的设备发现为“${settings.usbBluetoothName.ifBlank { "OpenHC" }}”",
        checked = settings.usbBluetoothDiscoverable,
        description = if (settings.usbBluetoothDiscoverable) "手机可以在蓝牙设置里搜到接收器" else "接收器不对外广播",
        onCheckedChange = { on ->
            settings.usbBluetoothDiscoverable = on
            usb.setDiscoverable(on)
            tick++
        },
    )

    // 已配对设备：外置 dongle 自己存的链路密钥（系统「已配对设备」列表里看不到这些）。
    val phones = usb.pairedAddresses(context)
    if (phones.isEmpty()) {
        ValueRow(
            title = "已配对设备",
            value = "还没有",
            description = "还没有和这颗接收器配对过的手机",
            showChevron = false,
        )
    } else {
        GroupRow(spacing = 6.dp) {
            RowHeader(
                "已配对设备",
                "和这颗接收器配对过的手机：点「连接」直接拨它，点「删除」清除配对和本地密钥。",
            )
            for (address in phones) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        address,
                        style = UiType.value(LocalCompact.current),
                        color = Palette.Text,
                        modifier = Modifier.weight(1f),
                    )
                    // 和「车机主动连接」同一个动作：直接拨这台手机，不用扫码。
                    ActionButton(
                        text = "连接",
                        kind = ActionKind.PRIMARY,
                        onClick = { onReconnectPhone(address) },
                    )
                    ActionButton(
                        text = "删除",
                        kind = ActionKind.DANGER,
                        onClick = {
                            usb.unpair(context, address)
                            android.widget.Toast.makeText(
                                context,
                                "已删除配对和本地密钥：$address",
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                            tick++
                        },
                    )
                }
            }
        }
    }

    ValueRow(
        title = "USB 接收器",
        value = usb.dongleText
            ?: io.github.gcbond.openhc.platform.usbbt.UsbBtDongles.find(context)?.describe()
            ?: "未找到 USB 蓝牙接收器",
        showChevron = false,
    )
    ValueRow(
        title = "蓝牙地址",
        value = usb.bdAddress ?: "未就绪（初始化时自动读取）",
        monospace = usb.bdAddress != null,
        showChevron = false,
    )
    usb.info?.let { info ->
        ValueRow(
            title = "控制器",
            value = "${usb.hciVersionText(info.hciVersion)} / ${usb.manufacturerText(info.manufacturer)} / ACL ${info.aclMtu}",
            showChevron = false,
        )
    }
}
