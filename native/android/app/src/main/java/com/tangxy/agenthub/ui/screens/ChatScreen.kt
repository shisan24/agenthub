package com.tangxy.agenthub.ui.screens

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tangxy.agenthub.data.AttachmentSubmit
import com.tangxy.agenthub.data.ChatMessage
import com.tangxy.agenthub.data.ChatStore
import com.tangxy.agenthub.data.ClarifyQuestion
import com.tangxy.agenthub.data.DraftSync
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.MessageCopy
import com.tangxy.agenthub.data.OutboxAttachment
import com.tangxy.agenthub.data.OutboxItem
import com.tangxy.agenthub.data.OutboxStatus
import com.tangxy.agenthub.data.OutboxStore
import com.tangxy.agenthub.data.PendingCard
import com.tangxy.agenthub.data.PreviewPolicy
import com.tangxy.agenthub.data.Reply
import com.tangxy.agenthub.data.UploadLimits
import com.tangxy.agenthub.data.UploadMime
import com.tangxy.agenthub.net.GatewayInbound
import com.tangxy.agenthub.net.GatewayRpcException
import com.tangxy.agenthub.net.GatewayState
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhBadge
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhErrorBanner
import com.tangxy.agenthub.ui.components.AhPrimaryButton
import com.tangxy.agenthub.ui.components.AhScreenTopBar
import com.tangxy.agenthub.ui.components.AhSecondaryButton
import com.tangxy.agenthub.ui.components.ahFieldColors
import com.tangxy.agenthub.ui.theme.AhRadius
import com.tangxy.agenthub.ui.theme.AhSize
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Real chat screen (M2): WS gateway + ChatStore reducer.
 * Resume snapshot on gateway.ready, live streaming events, approvals/clarify cards, submit/interrupt.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    graph: AppGraph,
    host: HostEntry,
    sessionId: String,
    initialTitle: String,
    onBack: () -> Unit,
) {
    val c = AhTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ws = remember(host.id, host.url, host.profile) { graph.gatewayHub.ensure(host) }
    val store = remember(sessionId, host.id, host.profile) { ChatStore(sessionId) }
    var ui by remember { mutableStateOf(store.state) }
    var conn by remember { mutableStateOf<GatewayState>(GatewayState.Idle) }
    val draftSync = remember(host.id, host.profile, sessionId) {
        DraftSync(graph.draftStore, host.id, host.profile, sessionId)
    }
    var input by remember(host.id, host.profile, sessionId) { mutableStateOf(draftSync.initial()) }
    val draftRevision by graph.draftStore.revision.collectAsState()
    // External draft writes (share panel / migration / another screen) refresh the input box.
    LaunchedEffect(draftRevision, host.id, host.profile, sessionId) {
        draftSync.onExternalChange()?.let { text -> input = text }
    }
    var resuming by remember { mutableStateOf(false) }
    var attachments by remember(host.id, host.profile, sessionId) { mutableStateOf<List<OutboxAttachment>>(emptyList()) }
    var uploading by remember { mutableStateOf(false) }
    var uploadError by remember { mutableStateOf<String?>(null) }
    var uploadName by remember { mutableStateOf<String?>(null) }
    var retainedUri by remember { mutableStateOf<Uri?>(null) }
    var retryingId by remember { mutableStateOf<String?>(null) }
    var confirmRetry by remember { mutableStateOf<ChatMessage?>(null) }

    fun uploadFromUri(uri: Uri) {
        if (uploading) return
        uploading = true
        uploadError = null
        retainedUri = uri
        scope.launch {
            try {
                val picked = withContext(Dispatchers.IO) { readPickedFile(context, uri) }
                uploadName = picked.name
                val result = graph.hubApi.uploadChatAttachment(
                    base = host.url,
                    profile = host.profile,
                    name = picked.name,
                    mime = picked.mime,
                    bytes = picked.bytes,
                )
                // Register the uploaded file with the session so the message carries a ref line.
                val attachParams = JSONObject()
                    .put("session_id", sessionId)
                    .put("path", result.path)
                    .put("name", picked.name)
                result.stagedUpload?.let { raw ->
                    runCatching { JSONObject(raw) }.getOrNull()?.let { attachParams.put("staged_upload", it) }
                }
                val refText = try {
                    ws.rpc("file.attach", attachParams, 20_000L).optString("ref_text", "").takeIf { it.isNotBlank() } ?: result.path
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Attachment still works via its path; file.attach is best-effort.
                    result.path
                }
                attachments = attachments + OutboxAttachment(
                    name = picked.name,
                    path = result.path,
                    mime = picked.mime,
                    stagedUpload = result.stagedUpload,
                    ref = refText,
                )
                retainedUri = null
                uploadError = null
                uploadName = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep the URI + name so the user can retry without picking again.
                uploadError = e.message ?: "上传失败"
                if (uploadName.isNullOrBlank()) {
                    uploadName = uri.lastPathSegment?.substringAfterLast('/') ?: "附件"
                }
            } finally {
                uploading = false
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) uploadFromUri(uri)
    }

    // REST transcript fallback / pagination (GET /api/sessions/{id}/messages?limit=&before_cursor=).
    val loadRestHistory: suspend (String?) -> Unit = { cursor ->
        if (!store.state.historyLoading) {
            store.historyStarted()
            try {
                val page = graph.hubApi.sessionMessages(
                    base = host.url,
                    profile = host.profile,
                    sessionId = sessionId,
                    limit = HISTORY_PAGE_SIZE,
                    beforeCursor = cursor,
                )
                store.applyRestHistory(page, prepend = cursor != null)
            } catch (e: CancellationException) {
                store.historyFailed("已取消")
                throw e
            } catch (e: Exception) {
                store.historyFailed(e.message ?: "加载历史消息失败")
            }
        }
    }

    val doResume: suspend () -> Unit = {
        if (!resuming) {
            resuming = true
            try {
                val snap = ws.rpc("session.resume", JSONObject().put("session_id", sessionId), 20_000L)
                store.applyResume(snap)
                // Snapshot omitted/truncated the transcript: fill it from REST without blocking chat.
                if (ChatStore.needsRestHistory(snap)) loadRestHistory(null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                store.setError("同步会话失败：${e.message ?: "未知错误"}")
                // Best-effort REST fallback so the transcript still appears when resume fails.
                loadRestHistory(null)
                if (store.state.loaded) store.setError(null)
            } finally {
                resuming = false
            }
        }
    }

    val sendReplies: (String, List<Reply>) -> Unit = { key, replies ->
        scope.launch {
            try {
                for (r in replies) {
                    when (r) {
                        is Reply.Rpc -> ws.rpc(r.method, r.params, 20_000L)
                        is Reply.ServerResult -> if (!ws.reply(r.frameId, r.result)) throw GatewayRpcException("连接已断开")
                    }
                }
                store.replySucceeded(key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                store.replyFailed(key, e.message ?: "提交失败")
            }
        }
    }

    val doSend: () -> Unit = {
        val text = input.trim()
        val atts = attachments
        if (text.isNotEmpty() || atts.isNotEmpty()) {
            store.updateCapabilities(ws.canonicalClarifyBatch, ws.serverRequests, ws.attachmentsAllowed)
            val submissionId = OutboxStore.newSubmissionId()
            val queued = graph.outboxStore.enqueue(
                OutboxItem(
                    submissionId = submissionId,
                    hostId = host.id,
                    profile = host.profile,
                    sessionId = sessionId,
                    text = text,
                    createdAt = System.currentTimeMillis(),
                    status = OutboxStatus.PENDING,
                    attachments = atts,
                )
            )
            if (!queued) {
                val full = graph.outboxStore.count() >= OutboxStore.MAX_ITEMS
                store.setError(
                    if (full) "发件箱已满（最多 ${OutboxStore.MAX_ITEMS} 条），请先在待办中处理后再发送"
                    else "无法保存到本机发件箱，未发送；请检查存储空间后重试"
                )
            } else if (!graph.outboxStore.markSending(submissionId)) {
                // Persisting the sending state failed: abort before touching the input/attachments.
                graph.outboxStore.discard(submissionId)
                store.setError("无法保存到本机发件箱，未发送；请检查存储空间后重试")
            } else {
                val sub = store.submit(text, submissionId = submissionId, attachments = atts)
                if (sub != null) {
                    input = ""
                    attachments = emptyList()
                    scope.launch {
                        try {
                            val sendParams = if (atts.isNotEmpty() && !ws.attachmentsAllowed) {
                                AttachmentSubmit.fallbackParams(sub.params, text, atts)
                            } else {
                                sub.params
                            }
                            val res: JSONObject = try {
                                ws.rpc("prompt.submit", sendParams, 30_000L)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: GatewayRpcException) {
                                // Real gateway accepts only image/audio/video in attachments;
                                // retry once with ref lines in text (web client parity).
                                if (atts.isNotEmpty() && AttachmentSubmit.isUnsupportedMessage(e.message)) {
                                    ws.rpc("prompt.submit", AttachmentSubmit.fallbackParams(sub.params, text, atts), 30_000L)
                                } else {
                                    throw e
                                }
                            }
                            // Receipt received: remove from outbox and clear the draft it came from.
                            if (!graph.outboxStore.markDelivered(submissionId)) {
                                // Could not remove from durable storage: keep it as unclear receipt.
                                graph.outboxStore.markUnknown(submissionId)
                            }
                            store.applySubmitResult(sub.submissionId, res)
                            if (graph.draftStore.load(host.id, host.profile, sessionId) == text) {
                                graph.draftStore.clear(host.id, host.profile, sessionId)
                            }
                        } catch (e: CancellationException) {
                            graph.outboxStore.markUnknown(submissionId)
                            throw e
                        } catch (e: Exception) {
                            val explicitReject = e is GatewayRpcException && e.code != null
                            if (explicitReject) {
                                graph.outboxStore.markFailed(submissionId)
                                store.submitFailed(sub.submissionId, e.message ?: "发送失败")
                            } else {
                                // Disconnect / timeout / unclear receipt: never auto-resend, keep as unknown.
                                graph.outboxStore.markUnknown(submissionId)
                                store.submitFailed(
                                    sub.submissionId,
                                    "已记入待办发件箱，请核对后重发",
                                    kind = "unknown",
                                )
                            }
                        }
                    }
                } else {
                    graph.outboxStore.discard(submissionId)
                }
            }
        }
    }

    fun startRetry(m: ChatMessage) {
        val subId = m.submissionId ?: return
        if (retryingId != null) return
        retryingId = subId
        val prevStatus = if (m.status == "unknown") "unknown" else "failed"
        scope.launch {
            try {
                val existing = graph.outboxStore.find(subId) ?: run {
                    val fresh = OutboxItem(
                        submissionId = subId,
                        hostId = host.id,
                        profile = host.profile,
                        sessionId = sessionId,
                        text = m.text,
                        createdAt = System.currentTimeMillis(),
                        status = OutboxStatus.FAILED,
                    )
                    if (graph.outboxStore.enqueue(fresh)) fresh else null
                }
                if (existing == null) {
                    store.setError("找不到原消息记录，无法重试")
                    return@launch
                }
                val prevOutbox = existing.status
                val started = graph.outboxStore.resend(subId)
                if (started == null) {
                    store.setError("无法写入本机发件箱，未重试")
                    return@launch
                }
                var resumed = false
                try {
                    // 1) Resume the session before resubmitting (fresh WS subscription / state fence).
                    val snap = ws.rpc("session.resume", JSONObject().put("session_id", sessionId), 20_000L)
                    store.applyResume(snap)
                    resumed = true
                    // 2) Resend with the original submission_id and attachments.
                    val sub = store.submit(
                        started.text,
                        submissionId = started.submissionId,
                        attachments = started.attachments,
                    ) ?: throw IllegalStateException("消息内容为空，无法重试")
                    val baseParams = if (started.attachments.isNotEmpty() && !ws.attachmentsAllowed) {
                        AttachmentSubmit.fallbackParams(sub.params, started.text, started.attachments)
                    } else {
                        sub.params
                    }
                    val res: JSONObject = try {
                        ws.rpc("prompt.submit", baseParams, 30_000L)
                    } catch (e: GatewayRpcException) {
                        if (started.attachments.isNotEmpty() && AttachmentSubmit.isUnsupportedMessage(e.message)) {
                            ws.rpc(
                                "prompt.submit",
                                AttachmentSubmit.fallbackParams(sub.params, started.text, started.attachments),
                                30_000L,
                            )
                        } else {
                            throw e
                        }
                    }
                    if (!graph.outboxStore.markDelivered(subId)) graph.outboxStore.markUnknown(subId)
                    store.applySubmitResult(subId, res)
                    if (graph.draftStore.load(host.id, host.profile, sessionId) == started.text) {
                        graph.draftStore.clear(host.id, host.profile, sessionId)
                    }
                } catch (e: CancellationException) {
                    graph.outboxStore.markUnknown(subId)
                    store.submitFailed(subId, "重试已中断", kind = "unknown")
                    throw e
                } catch (e: Exception) {
                    val explicitReject = e is GatewayRpcException && e.code != null
                    when {
                        !resumed -> {
                            if (prevOutbox == OutboxStatus.FAILED) graph.outboxStore.markFailed(subId)
                            else graph.outboxStore.markUnknown(subId)
                            store.submitFailed(subId, "重试前同步会话失败：${e.message ?: "请稍后重试"}", kind = prevStatus)
                        }
                        explicitReject -> {
                            graph.outboxStore.markFailed(subId)
                            store.submitFailed(subId, e.message ?: "发送失败", kind = "failed")
                        }
                        else -> {
                            graph.outboxStore.markUnknown(subId)
                            store.submitFailed(subId, "${e.message ?: "未收到回执"}，可核对后重试", kind = "unknown")
                        }
                    }
                }
            } finally {
                retryingId = null
            }
        }
    }

    val doStop: () -> Unit = {
        store.interruptParams()?.let { params ->
            scope.launch {
                try {
                    ws.rpc("session.interrupt", params, 10_000L)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    store.setError("停止失败：${e.message ?: "未知错误"}")
                }
            }
        }
    }

    DisposableEffect(store) {
        store.onChange = { next ->
            ui = next
            graph.pendingCenter.update(
                host.id,
                host.profile,
                sessionId,
                next.title ?: initialTitle,
                next.pending,
            )
        }
        store.onResync = { scope.launch { doResume() } }
        onDispose {
            store.onChange = null
            store.onResync = null
        }
    }

    DisposableEffect(ws) {
        val jobIn = scope.launch {
            ws.inbound.collect { frame ->
                when (frame) {
                    is GatewayInbound.Event -> {
                        store.applyEvent(frame.type, frame.payload, frame.sessionId)
                    }
                    is GatewayInbound.ServerRequest -> {
                        // Notifications/pending for background sessions are handled by GatewayHub;
                        // the open screen only applies the card to its store and replies.
                        val accepted = store.applyServerRequest(frame.id, frame.method, frame.params)
                        if (accepted) {
                            if (frame.method == "approval") {
                                val rid = frame.params.optString("request_id", "").ifBlank { frame.id }
                                val sid = frame.params.optString("session_id", "").ifBlank { sessionId }
                                launch {
                                    runCatching {
                                        ws.rpc(
                                            "approval.received",
                                            JSONObject().put("session_id", sid).put("request_id", rid),
                                            10_000L,
                                        )
                                    }
                                }
                            }
                        } else {
                            ws.replyError(frame.id, "unsupported request", -32601)
                        }
                    }
                }
            }
        }
        val jobState = scope.launch {
            ws.state.collect { st ->
                conn = st
                if (st == GatewayState.Ready) {
                    store.updateCapabilities(ws.canonicalClarifyBatch, ws.serverRequests, ws.attachmentsAllowed)
                    scope.launch { doResume() }
                }
            }
        }
        // The connection is owned by AppGraph.gatewayHub and survives leaving this screen.
        ws.start()
        onDispose {
            jobIn.cancel()
            jobState.cancel()
        }
    }

    BackHandler(onBack = onBack)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        AhScreenTopBar(
            title = ui.title?.takeIf { it.isNotBlank() } ?: initialTitle.ifBlank { "会话" },
            onBack = onBack,
        ) {
            val badge = when (conn) {
                GatewayState.Ready -> "已连接"
                GatewayState.Connecting -> "连接中"
                is GatewayState.Offline -> "重连中"
                is GatewayState.Unauthorized -> if ((conn as GatewayState.Unauthorized).reason == "device_unpaired") "未配对" else "未登录"
                GatewayState.Idle -> ""
            }
            if (badge.isNotEmpty()) {
                AhBadge(
                    text = badge,
                    bg = if (conn == GatewayState.Ready) c.tint else c.warm,
                    fg = if (conn == GatewayState.Ready) c.signal else c.warn,
                )
            }
        }

        val unauthorized = conn as? GatewayState.Unauthorized
        if (unauthorized != null) {
            val msg = if (unauthorized.reason == "device_unpaired") {
                "设备未配对或已被撤销，请在电脑端重新配对"
            } else {
                "登录已失效，请返回并重新登录"
            }
            AhErrorBanner(msg, Modifier.padding(horizontal = AhSpace.s4, vertical = AhSpace.s1))
        } else if (conn is GatewayState.Offline) {
            Text(
                text = "连接已断开，正在重连…",
                style = AhType.caption,
                color = c.warn,
                modifier = Modifier.padding(horizontal = AhSpace.s4, vertical = AhSpace.s1),
            )
        }
        ui.error?.takeIf { it.isNotBlank() }?.let {
            AhErrorBanner(it, Modifier.padding(horizontal = AhSpace.s4, vertical = AhSpace.s1))
        }

        val listState = rememberLazyListState()
        LaunchedEffect(ui.messages.size, ui.pending.size, ui.messages.lastOrNull()?.text?.length ?: 0) {
            val total = listState.layoutInfo.totalItemsCount
            if (total > 0) runCatching { listState.animateScrollToItem(total - 1) }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = AhSpace.s4, vertical = AhSpace.s3),
            verticalArrangement = Arrangement.spacedBy(AhSpace.s3),
        ) {
            if (ui.historyHasMore || ui.historyLoading || ui.historyError != null) {
                item(key = "history") {
                    HistoryRow(
                        loading = ui.historyLoading,
                        hasMore = ui.historyHasMore,
                        error = ui.historyError,
                        onLoadEarlier = { scope.launch { loadRestHistory(ui.historyCursor) } },
                    )
                }
            }
            if (!ui.loaded && ui.messages.isEmpty()) {
                item(key = "loading") { SyncRow() }
            } else if (ui.messages.isEmpty() && ui.pending.isEmpty()) {
                item(key = "empty") { EmptyChat() }
            }
            items(items = ui.messages, key = { "m_" + it.id }) { m ->
                MessageItem(
                    m = m,
                    retrying = retryingId == m.submissionId,
                    onRetry = { target ->
                        if (target.status == "unknown") confirmRetry = target else startRetry(target)
                    },
                )
            }
            items(items = ui.pending, key = { "p_" + it.key }) { card ->
                PendingCardItem(
                    card = card,
                    onApproval = { choice ->
                        store.approvalReply(card.key, choice)?.let { sendReplies(card.key, it) }
                    },
                    onClarify = { answers ->
                        store.clarifyReplySelections(card.key, answers)?.let { sendReplies(card.key, it) }
                    },
                )
            }
            if (ui.gap) {
                item(key = "gap") { Text("消息不完整，正在重新同步…", style = AhType.caption, color = c.warn) }
            }
            item(key = "tail") { Spacer(Modifier.height(1.dp)) }
        }

        Surface(color = c.paper, contentColor = c.ink, shadowElevation = 0.dp) {
            Column {
                HorizontalDivider(color = c.line, thickness = AhSize.border)
                if (attachments.isNotEmpty()) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s4, vertical = AhSpace.s2),
                        horizontalArrangement = Arrangement.spacedBy(AhSpace.s2),
                        verticalArrangement = Arrangement.spacedBy(AhSpace.s1),
                    ) {
                        for (att in attachments) {
                            Surface(
                                color = c.tint,
                                contentColor = c.signal,
                                shape = RoundedCornerShape(AhRadius.control),
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = AhSpace.s2, end = AhSpace.s1, top = 2.dp, bottom = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "📎 ${att.name}",
                                        style = AhType.caption,
                                        color = c.signal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 220.dp),
                                    )
                                    Text(
                                        text = " ×",
                                        style = AhType.ui,
                                        color = c.signal,
                                        modifier = Modifier
                                            .clickable(enabled = !uploading) {
                                                attachments = attachments.filterNot { it == att }
                                            }
                                            .padding(horizontal = AhSpace.s1, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                if (uploading) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s4, vertical = AhSpace.s1),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), color = c.signal, strokeWidth = 2.dp)
                        Spacer(Modifier.width(AhSpace.s2))
                        Text(
                            text = "正在上传 ${uploadName ?: ""}…",
                            style = AhType.caption,
                            color = c.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else if (uploadError != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s4, vertical = AhSpace.s1),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "附件上传失败：${uploadError ?: ""}",
                            style = AhType.caption,
                            color = c.danger,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (retainedUri != null) {
                            Text(
                                text = "重试",
                                style = AhType.ui,
                                color = c.signal,
                                modifier = Modifier
                                    .clickable(enabled = !uploading) { retainedUri?.let { uploadFromUri(it) } }
                                    .padding(horizontal = AhSpace.s2, vertical = AhSpace.s1),
                            )
                        }
                        Text(
                            text = "取消",
                            style = AhType.ui,
                            color = c.muted,
                            modifier = Modifier
                                .clickable(enabled = !uploading) {
                                    uploadError = null
                                    retainedUri = null
                                    uploadName = null
                                }
                                .padding(horizontal = AhSpace.s1, vertical = AhSpace.s1),
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s4, vertical = AhSpace.s2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "📎",
                        style = AhType.section,
                        color = if (uploading) c.muted else c.signal,
                        modifier = Modifier
                            .clickable(enabled = !uploading) { filePicker.launch(arrayOf("*/*")) }
                            .padding(horizontal = AhSpace.s1, vertical = AhSpace.s1),
                    )
                    Spacer(Modifier.width(AhSpace.s1))
                    OutlinedTextField(
                        value = input,
                        onValueChange = { value ->
                            input = value
                            draftSync.onUserInput(value)
                        },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("输入消息…", style = AhType.body, color = c.muted) },
                        textStyle = AhType.body,
                        colors = ahFieldColors(),
                        shape = RoundedCornerShape(AhRadius.control),
                        maxLines = 4,
                    )
                    Spacer(Modifier.width(AhSpace.s2))
                    val busy = ui.running || ui.busy
                    if (busy) {
                        AhSecondaryButton(
                            text = "停止",
                            onClick = doStop,
                            enabled = conn == GatewayState.Ready,
                        )
                    } else {
                        AhPrimaryButton(
                            text = "发送",
                            onClick = doSend,
                            enabled = (input.isNotBlank() || attachments.isNotEmpty()) &&
                                conn == GatewayState.Ready && ui.loaded && !uploading,
                        )
                    }
                }
            }
        }
    }

    confirmRetry?.let { target ->
        AlertDialog(
            onDismissRequest = { if (retryingId == null) confirmRetry = null },
            containerColor = c.paper,
            title = { Text("重试这条消息？", style = AhType.section, color = c.ink) },
            text = {
                Column {
                    Text(
                        "上次没有收到回执，消息可能已经送达。重试会沿用原提交 ID 重新发送，可能产生重复消息。",
                        style = AhType.body,
                        color = c.muted,
                    )
                    if (target.attachments.isNotEmpty()) {
                        Spacer(Modifier.height(AhSpace.s2))
                        Text(
                            "同时带原附件：" + target.attachments.joinToString("、"),
                            style = AhType.caption,
                            color = c.signal,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRetry = null
                        startRetry(target)
                    },
                    enabled = retryingId == null,
                ) {
                    Text("确认重试", style = AhType.ui, color = c.signal)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRetry = null }, enabled = retryingId == null) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }
}

@Composable
private fun HistoryRow(
    loading: Boolean,
    hasMore: Boolean,
    error: String?,
    onLoadEarlier: () -> Unit,
) {
    val c = AhTheme.colors
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (loading) {
            Text("正在加载更早消息…", style = AhType.caption, color = c.muted)
        } else if (error != null) {
            Text("历史消息加载失败：$error", style = AhType.caption, color = c.danger)
            Spacer(Modifier.height(AhSpace.s1))
            Text(
                text = "重试",
                style = AhType.ui,
                color = c.signal,
                modifier = Modifier.clickable { onLoadEarlier() }.padding(horizontal = AhSpace.s2, vertical = 2.dp),
            )
        } else if (hasMore) {
            Text(
                text = "加载更早消息",
                style = AhType.ui,
                color = c.signal,
                modifier = Modifier.clickable { onLoadEarlier() }.padding(horizontal = AhSpace.s2, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun SyncRow() {
    val c = AhTheme.colors
    Box(Modifier.fillMaxWidth().padding(top = AhSpace.s8), contentAlignment = Alignment.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), color = c.signal, strokeWidth = 2.dp)
            Spacer(Modifier.width(AhSpace.s2))
            Text("正在同步会话…", style = AhType.caption, color = c.muted)
        }
    }
}

@Composable
private fun EmptyChat() {
    val c = AhTheme.colors
    Box(Modifier.fillMaxWidth().padding(top = AhSpace.s8), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("还没有消息", style = AhType.section, color = c.ink)
            Spacer(Modifier.height(AhSpace.s2))
            Text("在下方输入消息开始对话。", style = AhType.caption, color = c.muted)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageItem(
    m: ChatMessage,
    retrying: Boolean = false,
    onRetry: (ChatMessage) -> Unit = {},
) {
    val c = AhTheme.colors
    val context = LocalContext.current
    if (m.role == "user") {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            Surface(
                color = c.tint,
                contentColor = c.ink,
                shape = RoundedCornerShape(AhRadius.control),
                modifier = Modifier
                    .widthIn(max = 320.dp)
                    .combinedClickable(onClick = {}, onLongClick = { copyMessage(context, m) }),
            ) {
                Column(modifier = Modifier.padding(horizontal = AhSpace.s3, vertical = AhSpace.s2)) {
                    if (m.attachments.isNotEmpty()) {
                        for (name in m.attachments) {
                            Text(
                                text = "📎 $name",
                                style = AhType.caption,
                                color = c.signal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (m.text.isNotBlank()) Spacer(Modifier.height(AhSpace.s1))
                    }
                    if (m.text.isNotBlank()) {
                        Text(
                            text = m.text,
                            style = AhType.body,
                            color = c.ink,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "复制",
                    style = AhType.time,
                    color = c.muted,
                    modifier = Modifier
                        .clickable { copyMessage(context, m) }
                        .padding(horizontal = AhSpace.s1, vertical = 2.dp),
                )
            }
            when (m.status) {
                "sending" -> Text("发送中…", style = AhType.time, color = c.muted, modifier = Modifier.padding(top = 2.dp))
                "queued" -> Text("排队中", style = AhType.time, color = c.warn, modifier = Modifier.padding(top = 2.dp))
                "failed", "unknown" -> Row(
                    modifier = Modifier.padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        (if (m.status == "unknown") "回执不明" else "发送失败") + (m.error?.let { "：$it" } ?: ""),
                        style = AhType.time,
                        color = c.danger,
                        modifier = Modifier.widthIn(max = 260.dp),
                    )
                    if (m.submissionId != null) {
                        Text(
                            text = if (retrying) "重试中…" else "重试",
                            style = AhType.time,
                            color = if (retrying) c.muted else c.signal,
                            modifier = Modifier
                                .clickable(enabled = !retrying) { onRetry(m) }
                                .padding(horizontal = AhSpace.s2, vertical = 2.dp),
                        )
                    }
                }
                "cancelled" -> Text("已取消", style = AhType.time, color = c.muted, modifier = Modifier.padding(top = 2.dp))
                else -> Unit
            }
        }
    } else {
        AssistantItem(m)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AssistantItem(m: ChatMessage) {
    val c = AhTheme.colors
    val context = LocalContext.current
    var showReasoning by remember(m.id) { mutableStateOf(false) }
    var showTools by remember(m.id) { mutableStateOf(true) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
        if (m.reasoning.isNotBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { showReasoning = !showReasoning }.padding(vertical = AhSpace.s1),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (showReasoning) "▾ 思考" else "▸ 思考", style = AhType.caption, color = c.signal)
                Spacer(Modifier.width(AhSpace.s2))
                if (!showReasoning) Text("${m.reasoning.length} 字", style = AhType.time, color = c.muted)
            }
            if (showReasoning) {
                Surface(color = c.soft, shape = RoundedCornerShape(AhRadius.control), modifier = Modifier.fillMaxWidth()) {
                    Text(m.reasoning, style = AhType.caption, color = c.muted, modifier = Modifier.padding(AhSpace.s3))
                }
                Spacer(Modifier.height(AhSpace.s1))
            }
        }
        if (m.tools.isNotEmpty()) {
            Surface(color = c.soft, shape = RoundedCornerShape(AhRadius.control), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = AhSpace.s3, vertical = AhSpace.s2)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { showTools = !showTools },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(if (showTools) "▾" else "▸", style = AhType.caption, color = c.muted)
                        Spacer(Modifier.width(AhSpace.s1))
                        Text("工具调用 ${m.tools.size} 次", style = AhType.caption, color = c.muted, modifier = Modifier.weight(1f))
                    }
                    if (showTools) {
                        for (t in m.tools) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = AhSpace.s1),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = t.name,
                                    style = AhType.ui,
                                    color = c.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(AhSpace.s2))
                                val label = when (t.status) {
                                    "done" -> "完成"
                                    "error" -> "失败"
                                    else -> "运行中"
                                }
                                val col = when (t.status) {
                                    "done" -> c.signal
                                    "error" -> c.danger
                                    else -> c.warn
                                }
                                Text(
                                    text = label + (t.durationS?.let { String.format(Locale.US, " %.1fs", it) } ?: ""),
                                    style = AhType.time,
                                    color = col,
                                )
                            }
                            if (!t.detail.isNullOrBlank()) {
                                Text(
                                    text = t.detail ?: "",
                                    style = AhType.time,
                                    color = c.muted,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(AhSpace.s1))
        }
        val body = if (m.text.isBlank() && m.streaming) "…" else m.text
        Surface(
            color = c.paper,
            contentColor = c.ink,
            shape = RoundedCornerShape(AhRadius.control),
            modifier = Modifier
                .widthIn(max = 340.dp)
                .combinedClickable(onClick = {}, onLongClick = { copyMessage(context, m) }),
        ) {
            Text(
                text = body + if (m.streaming && m.text.isNotBlank()) " ▍" else "",
                style = AhType.body,
                color = c.ink,
                modifier = Modifier.padding(horizontal = AhSpace.s3, vertical = AhSpace.s2),
            )
        }
        Row(
            modifier = Modifier.padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "复制",
                style = AhType.time,
                color = c.muted,
                modifier = Modifier
                    .clickable { copyMessage(context, m) }
                    .padding(horizontal = AhSpace.s1, vertical = 2.dp),
            )
        }
        if (m.error != null) {
            Spacer(Modifier.height(AhSpace.s1))
            Text(m.error, style = AhType.caption, color = c.danger)
        } else if (m.status == "paused") {
            Spacer(Modifier.height(AhSpace.s1))
            Text("已暂停，继续生成中…", style = AhType.caption, color = c.warn)
        } else if (m.status == "interrupted") {
            Spacer(Modifier.height(AhSpace.s1))
            Text("已中断", style = AhType.caption, color = c.warn)
        }
    }
}

private fun copyMessage(context: Context, m: ChatMessage) {
    val text = MessageCopy.body(m)
    if (text.isBlank()) {
        Toast.makeText(context, "没有可复制的文字", Toast.LENGTH_SHORT).show()
        return
    }
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    if (cm == null) {
        Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show()
        return
    }
    cm.setPrimaryClip(ClipData.newPlainText("message", text))
    Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
}

private fun choiceLabel(choice: String): String = when (choice) {
    "once" -> "允许一次"
    "session" -> "本会话允许"
    "always" -> "总是允许"
    "deny" -> "拒绝"
    else -> choice
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PendingCardItem(
    card: PendingCard,
    onApproval: (String) -> Unit,
    onClarify: (Map<String, List<String>>) -> Unit,
) {
    val c = AhTheme.colors
    val answers = remember(card.key) { mutableStateMapOf<String, List<String>>() }
    val typed = remember(card.key) { mutableStateMapOf<String, String>() }
    AhCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(AhSpace.s3)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AhBadge(
                    text = if (card.kind == "approval") "需要审批" else "需要确认",
                    bg = c.warm,
                    fg = c.warn,
                )
                Spacer(Modifier.width(AhSpace.s2))
                card.toolName?.let { Text(it, style = AhType.time, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            if (card.kind == "approval") {
                val cmd = card.command ?: card.description ?: "待审批操作"
                Spacer(Modifier.height(AhSpace.s2))
                Text(cmd, style = AhType.code, color = c.ink)
                card.description?.takeIf { it != cmd }?.let {
                    Spacer(Modifier.height(AhSpace.s1))
                    Text(it, style = AhType.caption, color = c.muted)
                }
                Spacer(Modifier.height(AhSpace.s2))
                val choices = if (card.choices.isEmpty()) listOf("once", "session", "always", "deny") else card.choices
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(AhSpace.s2),
                    verticalArrangement = Arrangement.spacedBy(AhSpace.s2),
                ) {
                    for (ch in choices) {
                        if (ch == "deny") {
                            AhSecondaryButton(text = choiceLabel(ch), onClick = { onApproval(ch) }, enabled = !card.sending)
                        } else {
                            AhPrimaryButton(text = choiceLabel(ch), onClick = { onApproval(ch) }, enabled = !card.sending)
                        }
                    }
                }
            } else {
                Spacer(Modifier.height(AhSpace.s2))
                val qs = card.questions.ifEmpty { listOf(ClarifyQuestion(null, "", card.choices)) }
                fun effective(q: ClarifyQuestion): List<String> {
                    val qkey = q.qid ?: ""
                    val typedVal = typed[qkey]?.trim().orEmpty()
                    val chosen = answers[qkey].orEmpty()
                    return when {
                        q.multiSelect -> if (typedVal.isNotEmpty() && typedVal !in chosen) chosen + typedVal else chosen
                        typedVal.isNotEmpty() -> listOf(typedVal)
                        else -> chosen
                    }
                }
                val missing = qs.filter { it.required && effective(it).isEmpty() }
                val hasOptional = qs.any { !it.required }
                for (q in qs) {
                    val qkey = q.qid ?: ""
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (q.question.isNotBlank()) {
                            Text(q.question, style = AhType.row, color = c.ink, modifier = Modifier.weight(1f, fill = false))
                            Spacer(Modifier.width(AhSpace.s1))
                        }
                        Text(
                            text = if (q.required) "必填" else "可跳过",
                            style = AhType.time,
                            color = if (q.required) c.warn else c.muted,
                        )
                        if (q.multiSelect) {
                            Spacer(Modifier.width(AhSpace.s1))
                            Text("多选", style = AhType.time, color = c.signal)
                        }
                    }
                    Spacer(Modifier.height(AhSpace.s1))
                    if (q.choices.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(AhSpace.s2),
                            verticalArrangement = Arrangement.spacedBy(AhSpace.s2),
                        ) {
                            for (ch in q.choices) {
                                val selected = effective(q).contains(ch)
                                val label = if (q.multiSelect) (if (selected) "☑ " else "☐ ") + ch else ch
                                if (selected) {
                                    AhPrimaryButton(
                                        text = label,
                                        onClick = {
                                            if (q.multiSelect) {
                                                answers[qkey] = answers[qkey].orEmpty().let { cur ->
                                                    if (ch in cur) cur - ch else cur + ch
                                                }
                                            } else {
                                                typed[qkey] = ""
                                            }
                                        },
                                        enabled = !card.sending,
                                    )
                                } else {
                                    AhSecondaryButton(
                                        text = label,
                                        onClick = {
                                            if (q.multiSelect) {
                                                answers[qkey] = answers[qkey].orEmpty().let { cur -> cur + ch }
                                            } else {
                                                answers[qkey] = listOf(ch)
                                                typed[qkey] = ""
                                            }
                                        },
                                        enabled = !card.sending,
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(AhSpace.s1))
                    }
                    OutlinedTextField(
                        value = typed[qkey].orEmpty(),
                        onValueChange = { typed[qkey] = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = {
                            Text(
                                when {
                                    q.multiSelect -> "或补充自定义答案（可选）"
                                    q.choices.isEmpty() -> if (q.required) "输入回答（必填）" else "输入回答（可跳过）"
                                    else -> "或自行输入"
                                },
                                style = AhType.caption,
                                color = c.muted,
                            )
                        },
                        textStyle = AhType.body,
                        colors = ahFieldColors(),
                        shape = RoundedCornerShape(AhRadius.control),
                        enabled = !card.sending,
                    )
                    Spacer(Modifier.height(AhSpace.s1))
                }
                if (missing.isNotEmpty()) {
                    Text(
                        text = "还有 ${missing.size} 道必填题未回答",
                        style = AhType.time,
                        color = c.danger,
                    )
                    Spacer(Modifier.height(AhSpace.s1))
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(AhSpace.s2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AhPrimaryButton(
                        text = if (card.sending) "提交中…" else "提交",
                        onClick = {
                            onClarify(qs.associate { (it.qid ?: "") to effective(it) })
                        },
                        enabled = missing.isEmpty() && !card.sending,
                    )
                    if (hasOptional) {
                        AhSecondaryButton(
                            text = "跳过",
                            onClick = {
                                onClarify(qs.associate { (it.qid ?: "") to (if (it.required) effective(it) else emptyList()) })
                            },
                            enabled = missing.isEmpty() && !card.sending,
                        )
                    }
                }
            }
            if (card.sending) {
                Spacer(Modifier.height(AhSpace.s1))
                Text("提交中…", style = AhType.time, color = c.muted)
            }
            card.sendError?.let {
                Spacer(Modifier.height(AhSpace.s1))
                Text("提交失败：$it", style = AhType.time, color = c.danger)
            }
        }
    }
}

private data class PickedFile(val name: String, val mime: String, val bytes: ByteArray)

/** Reads a SAF document fully into memory (never to disk); enforces the 16MB cap while streaming. */
private fun readPickedFile(context: Context, uri: Uri): PickedFile {
    var name = ""
    var size = -1L
    runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val ni = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (ni >= 0 && !cursor.isNull(ni)) name = cursor.getString(ni) ?: ""
                val si = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (si >= 0 && !cursor.isNull(si)) size = cursor.getLong(si)
            }
        }
    }
    if (name.isBlank()) {
        name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "attachment"
    }
    if (UploadLimits.exceedsLimit(size)) {
        throw IllegalStateException("文件超过 16MB 上限（${PreviewPolicy.formatSize(size)}），暂不支持上传")
    }
    val reportedMime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
    val mime = UploadMime.resolve(name, reportedMime)
    val stream = context.contentResolver.openInputStream(uri)
        ?: throw IllegalStateException("无法读取所选文件")
    val bytes = stream.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (UploadLimits.exceedsLimit(total)) {
                throw IllegalStateException("文件超过 16MB 上限，暂不支持上传")
            }
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }
    return PickedFile(name = name, mime = mime, bytes = bytes)
}

private const val HISTORY_PAGE_SIZE = 100
