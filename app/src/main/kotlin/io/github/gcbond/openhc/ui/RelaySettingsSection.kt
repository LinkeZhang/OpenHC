package io.github.gcbond.openhc.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.gcbond.openhc.settings.RelayPreferences
import io.github.gcbond.openhc.settings.WirelessPreferences

/**
 * 「连接方式」组里的一行：运行模式（车机 / 中转 / 接收）。
 *
 * - 车机：本机直接连手机投屏，原有行为；
 * - 中转：本机连手机，但本机不显示，把画面/声音经 TCP 转发给接收模式设备；
 * - 接收：本机作为瘦客户端，连中转设备收画面/声音。
 *
 * 切到「中转」时自动把无线方式切到「车机自带热点」（和安卓4一致），不用车主再单独选。
 * 切换后要重新连接才生效。
 */
@Composable
internal fun RelayModeSetting(onModeChanged: () -> Unit = {}) {
    val context = LocalContext.current
    var mode by remember(context) { mutableStateOf(RelayPreferences(context).mode) }
    val modes = listOf(RelayPreferences.MODE_CAR, RelayPreferences.MODE_RELAY, RelayPreferences.MODE_RECEIVER)
    CardChoiceRow(
        title = "运行模式",
        options = listOf(
            CardOption("车机", "本机连接手机，直接在本机投屏（默认）"),
            CardOption("中转", "本机连接手机，把画面和声音转给接收端，本机不显示"),
            CardOption("接收", "本机作为瘦客户端，接收中转端的画面和声音"),
        ),
        selected = modes.indexOf(mode).coerceAtLeast(0),
        description = "切换后需要重新连接；中转/接收用于两台设备协作。中转模式下无线方式固定用「车机自带热点」。",
    ) { index ->
        RelayPreferences(context).mode = modes[index]
        // 中转模式固定走车机自带热点（和安卓4一致）：手机加入车主热点，不再由车机开本地热点。
        if (modes[index] == RelayPreferences.MODE_RELAY) {
            WirelessPreferences(context).carHotspot = true
        }
        mode = modes[index]
        // 改了 WirelessPreferences 之后通知外面重读，下面「无线方式」的选中态才会立即跟着变。
        onModeChanged()
    }
}