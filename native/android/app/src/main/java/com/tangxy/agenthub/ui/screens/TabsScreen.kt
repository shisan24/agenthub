package com.tangxy.agenthub.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tangxy.agenthub.data.AhThemeMode
import com.tangxy.agenthub.data.AttachmentCodec
import com.tangxy.agenthub.data.AttachmentSubmit
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.OutboxItem
import com.tangxy.agenthub.data.OutboxStatus
import com.tangxy.agenthub.data.PendingInbox
import com.tangxy.agenthub.data.PendingTask
import com.tangxy.agenthub.data.TodoEntry
import com.tangxy.agenthub.net.GatewayRpcException
import com.tangxy.agenthub.net.GatewayState
import com.tangxy.agenthub.net.GatewayWs
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhBadge
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhPrimaryButton
import com.tangxy.agenthub.ui.theme.AhRadius
import com.tangxy.agenthub.ui.theme.AhSize
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class TabItem(val icon: String, val label: String)

@Composable
fun TabsScreen(
    graph: AppGraph,
    themeMode: AhThemeMode,
    onThemeChange: (AhThemeMode) -> Unit,
    onOpenHosts: () -> Unit,
    onRelogin: (String) -> Unit,
    onOpenSession: (String, String, String, String) -> Unit,
    onOpenWorkbench: (String, String) -> Unit,
    onOpenDevices: () -> Unit = {},
) {
    val c = AhTheme.colors
    val context = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var tick by remember { mutableIntStateOf(0) }
    var host by remember { mutableStateOf(graph.hostRepository.currentHost()) }
    val pendingRevision by graph.pendingCenter.revision.collectAsState()
    val inboxState by graph.pendingInboxCenter.state.collectAsState()
    // Badge is recomputed whenever the Todo tab mutates the outbox or background events add cards.
    // M13: current-session pending cards + cross-session inbox, deduped by request id.
    val todoBadge = remember(tick, pendingRevision, inboxState) {
        val merged = PendingInbox.todoEntries(
            inboxState.items,
            inboxState.hostId,
            inboxState.profile,
            graph.pendingCenter.all(),
        )
        merged.size + graph.outboxStore.count()
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = c.bg,
        contentColor = c.ink,
        bottomBar = { AhBottomBar(selected = tab, todoBadge = todoBadge, onSelect = { tab = it }) },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (tab) {
                0 -> SessionsScreen(
                    graph = graph,
                    host = host,
                    onOpenHosts = onOpenHosts,
                    onRelogin = onRelogin,
                    onOpenSession = { id, title -> onOpenSession(id, title, host?.id ?: "", host?.profile ?: "") },
                )
                1 -> TodoTab(
                    graph = graph,
                    host = host,
                    tick = tick,
                    onOpenHosts = onOpenHosts,
                    onOpenSession = onOpenSession,
                    onChanged = { tick++ },
                )
                2 -> WorkbenchTab(
                    host = host,
                    onOpenHosts = onOpenHosts,
                    onOpenWorkbench = onOpenWorkbench,
                )
                else -> SettingsTab(
                    graph = graph,
                    host = host,
                    themeMode = themeMode,
                    onThemeChange = onThemeChange,
                    onOpenHosts = onOpenHosts,
                    onOpenDevices = onOpenDevices,
                    onProfileChanged = {
                        host = graph.hostRepository.currentHost()
                        graph.syncGatewayService(context)
                        tick++
                    },
                    onSessionsChanged = { tick++ },
                )
            }
        }
    }
}

@Composable
private fun AhBottomBar(selected: Int, todoBadge: Int, onSelect: (Int) -> Unit) {
    val c = AhTheme.colors
    val tabs = listOf(
        TabItem("💬", "会话"),
        TabItem("✓", "待办"),
        TabItem("▦", "工作台"),
        TabItem("⚙", "设置"),
    )
    Surface(color = c.paper, contentColor = c.ink) {
        Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
            HorizontalDivider(color = c.line, thickness = AhSize.border)
            Row(
                modifier = Modifier.fillMaxWidth().height(AhSize.tabbar),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEachIndexed { index, item ->
                    val isSelected = index == selected
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clickable { onSelect(index) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .background(
                                    if (isSelected) c.tint else Color.Transparent,
                                    RoundedCornerShape(AhRadius.pill),
                                )
                                .padding(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = item.icon,
                                    style = AhType.ui,
                                    color = if (isSelected) c.signal else c.muted,
                                )
                                if (index == 1 && todoBadge > 0) {
                                    Spacer(Modifier.width(3.dp))
                                    Box(
                                        modifier = Modifier
                                            .background(c.cut, RoundedCornerShape(AhRadius.pill))
                                            .padding(horizontal = 4.dp, vertical = 1.dp),
                                    ) {
                                        Text(
                                            text = if (todoBadge > 99) "99+" else todoBadge.toString(),
                                            style = AhType.time.copy(fontSize = 10.sp, lineHeight = 12.sp),
                                            color = c.danger,
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = item.label,
                            style = AhType.time,
                            color = if (isSelected) c.signal else c.muted,
                        )
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ Todo tab

@Composable
private fun TodoTab(
    graph: AppGraph,
    host: HostEntry?,
    tick: Int,
    onOpenHosts: () -> Unit,
    onOpenSession: (String, String, String, String) -> Unit,
    onChanged: () -> Unit,
) {
    val c = AhTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val pendingRevision by graph.pendingCenter.revision.collectAsState()
    val pending = remember(tick, pendingRevision) { graph.pendingCenter.all() }
    val inboxState by graph.pendingInboxCenter.state.collectAsState()
    val todoEntries = remember(tick, pendingRevision, inboxState) {
        PendingInbox.todoEntries(
            inboxState.items,
            inboxState.hostId,
            inboxState.profile,
            pending,
        )
    }
    val outbox = remember(tick) { graph.outboxStore.all() }
    val hostsById = remember(tick) { graph.hostRepository.load().associateBy { it.id } }
    var titles by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var confirmResend by remember { mutableStateOf<OutboxItem?>(null) }
    var confirmDiscard by remember { mutableStateOf<OutboxItem?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }

    // Persisted inbox is shown immediately after restart / host switch; the poller refreshes later.
    LaunchedEffect(host?.id, host?.profile) {
        val h = host ?: return@LaunchedEffect
        graph.pendingInboxCenter.loadCache(h.id, h.profile)
    }

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    // Best-effort title lookup for outbox rows currently belonging to this host.
    LaunchedEffect(host?.id, host?.url, tick) {
        val h = host ?: return@LaunchedEffect
        val list = runCatching { graph.hubApi.sessions(h.url, h.profile) }.getOrNull() ?: return@LaunchedEffect
        titles = list.associate { it.id to it.title }
    }

    fun titleFor(item: OutboxItem): String =
        titles[item.sessionId]?.takeIf { it.isNotBlank() }
            ?: "会话 ${item.sessionId.takeLast(8).ifEmpty { item.sessionId }}"

    fun copyText(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm == null) {
            toast("无法访问剪贴板")
            return
        }
        cm.setPrimaryClip(ClipData.newPlainText("消息原文", text))
        toast("已复制原文")
    }

    fun startResend(item: OutboxItem) {
        if (busyId != null) return
        busyId = item.submissionId
        scope.launch {
            val hostEntry = graph.hostRepository.load().firstOrNull { it.id == item.hostId }
            if (hostEntry == null) {
                graph.outboxStore.markUnknown(item.submissionId)
                toast("找不到原电脑（${item.hostId}），无法重发")
                busyId = null
                onChanged()
                return@launch
            }
            val started = graph.outboxStore.resend(item.submissionId)
            if (started == null) {
                val stillThere = graph.outboxStore.find(item.submissionId) != null
                toast(if (stillThere) "无法写入本机存储，未重发" else "这条记录已不存在")
                busyId = null
                onChanged()
                return@launch
            }
            val ws = GatewayWs(graph.hubApi, hostEntry.url, started.profile)
            try {
                ws.start()
                val readyState = withTimeoutOrNull(15_000L) {
                    ws.state.first { it == GatewayState.Ready || it is GatewayState.Unauthorized }
                }
                if (readyState != GatewayState.Ready) {
                    val reason = if (readyState is GatewayState.Unauthorized) "登录已失效，请重新登录" else "连接超时"
                    throw GatewayRpcException(reason)
                }
                // A fresh WS connection must subscribe (resume) to the session before submit;
                // otherwise the gateway rejects prompt.submit with 4001 permission_denied.
                ws.rpc(
                    "session.resume",
                    JSONObject().put("session_id", started.sessionId),
                    20_000L,
                )
                // Reuse the original submission_id — never generate a new one on resend.
                val params = JSONObject()
                    .put("session_id", started.sessionId)
                    .put("text", started.text)
                    .put("submission_id", started.submissionId)
                val atts = AttachmentCodec.promptJson(started.attachments)
                if (atts.length() > 0) params.put("attachments", atts)
                try {
                    ws.rpc("prompt.submit", params, 30_000L)
                } catch (e: GatewayRpcException) {
                    if (started.attachments.isNotEmpty() && AttachmentSubmit.isUnsupportedMessage(e.message)) {
                        ws.rpc(
                            "prompt.submit",
                            AttachmentSubmit.fallbackParams(params, started.text, started.attachments),
                            30_000L,
                        )
                    } else {
                        throw e
                    }
                }
                Log.i("Outbox", "resend delivered submission_id=${started.submissionId}")
                graph.outboxStore.markDelivered(started.submissionId)
                // If the chat draft still holds exactly this text, it has now been delivered.
                if (graph.draftStore.load(item.hostId, item.profile, item.sessionId) == started.text) {
                    graph.draftStore.clear(item.hostId, item.profile, item.sessionId)
                }
                toast("已重发并收到回执")
            } catch (e: CancellationException) {
                graph.outboxStore.markUnknown(item.submissionId)
                throw e
            } catch (e: Exception) {
                val explicitReject = e is GatewayRpcException && e.code != null
                if (explicitReject) {
                    graph.outboxStore.markFailed(item.submissionId)
                } else {
                    graph.outboxStore.markUnknown(item.submissionId)
                }
                Log.i(
                    "Outbox",
                    "resend not confirmed submission_id=${item.submissionId} reason=${e.javaClass.simpleName}",
                )
                toast("重发未确认：${e.message ?: "回执不明，仍记为 unknown"}")
            } finally {
                ws.close()
                busyId = null
                onChanged()
            }
        }
    }

    val total = todoEntries.size + outbox.size
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .verticalScroll(rememberScrollState())
            .padding(AhSpace.s4),
        verticalArrangement = Arrangement.spacedBy(AhSpace.s3),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("待办", style = AhType.page, color = c.ink)
                Text(
                    text = host?.let { "${it.name} · Profile ${it.profile}" } ?: "还没有选择电脑",
                    style = AhType.caption,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(
                onClick = { graph.refreshInboxNow() },
                enabled = !inboxState.loading,
            ) {
                Text(
                    text = if (inboxState.loading) "刷新中…" else "刷新",
                    style = AhType.ui,
                    color = if (inboxState.loading) c.muted else c.signal,
                )
            }
            AhBadge(
                text = "$total 项",
                bg = if (total > 0) c.tint else c.soft,
                fg = if (total > 0) c.signal else c.muted,
            )
        }

        if (inboxState.error.isNotBlank()) {
            AhCard(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = inboxState.error,
                    style = AhType.caption,
                    color = if (inboxState.error == PendingInbox.MSG_UNAVAILABLE) c.warn else c.danger,
                    modifier = Modifier.padding(AhSpace.s4),
                )
            }
        }

        if (inboxState.loading) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.width(14.dp).height(14.dp),
                    color = c.signal,
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(AhSpace.s2))
                Text("正在刷新跨会话待办…", style = AhType.time, color = c.muted)
            }
        }

        if (total == 0 && !inboxState.loading) {
            AhCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(AhSpace.s5),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("没有待办", style = AhType.section, color = c.ink)
                    Spacer(Modifier.height(AhSpace.s2))
                    Text(
                        text = "所有活跃会话里都没有等你处理的审批或澄清，发件箱里也没有待核对的消息。",
                        style = AhType.caption,
                        color = c.muted,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }

        SectionHeader(title = "等你处理", count = todoEntries.size)
        if (todoEntries.isEmpty()) {
            EmptySection("当前没有等你处理的审批或澄清（含其它会话）。")
        } else {
            todoEntries.forEach { entry ->
                TodoEntryCard(
                    entry = entry,
                    onClick = {
                        onOpenSession(
                            entry.sessionId,
                            entry.sessionTitle.ifBlank { "会话" },
                            entry.hostId.ifBlank { host?.id ?: "" },
                            entry.profile.ifBlank { host?.profile ?: "" },
                        )
                    },
                )
            }
        }

        SectionHeader(title = "发件箱（回执不明/待发）", count = outbox.size)
        if (outbox.isEmpty()) {
            EmptySection("发件箱是空的，没有待核对的消息。")
        } else {
            outbox.forEach { item ->
                OutboxCard(
                    item = item,
                    sessionTitle = titleFor(item),
                    hostLabel = hostsById[item.hostId]?.name ?: item.hostId.ifBlank { "未知电脑" },
                    busy = busyId == item.submissionId,
                    actionsEnabled = busyId == null,
                    onOpen = {
                        onOpenSession(
                            item.sessionId,
                            titleFor(item),
                            item.hostId,
                            item.profile,
                        )
                    },
                    onResend = { confirmResend = item },
                    onDiscard = { confirmDiscard = item },
                    onCopy = { copyText(item.text) },
                )
            }
        }

        Text(
            text = "回执不明的消息不会自动重发，也不会自动消失；请核对后手动重发（沿用原提交 ID）或丢弃（仅删本机）。",
            style = AhType.time,
            color = c.muted,
        )
    }

    confirmResend?.let { item ->
        AlertDialog(
            onDismissRequest = { if (busyId == null) confirmResend = null },
            containerColor = c.paper,
            title = { Text("重发这条消息？", style = AhType.section, color = c.ink) },
            text = {
                Column {
                    Text("将在原会话重发，并沿用原提交 ID：", style = AhType.body, color = c.muted)
                    Spacer(Modifier.height(AhSpace.s1))
                    Text(item.submissionId, style = AhType.code, color = c.ink)
                    if (item.attachments.isNotEmpty()) {
                        Spacer(Modifier.height(AhSpace.s2))
                        Text(
                            "同时带原附件：" + item.attachments.joinToString("、") { it.name },
                            style = AhType.caption,
                            color = c.signal,
                        )
                    }
                    Spacer(Modifier.height(AhSpace.s2))
                    Text("如果上次实际已送达，重发可能产生重复消息。", style = AhType.caption, color = c.warn)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmResend = null
                        startResend(item)
                    },
                    enabled = busyId == null,
                ) {
                    Text("确认重发", style = AhType.ui, color = c.signal)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmResend = null }, enabled = busyId == null) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }

    confirmDiscard?.let { item ->
        AlertDialog(
            onDismissRequest = { confirmDiscard = null },
            containerColor = c.paper,
            title = { Text("丢弃这条消息？", style = AhType.section, color = c.ink) },
            text = {
                Text(
                    "只会删除本机的发件箱记录，不会撤回已发出的消息，丢弃后不可恢复。",
                    style = AhType.body,
                    color = c.muted,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val existed = graph.outboxStore.find(item.submissionId) != null
                        val removed = graph.outboxStore.discard(item.submissionId)
                        confirmDiscard = null
                        toast(
                            when {
                                removed != null -> "已丢弃（仅本机，不可撤回）"
                                existed -> "无法写入本机存储，未丢弃"
                                else -> "记录已不存在"
                            }
                        )
                        onChanged()
                    },
                ) {
                    Text("丢弃", style = AhType.ui, color = c.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = null }) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }
}

@Composable
private fun SectionHeader(title: String, count: Int) {
    val c = AhTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = AhType.section, color = c.ink, modifier = Modifier.weight(1f))
        if (count > 0) {
            AhBadge("$count", bg = c.warm, fg = c.warn)
        }
    }
}

@Composable
private fun EmptySection(text: String) {
    val c = AhTheme.colors
    AhCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = text,
            style = AhType.caption,
            color = c.muted,
            modifier = Modifier.padding(AhSpace.s4),
        )
    }
}

@Composable
private fun TodoEntryCard(entry: TodoEntry, onClick: () -> Unit) {
    val c = AhTheme.colors
    val (label, badgeBg, badgeFg) = when (entry.method) {
        "approval" -> Triple("审批", c.warm, c.warn)
        "clarify" -> Triple("澄清", c.warm, c.warn)
        else -> Triple("请求", c.soft, c.muted)
    }
    val summary = entry.summary.ifBlank {
        when (entry.method) {
            "approval" -> "等待你的审批"
            "clarify" -> "等待你的澄清回答"
            else -> "等待你处理"
        }
    }
    AhCard(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        Column(modifier = Modifier.padding(AhSpace.s4)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AhBadge(
                    text = label,
                    bg = badgeBg,
                    fg = badgeFg,
                )
                Spacer(Modifier.width(AhSpace.s2))
                Text(
                    text = entry.sessionTitle.ifBlank { "会话 ${entry.sessionId.takeLast(8)}" },
                    style = AhType.caption,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                val time = formatInboxTime(entry.createdAt)
                if (time.isNotBlank()) {
                    Spacer(Modifier.width(AhSpace.s2))
                    Text(time, style = AhType.time, color = c.muted)
                }
            }
            Spacer(Modifier.height(AhSpace.s2))
            Text(
                text = summary,
                style = AhType.body,
                color = c.ink,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(AhSpace.s1))
            Text(
                text = if (entry.fromInbox) "跨会话 · 点开进入会话处理" else "点开进入会话处理",
                style = AhType.time,
                color = c.signal,
            )
        }
    }
}

/** created_at may be epoch seconds (gateway) or millis; renders HH:mm today, else MM-dd HH:mm. */
private fun formatInboxTime(raw: Long): String {
    if (raw <= 0L) return ""
    val ms = if (raw < 10_000_000_000L) raw * 1000L else raw
    return runCatching {
        val sameDay = System.currentTimeMillis() - ms in 0 until 24L * 60 * 60 * 1000
        SimpleDateFormat(if (sameDay) "HH:mm" else "MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
    }.getOrDefault("")
}

@Composable
private fun OutboxCard(
    item: OutboxItem,
    sessionTitle: String,
    hostLabel: String,
    busy: Boolean,
    actionsEnabled: Boolean,
    onOpen: () -> Unit,
    onResend: () -> Unit,
    onDiscard: () -> Unit,
    onCopy: () -> Unit,
) {
    val c = AhTheme.colors
    val (bg, fg) = when (item.status) {
        OutboxStatus.UNKNOWN -> c.warm to c.warn
        OutboxStatus.FAILED -> c.cut to c.danger
        else -> c.tint to c.signal
    }
    AhCard(modifier = Modifier.fillMaxWidth(), onClick = onOpen) {
        Column(modifier = Modifier.padding(AhSpace.s4)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AhBadge(OutboxStatus.label(item.status), bg = bg, fg = fg)
                Spacer(Modifier.width(AhSpace.s2))
                Text(
                    text = sessionTitle,
                    style = AhType.row,
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(AhSpace.s2))
            Text(
                text = if (item.text.isBlank()) "（仅附件）" else item.text,
                style = AhType.body,
                color = c.ink,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.attachments.isNotEmpty()) {
                Spacer(Modifier.height(AhSpace.s1))
                Text(
                    text = "📎 " + item.attachments.joinToString("、") { it.name },
                    style = AhType.caption,
                    color = c.signal,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(AhSpace.s1))
            Text(
                text = "$hostLabel · Profile ${item.profile} · ${formatOutboxTime(item.createdAt)}",
                style = AhType.time,
                color = c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "提交 ID ${item.submissionId} · 会话 ${item.sessionId.takeLast(8)}",
                style = AhType.time,
                color = c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(AhSpace.s2))
            Row(horizontalArrangement = Arrangement.spacedBy(AhSpace.s2)) {
                TextButton(onClick = onResend, enabled = actionsEnabled) {
                    Text(
                        text = if (busy) "重发中…" else "重发",
                        style = AhType.ui,
                        color = if (actionsEnabled) c.signal else c.muted,
                    )
                }
                TextButton(onClick = onDiscard, enabled = actionsEnabled) {
                    Text(
                        text = "丢弃",
                        style = AhType.ui,
                        color = if (actionsEnabled) c.danger else c.muted,
                    )
                }
                TextButton(onClick = onCopy) {
                    Text("复制", style = AhType.ui, color = c.signal)
                }
            }
        }
    }
}

private fun formatOutboxTime(millis: Long): String {
    if (millis <= 0L) return "时间未知"
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}

// ------------------------------------------------------------------ Workbench tab

@Composable
private fun WorkbenchTab(
    host: HostEntry?,
    onOpenHosts: () -> Unit,
    onOpenWorkbench: (String, String) -> Unit,
) {
    val c = AhTheme.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .verticalScroll(rememberScrollState())
            .padding(AhSpace.s4),
        verticalArrangement = Arrangement.spacedBy(AhSpace.s4),
    ) {
        Text("工作台", style = AhType.page, color = c.ink)

        AhCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(AhSpace.s4)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("当前电脑", style = AhType.section, color = c.ink, modifier = Modifier.weight(1f))
                    AhBadge(
                        text = if (host != null) "已选择" else "未连接",
                        bg = if (host != null) c.tint else c.warm,
                        fg = if (host != null) c.signal else c.warn,
                    )
                }
                Spacer(Modifier.height(AhSpace.s2))
                if (host != null) {
                    Text(host.name, style = AhType.row, color = c.ink)
                    Spacer(Modifier.height(2.dp))
                    Text(host.url, style = AhType.code, color = c.muted)
                    Text("Profile · ${host.profile}", style = AhType.caption, color = c.muted)
                } else {
                    Text("还没连接电脑", style = AhType.row, color = c.ink)
                    Spacer(Modifier.height(2.dp))
                    Text("添加一台运行 AgentHub Hub 的电脑后，这里会显示它的身份。", style = AhType.caption, color = c.muted)
                    Spacer(Modifier.height(AhSpace.s3))
                    AhPrimaryButton(
                        text = "添加电脑",
                        onClick = onOpenHosts,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(AhSpace.s3)) {
            WorkbenchTile(
                modifier = Modifier.weight(1f),
                icon = "⏱",
                title = "定时任务",
                subtitle = "按电脑时区运行",
                onClick = { onOpenWorkbench("cron", "定时任务") },
            )
            WorkbenchTile(
                modifier = Modifier.weight(1f),
                icon = "📁",
                title = "文件",
                subtitle = "浏览与预览",
                onClick = { onOpenWorkbench("files", "文件") },
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(AhSpace.s3)) {
            WorkbenchTile(
                modifier = Modifier.weight(1f),
                icon = "⎇",
                title = "Git 改动",
                subtitle = "暂存/提交/推送",
                onClick = { onOpenWorkbench("git", "Git 改动") },
            )
            WorkbenchTile(
                modifier = Modifier.weight(1f),
                icon = "✨",
                title = "技能库",
                subtitle = "查看与启停",
                onClick = { onOpenWorkbench("skills", "技能库") },
            )
        }

        Text(
            text = "定时任务按电脑时区运行；文件只读核对；Git 可暂存/提交/推送；技能可查看说明、启停和编辑。",
            style = AhType.caption,
            color = c.muted,
        )
    }
}

@Composable
private fun WorkbenchTile(
    modifier: Modifier,
    icon: String,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    val c = AhTheme.colors
    AhCard(modifier = modifier.height(118.dp), onClick = onClick) {
        Column(modifier = Modifier.fillMaxWidth().padding(AhSpace.s4)) {
            Text(icon, style = AhType.section, color = c.signal)
            Spacer(Modifier.height(AhSpace.s2))
            Text(title, style = AhType.row, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = AhType.time, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

// ------------------------------------------------------------------ Settings tab

@Composable
private fun SettingsTab(
    graph: AppGraph,
    host: HostEntry?,
    themeMode: AhThemeMode,
    onThemeChange: (AhThemeMode) -> Unit,
    onOpenHosts: () -> Unit,
    onProfileChanged: () -> Unit,
    onSessionsChanged: () -> Unit,
    onOpenDevices: () -> Unit = {},
) {
    val c = AhTheme.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .verticalScroll(rememberScrollState())
            .padding(AhSpace.s4),
        verticalArrangement = Arrangement.spacedBy(AhSpace.s4),
    ) {
        Text("设置", style = AhType.page, color = c.ink)

        AhCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(AhSpace.s4)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("身份", style = AhType.section, color = c.ink, modifier = Modifier.weight(1f))
                    AhBadge(
                        text = if (host != null) "当前电脑" else "未选择",
                        bg = if (host != null) c.tint else c.warm,
                        fg = if (host != null) c.signal else c.warn,
                    )
                }
                Spacer(Modifier.height(AhSpace.s2))
                if (host != null) {
                    Text(host.name, style = AhType.row, color = c.ink)
                    Spacer(Modifier.height(2.dp))
                    Text(host.url, style = AhType.code, color = c.muted)
                    Text("Profile · ${host.profile}", style = AhType.caption, color = c.muted)
                    if (host.username.isNotBlank()) {
                        Text("用户名 · ${host.username}", style = AhType.caption, color = c.muted)
                    }
                } else {
                    Text("还没有选择电脑", style = AhType.body, color = c.muted)
                }
                Spacer(Modifier.height(AhSpace.s3))
                Text(
                    "添加电脑、修改地址、切换默认连接与 Profile。",
                    style = AhType.caption,
                    color = c.muted,
                )
                Spacer(Modifier.height(AhSpace.s2))
                AhPrimaryButton(
                    text = "管理电脑",
                    onClick = onOpenHosts,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        DeviceSettingsCard(
            graph = graph,
            host = host,
            onOpenDevices = onOpenDevices,
        )

        ProfileSettingsCard(
            graph = graph,
            host = host,
            onProfileChanged = onProfileChanged,
        )

        NotificationSettingsCard(
            graph = graph,
            host = host,
            onLoggedOut = onOpenHosts,
        )

        AhCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(AhSpace.s4)) {
                Text("外观主题", style = AhType.section, color = c.ink)
                Spacer(Modifier.height(AhSpace.s2))
                AhThemeMode.entries.forEach { mode ->
                    val selected = mode == themeMode
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { onThemeChange(mode) }
                            .padding(vertical = AhSpace.s1),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (selected) "◉" else "○",
                            style = AhType.body,
                            color = if (selected) c.signal else c.muted,
                        )
                        Spacer(Modifier.width(AhSpace.s3))
                        Text(
                            text = mode.label,
                            style = AhType.row,
                            color = c.ink,
                            modifier = Modifier.weight(1f),
                        )
                        if (selected) {
                            AhBadge("当前", bg = c.tint, fg = c.signal)
                        }
                    }
                }
                Text(
                    "主题切换立即生效，并保存在本机。",
                    style = AhType.time,
                    color = c.muted,
                )
            }
        }

        AhCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(AhSpace.s4)) {
                Text("关于", style = AhType.section, color = c.ink)
                Spacer(Modifier.height(AhSpace.s2))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("AgentHub 原生", style = AhType.row, color = c.ink, modifier = Modifier.weight(1f))
                    Text("4.0.0", style = AhType.code, color = c.muted)
                }
                Spacer(Modifier.height(AhSpace.s1))
                Text("当前电脑：${host?.name ?: "未选择"}", style = AhType.caption, color = c.muted)
                Text("协议 v2 · 草稿与发件箱仅保存在本机", style = AhType.caption, color = c.muted)
            }
        }

        MoreSettingsCard(
            graph = graph,
            host = host,
            onSessionsChanged = onSessionsChanged,
        )
    }
}
