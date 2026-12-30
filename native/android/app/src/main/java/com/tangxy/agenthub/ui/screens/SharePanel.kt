package com.tangxy.agenthub.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.tangxy.agenthub.data.DraftMigration
import com.tangxy.agenthub.data.DraftMigrator
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.PendingShare
import com.tangxy.agenthub.data.SessionItem
import com.tangxy.agenthub.data.ShareApplier
import com.tangxy.agenthub.data.ShareApplyOutcome
import com.tangxy.agenthub.net.SessionCreate
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhErrorBanner
import com.tangxy.agenthub.ui.components.AhPrimaryButton
import com.tangxy.agenthub.ui.components.AhScreenTopBar
import com.tangxy.agenthub.ui.components.AhSecondaryButton
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Share target panel (SHR-2/SHR-3/SHR-4): preview shared text, choose a session of the current
 * host or a new unbound draft ("__new__"), write the draft (append, never auto-send), ACK on
 * success. Failures keep the share pending with copy / retry.
 */
@Composable
fun SharePanel(
    graph: AppGraph,
    share: PendingShare,
    remaining: Int,
    onChanged: () -> Unit,
    onOpenSession: (String, String) -> Unit = { _, _ -> },
) {
    val c = AhTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val host = graph.hostRepository.currentHost()

    var sessions by remember(host?.id) { mutableStateOf<List<SessionItem>>(emptyList()) }
    var loading by remember(host?.id) { mutableStateOf(false) }
    var loadError by remember(host?.id) { mutableStateOf<String?>(null) }
    var selected by remember(share.shareId) { mutableStateOf<String?>(null) }
    var applying by remember { mutableStateOf(false) }
    var applyError by remember { mutableStateOf<String?>(null) }
    var newSessionId by remember(share.shareId) { mutableStateOf<String?>(null) }

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    fun copyText() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        runCatching { cm?.setPrimaryClip(ClipData.newPlainText("分享文本", share.text)) }
        toast("已复制原文")
    }

    fun applyTo(targetId: String) {
        val h = host ?: return
        if (applying) return
        applying = true
        applyError = null
        scope.launch {
            try {
                if (targetId == ShareApplier.NEW_SESSION_DRAFT) {
                    // M5 new-session entry: create the session first, migrate any __new__ draft,
                    // then apply this share to the new session's draft (never auto-sends).
                    val sid = newSessionId ?: withContext(Dispatchers.IO) {
                        SessionCreate.create(graph.hubApi, h)
                    }.also { newSessionId = it }
                    val migration = withContext(Dispatchers.IO) {
                        DraftMigrator.migrateNewDraft(graph.draftStore, h.id, h.profile, sid)
                    }
                    if (migration is DraftMigration.Failed) {
                        applyError = "新建草稿迁移失败，草稿仍保留，请重试"
                        return@launch
                    }
                    val outcome = withContext(Dispatchers.IO) {
                        runCatching { graph.shareApplier.apply(share.shareId, h.id, h.profile, sid) }
                            .getOrElse { ShareApplyOutcome.Failed("写入草稿失败：${it.message ?: "未知错误"}") }
                    }
                    when (outcome) {
                        ShareApplyOutcome.Applied -> {
                            toast("已写入新会话草稿")
                            onChanged()
                            onOpenSession(sid, "新会话")
                        }
                        ShareApplyOutcome.AlreadyApplied -> {
                            toast("这条分享已处理过，未重复写入")
                            onChanged()
                            onOpenSession(sid, "新会话")
                        }
                        is ShareApplyOutcome.Failed -> applyError = outcome.message
                    }
                } else {
                    val outcome = withContext(Dispatchers.IO) {
                        runCatching { graph.shareApplier.apply(share.shareId, h.id, h.profile, targetId) }
                            .getOrElse { ShareApplyOutcome.Failed("写入草稿失败：${it.message ?: "未知错误"}") }
                    }
                    when (outcome) {
                        ShareApplyOutcome.Applied -> {
                            toast("已写入草稿")
                            onChanged()
                        }
                        ShareApplyOutcome.AlreadyApplied -> {
                            toast("这条分享已处理过，未重复写入")
                            onChanged()
                        }
                        is ShareApplyOutcome.Failed -> applyError = outcome.message
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                applyError = if (targetId == ShareApplier.NEW_SESSION_DRAFT) {
                    "新建会话失败：${e.message ?: "未知错误"}"
                } else {
                    "写入草稿失败：${e.message ?: "未知错误"}"
                }
            } finally {
                applying = false
            }
        }
    }

    LaunchedEffect(host?.id, host?.url, host?.profile, share.shareId) {
        if (host == null) return@LaunchedEffect
        loading = true
        loadError = null
        try {
            sessions = graph.hubApi.sessions(host.url, host.profile, "")
            applyError = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: HubException) {
            loadError = if (e.httpCode == 401) "登录已失效，无法列出会话；仍可选择「新建草稿」。" else (e.message ?: "加载会话失败")
            sessions = emptyList()
        } catch (e: Exception) {
            loadError = "加载会话失败，请稍后重试；仍可选择「新建草稿」。"
            sessions = emptyList()
        } finally {
            loading = false
        }
    }

    BackHandler(enabled = true) { /* keep pending share until explicitly applied or discarded */ }

    Surface(modifier = Modifier.fillMaxSize(), color = c.bg, contentColor = c.ink) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            AhScreenTopBar(title = "保存分享到草稿")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(AhSpace.s4),
                verticalArrangement = Arrangement.spacedBy(AhSpace.s3),
            ) {
                if (remaining > 0) {
                    Text("还有 $remaining 条分享等待处理", style = AhType.caption, color = c.warn)
                }

                AhCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(AhSpace.s4)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("分享内容", style = AhType.section, color = c.ink, modifier = Modifier.weight(1f))
                            Text("共 ${share.text.length} 字", style = AhType.time, color = c.muted)
                        }
                        Spacer(Modifier.height(AhSpace.s2))
                        val preview = if (share.text.length > 800) share.text.take(800) + "…" else share.text
                        Text(preview, style = AhType.body, color = c.ink)
                        Spacer(Modifier.height(AhSpace.s1))
                        TextButton(onClick = { copyText() }) {
                            Text("复制原文", style = AhType.ui, color = c.signal)
                        }
                    }
                }

                Text("选择目标", style = AhType.section, color = c.ink)
                if (host == null) {
                    AhCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(AhSpace.s4)) {
                            Text("还没有选择电脑", style = AhType.row, color = c.ink)
                            Spacer(Modifier.height(AhSpace.s1))
                            Text("请先在「电脑」页添加并登录一台电脑，再回来保存分享。", style = AhType.caption, color = c.muted)
                        }
                    }
                } else {
                    Text("当前电脑：${host.name} · Profile ${host.profile}", style = AhType.caption, color = c.muted)
                    ShareTargetRow(
                        label = "新建会话（创建后打开）",
                        sub = "创建新会话并合并草稿，不自动发送",
                        selected = selected == ShareApplier.NEW_SESSION_DRAFT,
                        onClick = { if (!applying) selected = ShareApplier.NEW_SESSION_DRAFT },
                    )
                    when {
                        loading -> Text("正在加载会话…", style = AhType.caption, color = c.muted)
                        else -> {
                            loadError?.takeIf { it.isNotBlank() }?.let { AhErrorBanner(it) }
                            sessions.forEach { item ->
                                ShareTargetRow(
                                    label = item.title,
                                    sub = (if (item.pinned) "置顶 · " else "") + "会话 ${item.id.takeLast(8)}",
                                    selected = selected == item.id,
                                    onClick = { if (!applying) selected = item.id },
                                )
                            }
                        }
                    }
                }
            }
            Surface(color = c.paper, contentColor = c.ink, modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AhSpace.s4, vertical = AhSpace.s2),
                    verticalArrangement = Arrangement.spacedBy(AhSpace.s2),
                ) {
                    applyError?.takeIf { it.isNotBlank() }?.let { err ->
                        AhErrorBanner(err)
                        Text("分享仍保留在本机，可重试写入或复制原文。", style = AhType.caption, color = c.muted)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(AhSpace.s2)) {
                        AhPrimaryButton(
                            text = if (applying) "写入中…" else "写入草稿",
                            onClick = { selected?.let { applyTo(it) } },
                            enabled = host != null && selected != null && !applying,
                            modifier = Modifier.weight(1f),
                        )
                        AhSecondaryButton(
                            text = "取消并丢弃",
                            onClick = {
                                graph.shareStore.ack(share.shareId)
                                onChanged()
                            },
                            enabled = !applying,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        "只写入草稿，不会自动发送；已有草稿会保留，新内容合并到末尾。选「新建会话」会先创建会话再打开聊天页。",
                        style = AhType.time,
                        color = c.muted,
                    )
                }
            }
        }
    }
}

@Composable
private fun ShareTargetRow(
    label: String,
    sub: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val c = AhTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .padding(vertical = AhSpace.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (selected) "◉" else "○",
            style = AhType.body,
            color = if (selected) c.signal else c.muted,
        )
        Spacer(Modifier.padding(start = AhSpace.s2))
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = AhType.row, color = c.ink)
            Text(sub, style = AhType.time, color = c.muted)
        }
    }
}
