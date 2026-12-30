package com.tangxy.agenthub.ui.screens

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tangxy.agenthub.data.CronActions
import com.tangxy.agenthub.data.CronJob
import com.tangxy.agenthub.data.CronJson
import com.tangxy.agenthub.data.CronRun
import com.tangxy.agenthub.data.CronSchedule
import com.tangxy.agenthub.data.CronWrite
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhBadge
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhErrorBanner
import com.tangxy.agenthub.ui.components.AhPrimaryButton
import com.tangxy.agenthub.ui.components.AhScreenTopBar
import com.tangxy.agenthub.ui.components.AhSecondaryButton
import com.tangxy.agenthub.ui.components.ahFieldColors
import com.tangxy.agenthub.ui.theme.AhRadius
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/** M5: cron jobs list, detail + runs, pause/resume/trigger, create, delete (parity §4.9). */
@Composable
fun CronScreen(graph: AppGraph, host: HostEntry?, onBack: () -> Unit) {
    val c = AhTheme.colors
    if (host == null) {
        Column(
            modifier = Modifier.fillMaxSize().background(c.bg).statusBarsPadding(),
        ) {
            AhScreenTopBar(title = "定时任务", onBack = onBack)
            Box(Modifier.fillMaxSize().padding(AhSpace.s4), contentAlignment = Alignment.Center) {
                AhCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "还没有选择电脑，请先返回会话列表选择电脑后再查看定时任务。",
                        style = AhType.body,
                        color = c.muted,
                        modifier = Modifier.padding(AhSpace.s5),
                    )
                }
            }
        }
        return
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var jobs by remember(host.id, host.profile) { mutableStateOf<List<CronJob>>(emptyList()) }
    var loaded by remember(host.id, host.profile) { mutableStateOf(false) }
    var loading by remember(host.id, host.profile) { mutableStateOf(false) }
    var errorMsg by remember(host.id, host.profile) { mutableStateOf<String?>(null) }
    var reloadKey by remember(host.id, host.profile) { mutableIntStateOf(0) }
    val requestSeq = remember(host.id, host.profile) { AtomicInteger(0) }

    var detailId by remember(host.id, host.profile) { mutableStateOf<String?>(null) }
    var showForm by remember(host.id, host.profile) { mutableStateOf(false) }
    var editingJob by remember(host.id, host.profile) { mutableStateOf<CronJob?>(null) }

    var actionError by remember { mutableStateOf<String?>(null) }
    var actionBusy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<CronConfirm?>(null) }

    var runs by remember { mutableStateOf<List<CronRun>>(emptyList()) }
    var runsLoaded by remember { mutableStateOf(false) }
    var runsLoading by remember { mutableStateOf(false) }
    var runsError by remember { mutableStateOf<String?>(null) }
    var runsKey by remember { mutableIntStateOf(0) }

    val listState = rememberLazyListState()

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(host.id, host.url, host.profile, reloadKey) {
        val my = requestSeq.incrementAndGet()
        loading = true
        errorMsg = null
        try {
            val result = graph.hubApi.cronJobs(host.url, host.profile)
            if (my != requestSeq.get()) return@LaunchedEffect
            jobs = result
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: HubException) {
            if (my != requestSeq.get()) return@LaunchedEffect
            errorMsg = if (e.httpCode == 401) "登录已失效，请重新登录" else (e.message ?: "加载定时任务失败")
            loaded = true
        } catch (e: Exception) {
            if (my != requestSeq.get()) return@LaunchedEffect
            errorMsg = "加载定时任务失败，请稍后重试"
            loaded = true
        } finally {
            if (my == requestSeq.get()) loading = false
        }
    }

    LaunchedEffect(host.id, host.url, host.profile, detailId, runsKey) {
        val id = detailId
        if (id == null) {
            runs = emptyList()
            runsLoaded = false
            runsError = null
            runsLoading = false
            return@LaunchedEffect
        }
        runsLoading = true
        runsError = null
        runsLoaded = false
        try {
            runs = graph.hubApi.cronRuns(host.url, host.profile, id, 20)
            runsLoaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: HubException) {
            runsError = if (e.httpCode == 401) "登录已失效，请重新登录" else (e.message ?: "加载运行记录失败")
            runsLoaded = true
        } catch (e: Exception) {
            runsError = "加载运行记录失败，请稍后重试"
            runsLoaded = true
        } finally {
            runsLoading = false
        }
    }

    fun runAction(kind: String, jobId: String) {
        if (actionBusy) return
        actionBusy = true
        actionError = null
        scope.launch {
            try {
                if (kind == "delete") {
                    graph.hubApi.cronDelete(host.url, host.profile, jobId)
                    toast(CronActions.doneMessage(kind))
                    detailId = null
                } else {
                    val result = graph.hubApi.cronAction(host.url, host.profile, jobId, kind)
                    toast(if (kind == "cancel") CronActions.cancelToast(result) else CronActions.doneMessage(kind))
                }
                confirm = null
                reloadKey++
                runsKey++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = if (e is HubException) (e.message ?: "操作失败") else "操作失败，请稍后重试"
                actionError = msg
                confirm = null
                toast(msg)
            } finally {
                actionBusy = false
            }
        }
    }

    BackHandler(enabled = detailId != null || showForm) {
        if (showForm) showForm = false else detailId = null
    }

    when {
        showForm -> {
            CronFormView(
                graph = graph,
                host = host,
                editing = editingJob,
                onBack = { showForm = false },
                onSaved = {
                    showForm = false
                    reloadKey++
                    runsKey++
                },
            )
            return
        }
        detailId != null -> {
            val job = jobs.firstOrNull { it.id == detailId }
            if (job == null) {
                // Job vanished after a refresh: go back to the list on the next frame.
                LaunchedEffect(detailId) { detailId = null }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("任务已不存在，正在返回列表…", style = AhType.caption, color = c.muted)
                }
            } else {
                CronDetailView(
                    job = job,
                    runs = runs,
                    runsLoaded = runsLoaded,
                    runsLoading = runsLoading,
                    runsError = runsError,
                    actionError = actionError,
                    actionBusy = actionBusy,
                    loadingJob = loading,
                    onBack = { detailId = null },
                    onRefreshJob = {
                        reloadKey++
                        runsKey++
                    },
                    onRefreshRuns = { runsKey++ },
                    onAction = { kind -> confirm = CronConfirm(kind, job.id, job.name) },
                    onEdit = {
                        actionError = null
                        editingJob = job
                        showForm = true
                    },
                )
            }
        }
        else -> {
            CronListView(
                host = host,
                jobs = jobs,
                loaded = loaded,
                loading = loading,
                errorMsg = errorMsg,
                listState = listState,
                onBack = onBack,
                onRefresh = { reloadKey++ },
                onOpen = { job ->
                    actionError = null
                    detailId = job.id
                    runsKey++
                },
                onCreate = {
                    editingJob = null
                    showForm = true
                },
            )
        }
    }

    confirm?.let { pending ->
        val message = CronActions.confirmMessage(pending.kind, pending.jobName)
        val confirmLabel = CronActions.confirmLabel(pending.kind)
        AlertDialog(
            onDismissRequest = { if (!actionBusy) confirm = null },
            containerColor = c.paper,
            title = { Text("定时任务", style = AhType.section, color = c.ink) },
            text = { Text(message, style = AhType.body, color = c.muted) },
            confirmButton = {
                TextButton(
                    onClick = { runAction(pending.kind, pending.jobId) },
                    enabled = !actionBusy,
                ) {
                    Text(
                        text = if (actionBusy) "处理中…" else confirmLabel,
                        style = AhType.ui,
                        color = if (pending.kind == "delete") c.danger else c.signal,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = null }, enabled = !actionBusy) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }
}

private data class CronConfirm(val kind: String, val jobId: String, val jobName: String)

@Composable
private fun CronListView(
    host: HostEntry,
    jobs: List<CronJob>,
    loaded: Boolean,
    loading: Boolean,
    errorMsg: String?,
    listState: androidx.compose.foundation.lazy.LazyListState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpen: (CronJob) -> Unit,
    onCreate: () -> Unit,
) {
    val c = AhTheme.colors
    Column(modifier = Modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
        AhScreenTopBar(
            title = "定时任务",
            onBack = onBack,
            actions = {
                TextButton(onClick = onCreate, enabled = !loading) {
                    Text("新建", style = AhType.ui, color = if (loading) c.muted else c.signal)
                }
                TextButton(onClick = onRefresh, enabled = !loading) {
                    Text("刷新", style = AhType.ui, color = if (loading) c.muted else c.signal)
                }
            },
        )
        Column(modifier = Modifier.padding(horizontal = AhSpace.s4)) {
            Text("当前电脑：${host.name} · Profile ${host.profile}", style = AhType.caption, color = c.muted)
            Spacer(Modifier.height(AhSpace.s1))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("任务", style = AhType.section, color = c.ink, modifier = Modifier.weight(1f))
                if (loading && loaded) Text("更新中…", style = AhType.time, color = c.muted)
            }
            Spacer(Modifier.height(AhSpace.s2))
            if (errorMsg != null && jobs.isNotEmpty()) {
                AhErrorBanner(errorMsg)
                Spacer(Modifier.height(AhSpace.s2))
            }
        }
        when {
            !loaded && loading -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            color = c.signal,
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.height(AhSpace.s2))
                        Text("正在加载定时任务…", style = AhType.caption, color = c.muted)
                    }
                }
            }
            loaded && jobs.isEmpty() && errorMsg != null -> {
                Box(Modifier.fillMaxSize().padding(AhSpace.s4), contentAlignment = Alignment.Center) {
                    AhCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(AhSpace.s5),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("加载失败", style = AhType.section, color = c.ink)
                            Spacer(Modifier.height(AhSpace.s2))
                            Text(
                                text = errorMsg,
                                style = AhType.caption,
                                color = c.danger,
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(AhSpace.s4))
                            AhPrimaryButton(text = "重试", onClick = onRefresh, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
            loaded && jobs.isEmpty() -> {
                Box(Modifier.fillMaxSize().padding(AhSpace.s4), contentAlignment = Alignment.Center) {
                    AhCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(AhSpace.s6),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("还没有定时任务", style = AhType.section, color = c.ink)
                            Spacer(Modifier.height(AhSpace.s2))
                            Text(
                                "新建任务后，它会按电脑时区的日程在电脑上运行。",
                                style = AhType.caption,
                                color = c.muted,
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(AhSpace.s4))
                            AhPrimaryButton(text = "新建任务", onClick = onCreate, modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(AhSpace.s2))
                            AhSecondaryButton(text = "刷新", onClick = onRefresh, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
            else -> {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = AhSpace.s4,
                        end = AhSpace.s4,
                        top = AhSpace.s1,
                        bottom = AhSpace.s6,
                    ),
                    verticalArrangement = Arrangement.spacedBy(AhSpace.s2),
                ) {
                    items(jobs, key = { it.id }) { job ->
                        CronJobCard(job = job, onClick = { onOpen(job) })
                    }
                }
            }
        }
    }
}

@Composable
private fun CronJobCard(job: CronJob, onClick: () -> Unit) {
    val c = AhTheme.colors
    AhCard(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        Column(modifier = Modifier.padding(AhSpace.s4)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = job.name,
                    style = AhType.row,
                    color = c.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(AhSpace.s2))
                CronStatusBadge(job)
            }
            Spacer(Modifier.height(AhSpace.s1))
            Text("日程 · ${job.schedule}", style = AhType.code, color = c.muted)
            val next = CronJson.displayTime(job.nextRunAt)
            if (next.isNotEmpty()) {
                Text("下次运行 · $next", style = AhType.caption, color = c.muted)
            }
            val last = CronJson.displayTime(job.lastRunAt)
            if (last.isNotEmpty()) {
                val status = if (job.lastStatus.isNotBlank()) " · ${job.lastStatus}" else ""
                Text("上次运行 · $last$status", style = AhType.caption, color = c.muted)
            }
            if (job.lastError.isNotBlank()) {
                Text(
                    text = "错误 · ${job.lastError}",
                    style = AhType.caption,
                    color = c.danger,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun CronStatusBadge(job: CronJob) {
    val c = AhTheme.colors
    val (bg, fg) = when {
        job.isPaused -> c.warm to c.warn
        !job.enabled -> c.soft to c.muted
        else -> c.tint to c.signal
    }
    AhBadge(job.statusLabel, bg = bg, fg = fg)
}

@Composable
private fun CronDetailView(
    job: CronJob,
    runs: List<CronRun>,
    runsLoaded: Boolean,
    runsLoading: Boolean,
    runsError: String?,
    actionError: String?,
    actionBusy: Boolean,
    loadingJob: Boolean,
    onBack: () -> Unit,
    onRefreshJob: () -> Unit,
    onRefreshRuns: () -> Unit,
    onAction: (String) -> Unit,
    onEdit: () -> Unit,
) {
    val c = AhTheme.colors
    var runsExpanded by remember { mutableStateOf(true) }
    Column(modifier = Modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
        AhScreenTopBar(
            title = job.name,
            onBack = onBack,
            actions = {
                TextButton(onClick = onEdit, enabled = !loadingJob) {
                    Text("编辑", style = AhType.ui, color = if (loadingJob) c.muted else c.signal)
                }
                TextButton(onClick = onRefreshJob, enabled = !loadingJob) {
                    Text("刷新", style = AhType.ui, color = if (loadingJob) c.muted else c.signal)
                }
            },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AhSpace.s4),
            verticalArrangement = Arrangement.spacedBy(AhSpace.s3),
        ) {
            actionError?.takeIf { it.isNotBlank() }?.let { AhErrorBanner(it) }

            AhCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(AhSpace.s4)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("任务信息", style = AhType.section, color = c.ink, modifier = Modifier.weight(1f))
                        CronStatusBadge(job)
                    }
                    Spacer(Modifier.height(AhSpace.s2))
                    Text(job.name, style = AhType.row, color = c.ink)
                    Spacer(Modifier.height(AhSpace.s1))
                    Text("日程 · ${job.schedule}", style = AhType.code, color = c.muted)
                    if (job.state.isNotBlank()) {
                        Text("状态 · ${job.state}", style = AhType.caption, color = c.muted)
                    }
                    CronJson.displayTime(job.nextRunAt).takeIf { it.isNotEmpty() }?.let {
                        Text("下次运行 · $it", style = AhType.caption, color = c.muted)
                    }
                    CronJson.displayTime(job.lastRunAt).takeIf { it.isNotEmpty() }?.let {
                        val status = if (job.lastStatus.isNotBlank()) " · ${job.lastStatus}" else ""
                        Text("上次运行 · $it$status", style = AhType.caption, color = c.muted)
                    }
                    if (job.lastError.isNotBlank()) {
                        Text("最近错误 · ${job.lastError}", style = AhType.caption, color = c.danger)
                    }
                    Spacer(Modifier.height(AhSpace.s2))
                    Text("提示词", style = AhType.caption, color = c.muted)
                    Spacer(Modifier.height(AhSpace.s1))
                    val promptText = if (job.prompt.length > 4000) job.prompt.take(4000) + "\n…（内容过长，已截断）" else job.prompt
                    Text(
                        text = promptText.ifBlank { "（无提示词）" },
                        style = AhType.body,
                        color = c.ink,
                    )
                }
            }

            AhCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(AhSpace.s4),
                    verticalArrangement = Arrangement.spacedBy(AhSpace.s2),
                ) {
                    Text("操作", style = AhType.section, color = c.ink)
                    AhSecondaryButton(
                        text = "编辑任务",
                        onClick = onEdit,
                        enabled = !actionBusy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (job.canPause) {
                        AhSecondaryButton(
                            text = "暂停任务",
                            onClick = { onAction("pause") },
                            enabled = !actionBusy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        AhPrimaryButton(
                            text = "恢复任务",
                            onClick = { onAction("resume") },
                            enabled = !actionBusy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    AhSecondaryButton(
                        text = "立即触发",
                        onClick = { onAction("trigger") },
                        enabled = !actionBusy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AhSecondaryButton(
                        text = "取消运行",
                        onClick = { onAction("cancel") },
                        enabled = !actionBusy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(
                        onClick = { onAction("delete") },
                        enabled = !actionBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("删除任务", style = AhType.ui, color = c.danger)
                    }
                    Text(
                        "编辑、暂停、恢复、立即触发、取消运行和删除都会先确认；操作成功后列表与运行历史会刷新。取消运行只中止当前这次，不改动日程。",
                        style = AhType.time,
                        color = c.muted,
                    )
                }
            }

            AhCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(AhSpace.s4)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (runs.isNotEmpty()) "运行历史（${runs.size}）" else "运行历史",
                            style = AhType.section,
                            color = c.ink,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { runsExpanded = !runsExpanded }) {
                            Text(if (runsExpanded) "收起" else "展开", style = AhType.caption, color = c.signal)
                        }
                        TextButton(onClick = onRefreshRuns, enabled = !runsLoading) {
                            Text(if (runsLoading) "加载中…" else "刷新", style = AhType.caption, color = c.signal)
                        }
                    }
                    if (!runsExpanded) {
                        Text(
                            text = if (runs.isEmpty()) "已收起，点「展开」查看运行历史。" else "已收起 ${runs.size} 条运行记录，点「展开」查看。",
                            style = AhType.caption,
                            color = c.muted,
                        )
                    } else when {
                        runsLoading && !runsLoaded -> {
                            Text("正在加载运行记录…", style = AhType.caption, color = c.muted)
                        }
                        runsError != null && runs.isEmpty() -> {
                            AhErrorBanner(runsError)
                            Spacer(Modifier.height(AhSpace.s2))
                            AhSecondaryButton(text = "重试", onClick = onRefreshRuns, modifier = Modifier.fillMaxWidth())
                        }
                        runsLoaded && runs.isEmpty() -> {
                            Text("还没有运行记录。任务运行后，时间、状态和摘要会显示在这里。", style = AhType.caption, color = c.muted)
                        }
                        else -> {
                            if (runsError != null) {
                                AhErrorBanner(runsError)
                                Spacer(Modifier.height(AhSpace.s2))
                            }
                            runs.forEachIndexed { index, run ->
                                if (index > 0) Spacer(Modifier.height(AhSpace.s2))
                                CronRunRow(run)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CronRunRow(run: CronRun) {
    val c = AhTheme.colors
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val raw = run.status
            val status = run.statusLabel
            val isErr = status == "失败" || status == "已取消" ||
                raw.contains("fail", true) || raw.contains("error", true) || raw.contains("cancel", true)
            AhBadge(
                text = status,
                bg = if (isErr) c.cut else c.tint,
                fg = if (isErr) c.danger else c.signal,
            )
            Spacer(Modifier.width(AhSpace.s2))
            Text(
                text = formatRunTime(run.startedAt),
                style = AhType.time,
                color = c.muted,
            )
            if (run.messageCount > 0) {
                Text(" · ${run.messageCount} 条消息", style = AhType.time, color = c.muted)
            }
        }
        Spacer(Modifier.height(2.dp))
        val body = run.preview.ifBlank { run.title }
        val clipped = if (body.length > 240) body.take(240) + "…" else body
        Text(text = clipped, style = AhType.caption, color = c.ink)
    }
}

private fun formatRunTime(millis: Long): String {
    if (millis <= 0L) return "时间未知"
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}

@Composable
private fun CronFormView(
    graph: AppGraph,
    host: HostEntry,
    editing: CronJob?,
    onBack: () -> Unit,
    onSaved: () -> Unit,
) {
    val c = AhTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val origName = editing?.name?.trim().orEmpty()
    val origSchedule = editing?.schedule?.trim().orEmpty()
    val origPrompt = editing?.prompt?.trim().orEmpty()
    val isEdit = editing != null

    var name by remember { mutableStateOf(origName) }
    var schedule by remember { mutableStateOf(origSchedule) }
    var prompt by remember { mutableStateOf(origPrompt) }
    var scheduleError by remember { mutableStateOf<String?>(null) }
    var promptError by remember { mutableStateOf<String?>(null) }
    var submitError by remember { mutableStateOf<String?>(null) }
    var submitting by remember { mutableStateOf(false) }

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    fun submit() {
        if (submitting) return
        submitError = null
        val promptBlank = prompt.trim().isEmpty()
        val scheduleChanged = schedule.trim() != origSchedule.trim()
        val scheduleInvalid = if (isEdit) {
            scheduleChanged && !CronSchedule.isValid(schedule)
        } else {
            schedule.trim().isEmpty() || !CronSchedule.isValid(schedule)
        }
        promptError = if (promptBlank) "提示词不能为空" else null
        scheduleError = when {
            !scheduleInvalid -> null
            !isEdit && schedule.trim().isEmpty() -> "请填写日程（cron 表达式）"
            else -> CronSchedule.INVALID_SCHEDULE
        }
        if (promptError != null || scheduleError != null) return
        val validation = if (isEdit) {
            CronWrite.validateEdit(origSchedule, schedule, prompt)
        } else {
            CronWrite.validateCreate(schedule, prompt)
        }
        if (validation != null) {
            submitError = validation
            return
        }
        if (isEdit) {
            val changes = CronWrite.updateChanges(
                origName = origName,
                origSchedule = origSchedule,
                origPrompt = origPrompt,
                name = name,
                schedule = schedule,
                prompt = prompt,
            )
            if (changes == null) {
                toast("没有改动")
                onBack()
                return
            }
            submitting = true
            scope.launch {
                try {
                    graph.hubApi.cronUpdate(host.url, host.profile, editing!!.id, changes)
                    toast("已保存修改")
                    submitting = false
                    onSaved()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    submitError = if (e is HubException) (e.message ?: "保存失败") else "保存失败，请稍后重试"
                    submitting = false
                }
            }
        } else {
            submitting = true
            scope.launch {
                try {
                    graph.hubApi.cronCreate(
                        base = host.url,
                        profile = host.profile,
                        name = name,
                        schedule = schedule,
                        prompt = prompt,
                    )
                    toast("已创建定时任务")
                    submitting = false
                    onSaved()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    submitError = if (e is HubException) (e.message ?: "创建失败") else "创建失败，请稍后重试"
                    submitting = false
                }
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
        AhScreenTopBar(
            title = if (isEdit) "编辑定时任务" else "新建定时任务",
            onBack = { if (!submitting) onBack() },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AhSpace.s4),
            verticalArrangement = Arrangement.spacedBy(AhSpace.s3),
        ) {
            Text("当前电脑：${host.name} · Profile ${host.profile}", style = AhType.caption, color = c.muted)
            submitError?.takeIf { it.isNotBlank() }?.let { AhErrorBanner(it) }

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("任务名称（选填）", style = AhType.caption, color = c.muted) },
                placeholder = { Text("例如：每天早上的待办摘要", style = AhType.body, color = c.muted) },
                textStyle = AhType.body,
                colors = ahFieldColors(),
                shape = RoundedCornerShape(AhRadius.control),
                enabled = !submitting,
            )
            OutlinedTextField(
                value = schedule,
                onValueChange = { schedule = it; scheduleError = null },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("日程（cron 表达式）", style = AhType.caption, color = c.muted) },
                placeholder = { Text("例如：0 9 * * *（每天 9 点）", style = AhType.body, color = c.muted) },
                isError = scheduleError != null,
                supportingText = {
                    Text(
                        text = scheduleError ?: "5 或 6 段 cron，由电脑按本地时区执行",
                        style = AhType.caption,
                        color = if (scheduleError != null) c.danger else c.muted,
                    )
                },
                textStyle = AhType.body,
                colors = ahFieldColors(),
                shape = RoundedCornerShape(AhRadius.control),
                enabled = !submitting,
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(AhSpace.s2),
            ) {
                CronSchedule.presets.forEach { (label, expr) ->
                    val selected = schedule.trim() == expr
                    Surface(
                        onClick = { schedule = expr; scheduleError = null },
                        enabled = !submitting,
                        shape = RoundedCornerShape(AhRadius.pill),
                        color = if (selected) c.tint else c.paper,
                        border = BorderStroke(1.dp, if (selected) c.signal else c.line),
                    ) {
                        Text(
                            text = label,
                            style = AhType.caption,
                            color = if (selected) c.signal else c.ink,
                            modifier = Modifier.padding(horizontal = AhSpace.s3, vertical = AhSpace.s2),
                        )
                    }
                }
            }
            if (isEdit && schedule.trim() == origSchedule && !CronSchedule.isValid(schedule)) {
                Text(
                    "这项是电脑给出的日程显示文本；只有改成 5 段或 6 段 cron 表达式并保存，才会修改日程。",
                    style = AhType.time,
                    color = c.muted,
                )
            }
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it; promptError = null },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("要电脑做什么（提示词）", style = AhType.caption, color = c.muted) },
                placeholder = { Text("写清楚要它做的事和结果放到哪里", style = AhType.body, color = c.muted) },
                isError = promptError != null,
                supportingText = promptError?.let { { Text(it, style = AhType.caption, color = c.danger) } },
                textStyle = AhType.body,
                colors = ahFieldColors(),
                shape = RoundedCornerShape(AhRadius.control),
                minLines = 5,
                maxLines = 10,
                enabled = !submitting,
            )
            Text(
                "按电脑上的时区执行；保存和立即触发是两回事。",
                style = AhType.time,
                color = c.muted,
            )
            AhPrimaryButton(
                text = if (submitting) "保存中…" else "保存",
                onClick = { submit() },
                enabled = !submitting,
                busy = submitting,
                modifier = Modifier.fillMaxWidth(),
            )
            AhSecondaryButton(
                text = "取消",
                onClick = { if (!submitting) onBack() },
                enabled = !submitting,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                if (isEdit) "只提交你改动过的字段；未改动的日程、名称或提示词会保持原样。" else "创建后任务会出现在列表中；在手机上不会自动执行，按电脑时区的日程由电脑运行。",
                style = AhType.time,
                color = c.muted,
            )
        }
    }
}
