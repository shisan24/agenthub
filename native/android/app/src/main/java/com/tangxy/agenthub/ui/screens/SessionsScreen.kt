package com.tangxy.agenthub.ui.screens

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tangxy.agenthub.data.DraftMigration
import com.tangxy.agenthub.data.DraftMigrator
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.SessionGrouper
import com.tangxy.agenthub.data.SessionItem
import com.tangxy.agenthub.net.SessionCreate
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhBadge
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhErrorBanner
import com.tangxy.agenthub.ui.components.AhPrimaryButton
import com.tangxy.agenthub.ui.components.AhSecondaryButton
import com.tangxy.agenthub.ui.components.ahFieldColors
import com.tangxy.agenthub.ui.theme.AhRadius
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionsScreen(
    graph: AppGraph,
    host: HostEntry?,
    onOpenHosts: () -> Unit,
    onRelogin: (String) -> Unit,
    onOpenSession: (String, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = AhTheme.colors
    if (host == null) {
        Column(
            modifier = modifier.fillMaxSize().background(c.bg).padding(AhSpace.s4),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text("还没有选择电脑", style = AhType.section, color = c.ink)
            Spacer(Modifier.height(AhSpace.s2))
            Text("添加或选择一台电脑后再查看会话。", style = AhType.body, color = c.muted, textAlign = TextAlign.Center)
            Spacer(Modifier.height(AhSpace.s4))
            AhPrimaryButton(
                text = "管理电脑",
                onClick = onOpenHosts,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        return
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var query by rememberSaveable(host.id) { mutableStateOf("") }
    var appliedQuery by remember(host.id) { mutableStateOf("") }
    val cached = remember(host.id, host.profile) { graph.sessionCacheStore.load(host.id, host.profile) }
    var items by remember(host.id, host.profile) { mutableStateOf<List<SessionItem>>(cached ?: emptyList()) }
    var loaded by remember(host.id, host.profile) { mutableStateOf(cached != null) }
    var fromCache by remember(host.id, host.profile) { mutableStateOf(cached != null) }
    var loading by remember(host.id, host.profile) { mutableStateOf(false) }
    var errorMsg by remember(host.id, host.profile) { mutableStateOf<String?>(null) }
    var needsLogin by remember(host.id, host.profile) { mutableStateOf(false) }
    var reloadKey by remember(host.id, host.profile) { mutableIntStateOf(0) }
    val requestSeq = remember(host.id, host.profile) { AtomicInteger(0) }
    var creating by remember(host.id, host.profile) { mutableStateOf(false) }
    var createError by remember(host.id, host.profile) { mutableStateOf<String?>(null) }

    var menuFor by remember { mutableStateOf<SessionItem?>(null) }
    var renameFor by remember { mutableStateOf<SessionItem?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deleteFor by remember { mutableStateOf<SessionItem?>(null) }
    var mutating by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    // M5 new-session entry: WS session.create → migrate __new__ draft (if any) → open ChatScreen.
    fun startNewSession() {
        if (creating) return
        creating = true
        createError = null
        scope.launch {
            try {
                val newId = withContext(Dispatchers.IO) { SessionCreate.create(graph.hubApi, host) }
                val migration = withContext(Dispatchers.IO) {
                    DraftMigrator.migrateNewDraft(graph.draftStore, host.id, host.profile, newId)
                }
                creating = false
                if (migration is DraftMigration.Failed) {
                    toast("新会话已创建，但新建草稿迁移失败；草稿仍保留")
                }
                onOpenSession(newId, "新会话")
            } catch (e: CancellationException) {
                creating = false
                throw e
            } catch (e: Exception) {
                creating = false
                val msg = if (e is HubException) {
                    "新建会话失败：${e.message ?: "请稍后重试"}"
                } else {
                    "新建会话失败，请稍后重试"
                }
                createError = msg
                toast(msg)
            }
        }
    }

    // 300ms debounce for the search box; typing again cancels the pending delay.
    LaunchedEffect(host.id, query) {
        if (query == appliedQuery) return@LaunchedEffect
        delay(300)
        appliedQuery = query
    }

    // Each load bumps requestSeq; a response is applied only if it is still the newest.
    LaunchedEffect(host.id, host.url, host.profile, appliedQuery, reloadKey) {
        val my = requestSeq.incrementAndGet()
        loading = true
        errorMsg = null
        try {
            val result = graph.hubApi.sessions(host.url, host.profile, appliedQuery)
            if (my != requestSeq.get()) return@LaunchedEffect
            // The current Hub ignores `q` on /api/sessions, so also match locally on
            // title/preview (parity SESS-4) while still sending q for servers that support it.
            val needle = appliedQuery.trim()
            items = if (needle.isEmpty()) result else result.filter {
                it.title.contains(needle, ignoreCase = true) || it.preview.contains(needle, ignoreCase = true)
            }
            loaded = true
            needsLogin = false
            fromCache = false
            // Only the unfiltered full list is cached (offline cache must not persist a search result).
            if (needle.isEmpty()) graph.sessionCacheStore.save(host.id, host.profile, result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HubException) {
            if (my != requestSeq.get()) return@LaunchedEffect
            errorMsg = e.message ?: "加载失败"
            needsLogin = e.httpCode == 401
            loaded = true
        } catch (e: Exception) {
            if (my != requestSeq.get()) return@LaunchedEffect
            errorMsg = "加载失败，请稍后重试"
            needsLogin = false
            loaded = true
        } finally {
            if (my == requestSeq.get()) loading = false
        }
    }

    fun togglePin(item: SessionItem) {
        if (mutating) return
        mutating = true
        scope.launch {
            try {
                val snapshot = graph.hubApi.mutationSnapshot(host.url, host.profile, item.id)
                val nextPinned = !item.pinned
                graph.hubApi.patchSession(
                    host.url,
                    host.profile,
                    item.id,
                    JSONObject().put("pinned", nextPinned),
                    snapshot,
                    HubApi.newRequestId(),
                )
                items = items.map { if (it.id == item.id) it.copy(pinned = nextPinned) else it }
                toast(if (nextPinned) "已置顶" else "已取消置顶")
                // Pinned rows move to the top group; bring the list back so the change is visible.
                if (nextPinned) scope.launch { listState.scrollToItem(0) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HubException) {
                if (e.httpCode == 409) {
                    toast("会话状态已变化（409），已刷新列表")
                    reloadKey++
                } else {
                    toast(e.message ?: "操作失败")
                }
            } catch (e: Exception) {
                toast("操作失败，请稍后重试")
            } finally {
                mutating = false
            }
        }
    }

    fun doRename(item: SessionItem, rawTitle: String) {
        val title = rawTitle.trim()
        if (title.isEmpty()) {
            toast("标题不能为空")
            return
        }
        if (title == item.title) {
            renameFor = null
            return
        }
        if (mutating) return
        mutating = true
        scope.launch {
            try {
                val snapshot = graph.hubApi.mutationSnapshot(host.url, host.profile, item.id)
                graph.hubApi.patchSession(
                    host.url,
                    host.profile,
                    item.id,
                    JSONObject().put("title", title),
                    snapshot,
                    HubApi.newRequestId(),
                )
                items = items.map { if (it.id == item.id) it.copy(title = title) else it }
                renameFor = null
                toast("已重命名")
            } catch (e: CancellationException) {
                throw e
            } catch (e: HubException) {
                if (e.httpCode == 409) {
                    renameFor = null
                    toast("会话状态已变化（409），已刷新列表")
                    reloadKey++
                } else {
                    toast(e.message ?: "重命名失败")
                }
            } catch (e: Exception) {
                toast("重命名失败，请稍后重试")
            } finally {
                mutating = false
            }
        }
    }

    fun doDelete(item: SessionItem) {
        if (mutating) return
        mutating = true
        scope.launch {
            try {
                val snapshot = graph.hubApi.mutationSnapshot(host.url, host.profile, item.id)
                graph.hubApi.deleteSession(
                    host.url,
                    host.profile,
                    item.id,
                    snapshot,
                    HubApi.newRequestId(),
                    keepPinned = false,
                )
                items = items.filterNot { it.id == item.id }
                deleteFor = null
                toast("已删除")
            } catch (e: CancellationException) {
                throw e
            } catch (e: HubException) {
                if (e.httpCode == 409) {
                    deleteFor = null
                    toast("会话状态已变化（409），已刷新列表")
                    reloadKey++
                } else {
                    toast(e.message ?: "删除失败")
                }
            } catch (e: Exception) {
                toast("删除失败，请稍后重试")
            } finally {
                mutating = false
            }
        }
    }

    Column(modifier = modifier.fillMaxSize().background(c.bg)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = AhSpace.s4, end = AhSpace.s4, top = AhSpace.s4, bottom = AhSpace.s2),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = host.name,
                        style = AhType.page,
                        color = c.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(AhSpace.s1))
                    Text(host.url, style = AhType.code, color = c.muted)
                    Text("Profile · ${host.profile}", style = AhType.caption, color = c.muted)
                }
                TextButton(onClick = { startNewSession() }, enabled = !creating) {
                    Text(
                        text = if (creating) "创建中…" else "＋ 新会话",
                        style = AhType.ui,
                        color = if (creating) c.muted else c.signal,
                    )
                }
                TextButton(onClick = onOpenHosts) {
                    Text("切换电脑", style = AhType.ui, color = c.signal)
                }
            }
            if (createError != null) {
                Spacer(Modifier.height(AhSpace.s2))
                AhErrorBanner(createError ?: "")
            }
            Spacer(Modifier.height(AhSpace.s3))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text("搜索会话…", style = AhType.body, color = c.muted) },
                textStyle = AhType.body,
                colors = ahFieldColors(),
                shape = RoundedCornerShape(AhRadius.control),
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        TextButton(onClick = { query = "" }) {
                            Text("清除", style = AhType.caption, color = c.signal)
                        }
                    }
                } else {
                    null
                },
            )
            Spacer(Modifier.height(AhSpace.s3))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "会话",
                    style = AhType.section,
                    color = c.ink,
                    modifier = Modifier.weight(1f),
                )
                if (fromCache) {
                    AhBadge(text = "离线缓存", bg = c.warm, fg = c.warn)
                    Spacer(Modifier.width(AhSpace.s2))
                }
                if (loading && loaded) {
                    Text("更新中…", style = AhType.time, color = c.muted)
                    Spacer(Modifier.width(AhSpace.s2))
                }
                TextButton(
                    onClick = { reloadKey++ },
                    enabled = !loading,
                ) {
                    Text(
                        text = "刷新",
                        style = AhType.ui,
                        color = if (loading) c.muted else c.signal,
                    )
                }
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
                        Text("正在加载会话…", style = AhType.caption, color = c.muted)
                    }
                }
            }
            loaded && items.isEmpty() && errorMsg != null -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(AhSpace.s4),
                    contentAlignment = Alignment.Center,
                ) {
                    AhCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(AhSpace.s5),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("加载失败", style = AhType.section, color = c.ink)
                            Spacer(Modifier.height(AhSpace.s2))
                            Text(
                                text = errorMsg ?: "加载失败",
                                style = AhType.caption,
                                color = c.danger,
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(AhSpace.s4))
                            Row(horizontalArrangement = Arrangement.Center) {
                                AhPrimaryButton(text = "重试", onClick = { reloadKey++ })
                                if (needsLogin) {
                                    Spacer(Modifier.width(AhSpace.s2))
                                    AhSecondaryButton(text = "重新登录", onClick = { onRelogin(host.id) })
                                }
                            }
                        }
                    }
                }
            }
            loaded && items.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(AhSpace.s4),
                    contentAlignment = Alignment.Center,
                ) {
                    AhCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(AhSpace.s6),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = if (appliedQuery.isNotBlank()) "没有匹配的会话" else "还没有会话",
                                style = AhType.section,
                                color = c.ink,
                            )
                            Spacer(Modifier.height(AhSpace.s2))
                            Text(
                                text = if (appliedQuery.isNotBlank()) {
                                    "没有找到包含「${appliedQuery.trim()}」的会话。"
                                } else {
                                    "在电脑上用 AgentHub 开始一段对话后，会显示在这里。"
                                },
                                style = AhType.caption,
                                color = c.muted,
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(AhSpace.s4))
                            if (appliedQuery.isNotBlank()) {
                                AhSecondaryButton(
                                    text = "清除搜索",
                                    onClick = { query = "" },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                AhPrimaryButton(
                                    text = if (creating) "创建中…" else "新会话",
                                    onClick = { startNewSession() },
                                    enabled = !creating,
                                    busy = creating,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Spacer(Modifier.height(AhSpace.s2))
                                AhSecondaryButton(
                                    text = "刷新",
                                    onClick = { reloadKey++ },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
            else -> {
                val groups = SessionGrouper.group(items, System.currentTimeMillis())
                Column(Modifier.fillMaxSize()) {
                    if (fromCache) {
                        Text(
                            text = "离线缓存：显示上次成功加载的会话列表，联网后可下拉刷新。",
                            style = AhType.caption,
                            color = c.warn,
                            modifier = Modifier.padding(horizontal = AhSpace.s4, vertical = AhSpace.s1),
                        )
                    }
                    if (errorMsg != null) {
                        Column(Modifier.padding(horizontal = AhSpace.s4, vertical = AhSpace.s1)) {
                            AhErrorBanner(errorMsg ?: "")
                            TextButton(onClick = { reloadKey++ }) {
                                Text("重试", style = AhType.caption, color = c.signal)
                            }
                        }
                    }
                    PullToRefreshBox(
                        isRefreshing = loading && loaded,
                        onRefresh = { reloadKey++ },
                        modifier = Modifier.fillMaxSize(),
                    ) {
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
                            groups.forEach { group ->
                                item(key = "g_${group.title}") {
                                    Text(
                                        text = group.title,
                                        style = AhType.section,
                                        color = c.ink,
                                        modifier = Modifier.padding(
                                            start = AhSpace.s1,
                                            top = AhSpace.s3,
                                            bottom = AhSpace.s1,
                                        ),
                                    )
                                }
                                items(group.items, key = { it.id }) { item ->
                                    SessionRow(
                                        item = item,
                                        onClick = { onOpenSession(item.id, item.title) },
                                        onMenu = { menuFor = item },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    menuFor?.let { item ->
        AlertDialog(
            onDismissRequest = { menuFor = null },
            containerColor = c.paper,
            title = {
                Text(
                    text = item.title,
                    style = AhType.section,
                    color = c.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            text = {
                Column {
                    MenuAction(if (item.pinned) "取消置顶" else "置顶") {
                        menuFor = null
                        togglePin(item)
                    }
                    MenuAction("重命名") {
                        menuFor = null
                        renameText = item.title
                        renameFor = item
                    }
                    MenuAction("删除", danger = true) {
                        menuFor = null
                        deleteFor = item
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { menuFor = null }) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }

    renameFor?.let { item ->
        AlertDialog(
            onDismissRequest = { if (!mutating) renameFor = null },
            containerColor = c.paper,
            title = { Text("重命名会话", style = AhType.section, color = c.ink) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("会话标题", style = AhType.caption, color = c.muted) },
                    textStyle = AhType.body,
                    colors = ahFieldColors(),
                    shape = RoundedCornerShape(AhRadius.control),
                    enabled = !mutating,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { doRename(item, renameText) },
                    enabled = !mutating && renameText.isNotBlank(),
                ) {
                    Text(if (mutating) "保存中…" else "保存", style = AhType.ui, color = c.signal)
                }
            },
            dismissButton = {
                TextButton(onClick = { renameFor = null }, enabled = !mutating) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }

    deleteFor?.let { item ->
        AlertDialog(
            onDismissRequest = { if (!mutating) deleteFor = null },
            containerColor = c.paper,
            title = { Text("删除会话", style = AhType.section, color = c.ink) },
            text = {
                Text(
                    text = buildString {
                        append("确定删除「${item.title}」吗？")
                        if (item.messageCount > 0) append("（${item.messageCount} 条消息）")
                        append("\n删除后不可恢复。")
                    },
                    style = AhType.body,
                    color = c.muted,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { doDelete(item) },
                    enabled = !mutating,
                ) {
                    Text(if (mutating) "删除中…" else "删除", style = AhType.ui, color = c.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteFor = null }, enabled = !mutating) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }
}

@Composable
private fun MenuAction(text: String, danger: Boolean = false, onClick: () -> Unit) {
    val c = AhTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .padding(vertical = AhSpace.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = text, style = AhType.body, color = if (danger) c.danger else c.ink)
    }
}

@Composable
private fun SessionRow(item: SessionItem, onClick: () -> Unit, onMenu: () -> Unit) {
    val c = AhTheme.colors
    AhCard(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        Column(modifier = Modifier.padding(AhSpace.s4)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.title,
                    style = AhType.row,
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (item.pinned) {
                    Spacer(Modifier.width(AhSpace.s2))
                    AhBadge("置顶", bg = c.warm, fg = c.warn)
                }
                if (item.running) {
                    Spacer(Modifier.width(AhSpace.s2))
                    AhBadge("运行中", bg = c.tint, fg = c.signal)
                }
                Spacer(Modifier.width(AhSpace.s1))
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clickable(onClick = onMenu),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("⋯", style = AhType.section, color = c.muted)
                }
            }
            Spacer(Modifier.height(AhSpace.s1))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(formatSessionTime(item.lastActiveAt), style = AhType.time, color = c.muted)
                if (item.messageCount > 0) {
                    Text("  ·  ${item.messageCount} 条消息", style = AhType.time, color = c.muted)
                }
            }
        }
    }
}

private fun formatSessionTime(millis: Long): String {
    if (millis <= 0L) return "时间未知"
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = millis }
    val pattern = if (now.get(Calendar.YEAR) == then.get(Calendar.YEAR)) "MM-dd HH:mm" else "yyyy-MM-dd HH:mm"
    return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(millis))
}
