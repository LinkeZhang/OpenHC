package io.github.gcbond.openhc.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gcbond.openhc.relay.RelayDiscovery

/**
 * 中转模式首页：空闲时扫描/勾选接收端并开始连接；投屏中显示「中转中」，本机不显示画面。
 * 已就绪的有线 IP 会显示出来，便于确认与接收端同网段。
 */
@Composable
internal fun RelayTransmitterScreen(
    receivers: List<RelayDiscovery.ReceiverInfo>,
    scanning: Boolean,
    selectedIp: String?,
    phase: Int,
    wiredIp: String?,
    onScan: () -> Unit,
    onSelect: (RelayDiscovery.ReceiverInfo) -> Unit,
    onStart: () -> Unit,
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
                Text("OpenHC · 中转模式", color = Palette.Text)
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
                    if (phase == 4) {
                        Text("中转中", color = Palette.Text)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "画面与声音已转发到接收端" + (selectedIp?.let { "（$it）" } ?: "") + "，本机不显示画面。",
                            color = Palette.Text2,
                        )
                        Spacer(Modifier.height(16.dp))
                        ActionButton("停止", onStop, kind = ActionKind.NORMAL)
                    } else {
                        Text(if (phase > 0) "连接中…" else "中转模式", color = Palette.Text)
                        Spacer(Modifier.height(8.dp))
                        Text("扫描并勾选一台接收设备，再点「开始连接」", color = Palette.Text2)
                        Text(
                            if (wiredIp != null) "有线已就绪：$wiredIp" else "有线未就绪：USB 直连请在系统里开启「USB 共享网络」",
                            color = if (wiredIp != null) Palette.Text2 else Palette.Warn,
                        )
                        if (wiredIp == null) {
                            ActionButton("打开 USB 共享设置", onOpenUsbTether, kind = ActionKind.NORMAL)
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            ActionButton(if (scanning) "扫描中…" else "扫描", onScan, enabled = !scanning)
                            ActionButton(
                                "开始连接",
                                onStart,
                                kind = ActionKind.PRIMARY,
                                enabled = selectedIp != null && phase == 0,
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        if (receivers.isEmpty()) {
                            Text(if (scanning) "正在扫描…" else "未发现接收设备", color = Palette.Muted)
                        } else {
                            for (r in receivers) {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable { onSelect(r) }
                                        .padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(if (r.ip == selectedIp) "✓" else " ", color = Palette.Accent)
                                    Spacer(Modifier.width(8.dp))
                                    Text("${r.name}  ${r.ip}  ${r.width}x${r.height}", color = Palette.Text2)
                                }
                            }
                        }
                        if (phase > 0) {
                            Spacer(Modifier.height(8.dp))
                            ActionButton("停止", onStop, kind = ActionKind.NORMAL)
                        }
                    }
                }
            }
        }
    }
}