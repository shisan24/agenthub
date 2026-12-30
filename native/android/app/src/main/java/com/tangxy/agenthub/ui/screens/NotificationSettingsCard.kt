package com.tangxy.agenthub.ui.screens

import android.Manifest
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.NotificationTargets
import com.tangxy.agenthub.notify.NotificationCenter
import com.tangxy.agenthub.notify.NotificationPermission
import com.tangxy.agenthub.notify.NotificationPermissionStatus
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhBadge
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhPrimaryButton
import com.tangxy.agenthub.ui.components.AhSecondaryButton
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType

/** Settings card: notification permission status/request/settings, preference switches, logout. */
@Composable
fun NotificationSettingsCard(
    graph: AppGraph,
    host: HostEntry?,
    onLoggedOut: () -> Unit,
) {
    val c = AhTheme.colors
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var state by remember { mutableStateOf(NotificationPermission.read(context)) }
    fun refresh() {
        state = NotificationPermission.read(context)
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        refresh()
        Toast.makeText(
            context,
            if (granted) "通知权限已开启" else "未获得通知权限，可在系统设置中开启",
            Toast.LENGTH_SHORT,
        ).show()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var promptOn by remember { mutableStateOf(graph.localStore.get(NotificationCenter.KEY_PROMPT)?.trim() != "0") }
    var doneOn by remember { mutableStateOf(graph.localStore.get(NotificationCenter.KEY_DONE)?.trim() != "0") }
    var keepAliveOn by remember { mutableStateOf(graph.keepAliveEnabled) }
    var confirmLogout by remember { mutableStateOf(false) }

    AhCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(AhSpace.s4)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("通知", style = AhType.section, color = c.ink, modifier = Modifier.weight(1f))
                val (bg, fg) = when (state.status) {
                    NotificationPermissionStatus.ALLOWED -> c.tint to c.signal
                    NotificationPermissionStatus.NOT_GRANTED -> c.warm to c.warn
                    NotificationPermissionStatus.SYSTEM_OFF -> c.cut to c.danger
                }
                AhBadge(state.status.label, bg = bg, fg = fg)
            }
            Spacer(Modifier.height(AhSpace.s2))
            Text(
                text = when (state.status) {
                    NotificationPermissionStatus.ALLOWED -> "审批、澄清与回复完成会在应用后台时提醒；锁屏隐藏内容。"
                    NotificationPermissionStatus.NOT_GRANTED -> "尚未允许发送通知，审批与完成提醒不会出现。"
                    NotificationPermissionStatus.SYSTEM_OFF -> "系统已关闭本应用的通知，请在系统设置中重新开启。"
                },
                style = AhType.caption,
                color = c.muted,
            )
            Spacer(Modifier.height(AhSpace.s3))
            if (state.canRequest) {
                Row(horizontalArrangement = Arrangement.spacedBy(AhSpace.s2)) {
                    AhPrimaryButton(
                        text = "允许通知",
                        onClick = { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                        modifier = Modifier.weight(1f),
                    )
                    AhSecondaryButton(
                        text = "系统通知设置",
                        onClick = { NotificationPermission.openSettings(context) },
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                AhSecondaryButton(
                    text = "系统通知设置",
                    onClick = { NotificationPermission.openSettings(context) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(Modifier.height(AhSpace.s3))
            SettingSwitchRow(
                label = "审批 / 澄清提醒",
                checked = promptOn,
                onCheckedChange = { value ->
                    promptOn = value
                    graph.localStore.put(NotificationCenter.KEY_PROMPT, if (value) "1" else "0")
                },
            )
            SettingSwitchRow(
                label = "回复完成提醒",
                checked = doneOn,
                onCheckedChange = { value ->
                    doneOn = value
                    graph.localStore.put(NotificationCenter.KEY_DONE, if (value) "1" else "0")
                },
            )
            SettingSwitchRow(
                label = "后台保持连接（前台服务）",
                sub = "登录后由前台服务保持进程；常驻通知为低优先级，可在此关闭。",
                checked = keepAliveOn,
                onCheckedChange = { value ->
                    keepAliveOn = value
                    graph.setKeepAlive(value, context)
                    Toast.makeText(
                        context,
                        if (value) "已开启后台保持连接" else "已关闭后台保持连接",
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            )
        }
    }

    if (host != null) {
        AhCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(AhSpace.s4)) {
                Text("登录状态", style = AhType.section, color = c.ink)
                Spacer(Modifier.height(AhSpace.s2))
                Text("当前电脑：${host.name}（${host.url}）", style = AhType.caption, color = c.muted)
                Spacer(Modifier.height(AhSpace.s3))
                AhSecondaryButton(
                    text = "退出登录",
                    onClick = { confirmLogout = true },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    if (confirmLogout && host != null) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("退出登录", style = AhType.section, color = c.ink) },
            text = {
                Text(
                    "将清除这台电脑在本机的登录状态，并停止后台保持连接。电脑与主题设置会保留。",
                    style = AhType.body,
                    color = c.muted,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmLogout = false
                    graph.cookieStore.clearOrigin(host.url)
                    graph.sessionCacheStore.clearHost(host.id)
                    graph.clearPendingInboxHost(host.id)
                    graph.pendingNav.load()?.let { pending ->
                        val resolved = NotificationTargets.resolve(pending, graph.hostRepository.load())
                        if (resolved == null || resolved.id == host.id) graph.pendingNav.clear()
                    }
                    graph.syncGatewayService(context)
                    Toast.makeText(context, "已退出登录", Toast.LENGTH_SHORT).show()
                    onLoggedOut()
                }) {
                    Text("退出登录", style = AhType.ui, color = c.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmLogout = false }) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }
}

@Composable
private fun SettingSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    sub: String? = null,
) {
    val c = AhTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = AhSpace.s1),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = AhType.row, color = c.ink)
            if (sub != null) {
                Text(sub, style = AhType.time, color = c.muted)
            }
        }
        Spacer(Modifier.width(AhSpace.s2))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
