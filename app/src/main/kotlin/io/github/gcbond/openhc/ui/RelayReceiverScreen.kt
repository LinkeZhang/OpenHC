package io.github.gcbond.openhc.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * 接收模式首页（中转方案的车机瘦客户端入口）：
 * 显示与中转端的控制长连接状态、中转端连接页的标题/说明/错误（镜像）、二维码，以及连接按钮。
 *
 * 连接中（phase > 0）隐藏「快速连接/无线连接」，只留停止，避免重复点击。
 */
@Composable
internal fun RelayReceiverScreen(
    connected: Boolean,
    phase: Int,
    qr: String?,
    title: String?,
    detail: String?,
    notice: String?,
    wiredIp: String?,
    canControl: Boolean,
    onQuick: () -> Unit,
    onWireless: () -> Unit,
    onStop: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenUsbTether: () -> Unit,
) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Palette.Background)
            .padding(horizontal = 24.dp, vertical = 18.dp),
    ) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ActionButton("设置", onOpenSettings, kind = ActionKind.NORMAL)
                Spacer(Modifier.width(16.dp))
                Text("OpenHC · 接收模式", color = Palette.Text)
            }
            Spacer(Modifier.height(16.dp))
            CardBox(Modifier.fillMaxWidth().weight(1f)) {
                Column(
                    Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    IconTile(Glyphs.Wifi, large = true)
                    Spacer(Modifier.height(10.dp))
                    Text(title ?: "接收模式", color = Palette.Text)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        if (connected) "当前连接中转端：已连接" else "当前连接中转端：未连接",
                        color = if (connected) Palette.Text2 else Palette.Warn,
                    )
                    Text(
                        if (wiredIp != null) "本机有线 IP：$wiredIp" else "本机有线 IP：未就绪",
                        color = Palette.Muted,
                    )
                    if (wiredIp == null) {
                        ActionButton("打开 USB 共享设置", onOpenUsbTether, kind = ActionKind.NORMAL)
                    }
                    if (qr != null) {
                        Spacer(Modifier.height(12.dp))
                        QrCodeImage(qr, Modifier.size(240.dp))
                    }
                    detail?.takeIf { it.isNotBlank() }?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, color = Palette.Text2, textAlign = TextAlign.Center)
                    }
                    notice?.takeIf { it.isNotBlank() }?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, color = Palette.Warn, textAlign = TextAlign.Center)
                    }
                    Spacer(Modifier.height(16.dp))
                    if (phase == 0) {
                        if (canControl) {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                ActionButton("快速连接", onQuick, kind = ActionKind.PRIMARY)
                                ActionButton("无线连接", onWireless)
                            }
                        } else {
                            Text("在设置里填中转设备 IP 且与其同网段", color = Palette.Muted)
                        }
                    } else {
                        ActionButton("停止", onStop, kind = ActionKind.NORMAL)
                    }
                }
            }
        }
    }
}