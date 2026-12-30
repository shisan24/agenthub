package com.tangxy.agenthub.ui.screens

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.unit.dp
import com.tangxy.agenthub.data.ActiveProfile
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.ProfileInfo
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhBadge
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhErrorBanner
import com.tangxy.agenthub.ui.components.AhPrimaryButton
import com.tangxy.agenthub.ui.components.AhSecondaryButton
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType
import kotlinx.coroutines.CancellationException

/**
 * Settings card: lists profiles from GET /api/profiles and switches the active profile for the
 * current host locally (persisted in HostRepository). Never calls POST /api/profiles/active.
 */
@Composable
fun ProfileSettingsCard(
    graph: AppGraph,
    host: HostEntry?,
    onProfileChanged: () -> Unit,
) {
    val c = AhTheme.colors
    val context = LocalContext.current

    var profiles by remember { mutableStateOf<List<ProfileInfo>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var switchError by remember { mutableStateOf<String?>(null) }
    var reloadKey by remember { mutableIntStateOf(0) }

    LaunchedEffect(host?.id, host?.url, reloadKey) {
        val h = host
        if (h == null) {
            loaded = true
            loading = false
            profiles = emptyList()
            errorMsg = null
            return@LaunchedEffect
        }
        loading = true
        errorMsg = null
        try {
            profiles = graph.hubApi.profiles(h.url)
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: HubException) {
            errorMsg = if (e.httpCode == 401) "登录已失效，请重新登录" else (e.message ?: "加载 Profile 失败")
            loaded = true
        } catch (e: Exception) {
            errorMsg = "加载 Profile 失败，请稍后重试"
            loaded = true
        } finally {
            loading = false
        }
    }

    fun switchTo(p: ProfileInfo) {
        val h = host ?: return
        if (p.name == h.profile) return
        switchError = null
        val updated = try {
            ActiveProfile.switchTo(graph.hostRepository, h.id, p.name)
        } catch (e: Exception) {
            null
        }
        if (updated == null) {
            switchError = "切换 Profile 失败，请重试"
            Toast.makeText(context, "切换 Profile 失败", Toast.LENGTH_SHORT).show()
            return
        }
        onProfileChanged()
        Toast.makeText(context, "已切换到 Profile：${p.title}", Toast.LENGTH_SHORT).show()
    }

    AhCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(AhSpace.s4)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Profile", style = AhType.section, color = c.ink, modifier = Modifier.weight(1f))
                if (host != null) AhBadge("当前 · ${host.profile}", bg = c.tint, fg = c.signal)
            }
            Spacer(Modifier.height(AhSpace.s2))
            if (host == null) {
                Text("还没有选择电脑，无法切换 Profile。", style = AhType.caption, color = c.muted)
                return@Column
            }
            Text("当前电脑：${host.name} · Profile ${host.profile}", style = AhType.caption, color = c.muted)
            Spacer(Modifier.height(AhSpace.s2))

            when {
                !loaded && loading -> {
                    Text("正在加载 Profile…", style = AhType.caption, color = c.muted)
                }
                errorMsg != null && profiles.isEmpty() -> {
                    AhErrorBanner(errorMsg ?: "加载 Profile 失败")
                    Spacer(Modifier.height(AhSpace.s2))
                    Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(AhSpace.s2)) {
                        AhPrimaryButton(text = "重试", onClick = { reloadKey++ }, modifier = Modifier.weight(1f))
                        AhSecondaryButton(
                            text = if (loading) "加载中…" else "刷新",
                            onClick = { reloadKey++ },
                            enabled = !loading,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                loaded && profiles.isEmpty() -> {
                    Text("这台电脑没有返回可用的 Profile。", style = AhType.caption, color = c.warn)
                    Spacer(Modifier.height(AhSpace.s2))
                    AhSecondaryButton(
                        text = if (loading) "加载中…" else "重新加载",
                        onClick = { reloadKey++ },
                        enabled = !loading,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                else -> {
                    errorMsg?.takeIf { it.isNotBlank() }?.let {
                        AhErrorBanner(it)
                        Spacer(Modifier.height(AhSpace.s2))
                    }
                    profiles.forEach { p ->
                        val selected = p.name == host.profile
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable { switchTo(p) }
                                .padding(vertical = AhSpace.s1),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (selected) "◉" else "○",
                                style = AhType.body,
                                color = if (selected) c.signal else c.muted,
                            )
                            Spacer(Modifier.width(AhSpace.s3))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = p.title,
                                    style = AhType.row,
                                    color = c.ink,
                                    maxLines = 1,
                                )
                                if (p.title != p.name || p.isDefault) {
                                    Text(
                                        text = buildString {
                                            if (p.title != p.name) append("name · ${p.name}")
                                            if (p.isDefault) {
                                                if (isNotEmpty()) append(" · ")
                                                append("默认")
                                            }
                                        },
                                        style = AhType.caption,
                                        color = c.muted,
                                    )
                                }
                            }
                            if (p.gatewayRunning) {
                                AhBadge("运行中", bg = c.tint, fg = c.signal)
                            }
                        }
                    }
                    switchError?.takeIf { it.isNotBlank() }?.let {
                        Spacer(Modifier.height(AhSpace.s1))
                        AhErrorBanner(it)
                    }
                    Spacer(Modifier.height(AhSpace.s1))
                    Text(
                        "仅在本机切换当前电脑使用的 Profile，不会改动电脑上的全局 Profile；切换后会话列表会按新 Profile 重新加载。",
                        style = AhType.time,
                        color = c.muted,
                    )
                }
            }
        }
    }
}
