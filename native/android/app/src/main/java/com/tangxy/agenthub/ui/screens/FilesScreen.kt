package com.tangxy.agenthub.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tangxy.agenthub.data.ChunkAccumulator
import com.tangxy.agenthub.data.ChunkFetch
import com.tangxy.agenthub.data.ChunkLoop
import com.tangxy.agenthub.data.ChunkProgress
import com.tangxy.agenthub.data.DataUrl
import com.tangxy.agenthub.data.FileBreadcrumbs
import com.tangxy.agenthub.data.FileChunk
import com.tangxy.agenthub.data.FileEntry
import com.tangxy.agenthub.data.FileListing
import com.tangxy.agenthub.data.FileSaver
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.PreviewMode
import com.tangxy.agenthub.data.PreviewPolicy
import com.tangxy.agenthub.data.SaveNames
import com.tangxy.agenthub.data.SaveOutcome
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhErrorBanner
import com.tangxy.agenthub.ui.components.AhPrimaryButton
import com.tangxy.agenthub.ui.components.AhScreenTopBar
import com.tangxy.agenthub.ui.components.AhSecondaryButton
import com.tangxy.agenthub.ui.theme.AhRadius
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** M6: remote file browser + read-only preview (protocol-v2 §3.5). Nothing is cached to disk. */
@Composable
fun FilesScreen(graph: AppGraph, host: HostEntry?, onBack: () -> Unit) {
    val c = AhTheme.colors
    if (host == null) {
        Column(modifier = Modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
            AhScreenTopBar(title = "文件", onBack = onBack)
            Box(Modifier.fillMaxSize().padding(AhSpace.s4), contentAlignment = Alignment.Center) {
                AhCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "还没有选择电脑，请先返回会话列表选择电脑后再浏览文件。",
                        style = AhType.body,
                        color = c.muted,
                        modifier = Modifier.padding(AhSpace.s5),
                    )
                }
            }
        }
        return
    }

    var currentPath by remember(host.id, host.profile) { mutableStateOf<String?>(null) }
    var listing by remember(host.id, host.profile) { mutableStateOf<FileListing?>(null) }
    var loading by remember(host.id, host.profile) { mutableStateOf(false) }
    var errorMsg by remember(host.id, host.profile) { mutableStateOf<String?>(null) }
    var reloadKey by remember(host.id, host.profile) { mutableIntStateOf(0) }
    var previewEntry by remember(host.id, host.profile) { mutableStateOf<FileEntry?>(null) }

    LaunchedEffect(host.id, host.url, host.profile, currentPath, reloadKey) {
        loading = true
        errorMsg = null
        try {
            listing = graph.hubApi.files(host.url, host.profile, currentPath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorMsg = filesError(e)
        } finally {
            loading = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding(),
    ) {
        AhScreenTopBar(
            title = previewEntry?.let { "预览 · ${it.name}" } ?: "文件",
            onBack = { if (previewEntry != null) previewEntry = null else onBack() },
        )
        val entry = previewEntry
        if (entry != null) {
            FilePreviewPane(graph, host, entry, onBackToList = { previewEntry = null })
        } else {
            val list = listing
            val shownPath = list?.path?.takeIf { it.isNotBlank() } ?: currentPath.orEmpty()
            AhCard(modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s4, vertical = AhSpace.s2)) {
                Column(Modifier.padding(AhSpace.s3)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "↑ 返回上级",
                            style = AhType.ui,
                            color = if (list?.parent != null) c.signal else c.muted,
                            modifier = Modifier
                                .clickable(enabled = list?.parent != null && !loading) {
                                    listing?.parent?.let { currentPath = it }
                                }
                                .padding(end = AhSpace.s3),
                        )
                        Text(
                            text = if (shownPath.isBlank()) "可写根目录" else shownPath,
                            style = AhType.time,
                            color = c.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    val crumbs = FileBreadcrumbs.build(shownPath)
                    if (crumbs.isNotEmpty()) {
                        Spacer(Modifier.height(AhSpace.s2))
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            crumbs.forEachIndexed { index, crumb ->
                                if (index > 0) {
                                    Text(" / ", style = AhType.caption, color = c.muted)
                                }
                                val isLast = index == crumbs.lastIndex
                                Text(
                                    text = crumb.label,
                                    style = AhType.caption,
                                    color = if (isLast) c.muted else c.signal,
                                    modifier = Modifier
                                        .clickable(enabled = !isLast && !loading) {
                                            previewEntry = null
                                            currentPath = crumb.path
                                        }
                                        .padding(horizontal = 2.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }

            when {
                loading && list == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), color = c.signal, strokeWidth = 2.dp)
                        Spacer(Modifier.height(AhSpace.s2))
                        Text("正在读取目录…", style = AhType.caption, color = c.muted)
                    }
                }
                errorMsg != null -> Column(
                    modifier = Modifier.fillMaxWidth().padding(AhSpace.s4),
                    verticalArrangement = Arrangement.spacedBy(AhSpace.s2),
                ) {
                    AhErrorBanner(errorMsg ?: "读取失败")
                    Text(
                        text = "重试",
                        style = AhType.ui,
                        color = c.signal,
                        modifier = Modifier
                            .clickable(enabled = !loading) { reloadKey++ }
                            .padding(vertical = AhSpace.s2),
                    )
                }
                list == null || list.entries.isEmpty() -> Box(
                    Modifier.fillMaxSize().padding(AhSpace.s4),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (loading) "正在刷新…" else "这个目录是空的",
                        style = AhType.caption,
                        color = c.muted,
                    )
                }
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = AhSpace.s4, vertical = AhSpace.s2),
                    verticalArrangement = Arrangement.spacedBy(AhSpace.s2),
                ) {
                    if (loading) {
                        item(key = "refreshing") {
                            Text("正在刷新…", style = AhType.time, color = c.muted)
                        }
                    }
                    items(items = list.entries, key = { it.path }) { item ->
                        FileRow(item) {
                            if (item.isDirectory) {
                                previewEntry = null
                                currentPath = item.path
                            } else {
                                previewEntry = item
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FileRow(entry: FileEntry, onClick: () -> Unit) {
    val c = AhTheme.colors
    AhCard(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s3, vertical = AhSpace.s3),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (entry.isDirectory) "📁" else "📄",
                style = AhType.section,
                color = c.signal,
                modifier = Modifier.width(30.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = AhType.row,
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = if (entry.isDirectory) {
                    "目录"
                } else {
                    listOfNotNull(
                        entry.size?.let { PreviewPolicy.formatSize(it) },
                        entry.mimeType?.takeIf { it.isNotBlank() },
                    ).joinToString(" · ")
                }
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        style = AhType.time,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(if (entry.isDirectory) "进入 ›" else "预览 ›", style = AhType.time, color = c.muted)
        }
    }
}

@Composable
private fun FilePreviewPane(
    graph: AppGraph,
    host: HostEntry,
    entry: FileEntry,
    onBackToList: () -> Unit,
) {
    val c = AhTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mode = FileChunk.previewMode(entry.name, entry.mimeType, entry.size)
    var loading by remember(entry.path) { mutableStateOf(false) }
    var errorMsg by remember(entry.path) { mutableStateOf<String?>(null) }
    var text by remember(entry.path) { mutableStateOf<String?>(null) }
    var bitmap by remember(entry.path) { mutableStateOf<ImageBitmap?>(null) }
    var imageBytes by remember(entry.path) { mutableStateOf<ByteArray?>(null) }
    var meta by remember(entry.path) { mutableStateOf("") }
    var reloadKey by remember(entry.path) { mutableIntStateOf(0) }
    var progress by remember(entry.path) { mutableStateOf(ChunkProgress()) }
    var notice by remember(entry.path) { mutableStateOf<String?>(null) }
    var saving by remember(entry.path) { mutableStateOf(false) }
    var pendingDocText by remember(entry.path) { mutableStateOf<String?>(null) }

    val docLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(SaveNames.mimeFor(entry.name, entry.mimeType ?: "text/plain"))
    ) { uri ->
        val pending = pendingDocText
        pendingDocText = null
        if (uri != null && pending != null) {
            scope.launch {
                val outcome = withContext(Dispatchers.IO) { FileSaver.writeToDocument(context, uri, pending) }
                toastOutcome(context, outcome, partial = false)
            }
        }
    }

    fun copyToClipboard(label: String, value: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm == null) {
            Toast.makeText(context, "无法访问剪贴板", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching { cm.setPrimaryClip(ClipData.newPlainText(label, value)) }
            .onSuccess { Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show() }
            .onFailure { Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show() }
    }

    fun saveTextNow() {
        val current = text ?: return
        if (saving) return
        saving = true
        val partial = mode == PreviewMode.TEXT_CHUNK && progress.capped
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                FileSaver.saveText(context, entry.name, entry.mimeType, current)
            }
            saving = false
            if (outcome is SaveOutcome.NeedsDocumentPicker) {
                // API < 29: MediaStore insert without permissions is unavailable → SAF picker.
                pendingDocText = current
                docLauncher.launch(SaveNames.sanitize(entry.name))
            } else {
                toastOutcome(context, outcome, partial)
            }
        }
    }

    fun saveImageNow() {
        val bytes = imageBytes ?: return
        if (saving) return
        saving = true
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                FileSaver.saveImage(context, entry.name, entry.mimeType, bytes)
            }
            saving = false
            toastOutcome(context, outcome, partial = false)
        }
    }

    LaunchedEffect(entry.path, reloadKey) {
        if (mode != PreviewMode.TEXT_LEGACY && mode != PreviewMode.TEXT_CHUNK && mode != PreviewMode.IMAGE) return@LaunchedEffect
        loading = true
        errorMsg = null
        text = null
        bitmap = null
        imageBytes = null
        notice = null
        progress = ChunkProgress()
        meta = ""
        try {
            if (mode == PreviewMode.TEXT_CHUNK) {
                // M17: >500KB text → /hub/files/read-chunk loop (128KB chunks, <=1MB preview, UTF-8 streaming).
                val acc = ChunkAccumulator()
                var offset = 0L
                var legacyFallback = false
                while (true) {
                    val res = graph.hubApi.readChunk(host.url, host.profile, entry.path, offset, FileChunk.CHUNK_SIZE)
                    when (res) {
                        is ChunkFetch.Unsupported -> {
                            legacyFallback = true
                            break
                        }
                        is ChunkFetch.Error -> {
                            throw IllegalStateException(FileChunk.statusText(res.status, res.detail))
                        }
                        is ChunkFetch.Ok -> {
                            val p = withContext(Dispatchers.Default) { acc.append(res.data) }
                                ?: throw IllegalStateException("分块读取没有返回新内容")
                            val decoded = withContext(Dispatchers.Default) { acc.text() }
                            progress = p
                            text = decoded
                            val total = p.totalSize ?: entry.size
                            val ctype = res.data.contentType ?: entry.mimeType ?: ""
                            meta = listOf(
                                PreviewPolicy.formatSize(total),
                                ctype,
                            ).filter { it.isNotBlank() }.joinToString(" · ")
                            if (!ChunkLoop.canContinue(p)) break
                            offset = p.nextOffset
                        }
                    }
                }
                if (legacyFallback) {
                    // Old Hub (404 / non-JSON): fall back to whole-file /api/files/read up to 2MB.
                    if (FileChunk.legacyFallbackAllowed(entry.size)) {
                        val res = graph.hubApi.readFileUncapped(host.url, host.profile, entry.path)
                        meta = listOf(
                            PreviewPolicy.formatSize(res.size ?: entry.size),
                            res.mimeType.ifBlank { entry.mimeType ?: "" },
                        ).filter { it.isNotBlank() }.joinToString(" · ")
                        val bytes = withContext(Dispatchers.Default) {
                            DataUrl.decode(res.dataUrl) ?: throw IllegalStateException("文件内容无法解码")
                        }
                        if (bytes.size > FileChunk.LEGACY_FALLBACK_MAX) throw IllegalStateException("文件过大，不支持预览")
                        text = withContext(Dispatchers.Default) { bytes.toString(Charsets.UTF_8) }
                        notice = "当前电脑的 Hub 版本较旧，已改用整文件读取（≤2MB）"
                    } else {
                        throw IllegalStateException("当前电脑的 Hub 版本较旧，不支持大文件分块预览；文件超过 500KB，暂不在手机上预览")
                    }
                }
            } else {
                val res = graph.hubApi.readFile(host.url, host.profile, entry.path)
                meta = listOf(
                    PreviewPolicy.formatSize(res.size),
                    res.mimeType.ifBlank { entry.mimeType ?: "" },
                ).filter { it.isNotBlank() }.joinToString(" · ")
                PreviewPolicy.checkRead(PreviewPolicy.decide(entry.name, entry.mimeType, entry.size), res.size, res.dataUrl, decodedSize = null)?.let {
                    throw IllegalStateException(it)
                }
                val bytes = withContext(Dispatchers.Default) {
                    DataUrl.decode(res.dataUrl) ?: throw IllegalStateException("文件内容无法解码")
                }
                PreviewPolicy.checkRead(PreviewPolicy.decide(entry.name, entry.mimeType, entry.size), res.size, res.dataUrl, bytes.size.toLong())?.let {
                    throw IllegalStateException(it)
                }
                if (mode == PreviewMode.IMAGE) {
                    val bmp = withContext(Dispatchers.Default) {
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    } ?: throw IllegalStateException("图片无法解码")
                    bitmap = bmp.asImageBitmap()
                    imageBytes = bytes
                } else {
                    text = withContext(Dispatchers.Default) { bytes.toString(Charsets.UTF_8) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorMsg = filesError(e)
        } finally {
            loading = false
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = AhSpace.s4, vertical = AhSpace.s2),
        verticalArrangement = Arrangement.spacedBy(AhSpace.s2),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "‹ 返回列表",
                style = AhType.ui,
                color = c.signal,
                modifier = Modifier.clickable(onClick = onBackToList).padding(end = AhSpace.s3, top = AhSpace.s1, bottom = AhSpace.s1),
            )
            Column(Modifier.weight(1f)) {
                Text(entry.name, style = AhType.row, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val info = listOfNotNull(
                    PreviewPolicy.formatSize(entry.size).takeIf { it.isNotBlank() },
                    entry.mimeType?.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
                if (info.isNotBlank()) {
                    Text(info, style = AhType.time, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        when (mode) {
            PreviewMode.BINARY -> PreviewNotice(
                "二进制文件不支持预览",
                "仅支持 ≤512KB 的文本、≤2MB 的图片预览，以及 >500KB 的文本分块预览（最多 1MB）。",
            )
            PreviewMode.TOO_LARGE -> PreviewNotice(
                "文件过大或不支持预览",
                "文本上限 512KB（超过走分块预览），图片上限 2MB" + (entry.size?.let { "；当前文件 ${PreviewPolicy.formatSize(it)}" }
                    ?: "；无法确定文件大小，按超限处理"),
            )
            else -> when {
                loading && text == null && bitmap == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), color = c.signal, strokeWidth = 2.dp)
                        Spacer(Modifier.width(AhSpace.s2))
                        Text(
                            if (mode == PreviewMode.TEXT_CHUNK) "正在分块读取文件…" else "正在读取文件…",
                            style = AhType.caption,
                            color = c.muted,
                        )
                    }
                }
                errorMsg != null && text == null && bitmap == null -> Column(verticalArrangement = Arrangement.spacedBy(AhSpace.s2)) {
                    AhErrorBanner(errorMsg ?: "读取失败")
                    Text(
                        "重试",
                        style = AhType.ui,
                        color = c.signal,
                        modifier = Modifier.clickable { reloadKey++ }.padding(vertical = AhSpace.s2),
                    )
                }
                mode == PreviewMode.IMAGE -> {
                    if (meta.isNotBlank()) Text(meta, style = AhType.time, color = c.muted)
                    bitmap?.let { bmp ->
                        AhCard(modifier = Modifier.fillMaxWidth()) {
                            Image(
                                bitmap = bmp,
                                contentDescription = entry.name,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).padding(AhSpace.s2),
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Row(
                        modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
                        horizontalArrangement = Arrangement.spacedBy(AhSpace.s2),
                    ) {
                        AhSecondaryButton(
                            text = "复制路径",
                            onClick = { copyToClipboard("路径", entry.path) },
                            modifier = Modifier.weight(1f),
                        )
                        AhPrimaryButton(
                            text = "保存图片",
                            onClick = { saveImageNow() },
                            modifier = Modifier.weight(1f),
                            enabled = imageBytes != null,
                            busy = saving,
                        )
                    }
                }
                else -> {
                    if (errorMsg != null) {
                        AhErrorBanner(errorMsg ?: "读取失败")
                        Text(
                            "重试",
                            style = AhType.ui,
                            color = c.signal,
                            modifier = Modifier.clickable { reloadKey++ }.padding(vertical = AhSpace.s2),
                        )
                    }
                    if (meta.isNotBlank()) Text(meta, style = AhType.time, color = c.muted)
                    val hint = notice ?: if (mode == PreviewMode.TEXT_CHUNK) {
                        FileChunk.truncationNotice(progress, entry.size)
                    } else null
                    if (!hint.isNullOrBlank()) {
                        Text(
                            text = hint + if (loading) " · 正在读取…" else "",
                            style = AhType.time,
                            color = if (progress.capped) c.signal else c.muted,
                        )
                    }
                    val fullText = text
                    val displayText = remember(fullText) { FileChunk.displaySlice(fullText.orEmpty()) }
                    if (fullText != null && FileChunk.displaySliced(fullText)) {
                        Text(
                            text = FileChunk.displaySlicedHint(),
                            style = AhType.time,
                            color = c.muted,
                        )
                    }
                    AhCard(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(AhSpace.s3),
                        ) {
                            Box(Modifier.horizontalScroll(rememberScrollState())) {
                                Text(
                                    text = displayText,
                                    style = AhType.code,
                                    color = c.ink,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
                        horizontalArrangement = Arrangement.spacedBy(AhSpace.s2),
                    ) {
                        AhSecondaryButton(
                            text = "复制内容",
                            onClick = {
                                copyToClipboard(
                                    if (mode == PreviewMode.TEXT_CHUNK && progress.capped) "已加载的预览内容" else "内容",
                                    text.orEmpty(),
                                )
                            },
                            modifier = Modifier.weight(1f),
                            enabled = text != null,
                        )
                        AhPrimaryButton(
                            text = "保存文件",
                            onClick = { saveTextNow() },
                            modifier = Modifier.weight(1f),
                            enabled = text != null && !loading,
                            busy = saving,
                        )
                    }
                }
            }
        }
    }
}

private fun toastOutcome(context: Context, outcome: SaveOutcome, partial: Boolean) {
    when (outcome) {
        is SaveOutcome.Saved -> {
            val where = if (outcome.relativePath.isNotBlank()) "${outcome.relativePath}/${outcome.displayName}" else outcome.displayName
            val msg = if (partial) "已保存到 $where（保存的是预览部分）" else "已保存到 $where"
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
        is SaveOutcome.Failed -> Toast.makeText(context, "保存失败：${outcome.message}", Toast.LENGTH_LONG).show()
        SaveOutcome.NeedsDocumentPicker -> Toast.makeText(context, "请选择保存位置", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun PreviewNotice(title: String, detail: String) {
    val c = AhTheme.colors
    AhCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(AhSpace.s5), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("不支持预览", style = AhType.section, color = c.ink)
            Spacer(Modifier.height(AhSpace.s2))
            Text(title, style = AhType.body, color = c.ink)
            Spacer(Modifier.height(AhSpace.s1))
            Text(detail, style = AhType.caption, color = c.muted)
        }
    }
}

private fun filesError(e: Throwable): String {
    if (e is HubException) {
        return when (e.httpCode) {
            401 -> "登录已失效，请重新登录"
            403 -> "没有权限访问该文件或目录（403）" + (HubApiDetail.of(e)?.let { "：$it" } ?: "")
            404 -> "文件或目录不存在（404）"
            else -> e.message ?: "读取失败"
        }
    }
    return e.message ?: "读取失败"
}

private object HubApiDetail {
    fun of(e: HubException): String? = e.message?.takeIf { it.isNotBlank() && it.length <= 120 }
}
