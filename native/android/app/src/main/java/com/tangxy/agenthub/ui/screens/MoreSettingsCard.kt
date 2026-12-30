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
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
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
import com.tangxy.agenthub.data.EmptySessionsJson
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.ModelInfo
import com.tangxy.agenthub.data.SessionStats
import com.tangxy.agenthub.data.UpdateCheckInfo
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhErrorBanner
import com.tangxy.agenthub.ui.components.AhSecondaryButton
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * M7 "更多设置" section: model info, session stats, empty-session cleanup and update check.
 * Every block loads independently and fails softly (banner + retry); nothing blocks the page.
 */
@Composable
fun MoreSettingsCard(
    graph: AppGraph,
    host: HostEntry?,
    onSessionsChanged: () -> Unit,
) {
    val c = AhTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var minfo by remember { mutableStateOf<ModelInfo?>(null) }
    var minfoLoading by remember { mutableStateOf(false) }
    var minfoErr by remember { mutableStateOf<String?>(null) }
    var minfoReload by remember { mutableIntStateOf(0) }

    var stats by remember { mutableStateOf<SessionStats?>(null) }
    var statsLoading by remember { mutableStateOf(false) }
    var statsErr by remember { mutableStateOf<String?>(null) }
    var statsReload by remember { mutableIntStateOf(0) }

    var emptyCount by remember { mutableStateOf<Int?>(null) }
    var emptyLoading by remember { mutableStateOf(false) }
    var emptyErr by remember { mutableStateOf<String?>(null) }
    var emptyReload by remember { mutableIntStateOf(0) }
    var emptyBusy by remember { mutableStateOf(false) }
    var confirmEmpty by remember { mutableStateOf(false) }

    var upd by remember { mutableStateOf<UpdateCheckInfo?>(null) }
    var updLoading by remember { mutableStateOf(false) }
    var updErr by remember { mutableStateOf<String?>(null) }
    var updReload by remember { mutableIntStateOf(0) }

    fun friendly(e: Exception, fallback: String): String = when (e) {
        is HubException -> if (e.httpCode == 401) "登录已失效，请重新登录"
        else e.message?.takeIf { it.isNotBlank() } ?: fallback
        else -> fallback
    }

    LaunchedEffect(host?.id, host?.url, host?.profile, minfoReload) {
        val h = host
        if (h == null) {
            minfo = null; minfoErr = null; minfoLoading = false
            return@LaunchedEffect
        }
        minfoLoading = true
        minfoErr = null
        try {
            minfo = graph.hubApi.modelInfo(h.url, h.profile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HubException) {
            minfoErr = friendly(e, "读取模型信息失败")
        } catch (e: Exception) {
            minfoErr = "读取模型信息失败，请稍后重试"
        } finally {
            minfoLoading = false
        }
    }

    LaunchedEffect(host?.id, host?.url, host?.profile, statsReload) {
        val h = host
        if (h == null) {
            stats = null; statsErr = null; statsLoading = false
            return@LaunchedEffect
        }
        statsLoading = true
        statsErr = null
        try {
            stats = graph.hubApi.sessionStats(h.url, h.profile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HubException) {
            statsErr = friendly(e, "读取统计失败")
        } catch (e: Exception) {
            statsErr = "读取统计失败，请稍后重试"
        } finally {
            statsLoading = false
        }
    }

    LaunchedEffect(host?.id, host?.url, host?.profile, emptyReload) {
        val h = host
        if (h == null) {
            emptyCount = null; emptyErr = null; emptyLoading = false
            return@LaunchedEffect
        }
        emptyLoading = true
        emptyErr = null
        try {
            emptyCount = graph.hubApi.emptySessionCount(h.url, h.profile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HubException) {
            emptyErr = friendly(e, "读取空会话数量失败")
        } catch (e: Exception) {
            emptyErr = "读取空会话数量失败，请稍后重试"
        } finally {
            emptyLoading = false
        }
    }

    LaunchedEffect(host?.id, host?.url, host?.profile, updReload) {
        val h = host
        if (h == null) {
            upd = null; updErr = null; updLoading = false
            return@LaunchedEffect
        }
        updLoading = true
        updErr = null
        try {
            upd = graph.hubApi.checkUpdate(h.url, force = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HubException) {
            updErr = friendly(e, "检查更新失败，请稍后重试")
        } catch (e: Exception) {
            updErr = "检查更新失败，请稍后重试"
        } finally {
            updLoading = false
        }
    }

    fun clearEmptyNow() {
        val h = host ?: return
        if (emptyBusy) return
        emptyBusy = true
        emptyErr = null
        scope.launch {
            try {
                val requestId = HubApi.newRequestId()
                val snapshot = runCatching { graph.hubApi.emptyMutationSnapshot(h.url, h.profile) }.getOrNull()
                val result = graph.hubApi.clearEmptySessions(h.url, h.profile, requestId, snapshot)
                val deleted = EmptySessionsJson.parseDeleted(result.toString()) ?: emptyCount ?: 0
                emptyCount = 0
                Toast.makeText(context, "已清空 $deleted 个空会话", Toast.LENGTH_SHORT).show()
                emptyReload++
                onSessionsChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: HubException) {
                if (e.httpCode == 409) {
                    val pinned = e.code == "session_pinned" ||
                        e.message?.contains("置顶") == true ||
                        e.message?.contains("pinned", ignoreCase = true) == true
                    val msg = if (pinned) {
                        "有置顶会话包含在内，未清理（session_pinned）。请取消置顶后再试。"
                    } else {
                        e.message?.takeIf { it.isNotBlank() } ?: "会话状态已变化（409），请刷新后重试"
                    }
                    emptyErr = msg
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    emptyReload++
                } else {
                    val msg = friendly(e, "清空空会话失败，请稍后重试")
                    emptyErr = msg
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                val msg = "清空空会话失败，请稍后重试"
                emptyErr = msg
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            } finally {
                emptyBusy = false
            }
        }
    }

    if (confirmEmpty) {
        AlertDialog(
            onDismissRequest = { if (!emptyBusy) confirmEmpty = false },
            title = { Text("清理空会话？", style = AhType.section, color = c.ink) },
            text = {
                Text(
                    "将删除 ${emptyCount ?: 0} 个空会话，删除后无法恢复。若其中包含置顶会话，服务器会拒绝清理（409 session_pinned）。",
                    style = AhType.caption,
                    color = c.muted,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { confirmEmpty = false; clearEmptyNow() },
                    enabled = !emptyBusy,
                ) { Text(if (emptyBusy) "清理中…" else "清空", color = c.danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmEmpty = false }, enabled = !emptyBusy) {
                    Text("取消", color = c.muted)
                }
            },
        )
    }

    AhCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(AhSpace.s4)) {
            Text("更多设置", style = AhType.section, color = c.ink)
            Spacer(Modifier.height(AhSpace.s1))
            if (host == null) {
                Text("还没有选择电脑，无法读取模型信息、统计与更新。", style = AhType.caption, color = c.muted)
                return@Column
            }

            // ① 模型信息
            SectionHeader(
                title = "模型信息",
                action = if (minfoLoading) "读取中…" else "刷新",
                actionEnabled = !minfoLoading,
                onAction = { minfoReload++ },
            )
            val mi = minfo
            when {
                mi == null && minfoLoading -> HintLine("正在读取模型信息…")
                mi == null && minfoErr != null -> {
                    AhErrorBanner(minfoErr ?: "读取模型信息失败")
                    Spacer(Modifier.height(AhSpace.s1))
                    AhSecondaryButton(text = "重试", onClick = { minfoReload++ }, modifier = Modifier.fillMaxWidth())
                }
                mi == null -> HintLine("暂未读取到模型信息")
                else -> {
                    KvRow("模型", mi.model.ifBlank { "—" })
                    KvRow("提供方", mi.provider.ifBlank { "—" })
                    KvRow("有效上下文", mi.effectiveContextLength?.let { fmtNumber(it) } ?: "—")
                    mi.configContextLength?.takeIf { it > 0L }?.let { KvRow("配置上下文", fmtNumber(it)) }
                    mi.autoContextLength?.takeIf { it > 0L }?.let { KvRow("自动识别窗口", fmtNumber(it)) }
                    if (mi.capabilities.isNotEmpty()) KvRow("能力", mi.capabilities.joinToString(" / "))
                    if (mi.modelFamily.isNotBlank()) KvRow("模型族", mi.modelFamily)
                    minfoErr?.let {
                        Spacer(Modifier.height(AhSpace.s1))
                        AhErrorBanner(it)
                    }
                }
            }

            SectionDivider()

            // ② 会话统计
            SectionHeader(
                title = "会话统计",
                action = if (statsLoading) "读取中…" else "刷新",
                actionEnabled = !statsLoading,
                onAction = { statsReload++ },
            )
            val st = stats
            when {
                st == null && statsLoading -> HintLine("正在读取会话统计…")
                st == null && statsErr != null -> {
                    AhErrorBanner(statsErr ?: "读取统计失败")
                    Spacer(Modifier.height(AhSpace.s1))
                    AhSecondaryButton(text = "重试", onClick = { statsReload++ }, modifier = Modifier.fillMaxWidth())
                }
                st == null -> HintLine("暂未读取到统计数据")
                else -> {
                    KvRow("总会话", st.total?.let { fmtNumber(it) } ?: "—")
                    KvRow("消息数", st.messages?.let { fmtNumber(it) } ?: "—")
                    KvRow("活跃会话", st.active?.let { fmtNumber(it) } ?: "—")
                    KvRow("已归档", st.archived?.let { fmtNumber(it) } ?: "—")
                    if (st.bySource.isNotEmpty()) {
                        Spacer(Modifier.height(AhSpace.s1))
                        Text("来源分布", style = AhType.caption, color = c.muted)
                        st.bySource.forEach { e -> KvRow(e.label, e.value) }
                    }
                    st.extras.forEach { e -> KvRow(e.label, e.value) }
                    if (!st.hasAny) HintLine("响应中没有可识别的统计字段")
                    statsErr?.let {
                        Spacer(Modifier.height(AhSpace.s1))
                        AhErrorBanner(it)
                    }
                }
            }

            SectionDivider()

            // ③ 空会话
            SectionHeader(
                title = "空会话",
                action = if (emptyLoading) "读取中…" else "刷新",
                actionEnabled = !emptyLoading && !emptyBusy,
                onAction = { emptyReload++ },
            )
            val cnt = emptyCount
            when {
                cnt == null && emptyLoading -> HintLine("正在读取空会话数量…")
                cnt == null && emptyErr != null -> {
                    AhErrorBanner(emptyErr ?: "读取空会话数量失败")
                    Spacer(Modifier.height(AhSpace.s1))
                    AhSecondaryButton(text = "重试", onClick = { emptyReload++ }, modifier = Modifier.fillMaxWidth())
                }
                cnt == null -> HintLine("暂未读取到空会话数量")
                cnt == 0 -> HintLine("没有空会话")
                else -> HintLine("有 ${fmtNumber(cnt.toLong())} 个空会话可清理")
            }
            if (emptyErr != null && cnt != null) {
                Spacer(Modifier.height(AhSpace.s1))
                AhErrorBanner(emptyErr ?: "")
            }
            if (cnt != null && cnt > 0) {
                Spacer(Modifier.height(AhSpace.s2))
                AhSecondaryButton(
                    text = if (emptyBusy) "清理中…" else "清空空会话",
                    onClick = { confirmEmpty = true },
                    enabled = !emptyBusy && !emptyLoading,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(AhSpace.s1))
            Text("只清理没有消息的空会话；置顶会话会让服务器拒绝（409）。", style = AhType.time, color = c.muted)

            SectionDivider()

            // ④ 检查更新（只读）
            SectionHeader(
                title = "检查更新",
                action = if (updLoading) "检查中…" else "检查更新",
                actionEnabled = !updLoading,
                onAction = { updReload++ },
            )
            val u = upd
            when {
                u == null && updLoading -> HintLine("正在检查更新…")
                u == null && updErr != null -> {
                    AhErrorBanner(updErr ?: "检查更新失败，请稍后重试")
                    Spacer(Modifier.height(AhSpace.s1))
                    AhSecondaryButton(text = "重试", onClick = { updReload++ }, modifier = Modifier.fillMaxWidth())
                }
                u == null -> HintLine("暂未获取到更新信息")
                else -> {
                    KvRow("当前版本", u.currentVersion ?: "—（响应未提供）")
                    KvRow("最新版本", u.latestVersion ?: "—（响应未提供）")
                    KvRow(
                        "是否有更新",
                        when (u.updateAvailable) {
                            true -> "有新版本可用"
                            false -> "未发现可用更新"
                            null -> "未知（响应未标明）"
                        },
                    )
                    u.behind?.let { b ->
                        KvRow(
                            "落后提交",
                            when {
                                b > 0 -> "$b 个"
                                b == 0 -> "0（已最新）"
                                else -> "未知（$b）"
                            },
                        )
                    }
                    u.canApply?.let { KvRow("可应用", if (it) "是（请在电脑端更新）" else "否") }
                    u.installMethod?.let { KvRow("安装方式", it) }
                    u.channel?.let { KvRow("通道", it) }
                    u.message?.takeIf { it.isNotBlank() }?.let { KvRow("提示", it) }
                    u.commitCount?.takeIf { it > 0 }?.let { KvRow("新提交", "$it 条") }
                    u.extraFields.forEach { (k, v) -> KvRow(k, v) }
                    Text("只读检查，不会触发更新或重启网关。", style = AhType.time, color = c.muted)
                    updErr?.let {
                        Spacer(Modifier.height(AhSpace.s1))
                        AhErrorBanner(it)
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(
    title: String,
    action: String?,
    actionEnabled: Boolean,
    onAction: () -> Unit,
) {
    val c = AhTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = AhType.row, color = c.ink, modifier = Modifier.weight(1f))
        if (action != null) {
            Text(
                text = action,
                style = AhType.ui,
                color = if (actionEnabled) c.signal else c.muted,
                modifier = Modifier
                    .heightIn(min = 40.dp)
                    .wrapContentHeight(Alignment.CenterVertically)
                    .clickable(enabled = actionEnabled, onClick = onAction)
                    .padding(horizontal = AhSpace.s2),
            )
        }
    }
}

@Composable
private fun KvRow(label: String, value: String) {
    val c = AhTheme.colors
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, style = AhType.caption, color = c.muted, modifier = Modifier.width(88.dp))
        Text(value, style = AhType.caption, color = c.ink, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun HintLine(text: String) {
    Text(text, style = AhType.caption, color = AhTheme.colors.muted)
}

@Composable
private fun SectionDivider() {
    Spacer(Modifier.height(AhSpace.s3))
    HorizontalDivider(color = AhTheme.colors.line, thickness = 1.dp)
    Spacer(Modifier.height(AhSpace.s3))
}

private fun fmtNumber(value: Long): String = String.format(Locale.US, "%,d", value)
