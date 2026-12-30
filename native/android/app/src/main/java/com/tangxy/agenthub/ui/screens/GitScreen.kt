package com.tangxy.agenthub.ui.screens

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tangxy.agenthub.data.GitFileChange
import com.tangxy.agenthub.data.GitReviewListing
import com.tangxy.agenthub.data.GitWrite
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhBadge
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhErrorBanner
import com.tangxy.agenthub.ui.components.AhPrimaryButton
import com.tangxy.agenthub.ui.components.AhSecondaryButton
import com.tangxy.agenthub.ui.components.AhScreenTopBar
import com.tangxy.agenthub.ui.components.ahFieldColors
import com.tangxy.agenthub.ui.theme.AhRadius
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * M14: Git review workbench — list changed files, view diff, and write operations
 * (stage/unstage per file, commit with optional push, push current branch).
 */
@Composable
fun GitScreen(graph: AppGraph, host: HostEntry?, onBack: () -> Unit) {
    val c = AhTheme.colors
    if (host == null) {
        Column(modifier = Modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
            AhScreenTopBar(title = "Git 改动", onBack = onBack)
            Box(Modifier.fillMaxSize().padding(AhSpace.s4), contentAlignment = Alignment.Center) {
                AhCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "还没有选择电脑，请先返回会话列表选择电脑后再查看 Git 改动。",
                        style = AhType.body,
                        color = c.muted,
                        modifier = Modifier.padding(AhSpace.s5),
                    )
                }
            }
        }
        return
    }

    var pathInput by remember(host.id, host.profile) { mutableStateOf("") }
    var loadedPath by remember(host.id, host.profile) { mutableStateOf("") }
    var loadKey by remember(host.id, host.profile) { mutableIntStateOf(0) }
    var listing by remember(host.id, host.profile) { mutableStateOf<GitReviewListing?>(null) }
    var loading by remember(host.id, host.profile) { mutableStateOf(false) }
    var errorMsg by remember(host.id, host.profile) { mutableStateOf<String?>(null) }
    var inputError by remember(host.id, host.profile) { mutableStateOf<String?>(null) }
    var diffFile by remember(host.id, host.profile) { mutableStateOf<GitFileChange?>(null) }
    var diffText by remember { mutableStateOf("") }
    var diffLoading by remember { mutableStateOf(false) }
    var diffError by remember { mutableStateOf<String?>(null) }
    var diffKey by remember { mutableIntStateOf(0) }
    var cwdResolved by remember(host.id, host.profile) { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    var writeBusy by remember(host.id, host.profile) { mutableStateOf<String?>(null) }
    var writeError by remember(host.id, host.profile) { mutableStateOf<String?>(null) }
    var notice by remember(host.id, host.profile) { mutableStateOf<String?>(null) }
    var askStage by remember(host.id, host.profile) { mutableStateOf<GitFileChange?>(null) }
    var commitOpen by remember(host.id, host.profile) { mutableStateOf(false) }
    var commitMsg by remember(host.id, host.profile) { mutableStateOf("") }
    var commitPush by remember(host.id, host.profile) { mutableStateOf(false) }
    var commitInputError by remember(host.id, host.profile) { mutableStateOf<String?>(null) }
    var askCommit by remember(host.id, host.profile) { mutableStateOf(false) }
    var askPush by remember(host.id, host.profile) { mutableStateOf(false) }

    // Default path: cwd of the most recent session that has one (web GitScreen parity).
    LaunchedEffect(host.id, host.url, host.profile) {
        if (cwdResolved) return@LaunchedEffect
        val sessions = runCatching { graph.hubApi.sessions(host.url, host.profile) }.getOrNull()
        val cwd = sessions?.firstOrNull { it.cwd.isNotBlank() }?.cwd.orEmpty()
        if (cwd.isNotBlank() && pathInput.isBlank()) {
            pathInput = cwd
            loadedPath = cwd
            loadKey++
        }
        cwdResolved = true
    }

    LaunchedEffect(host.id, host.url, host.profile, loadedPath, loadKey) {
        val target = loadedPath.trim()
        if (target.isEmpty()) return@LaunchedEffect
        loading = true
        errorMsg = null
        try {
            listing = graph.hubApi.gitReviewList(host.url, host.profile, target)
            if (diffFile != null) diffFile = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorMsg = gitError(e)
            listing = null
        } finally {
            loading = false
        }
    }

    LaunchedEffect(host.id, host.url, host.profile, loadedPath, diffFile, diffKey) {
        val file = diffFile ?: return@LaunchedEffect
        val target = loadedPath.trim()
        if (target.isEmpty()) return@LaunchedEffect
        diffLoading = true
        diffError = null
        diffText = ""
        try {
            diffText = graph.hubApi.gitReviewDiff(host.url, host.profile, target, file.path, scope = "unstaged")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diffError = gitError(e)
        } finally {
            diffLoading = false
        }
    }

    fun submitPath() {
        val target = pathInput.trim()
        inputError = null
        if (target.isEmpty()) {
            inputError = "请填写仓库路径"
            return
        }
        diffFile = null
        listing = null
        errorMsg = null
        writeError = null
        notice = null
        loadedPath = target
        loadKey++
    }

    fun reloadAfterWrite() {
        // Reload the changed-file list; if a diff is open, refresh it too.
        if (diffFile != null) diffKey++
        loadKey++
    }

    fun runStage(change: GitFileChange) {
        if (writeBusy != null) return
        val target = loadedPath.trim()
        if (target.isEmpty()) {
            writeError = "请先读取仓库"
            askStage = null
            return
        }
        val action = GitWrite.actionFor(change.staged)
        writeBusy = "$action:${change.path}"
        writeError = null
        notice = null
        scope.launch {
            try {
                if (action == GitWrite.STAGE) {
                    graph.hubApi.gitStage(host.url, host.profile, target, change.path)
                } else {
                    graph.hubApi.gitUnstage(host.url, host.profile, target, change.path)
                }
                listing?.let { listing = GitWrite.applyStaged(it, change.path, action == GitWrite.STAGE) }
                notice = if (action == GitWrite.STAGE) "已暂存：${change.path}" else "已取消暂存：${change.path}"
                reloadAfterWrite()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                writeError = gitWriteError(e)
            } finally {
                writeBusy = null
                askStage = null
            }
        }
    }

    fun submitCommit() {
        if (writeBusy != null) return
        val target = loadedPath.trim()
        val check = GitWrite.commitValidation(commitMsg, listing?.files ?: emptyList())
        if (target.isEmpty() || check != null) {
            askCommit = false
            writeError = if (target.isEmpty()) "请先读取仓库" else check
            return
        }
        val msg = commitMsg.trim()
        val push = commitPush
        writeBusy = GitWrite.COMMIT
        writeError = null
        notice = null
        scope.launch {
            try {
                graph.hubApi.gitCommit(host.url, host.profile, target, msg, push)
                notice = if (push) "已提交并推送" else "已提交"
                commitMsg = ""
                commitPush = false
                commitInputError = null
                commitOpen = false
                reloadAfterWrite()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                writeError = gitWriteError(e)
            } finally {
                writeBusy = null
                askCommit = false
            }
        }
    }

    fun submitPush() {
        if (writeBusy != null) return
        val target = loadedPath.trim()
        if (target.isEmpty()) {
            writeError = "请先读取仓库"
            askPush = false
            return
        }
        writeBusy = GitWrite.PUSH
        writeError = null
        notice = null
        scope.launch {
            try {
                graph.hubApi.gitPush(host.url, host.profile, target)
                notice = "已推送当前分支"
                reloadAfterWrite()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                writeError = gitWriteError(e)
            } finally {
                writeBusy = null
                askPush = false
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding(),
    ) {
        AhScreenTopBar(
            title = diffFile?.let { "Diff · ${it.path}" } ?: "Git 改动",
            onBack = { if (diffFile != null) diffFile = null else onBack() },
        )

        AhCard(modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s4, vertical = AhSpace.s2)) {
            Column(Modifier.padding(AhSpace.s3)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = pathInput,
                        onValueChange = {
                            pathInput = it
                            inputError = null
                        },
                        modifier = Modifier.weight(1f),
                        label = { Text("仓库路径", style = AhType.caption) },
                        placeholder = { Text("例如 D:/repo", style = AhType.caption, color = c.muted) },
                        textStyle = AhType.code,
                        colors = ahFieldColors(),
                        shape = RoundedCornerShape(AhRadius.control),
                        singleLine = true,
                    )
                    Spacer(Modifier.width(AhSpace.s2))
                    AhPrimaryButton(
                        text = "读取",
                        onClick = { submitPath() },
                        enabled = !loading,
                    )
                }
                inputError?.let {
                    Spacer(Modifier.height(AhSpace.s1))
                    Text(it, style = AhType.caption, color = c.danger)
                }
                Spacer(Modifier.height(AhSpace.s2))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AhSpace.s2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AhSecondaryButton(
                        text = "提交",
                        onClick = {
                            commitInputError = null
                            writeError = null
                            commitOpen = true
                        },
                        enabled = !loading && writeBusy == null && loadedPath.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    )
                    AhSecondaryButton(
                        text = "推送当前分支",
                        onClick = {
                            writeError = null
                            askPush = true
                        },
                        enabled = !loading && writeBusy == null && loadedPath.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    text = "可暂存/取消暂存单个文件、提交（可选同时推送）并推送当前分支；操作会修改电脑上的该仓库。",
                    style = AhType.time,
                    color = c.muted,
                    modifier = Modifier.padding(top = AhSpace.s1),
                )
            }
        }

        writeError?.let {
            AhErrorBanner(
                message = it,
                modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s4, vertical = AhSpace.s1),
            )
        }
        notice?.let {
            AhCard(modifier = Modifier.fillMaxWidth().padding(horizontal = AhSpace.s4, vertical = AhSpace.s1)) {
                Text(
                    text = it,
                    style = AhType.caption,
                    color = c.signal,
                    modifier = Modifier.padding(horizontal = AhSpace.s3, vertical = AhSpace.s2),
                )
            }
        }

        val file = diffFile
        if (file != null) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = AhSpace.s4, vertical = AhSpace.s2),
                verticalArrangement = Arrangement.spacedBy(AhSpace.s2),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "‹ 返回列表",
                        style = AhType.ui,
                        color = c.signal,
                        modifier = Modifier
                            .clickable { diffFile = null }
                            .padding(end = AhSpace.s3, top = AhSpace.s1, bottom = AhSpace.s1),
                    )
                    Text(
                        text = file.path,
                        style = AhType.caption,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                when {
                    diffLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), color = c.signal, strokeWidth = 2.dp)
                            Spacer(Modifier.width(AhSpace.s2))
                            Text("正在读取 diff…", style = AhType.caption, color = c.muted)
                        }
                    }
                    diffError != null -> Column(verticalArrangement = Arrangement.spacedBy(AhSpace.s2)) {
                        AhErrorBanner(diffError ?: "读取失败")
                        Text(
                            "重试",
                            style = AhType.ui,
                            color = c.signal,
                            modifier = Modifier.clickable { diffKey++ }.padding(vertical = AhSpace.s2),
                        )
                    }
                    diffText.isBlank() -> PreviewEmpty("这个文件在当前范围内没有 diff 文本。")
                    else -> DiffView(diffText)
                }
            }
        } else {
            when {
                loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), color = c.signal, strokeWidth = 2.dp)
                        Spacer(Modifier.height(AhSpace.s2))
                        Text("正在读取改动列表…", style = AhType.caption, color = c.muted)
                    }
                }
                errorMsg != null -> Column(
                    modifier = Modifier.fillMaxWidth().padding(AhSpace.s4),
                    verticalArrangement = Arrangement.spacedBy(AhSpace.s2),
                ) {
                    AhErrorBanner(errorMsg ?: "读取失败")
                    Text(
                        "重试",
                        style = AhType.ui,
                        color = c.signal,
                        modifier = Modifier.clickable(enabled = loadedPath.isNotBlank()) { loadKey++ }.padding(vertical = AhSpace.s2),
                    )
                }
                listing == null -> Box(Modifier.fillMaxSize().padding(AhSpace.s4), contentAlignment = Alignment.Center) {
                    Text(
                        if (loadedPath.isBlank()) "输入仓库路径后点「读取」查看改动文件。" else "正在等待读取…",
                        style = AhType.caption,
                        color = c.muted,
                    )
                }
                listing!!.files.isEmpty() -> Box(Modifier.fillMaxSize().padding(AhSpace.s4), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("没有改动文件", style = AhType.section, color = c.ink)
                        Spacer(Modifier.height(AhSpace.s2))
                        Text(
                            "如果路径不是 Git 仓库，这里也会为空，请检查路径。",
                            style = AhType.caption,
                            color = c.muted,
                        )
                    }
                }
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = AhSpace.s4, vertical = AhSpace.s2),
                    verticalArrangement = Arrangement.spacedBy(AhSpace.s2),
                ) {
                    item(key = "summary") {
                        val base = listing?.base
                        Text(
                            text = "${listing?.files?.size ?: 0} 个改动文件" + (base?.let { " · 基准 $it" } ?: ""),
                            style = AhType.time,
                            color = c.muted,
                        )
                    }
                    items(items = listing?.files ?: emptyList(), key = { it.path }) { change ->
                        GitFileRow(
                            change = change,
                            actionEnabled = writeBusy == null,
                            busy = writeBusy != null &&
                                (writeBusy == "${GitWrite.STAGE}:${change.path}" ||
                                    writeBusy == "${GitWrite.UNSTAGE}:${change.path}"),
                            onClick = { diffFile = change },
                            onToggleStage = {
                                if (writeBusy == null) {
                                    writeError = null
                                    askStage = change
                                }
                            },
                        )
                    }
                    item(key = "tail") {
                        Text(
                            text = "提交与推送会修改仓库和远端，请确认后再执行。",
                            style = AhType.time,
                            color = c.muted,
                        )
                    }
                }
            }
        }
    }

    askStage?.let { change ->
        val action = GitWrite.actionFor(change.staged)
        val verb = GitWrite.verbFor(action)
        AlertDialog(
            onDismissRequest = { if (writeBusy == null) askStage = null },
            containerColor = c.paper,
            title = { Text("${verb}文件", style = AhType.section, color = c.ink) },
            text = {
                Text(
                    text = if (action == GitWrite.STAGE) "把「${change.path}」的改动加入暂存区？"
                    else "把「${change.path}」的改动移出暂存区（不会丢失修改）？",
                    style = AhType.body,
                    color = c.muted,
                )
            },
            confirmButton = {
                TextButton(onClick = { runStage(change) }, enabled = writeBusy == null) {
                    Text(if (writeBusy != null) "处理中…" else verb, style = AhType.ui, color = c.signal)
                }
            },
            dismissButton = {
                TextButton(onClick = { askStage = null }, enabled = writeBusy == null) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }

    if (commitOpen) {
        AlertDialog(
            onDismissRequest = { if (writeBusy == null) commitOpen = false },
            containerColor = c.paper,
            title = { Text("提交改动", style = AhType.section, color = c.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(AhSpace.s2)) {
                    OutlinedTextField(
                        value = commitMsg,
                        onValueChange = {
                            commitMsg = it
                            commitInputError = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("提交说明", style = AhType.caption) },
                        placeholder = { Text("必填，例如：修复登录超时", style = AhType.caption, color = c.muted) },
                        textStyle = AhType.body,
                        colors = ahFieldColors(),
                        shape = RoundedCornerShape(AhRadius.control),
                        minLines = 3,
                        maxLines = 6,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { commitPush = !commitPush },
                    ) {
                        Checkbox(checked = commitPush, onCheckedChange = { commitPush = it })
                        Spacer(Modifier.width(AhSpace.s1))
                        Text("提交后同时推送到远端", style = AhType.caption, color = c.ink)
                    }
                    commitInputError?.let { Text(it, style = AhType.caption, color = c.danger) }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val check = GitWrite.commitValidation(commitMsg, listing?.files ?: emptyList())
                        if (check != null) {
                            commitInputError = check
                        } else {
                            commitInputError = null
                            commitOpen = false
                            askCommit = true
                        }
                    },
                    enabled = writeBusy == null,
                ) {
                    Text("下一步", style = AhType.ui, color = c.signal)
                }
            },
            dismissButton = {
                TextButton(onClick = { commitOpen = false }, enabled = writeBusy == null) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }

    if (askCommit) {
        AlertDialog(
            onDismissRequest = { if (writeBusy == null) askCommit = false },
            containerColor = c.paper,
            title = { Text("确认提交？", style = AhType.section, color = c.ink) },
            text = {
                Text(
                    text = "提交说明：${commitMsg.trim().take(200)}\n" +
                        if (commitPush) "提交后会同时推送到远端。" else "只提交到本地仓库，不推送。",
                    style = AhType.body,
                    color = c.muted,
                )
            },
            confirmButton = {
                TextButton(onClick = { submitCommit() }, enabled = writeBusy == null) {
                    Text(if (writeBusy != null) "处理中…" else "确认提交", style = AhType.ui, color = c.signal)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        askCommit = false
                        commitOpen = true
                    },
                    enabled = writeBusy == null,
                ) {
                    Text("返回修改", style = AhType.ui, color = c.muted)
                }
            },
        )
    }

    if (askPush) {
        AlertDialog(
            onDismissRequest = { if (writeBusy == null) askPush = false },
            containerColor = c.paper,
            title = { Text("推送当前分支", style = AhType.section, color = c.ink) },
            text = {
                Text(
                    text = "将把当前分支的本地提交推送到远端仓库（未配置远端会失败）。确定推送吗？",
                    style = AhType.body,
                    color = c.muted,
                )
            },
            confirmButton = {
                TextButton(onClick = { submitPush() }, enabled = writeBusy == null) {
                    Text(if (writeBusy != null) "处理中…" else "确认推送", style = AhType.ui, color = c.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { askPush = false }, enabled = writeBusy == null) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }
}

@Composable
private fun GitFileRow(
    change: GitFileChange,
    actionEnabled: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
    onToggleStage: () -> Unit,
) {
    val c = AhTheme.colors
    AhCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clickable(onClick = onClick)
                    .padding(start = AhSpace.s3, top = AhSpace.s3, bottom = AhSpace.s3, end = AhSpace.s2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val status = change.status.ifBlank { "?" }
                AhBadge(
                    text = status,
                    bg = if (status == "?") c.tint else c.warm,
                    fg = if (status == "?") c.signal else c.warn,
                )
                Spacer(Modifier.width(AhSpace.s2))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = change.path,
                        style = AhType.ui,
                        color = c.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row {
                        if (change.added > 0) Text("+${change.added}", style = AhType.time, color = c.signal)
                        if (change.added > 0 && change.removed > 0) Spacer(Modifier.width(AhSpace.s1))
                        if (change.removed > 0) Text("-${change.removed}", style = AhType.time, color = c.danger)
                        if (change.staged) {
                            Spacer(Modifier.width(AhSpace.s2))
                            Text("已暂存", style = AhType.time, color = c.signal)
                        }
                    }
                }
                Text("diff ›", style = AhType.time, color = c.muted)
            }
            TextButton(
                onClick = onToggleStage,
                enabled = actionEnabled,
                modifier = Modifier.padding(end = AhSpace.s1),
            ) {
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), color = c.signal, strokeWidth = 2.dp)
                    Spacer(Modifier.width(AhSpace.s1))
                }
                Text(
                    text = if (change.staged) "取消暂存" else "暂存",
                    style = AhType.caption,
                    color = if (actionEnabled) c.signal else c.muted,
                )
            }
        }
    }
}

@Composable
private fun PreviewEmpty(message: String) {
    val c = AhTheme.colors
    AhCard(modifier = Modifier.fillMaxWidth()) {
        Text(message, style = AhType.caption, color = c.muted, modifier = Modifier.padding(AhSpace.s4))
    }
}

@Composable
private fun DiffView(text: String) {
    val c = AhTheme.colors
    val lines = remember(text) {
        val all = text.lineSequence().toList()
        if (all.size > 5000) all.take(5000) to true else all to false
    }
    AhCard(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AhSpace.s3),
        ) {
            Box(Modifier.horizontalScroll(rememberScrollState())) {
                Column {
                    for (line in lines.first) {
                        val color = when {
                            line.startsWith("+++") || line.startsWith("---") -> c.muted
                            line.startsWith("+") -> c.signal
                            line.startsWith("-") -> c.danger
                            line.startsWith("@@") -> c.warn
                            else -> c.ink
                        }
                        Text(
                            text = line.ifEmpty { " " },
                            style = AhType.code,
                            color = color,
                            softWrap = false,
                            maxLines = 1,
                        )
                    }
                    if (lines.second) {
                        Text("… 已截断，仅显示前 5000 行", style = AhType.caption, color = c.muted)
                    }
                }
            }
        }
    }
}

private fun gitError(e: Throwable): String {
    if (e is HubException) {
        return when (e.httpCode) {
            401 -> "登录已失效，请重新登录"
            403 -> "没有权限访问该仓库（403）"
            400 -> e.message ?: "仓库路径不正确"
            else -> e.message ?: "读取失败"
        }
    }
    return e.message ?: "读取失败"
}

/** Write-op failure: HubApi already formats Chinese detail/reason; never show a stack trace. */
private fun gitWriteError(e: Throwable): String =
    (e.message ?: "操作失败").replace('\n', ' ').trim().take(260).ifBlank { "操作失败" }
