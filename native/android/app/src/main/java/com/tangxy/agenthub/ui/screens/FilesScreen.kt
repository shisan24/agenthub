package com.tangxy.agenthub.ui.screens

import android.graphics.BitmapFactory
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tangxy.agenthub.data.DataUrl
import com.tangxy.agenthub.data.FileBreadcrumbs
import com.tangxy.agenthub.data.FileEntry
import com.tangxy.agenthub.data.FileListing
import com.tangxy.agenthub.data.FilePreviewKind
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.PreviewPolicy
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhErrorBanner
import com.tangxy.agenthub.ui.components.AhScreenTopBar
import com.tangxy.agenthub.ui.theme.AhRadius
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType
import kotlinx.coroutines.CancellationException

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
    val kind = PreviewPolicy.decide(entry.name, entry.mimeType, entry.size)
    var loading by remember(entry.path) { mutableStateOf(false) }
    var errorMsg by remember(entry.path) { mutableStateOf<String?>(null) }
    var text by remember(entry.path) { mutableStateOf<String?>(null) }
    var bitmap by remember(entry.path) { mutableStateOf<ImageBitmap?>(null) }
    var meta by remember(entry.path) { mutableStateOf("") }
    var reloadKey by remember(entry.path) { mutableIntStateOf(0) }

    LaunchedEffect(entry.path, reloadKey) {
        if (kind != FilePreviewKind.TEXT && kind != FilePreviewKind.IMAGE) return@LaunchedEffect
        loading = true
        errorMsg = null
        try {
            val res = graph.hubApi.readFile(host.url, host.profile, entry.path)
            meta = listOf(
                PreviewPolicy.formatSize(res.size),
                res.mimeType.ifBlank { entry.mimeType ?: "" },
            ).filter { it.isNotBlank() }.joinToString(" · ")
            PreviewPolicy.checkRead(kind, res.size, res.dataUrl, decodedSize = null)?.let {
                throw IllegalStateException(it)
            }
            val bytes = DataUrl.decode(res.dataUrl) ?: throw IllegalStateException("文件内容无法解码")
            PreviewPolicy.checkRead(kind, res.size, res.dataUrl, bytes.size.toLong())?.let {
                throw IllegalStateException(it)
            }
            if (kind == FilePreviewKind.IMAGE) {
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: throw IllegalStateException("图片无法解码")
                bitmap = bmp.asImageBitmap()
            } else {
                text = bytes.toString(Charsets.UTF_8)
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
        when (kind) {
            FilePreviewKind.BINARY -> PreviewNotice(
                "二进制文件不支持预览",
                "仅支持 ≤512KB 的文本与 ≤2MB 的图片预览。",
            )
            FilePreviewKind.TOO_LARGE -> PreviewNotice(
                "文件过大或不支持预览",
                "文本上限 512KB，图片上限 2MB" + (entry.size?.let { "；当前文件 ${PreviewPolicy.formatSize(it)}" }
                    ?: "；无法确定文件大小，按超限处理"),
            )
            else -> when {
                loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), color = c.signal, strokeWidth = 2.dp)
                        Spacer(Modifier.width(AhSpace.s2))
                        Text("正在读取文件…", style = AhType.caption, color = c.muted)
                    }
                }
                errorMsg != null -> Column(verticalArrangement = Arrangement.spacedBy(AhSpace.s2)) {
                    AhErrorBanner(errorMsg ?: "读取失败")
                    Text(
                        "重试",
                        style = AhType.ui,
                        color = c.signal,
                        modifier = Modifier.clickable { reloadKey++ }.padding(vertical = AhSpace.s2),
                    )
                }
                kind == FilePreviewKind.IMAGE -> {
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
                }
                else -> {
                    if (meta.isNotBlank()) Text(meta, style = AhType.time, color = c.muted)
                    AhCard(modifier = Modifier.fillMaxSize()) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(AhSpace.s3),
                        ) {
                            Box(Modifier.horizontalScroll(rememberScrollState())) {
                                Text(
                                    text = text ?: "",
                                    style = AhType.code,
                                    color = c.ink,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }
        }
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
