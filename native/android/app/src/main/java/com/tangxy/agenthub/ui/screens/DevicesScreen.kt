package com.tangxy.agenthub.ui.screens

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.tangxy.agenthub.data.DeviceAdmin
import com.tangxy.agenthub.data.DeviceInfo
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.RevokeEffect
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhBadge
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhErrorBanner
import com.tangxy.agenthub.ui.components.AhScreenTopBar
import com.tangxy.agenthub.ui.components.AhSecondaryButton
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Paired devices page (GET /hub/devices). Mobile clients normally only receive themselves
 * ("其他设备请在电脑上管理"); local-admin sessions may return every device and each row can be
 * revoked individually after a confirmation dialog.
 */
@Composable
fun DevicesScreen(
    graph: AppGraph,
    host: HostEntry?,
    onBack: () -> Unit,
    onSelfRevoked: () -> Unit,
) {
    val c = AhTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var devices by remember { mutableStateOf<List<DeviceInfo>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    var pendingRevoke by remember { mutableStateOf<DeviceInfo?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var revokeError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(host?.id, host?.url, tick) {
        val h = host
        if (h == null) {
            loading = false
            devices = emptyList()
            error = null
            return@LaunchedEffect
        }
        loading = true
        error = null
        try {
            devices = graph.hubApi.devices(h.url)
        } catch (e: CancellationException) {
            loading = false
            throw e
        } catch (e: HubException) {
            error = e.message ?: "加载配对设备失败"
        } catch (e: Exception) {
            error = "加载配对设备失败，请检查网络"
        }
        loading = false
    }

    fun revoke(device: DeviceInfo) {
        val h = host ?: return
        if (busyId != null) return
        pendingRevoke = null
        busyId = device.id
        revokeError = null
        scope.launch {
            try {
                graph.hubApi.revokeDevice(h.url, device.id)
                when (DeviceAdmin.revokeEffect(device, true)) {
                    RevokeEffect.SelfRevoked -> {
                        // Self revoke: clear the device cookie, stop WS, then return to the host list.
                        graph.cookieStore.clearOrigin(h.url)
                        graph.sessionCacheStore.clearHost(h.id)
                        graph.clearPendingInboxHost(h.id)
                        graph.gatewayHub.disconnect()
                        graph.syncGatewayService(context)
                        busyId = null
                        Toast.makeText(context, "已撤销本机配对", Toast.LENGTH_SHORT).show()
                        onSelfRevoked()
                    }
                    RevokeEffect.RemovedOther -> {
                        busyId = null
                        Toast.makeText(context, "已撤销设备「${device.name}」", Toast.LENGTH_SHORT).show()
                        tick++
                    }
                    RevokeEffect.Failed -> busyId = null
                }
            } catch (e: CancellationException) {
                busyId = null
                throw e
            } catch (e: HubException) {
                busyId = null
                revokeError = e.message ?: "撤销失败"
            } catch (e: Exception) {
                busyId = null
                revokeError = "撤销失败，请检查网络后重试"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        AhScreenTopBar(
            title = "配对设备",
            onBack = onBack,
            actions = {
                TextButton(
                    onClick = { tick++ },
                    enabled = busyId == null && !loading,
                ) {
                    Text("刷新", style = AhType.ui, color = if (loading) c.muted else c.signal)
                }
            },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AhSpace.s4),
            verticalArrangement = Arrangement.spacedBy(AhSpace.s3),
        ) {
            if (host != null) {
                AhCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(AhSpace.s4)) {
                        Text(host.name, style = AhType.section, color = c.ink)
                        Spacer(Modifier.height(2.dp))
                        Text(host.url, style = AhType.code, color = c.ink)
                        Text("Profile · ${host.profile}", style = AhType.caption, color = c.muted)
                    }
                }
            }

            if (host == null) {
                Text("还没有选择电脑，请先返回电脑列表选择。", style = AhType.body, color = c.muted)
            } else {
                if (loading && devices.isEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.width(18.dp).height(18.dp),
                            color = c.signal,
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(AhSpace.s2))
                        Text("正在读取配对设备…", style = AhType.caption, color = c.muted)
                    }
                }

                if (error != null) {
                    AhErrorBanner(error!!)
                    AhSecondaryButton(
                        text = "重试",
                        onClick = { tick++ },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (revokeError != null) {
                    AhErrorBanner(revokeError!!)
                }

                if (!loading && error == null && devices.isEmpty()) {
                    Text("这台电脑上没有配对设备记录。", style = AhType.body, color = c.muted)
                }

                if (DeviceAdmin.isSelfOnly(devices)) {
                    AhCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(AhSpace.s3)) {
                            Text("其他设备请在电脑上管理", style = AhType.ui, color = c.ink)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "手机端只能看到并撤销本机设备；全部设备请在电脑上运行 python -m hermes_hub devices 或打开电脑端 Hub 查看。",
                                style = AhType.caption,
                                color = c.muted,
                            )
                        }
                    }
                }

                devices.forEach { device ->
                    DeviceRow(
                        device = device,
                        busy = busyId == device.id,
                        enabled = busyId == null,
                        onRevoke = { pendingRevoke = device },
                    )
                }

                Text(
                    "撤销后设备会立即断开连接；撤销本机后需要重新配对/登录才能继续使用。",
                    style = AhType.time,
                    color = c.muted,
                )
            }
        }
    }

    val target = pendingRevoke
    if (target != null) {
        AlertDialog(
            onDismissRequest = { if (busyId == null) pendingRevoke = null },
            containerColor = c.paper,
            title = {
                Text(if (target.self) "撤销本机配对" else "撤销设备", style = AhType.section, color = c.ink)
            },
            text = {
                Text(
                    if (target.self) {
                        "确定撤销「${target.name}」吗？撤销后本机会清除登录状态、断开连接，需要重新配对或登录才能继续使用。"
                    } else {
                        "确定撤销设备「${target.name}」吗？该设备会立即断开连接，需要重新配对才能访问这台电脑。"
                    },
                    style = AhType.body,
                    color = c.muted,
                )
            },
            confirmButton = {
                TextButton(onClick = { revoke(target) }) {
                    Text("撤销", style = AhType.ui, color = c.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRevoke = null }) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }
}

@Composable
private fun DeviceRow(
    device: DeviceInfo,
    busy: Boolean,
    enabled: Boolean,
    onRevoke: () -> Unit,
) {
    val c = AhTheme.colors
    AhCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(AhSpace.s4)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = device.name,
                    style = AhType.row,
                    color = c.ink,
                    modifier = Modifier.weight(1f),
                )
                if (device.self) {
                    AhBadge("本机", bg = c.tint, fg = c.signal)
                }
            }
            Spacer(Modifier.height(2.dp))
            Text("ID · ${DeviceAdmin.shortId(device.id)}", style = AhType.code, color = c.ink)
            Spacer(Modifier.height(2.dp))
            Text("创建 · ${DeviceAdmin.formatTime(device.created)}", style = AhType.caption, color = c.muted)
            Text("最近使用 · ${DeviceAdmin.formatTime(device.lastSeen)}", style = AhType.caption, color = c.muted)
            Text("到期 · ${DeviceAdmin.formatTime(device.expires)}", style = AhType.caption, color = c.muted)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onRevoke, enabled = enabled && !busy) {
                    Text(
                        text = if (busy) "撤销中…" else "撤销",
                        style = AhType.ui,
                        color = if (enabled && !busy) c.danger else c.muted,
                    )
                }
            }
        }
    }
}
