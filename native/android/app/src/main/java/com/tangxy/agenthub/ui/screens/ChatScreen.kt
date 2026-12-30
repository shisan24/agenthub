package com.tangxy.agenthub.ui.screens

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tangxy.agenthub.data.AttachmentSubmit
import com.tangxy.agenthub.data.AudioDataUrl
import com.tangxy.agenthub.data.AudioLimits
import com.tangxy.agenthub.data.AudioRec
import com.tangxy.agenthub.data.ChatMessage
import com.tangxy.agenthub.data.ChatStore
import com.tangxy.agenthub.data.ClarifyQuestion
import com.tangxy.agenthub.data.DraftSync
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HostRepository
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.MessageCopy
import com.tangxy.agenthub.data.ModelChoice
import com.tangxy.agenthub.data.ModelOptions
import com.tangxy.agenthub.data.MutateOp
import com.tangxy.agenthub.data.OutboxAttachment
import com.tangxy.agenthub.data.OutboxItem
import com.tangxy.agenthub.data.OutboxStatus
import com.tangxy.agenthub.data.OutboxStore
import com.tangxy.agenthub.data.PendingCard
import com.tangxy.agenthub.data.PreviewPolicy
import com.tangxy.agenthub.data.ReasoningChoice
import com.tangxy.agenthub.data.Reply
import com.tangxy.agenthub.data.SessionExport
import com.tangxy.agenthub.data.SessionOps
import com.tangxy.agenthub.data.SlashCommand
import com.tangxy.agenthub.data.SlashCommands
import com.tangxy.agenthub.data.SlashParse
import com.tangxy.agenthub.data.SlashResult
import com.tangxy.agenthub.data.SpeechText
import com.tangxy.agenthub.data.Transcript
import com.tangxy.agenthub.data.UploadLimits
import com.tangxy.agenthub.data.UploadMime
import com.tangxy.agenthub.net.GatewayInbound
import com.tangxy.agenthub.net.GatewayRpcException
import com.tangxy.agenthub.net.GatewayState
import com.tangxy.agenthub.net.SessionCreate
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.MicPermission
import com.tangxy.agenthub.ui.VoicePlayer
import com.tangxy.agenthub.ui.VoiceRecorder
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

private sealed interface OpsConfirm {
    data object Compress : OpsConfirm
    data object Branch : OpsConfirm
    data class Rewind(val target: ChatMessage) : OpsConfirm
}

/**
 * Real chat screen (M2): WS gateway + ChatStore reducer.
 * Resume snapshot on gateway.ready, live streaming events, approvals/clarify cards, submit/interrupt.
 * M11 adds the session operations panel (compress / branch / rewind / model / reasoning / export).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    graph: AppGraph,
    host: HostEntry,
    sessionId: String,
    initialTitle: String,
    onBack: () -> Unit,
    onOpenSession: (String, String) -> Unit = { _, _ -> },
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

    // M12 slash commands: catalog (cached in memory), completion rows and keyboard selection.
    val slashCacheKey = remember(host.id, host.profile, sessionId) {
        SlashCommands.cacheKey(host.id, host.profile, sessionId)
    }
    var slashCommands by remember(host.id, host.profile, sessionId) {
        mutableStateOf(graph.slashCatalogCache.get(SlashCommands.cacheKey(host.id, host.profile, sessionId)) ?: emptyList())
    }
    var slashCatalogLoaded by remember(host.id, host.profile, sessionId) { mutableStateOf(false) }
    var slashIdx by remember(host.id, host.profile, sessionId) { mutableStateOf(0) }
    var slashMoved by remember { mutableStateOf(false) }
    var slashClosed by remember { mutableStateOf(false) }
    val inputFocus = remember { FocusRequester() }
    val slashRows = remember(input, slashCommands) { SlashCommands.suggestions(slashCommands, input) }
    val slashOpen = slashRows.isNotEmpty() && !slashClosed
    val slashActive = if (slashRows.isEmpty()) 0 else slashIdx.coerceIn(0, slashRows.lastIndex)

    // M10 voice input (record → transcribe → append to input) and read-aloud (TTS).
    val voiceRecorder = remember { VoiceRecorder(context.applicationContext) }
    val voicePlayer = remember { VoicePlayer() }
    var recording by remember { mutableStateOf(false) }
    var recordElapsedMs by remember { mutableStateOf(0L) }
    var recordJob by remember { mutableStateOf<Job?>(null) }
    var transcribing by remember { mutableStateOf(false) }
    var voiceError by remember { mutableStateOf<String?>(null) }
    var speakingId by remember(sessionId) { mutableStateOf<String?>(null) }
    var ttsBusyId by remember(sessionId) { mutableStateOf<String?>(null) }

    // M11 session operations: one session.mutate at a time, with confirm dialogs for edits.
    var opsOpen by remember(sessionId) { mutableStateOf(false) }
    var opBusy by remember(sessionId) { mutableStateOf<String?>(null) }
    var opError by remember(sessionId) { mutableStateOf<String?>(null) }
    var opInfo by remember(sessionId) { mutableStateOf<String?>(null) }
    var confirmOps by remember(sessionId) { mutableStateOf<OpsConfirm?>(null) }
    var showModelPicker by remember(sessionId) { mutableStateOf(false) }
    var modelChoices by remember(sessionId) { mutableStateOf<List<ModelChoice>?>(null) }
    var modelChoicesLoading by remember(sessionId) { mutableStateOf(false) }
    var modelChoicesError by remember(sessionId) { mutableStateOf<String?>(null) }
    var showReasoningPicker by remember(sessionId) { mutableStateOf(false) }
    var exportDraft by remember(sessionId) { mutableStateOf<String?>(null) }
    var branchChild by remember(sessionId) { mutableStateOf<String?>(null) }

    fun stopSpeaking() {
        voicePlayer.stop()
        speakingId = null
        ttsBusyId = null
    }

    fun stopRecording(transcribe: Boolean) {
        recordJob?.cancel()
        recordJob = null
        if (!recording && !voiceRecorder.isRecording) return
        recording = false
        val bytes = voiceRecorder.stop()
        recordElapsedMs = 0L
        if (!transcribe) return
        if (bytes == null || bytes.isEmpty()) {
            voiceError = "录音失败，请重试"
            return
        }
        if (AudioLimits.isTooLarge(bytes.size.toLong())) {
            voiceError = "录音超过 8MB 上限，请缩短录音后再试"
            return
        }
        transcribing = true
        voiceError = null
        scope.launch {
            try {
                val transcript = graph.hubApi.transcribeAudio(host.url, host.profile, AudioDataUrl.MIME_MP4, bytes)
                if (transcript.isBlank()) {
                    voiceError = "没有听清，请再说一次"
                } else {
                    // Editable, never auto-sent: append and keep the draft in sync.
                    val next = Transcript.append(input, transcript)
                    input = next
                    draftSync.onUserInput(next)
                    voiceError = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                voiceError = e.message ?: "转写失败"
            } finally {
                transcribing = false
            }
        }
    }

    fun startRecording() {
        if (transcribing || recording) return
        voiceError = null
        if (!voiceRecorder.start()) {
            voiceError = "无法开始录音，请检查麦克风是否被占用"
            return
        }
        recording = true
        recordElapsedMs = 0L
        val startedAt = SystemClock.elapsedRealtime()
        recordJob = scope.launch {
            while (isActive) {
                delay(100)
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                recordElapsedMs = elapsed
                if (AudioRec.autoStop(elapsed)) {
                    stopRecording(transcribe = true)
                    break
                }
            }
        }
    }

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startRecording() else voiceError = MicPermission.deniedMessage(context)
    }

    fun onMicClick() {
        if (transcribing) return
        when {
            recording -> stopRecording(transcribe = true)
            MicPermission.has(context) -> startRecording()
            else -> micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun toggleSpeak(m: ChatMessage) {
        if (ttsBusyId == m.id) {
            ttsBusyId = null
            return
        }
        if (speakingId == m.id) {
            stopSpeaking()
            return
        }
        val text = SpeechText.clean(MessageCopy.body(m))
        if (text == null) {
            Toast.makeText(context, "没有可朗读的文字", Toast.LENGTH_SHORT).show()
            return
        }
        voicePlayer.stop()
        speakingId = null
        ttsBusyId = m.id
        val messageId = m.id
        scope.launch {
            try {
                val dataUrl = graph.hubApi.speakText(host.url, host.profile, text)
                val payload = AudioDataUrl.decode(dataUrl) ?: throw IllegalStateException("朗读返回里没有音频")
                if (ttsBusyId != messageId) return@launch
                ttsBusyId = null
                val started = voicePlayer.play(
                    payload.bytes,
                    onDone = { if (speakingId == messageId) speakingId = null },
                    onError = {
                        if (speakingId == messageId) speakingId = null
                        Toast.makeText(context, "播放失败", Toast.LENGTH_SHORT).show()
                    },
                )
                if (started) {
                    speakingId = messageId
                } else {
                    Toast.makeText(context, "播放失败", Toast.LENGTH_SHORT).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ttsBusyId == messageId) ttsBusyId = null
                Toast.makeText(context, e.message ?: "朗读失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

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

    // M11: refresh the session after a mutate commits (resume snapshot carries new revision/model/messages).
    val refreshAfterMutate: suspend () -> Unit = {
        try {
            val snap = ws.rpc("session.resume", JSONObject().put("session_id", sessionId), 20_000L)
            store.applyResume(snap)
            if (ChatStore.needsRestHistory(snap)) loadRestHistory(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            store.setError("会话操作已完成，但刷新会话失败：${e.message ?: "未知错误"}")
        }
    }

    // M12: fetch slash command catalog once per connection; failures stay silent and non-blocking.
    suspend fun loadSlashCatalog() {
        try {
            val profile = HostRepository.sanitizeProfile(host.profile)
            val res = ws.rpc(
                "commands.catalog",
                SlashCommands.catalogParams(sessionId, profile),
                SlashCommands.CATALOG_TIMEOUT_MS,
            )
            val list = SlashCommands.parseCatalog(res)
            if (list.isNotEmpty()) {
                slashCommands = list
                graph.slashCatalogCache.put(slashCacheKey, list)
            }
            slashCatalogLoaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Silent: completion is optional and must never block the chat.
        }
    }

    fun mutateErrorText(op: MutateOp, e: Exception): String {
        val code = (e as? GatewayRpcException)?.code
        val reason = (e as? GatewayRpcException)?.reason ?: (e as? HubException)?.code
        val http = (e as? HubException)?.httpCode
        return SessionOps.errorMessage(op, e.message, code, http, reason)
    }

    fun runMutate(op: MutateOp, payload: JSONObject, onSuccess: suspend (JSONObject) -> Unit) {
        if (opBusy != null) return
        if (conn != GatewayState.Ready) {
            val msg = "${op.label}失败：连接尚未就绪"
            opError = msg
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            return
        }
        opBusy = op.wire
        opError = null
        opInfo = null
        scope.launch {
            try {
                // Fence values: REST mutation-snapshot first, falling back to the last resume counters.
                val snapshot = try {
                    graph.hubApi.mutationSnapshot(host.url, host.profile, sessionId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                val fence = SessionOps.fence(snapshot, store.state.revision, store.state.executionGeneration)
                val params = SessionOps.buildParams(
                    sessionId = sessionId,
                    requestId = SessionOps.newRequestId(),
                    fence = fence,
                    operation = op,
                    payload = payload,
                )
                val res = ws.rpc("session.mutate", params, op.timeoutMs)
                onSuccess(res)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = mutateErrorText(op, e)
                opError = msg
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            } finally {
                opBusy = null
            }
        }
    }

    fun compressNow(focus: String?) {
        runMutate(MutateOp.COMPRESS, SessionOps.compressPayload(focus)) { res ->
            val notice = SessionOps.compressNotice(res)
            opInfo = notice
            Toast.makeText(context, notice, Toast.LENGTH_SHORT).show()
            val pending = res.optString("status", "") == "pending" ||
                res.optJSONObject("result")?.optString("status", "") == "pending"
            if (!pending) refreshAfterMutate()
        }
    }

    fun loadModelChoices() {
        if (modelChoicesLoading) return
        modelChoicesLoading = true
        modelChoicesError = null
        scope.launch {
            try {
                val json = graph.hubApi.modelOptions(host.url, host.profile)
                modelChoices = ModelOptions.parse(json)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                modelChoicesError = "读取模型列表失败：${e.message ?: "未知错误"}"
            } finally {
                modelChoicesLoading = false
            }
        }
    }

    fun openModelPicker() {
        opsOpen = false
        showModelPicker = true
        if (modelChoices == null && !modelChoicesLoading) loadModelChoices()
    }

    fun submitModel(choice: ModelChoice) {
        showModelPicker = false
        if (choice.model == store.state.model &&
            (store.state.modelProvider.isNullOrBlank() || choice.provider == store.state.modelProvider)
        ) {
            Toast.makeText(context, "已是当前模型", Toast.LENGTH_SHORT).show()
            return
        }
        runMutate(MutateOp.MODEL, SessionOps.modelPayload(choice.model, choice.provider)) {
            opInfo = "已切换模型 ${choice.model}"
            Toast.makeText(context, opInfo, Toast.LENGTH_SHORT).show()
            refreshAfterMutate()
        }
    }

    fun submitReasoning(wire: String) {
        showReasoningPicker = false
        if (SessionOps.reasoningWire(store.state.reasoningEffort) == SessionOps.reasoningWire(wire)) {
            Toast.makeText(context, "已是当前思考强度", Toast.LENGTH_SHORT).show()
            return
        }
        runMutate(MutateOp.REASONING, SessionOps.reasoningPayload(wire)) {
            val label = SessionOps.reasoningLabel(wire)
            opInfo = "思考强度：$label"
            Toast.makeText(context, opInfo, Toast.LENGTH_SHORT).show()
            refreshAfterMutate()
        }
    }

    fun executeConfirm(action: OpsConfirm) {
        confirmOps = null
        when (action) {
            OpsConfirm.Compress -> compressNow(null)
            OpsConfirm.Branch -> runMutate(MutateOp.BRANCH, SessionOps.branchPayload()) { res ->
                val child = SessionOps.branchChildId(res, sessionId)
                if (child == null) {
                    val msg = "分叉失败：没有返回新会话"
                    opError = msg
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                } else {
                    opInfo = "已分叉为新会话"
                    branchChild = child
                    Toast.makeText(context, opInfo, Toast.LENGTH_SHORT).show()
                    // Refresh the session list cache so returning to the list sees the child too.
                    scope.launch {
                        runCatching {
                            val list = graph.hubApi.sessions(host.url, host.profile)
                            graph.sessionCacheStore.save(host.id, host.profile, list)
                        }
                    }
                }
            }
            is OpsConfirm.Rewind -> {
                val target = action.target.rowId
                if (target == null || target <= 0L) {
                    val msg = "回退失败：这条消息没有服务端行号，无法回退"
                    opError = msg
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    return
                }
                runMutate(MutateOp.REWIND, SessionOps.rewindPayload(target)) { res ->
                    val n = SessionOps.rewindCount(res)
                    val notice = if (n > 0) "已回退 $n 条消息" else "已回退"
                    opInfo = notice
                    Toast.makeText(context, notice, Toast.LENGTH_SHORT).show()
                    refreshAfterMutate()
                }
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

    // Shared outbox + prompt.submit pipeline for ordinary sends and slash `send/skill` results.
    val sendMessage: (String, List<OutboxAttachment>) -> Boolean = sm@{ textRaw, attsIn ->
        val text = textRaw.trim()
        val atts = attsIn
        if (text.isEmpty() && atts.isEmpty()) return@sm false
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
            return@sm false
        }
        if (!graph.outboxStore.markSending(submissionId)) {
            // Persisting the sending state failed: abort before touching the input/attachments.
            graph.outboxStore.discard(submissionId)
            store.setError("无法保存到本机发件箱，未发送；请检查存储空间后重试")
            return@sm false
        }
        val sub = store.submit(text, submissionId = submissionId, attachments = atts)
        if (sub == null) {
            graph.outboxStore.discard(submissionId)
            return@sm false
        }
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
        return@sm true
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

    // ---------------------------------------------------------------- M12 slash commands UI

    fun clearSlashInput(raw: String) {
        if (input.trim() == raw) {
            input = ""
            draftSync.onUserInput("")
            slashClosed = true
        }
    }

    fun pickSlash(cmd: SlashCommand) {
        val fill = SlashCommands.pickFill(cmd)
        input = fill
        draftSync.onUserInput(fill)
        slashIdx = 0
        slashMoved = false
        slashClosed = true
        runCatching { inputFocus.requestFocus() }
    }

    fun failSlash(text: String) {
        store.setError(text)
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    }

    fun runSlashNew(raw: String) {
        if (conn != GatewayState.Ready) {
            failSlash("新建会话失败：连接尚未就绪")
            return
        }
        scope.launch {
            try {
                val profile = HostRepository.sanitizeProfile(host.profile)
                val res = ws.rpc(
                    "session.create",
                    JSONObject().put("source", "tool").put("profile", profile),
                    25_000L,
                )
                val newId = SessionCreate.parseSessionId(res)
                    ?: throw IllegalStateException("服务器没有返回会话 ID")
                clearSlashInput(raw)
                onOpenSession(newId, "新会话")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failSlash("新建会话失败：${e.message?.takeIf { it.isNotBlank() } ?: "请稍后重试"}")
            }
        }
    }

    fun runSlashCompress(raw: String, focus: String?) {
        if (opBusy != null) {
            failSlash("压缩上下文失败：正在执行其他操作")
            return
        }
        if (conn != GatewayState.Ready) {
            failSlash("压缩上下文失败：连接尚未就绪")
            return
        }
        clearSlashInput(raw)
        compressNow(focus)
    }

    fun applySlashResult(raw: String, atts: List<OutboxAttachment>, result: SlashResult) {
        when (result) {
            is SlashResult.Alias -> failSlash("命令别名未解析：${result.target}")
            is SlashResult.Prefill -> {
                input = result.message
                draftSync.onUserInput(result.message)
                slashIdx = 0
                slashMoved = false
                slashClosed = true
                runCatching { inputFocus.requestFocus() }
            }
            is SlashResult.Send -> {
                val started = sendMessage(result.message, atts)
                if (started) {
                    if (input.trim() == raw) {
                        input = ""
                    }
                    if (graph.draftStore.load(host.id, host.profile, sessionId).trim() == raw) {
                        draftSync.onUserInput("")
                    }
                }
            }
            is SlashResult.Local -> {
                clearSlashInput(raw)
                store.addLocalAssistant(result.text)
            }
            SlashResult.Empty -> clearSlashInput(raw)
        }
    }

    fun runSlashRemote(raw: String, atts: List<OutboxAttachment>, parsed: SlashParse.Dispatch) {
        scope.launch {
            try {
                val profile = HostRepository.sanitizeProfile(host.profile)
                val first = ws.rpc(
                    "command.dispatch",
                    SlashCommands.dispatchParams(parsed.name, parsed.arg, sessionId, profile),
                    SlashCommands.DISPATCH_TIMEOUT_MS,
                )
                var result = SlashCommands.classifyDispatch(first)
                if (result is SlashResult.Alias) {
                    val second = ws.rpc(
                        "command.dispatch",
                        SlashCommands.dispatchParams(result.target, parsed.arg, sessionId, profile),
                        SlashCommands.DISPATCH_TIMEOUT_MS,
                    )
                    result = SlashCommands.classifyDispatch(second)
                }
                applySlashResult(raw, atts, result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val rpc = e as? GatewayRpcException
                if (SlashCommands.isUnsupported(rpc?.code, rpc?.reason, e.message)) {
                    // Unknown / unsupported command: send the original text as an ordinary message.
                    sendMessage(raw, atts)
                } else {
                    failSlash("命令执行失败：${e.message?.takeIf { it.isNotBlank() } ?: "未知错误"}")
                }
            }
        }
    }

    val doSend: () -> Unit = {
        val raw = input.trim()
        val atts = attachments
        if (raw.isNotEmpty() || atts.isNotEmpty()) {
            val parsed = if (SlashCommands.isSlashSubmission(raw, atts.size)) {
                SlashCommands.parse(raw)
            } else {
                SlashParse.NotSlash
            }
            when (parsed) {
                SlashParse.NotSlash -> sendMessage(raw, atts)
                SlashParse.New -> runSlashNew(raw)
                SlashParse.Stop -> {
                    clearSlashInput(raw)
                    doStop()
                }
                is SlashParse.Compress -> runSlashCompress(raw, parsed.focus)
                is SlashParse.Dispatch -> runSlashRemote(raw, atts, parsed)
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
                    if (!slashCatalogLoaded) scope.launch { loadSlashCatalog() }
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

    // Leaving the screen or backgrounding it stops the mic (discard, no upload) and playback.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                stopRecording(transcribe = false)
                stopSpeaking()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            recordJob?.cancel()
            voiceRecorder.cancel()
            voicePlayer.stop()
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
            Spacer(Modifier.width(AhSpace.s2))
            Text(
                text = "操作",
                style = AhType.ui,
                color = if (conn == GatewayState.Ready) c.signal else c.muted,
                modifier = Modifier
                    .clickable { opsOpen = true }
                    .padding(horizontal = AhSpace.s1, vertical = AhSpace.s1),
            )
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
        if (opBusy != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s4, vertical = AhSpace.s1),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), color = c.signal, strokeWidth = 2.dp)
                Spacer(Modifier.width(AhSpace.s2))
                val label = MutateOp.values().firstOrNull { it.wire == opBusy }?.label ?: opBusy
                Text("正在执行：${label}…", style = AhType.caption, color = c.muted)
            }
        }
        opError?.takeIf { it.isNotBlank() }?.let {
            AhErrorBanner(it, Modifier.padding(horizontal = AhSpace.s4, vertical = AhSpace.s1))
        }
        opInfo?.takeIf { it.isNotBlank() }?.let {
            Text(
                text = it,
                style = AhType.caption,
                color = c.signal,
                modifier = Modifier.padding(horizontal = AhSpace.s4, vertical = AhSpace.s1),
            )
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
                    speaking = speakingId == m.id,
                    ttsBusy = ttsBusyId == m.id,
                    onSpeak = { target -> toggleSpeak(target) },
                    canRewind = conn == GatewayState.Ready && opBusy == null && !ui.running &&
                        m.role == "user" && (m.rowId ?: 0L) > 0L,
                    onRewind = { target -> confirmOps = OpsConfirm.Rewind(target) },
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
                if (recording) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s4, vertical = AhSpace.s1),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("●", style = AhType.caption, color = c.danger)
                        Spacer(Modifier.width(AhSpace.s2))
                        Text(
                            text = AudioRec.recordingLabel(recordElapsedMs),
                            style = AhType.caption,
                            color = c.danger,
                            modifier = Modifier.weight(1f),
                        )
                        Text("点击 ⏹ 停止", style = AhType.time, color = c.muted)
                    }
                } else if (transcribing) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s4, vertical = AhSpace.s1),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), color = c.signal, strokeWidth = 2.dp)
                        Spacer(Modifier.width(AhSpace.s2))
                        Text("正在转写…", style = AhType.caption, color = c.muted)
                    }
                } else if (voiceError != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s4, vertical = AhSpace.s1),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "语音：${voiceError ?: ""}",
                            style = AhType.caption,
                            color = c.danger,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "知道了",
                            style = AhType.ui,
                            color = c.muted,
                            modifier = Modifier
                                .clickable { voiceError = null }
                                .padding(horizontal = AhSpace.s1, vertical = AhSpace.s1),
                        )
                    }
                }
                if (slashOpen) {
                    Surface(
                        color = c.paper,
                        contentColor = c.ink,
                        shape = RoundedCornerShape(AhRadius.control),
                        shadowElevation = 2.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AhSpace.s4, vertical = AhSpace.s1),
                    ) {
                        Column {
                            slashRows.forEachIndexed { index, cmd ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(if (index == slashActive) Modifier.background(c.tint) else Modifier)
                                        .clickable { pickSlash(cmd) }
                                        .padding(horizontal = AhSpace.s3, vertical = AhSpace.s2),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = cmd.name,
                                        style = AhType.ui,
                                        color = if (index == slashActive) c.signal else c.ink,
                                    )
                                    if (cmd.desc.isNotBlank()) {
                                        Spacer(Modifier.width(AhSpace.s2))
                                        Text(
                                            text = cmd.desc,
                                            style = AhType.caption,
                                            color = c.muted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s4, vertical = AhSpace.s2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (recording) "⏹" else "🎤",
                        style = AhType.section,
                        color = when {
                            recording -> c.danger
                            transcribing || uploading -> c.muted
                            else -> c.signal
                        },
                        modifier = Modifier
                            .clickable(enabled = !transcribing && !uploading) { onMicClick() }
                            .padding(horizontal = AhSpace.s1, vertical = AhSpace.s1),
                    )
                    Spacer(Modifier.width(AhSpace.s1))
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
                            slashIdx = 0
                            slashMoved = false
                            slashClosed = false
                        },
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(inputFocus)
                            .onPreviewKeyEvent { ev ->
                                if (!slashOpen || slashRows.isEmpty()) return@onPreviewKeyEvent false
                                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                when (ev.key) {
                                    Key.DirectionDown -> {
                                        slashIdx = (slashActive + 1) % slashRows.size
                                        slashMoved = true
                                        true
                                    }
                                    Key.DirectionUp -> {
                                        slashIdx = (slashActive - 1 + slashRows.size) % slashRows.size
                                        slashMoved = true
                                        true
                                    }
                                    Key.Enter -> if (slashMoved) {
                                        pickSlash(slashRows[slashActive])
                                        true
                                    } else {
                                        false
                                    }
                                    Key.Tab -> {
                                        pickSlash(slashRows[slashActive])
                                        true
                                    }
                                    Key.Escape -> {
                                        slashClosed = true
                                        true
                                    }
                                    else -> false
                                }
                            },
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

    // ------------------------------------------------------------ M11 session operations UI

    if (opsOpen) {
        Dialog(onDismissRequest = { if (opBusy == null) opsOpen = false }) {
            Surface(
                shape = RoundedCornerShape(AhRadius.card),
                color = c.paper,
                contentColor = c.ink,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AhSpace.s4)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("会话操作", style = AhType.section, color = c.ink, modifier = Modifier.weight(1f))
                        Text(
                            text = "关闭",
                            style = AhType.ui,
                            color = c.muted,
                            modifier = Modifier
                                .clickable(enabled = opBusy == null) { opsOpen = false }
                                .padding(AhSpace.s1),
                        )
                    }
                    val meta = listOfNotNull(
                        ui.model?.takeIf { it.isNotBlank() },
                        ui.modelProvider?.takeIf { it.isNotBlank() },
                        ui.reasoningEffort?.takeIf { it.isNotBlank() }
                            ?.let { "思考 ${SessionOps.reasoningLabel(it)}" },
                    ).joinToString(" · ")
                    if (meta.isNotEmpty()) Text("当前：$meta", style = AhType.caption, color = c.muted)
                    if (conn != GatewayState.Ready) {
                        Spacer(Modifier.height(AhSpace.s1))
                        Text(
                            "未连接：修改类操作需等待连接就绪；导出文本仍可用",
                            style = AhType.caption,
                            color = c.warn,
                        )
                    }
                    opError?.takeIf { it.isNotBlank() }?.let {
                        Spacer(Modifier.height(AhSpace.s1))
                        Text(it, style = AhType.caption, color = c.danger)
                    }
                    Spacer(Modifier.height(AhSpace.s2))
                    HorizontalDivider(color = c.line, thickness = AhSize.border)
                    val canCrisis = conn == GatewayState.Ready && opBusy == null && !ui.running
                    val canPick = conn == GatewayState.Ready && opBusy == null
                    OpsRow(
                        title = "压缩上下文",
                        desc = "把较早的对话压缩成摘要，保留当前工作",
                        enabled = canCrisis,
                        onClick = {
                            opsOpen = false
                            confirmOps = OpsConfirm.Compress
                        },
                    )
                    HorizontalDivider(color = c.line, thickness = AhSize.border)
                    OpsRow(
                        title = "分叉为新会话",
                        desc = "基于当前会话创建一个新会话",
                        enabled = canCrisis,
                        onClick = {
                            opsOpen = false
                            confirmOps = OpsConfirm.Branch
                        },
                    )
                    HorizontalDivider(color = c.line, thickness = AhSize.border)
                    OpsRow(
                        title = "回退到最近提问",
                        desc = "删除该提问及其之后的回复，不可恢复",
                        enabled = canCrisis && ui.messages.any { it.role == "user" && (it.rowId ?: 0L) > 0L },
                        onClick = {
                            val target = ui.messages.lastOrNull {
                                it.role == "user" && (it.rowId ?: 0L) > 0L
                            }
                            if (target == null) {
                                Toast.makeText(context, "没有可回退的提问", Toast.LENGTH_SHORT).show()
                            } else {
                                opsOpen = false
                                confirmOps = OpsConfirm.Rewind(target)
                            }
                        },
                    )
                    HorizontalDivider(color = c.line, thickness = AhSize.border)
                    OpsRow(
                        title = "切换模型",
                        desc = "当前：" + (ui.model?.takeIf { it.isNotBlank() } ?: "跟随电脑默认"),
                        enabled = canPick,
                        onClick = { openModelPicker() },
                    )
                    HorizontalDivider(color = c.line, thickness = AhSize.border)
                    OpsRow(
                        title = "思考强度",
                        desc = "当前：" + SessionOps.reasoningLabel(ui.reasoningEffort),
                        enabled = canPick,
                        onClick = {
                            opsOpen = false
                            showReasoningPicker = true
                        },
                    )
                    HorizontalDivider(color = c.line, thickness = AhSize.border)
                    OpsRow(
                        title = "导出文本",
                        desc = "生成纯文本，可复制或系统分享",
                        enabled = ui.messages.isNotEmpty(),
                        onClick = {
                            opsOpen = false
                            exportDraft = SessionExport.toText(
                                title = ui.title?.takeIf { it.isNotBlank() } ?: initialTitle,
                                messages = ui.messages,
                            )
                        },
                    )
                }
            }
        }
    }

    confirmOps?.let { action ->
        val (title, text, label) = when (action) {
            OpsConfirm.Compress -> Triple(
                "压缩上下文",
                "压缩当前会话上下文？\n较早的对话会被摘要替代，后续回复将基于摘要继续。",
                "压缩",
            )
            OpsConfirm.Branch -> Triple(
                "分叉为新会话",
                "基于当前会话创建一个新会话？\n当前会话不受影响。",
                "分叉",
            )
            is OpsConfirm.Rewind -> {
                val preview = action.target.text.trim().replace('\n', ' ').take(60).ifBlank { "（无文字）" }
                Triple(
                    "回退到这里",
                    "回退到这条提问之前？\n「$preview」及之后的所有消息会被删除，不可恢复。",
                    "回退",
                )
            }
        }
        AlertDialog(
            onDismissRequest = { if (opBusy == null) confirmOps = null },
            containerColor = c.paper,
            title = { Text(title, style = AhType.section, color = c.ink) },
            text = { Text(text, style = AhType.body, color = c.muted) },
            confirmButton = {
                TextButton(onClick = { executeConfirm(action) }, enabled = opBusy == null) {
                    Text(label, style = AhType.ui, color = c.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmOps = null }, enabled = opBusy == null) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }

    if (showModelPicker) {
        Dialog(onDismissRequest = { if (opBusy == null) showModelPicker = false }) {
            Surface(
                shape = RoundedCornerShape(AhRadius.card),
                color = c.paper,
                contentColor = c.ink,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.fillMaxWidth().padding(AhSpace.s4)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("切换模型", style = AhType.section, color = c.ink, modifier = Modifier.weight(1f))
                        Text(
                            text = "关闭",
                            style = AhType.ui,
                            color = c.muted,
                            modifier = Modifier
                                .clickable(enabled = opBusy == null) { showModelPicker = false }
                                .padding(AhSpace.s1),
                        )
                    }
                    Text(
                        "当前：" + (ui.model?.takeIf { it.isNotBlank() } ?: "跟随电脑默认"),
                        style = AhType.caption,
                        color = c.muted,
                    )
                    Spacer(Modifier.height(AhSpace.s2))
                    if (modelChoicesLoading) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), color = c.signal, strokeWidth = 2.dp)
                            Spacer(Modifier.width(AhSpace.s2))
                            Text("正在读取模型列表…", style = AhType.caption, color = c.muted)
                        }
                    }
                    modelChoicesError?.let { err ->
                        Text(err, style = AhType.caption, color = c.danger)
                        Text(
                            text = "重试",
                            style = AhType.ui,
                            color = c.signal,
                            modifier = Modifier
                                .clickable { loadModelChoices() }
                                .padding(vertical = AhSpace.s1),
                        )
                    }
                    val choices = modelChoices
                    if (!modelChoicesLoading && modelChoicesError == null && choices != null && choices.isEmpty()) {
                        Text("电脑上没有返回可用模型", style = AhType.caption, color = c.muted)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        for (choice in choices.orEmpty()) {
                            val selected = choice.model == ui.model &&
                                (ui.modelProvider.isNullOrBlank() || choice.provider == ui.modelProvider)
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = opBusy == null) { submitModel(choice) }
                                    .padding(vertical = AhSpace.s2),
                            ) {
                                Text(
                                    text = (if (selected) "✓ " else "") + choice.model,
                                    style = AhType.ui,
                                    color = if (selected) c.signal else c.ink,
                                )
                                if (choice.label != choice.model) {
                                    Text(choice.label, style = AhType.time, color = c.muted)
                                }
                            }
                            HorizontalDivider(color = c.line, thickness = AhSize.border)
                        }
                    }
                }
            }
        }
    }

    if (showReasoningPicker) {
        Dialog(onDismissRequest = { if (opBusy == null) showReasoningPicker = false }) {
            Surface(
                shape = RoundedCornerShape(AhRadius.card),
                color = c.paper,
                contentColor = c.ink,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.fillMaxWidth().padding(AhSpace.s4)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("思考强度", style = AhType.section, color = c.ink, modifier = Modifier.weight(1f))
                        Text(
                            text = "关闭",
                            style = AhType.ui,
                            color = c.muted,
                            modifier = Modifier
                                .clickable(enabled = opBusy == null) { showReasoningPicker = false }
                                .padding(AhSpace.s1),
                        )
                    }
                    Text(
                        "当前：" + SessionOps.reasoningLabel(ui.reasoningEffort),
                        style = AhType.caption,
                        color = c.muted,
                    )
                    Spacer(Modifier.height(AhSpace.s2))
                    val currentWire = SessionOps.reasoningWire(ui.reasoningEffort)
                    val rows: List<ReasoningChoice> =
                        listOf(ReasoningChoice("跟随电脑默认", "")) + SessionOps.REASONING_CHOICES
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        for (choice in rows) {
                            val selected = currentWire == SessionOps.reasoningWire(choice.wire)
                            Text(
                                text = (if (selected) "✓ " else "") + choice.label,
                                style = AhType.ui,
                                color = if (selected) c.signal else c.ink,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = opBusy == null) { submitReasoning(choice.wire) }
                                    .padding(vertical = AhSpace.s3),
                            )
                            HorizontalDivider(color = c.line, thickness = AhSize.border)
                        }
                    }
                }
            }
        }
    }

    exportDraft?.let { text ->
        AlertDialog(
            onDismissRequest = { exportDraft = null },
            containerColor = c.paper,
            title = { Text("导出文本", style = AhType.section, color = c.ink) },
            text = {
                Column {
                    Text("共 ${text.length} 字 · 纯文本", style = AhType.caption, color = c.muted)
                    Spacer(Modifier.height(AhSpace.s1))
                    Text(
                        text = if (text.length > 1200) text.take(1200) + "\n…" else text,
                        style = AhType.caption,
                        color = c.ink,
                        modifier = Modifier
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = {
                        val ok = copyTextToClipboard(context, "session", text)
                        Toast.makeText(context, if (ok) "已复制全文" else "复制失败", Toast.LENGTH_SHORT).show()
                        if (ok) exportDraft = null
                    }) { Text("复制全文", style = AhType.ui, color = c.signal) }
                    TextButton(onClick = {
                        sharePlainText(context, ui.title ?: initialTitle.ifBlank { "会话" }, text)
                        exportDraft = null
                    }) { Text("系统分享", style = AhType.ui, color = c.signal) }
                }
            },
            dismissButton = {
                TextButton(onClick = { exportDraft = null }) {
                    Text("关闭", style = AhType.ui, color = c.muted)
                }
            },
        )
    }

    branchChild?.let { child ->
        AlertDialog(
            onDismissRequest = { branchChild = null },
            containerColor = c.paper,
            title = { Text("已分叉为新会话", style = AhType.section, color = c.ink) },
            text = {
                Text(
                    "新会话：$child\n会话列表已刷新，可立即打开新会话。",
                    style = AhType.body,
                    color = c.muted,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    branchChild = null
                    val childTitle = ui.title?.takeIf { it.isNotBlank() }?.let { "$it（分叉）" } ?: "新会话"
                    onOpenSession(child, childTitle)
                }) { Text("打开新会话", style = AhType.ui, color = c.signal) }
            },
            dismissButton = {
                TextButton(onClick = { branchChild = null }) {
                    Text("留在此会话", style = AhType.ui, color = c.muted)
                }
            },
        )
    }
}

@Composable
private fun OpsRow(title: String, desc: String, enabled: Boolean, onClick: () -> Unit) {
    val c = AhTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = AhSpace.s2),
    ) {
        Text(title, style = AhType.ui, color = if (enabled) c.ink else c.muted)
        Text(
            desc,
            style = AhType.caption,
            color = if (enabled) c.muted else c.muted.copy(alpha = 0.6f),
        )
    }
}

private fun copyTextToClipboard(context: Context, label: String, text: String): Boolean {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
    return runCatching { cm.setPrimaryClip(ClipData.newPlainText(label, text)) }.isSuccess
}

private fun sharePlainText(context: Context, title: String, text: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, title)
        putExtra(Intent.EXTRA_TEXT, text)
    }
    try {
        context.startActivity(Intent.createChooser(send, "分享会话文本"))
    } catch (e: Exception) {
        val ok = copyTextToClipboard(context, title, text)
        Toast.makeText(context, if (ok) "系统分享不可用，已复制全文" else "分享失败", Toast.LENGTH_SHORT).show()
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
    speaking: Boolean = false,
    ttsBusy: Boolean = false,
    onSpeak: (ChatMessage) -> Unit = {},
    canRewind: Boolean = false,
    onRewind: (ChatMessage) -> Unit = {},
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
                if (m.role == "user" && canRewind) {
                    Spacer(Modifier.width(AhSpace.s2))
                    Text(
                        text = "回退到这里",
                        style = AhType.time,
                        color = c.signal,
                        modifier = Modifier
                            .clickable { onRewind(m) }
                            .padding(horizontal = AhSpace.s1, vertical = 2.dp),
                    )
                }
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
        AssistantItem(m, speaking = speaking, ttsBusy = ttsBusy, onSpeak = onSpeak)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AssistantItem(
    m: ChatMessage,
    speaking: Boolean = false,
    ttsBusy: Boolean = false,
    onSpeak: (ChatMessage) -> Unit = {},
) {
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
            Spacer(Modifier.width(AhSpace.s2))
            Text(
                text = when {
                    ttsBusy -> "朗读中…"
                    speaking -> "停止"
                    else -> "朗读"
                },
                style = AhType.time,
                color = if (speaking || ttsBusy) c.signal else c.muted,
                modifier = Modifier
                    .clickable { onSpeak(m) }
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
