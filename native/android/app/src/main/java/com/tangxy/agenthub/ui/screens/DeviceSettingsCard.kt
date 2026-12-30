package com.tangxy.agenthub.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.tangxy.agenthub.data.DeviceAdmin
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.MeInfo
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhBadge
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhSecondaryButton
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType
import kotlinx.coroutines.CancellationException
import androidx.compose.ui.unit.dp

/**
 * Settings card showing the current device from GET /hub/me (name / short id / expiry) and the
 * entry into the paired-devices management page.
 */
@Composable
fun DeviceSettingsCard(
    graph: AppGraph,
    host: HostEntry?,
    onOpenDevices: () -> Unit,
) {
    val c = AhTheme.colors
    val context = LocalContext.current
    var me by remember { mutableStateOf<MeInfo?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }

    LaunchedEffect(host?.id, host?.url, tick) {
        val h = host
        if (h == null) {
            me = null
            error = null
            loading = false
            return@LaunchedEffect
        }
        loading = true
        error = null
        try {
            me = graph.hubApi.me(h.url)
        } catch (e: CancellationException) {
            loading = false
            throw e
        } catch (e: Exception) {
            error = e.message ?: "读取设备信息失败"
        }
        loading = false
    }

    AhCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(AhSpace.s4), verticalArrangement = Arrangement.spacedBy(AhSpace.s1)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("当前设备", style = AhType.section, color = c.ink, modifier = Modifier.weight(1f))
                val m = me
                when {
                    m?.paired == true -> AhBadge("已配对", bg = c.tint, fg = c.signal)
                    m != null -> AhBadge("未配对", bg = c.warm, fg = c.warn)
                    loading -> AhBadge("读取中", bg = c.soft, fg = c.muted)
                }
            }
            if (host == null) {
                Text("还没有选择电脑", style = AhType.body, color = c.muted)
            } else {
                val m = me
                if (m?.paired == true) {
                    Text("设备名 · ${m.deviceName ?: "—"}", style = AhType.caption, color = c.muted)
                    Text(
                        "设备 ID · ${m.deviceId?.let { DeviceAdmin.shortId(it) } ?: "—"}",
                        style = AhType.caption,
                        color = c.muted,
                    )
                    Text(
                        "到期 · ${DeviceAdmin.formatTime(m.expiresAt)}",
                        style = AhType.caption,
                        color = c.muted,
                    )
                } else if (m != null) {
                    Text("设备尚未配对，请回到电脑列表用账号密码或配对码连接。", style = AhType.caption, color = c.muted)
                } else if (!loading && error == null) {
                    Text("暂无设备信息", style = AhType.caption, color = c.muted)
                }
                if (error != null) {
                    Text(error!!, style = AhType.caption, color = c.danger)
                }
            }
            Spacer(Modifier.height(AhSpace.s2))
            AhSecondaryButton(
                text = "配对设备",
                onClick = onOpenDevices,
                modifier = Modifier.fillMaxWidth(),
            )
            if (error != null) {
                TextButton(onClick = { tick++ }) {
                    Text("重试", style = AhType.ui, color = c.signal)
                }
            } else {
                Text(
                    "查看本机配对与到期时间；手机端只能撤销本机设备。",
                    style = AhType.time,
                    color = c.muted,
                )
            }
        }
    }
}
