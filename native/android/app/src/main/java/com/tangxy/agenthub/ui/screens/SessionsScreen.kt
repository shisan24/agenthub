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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.window.Dialog
import com.tangxy.agenthub.data.DraftMigration
import com.tangxy.agenthub.data.DraftMigrator
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.PeerApi
import com.tangxy.agenthub.data.PeerGroup
import com.tangxy.agenthub.data.PeerMessage
import com.tangxy.agenthub.data.PeerMessagesResult
import com.tangxy.agenthub.data.PeerSession
import com.tangxy.agenthub.data.PeersResult
import com.tangxy.agenthub.data.PeersUi
import com.tangxy.agenthub.data.SessionGrouper
import com.tangxy.agenthub.data.SessionItem
import com.tangxy.agenthub.data.SessionSearch
import com.tangxy.agenthub.data.SessionSearchHit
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

    // M16 其他电脑（Hub peers）只读会话：列表归一化结果 + 请求序号（旧响应丢弃）
    var peersResult by remember(host.id, host.profile) { mutableStateOf<PeersResult?>(null) }
    var peersLoading by remember(host.id, host.profile) { mutableStateOf(false) }
    var peersReload by remember(host.id, host.profile) { mutableIntStateOf(0) }
    val peersSeq = remember(host.id, host.profile) { AtomicInteger(0) }

    // M18 会话全文搜索（消息内容匹配）：/api/sessions/search 结果 + 请求序号（旧响应丢弃）
    var remoteHits by remember(host.id, host.profile) { mutableStateOf<List<SessionSearchHit>>(emptyList()) }
    var remoteBusy by remember(host.id, host.profile) { mutableStateOf(false) }
    var remoteErr by remember(host.id, host.profile) { mutableStateOf(false) }
    var remoteReload by remember(host.id, host.profile) { mutableIntStateOf(0) }
    val remoteSeq = remember(host.id, host.profile) { AtomicInteger(0) }

    // 只读正文弹窗：所点会话 + 加载/结果
    var peerView by remember { mutableStateOf<PeerOpen?>(null) }
    var peerMsgsLoading by remember { mutableStateOf(false) }
    var peerMsgsResult by remember { mutableStateOf<PeerMessagesResult?>(null) }
    val peerMsgsSeq = remember { AtomicInteger(0) }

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

    // M16 其他电脑只读会话：无搜索 4 条/对端、有搜索 20 条；搜索沿用上面的 300ms 防抖（appliedQuery）。
    LaunchedEffect(host.id, host.url, host.profile, appliedQuery, reloadKey, peersReload) {
        val my = peersSeq.incrementAndGet()
        peersLoading = true
        if (appliedQuery.isBlank()) delay(120)
        try {
            val result = graph.hubApi.peerSessions(host.url, host.profile, appliedQuery)
            if (my != peersSeq.get()) return@LaunchedEffect
            peersResult = result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (my != peersSeq.get()) return@LaunchedEffect
            peersResult = PeerApi.peersNetworkError()
        } finally {
            if (my == peersSeq.get()) peersLoading = false
        }
    }

    // M18 远端消息内容搜索：搜索词非空时 340ms 防抖拉取（对齐 Web SessionsScreen:286-325），
    // 每次请求递增序号，旧响应丢弃；搜索词为空时不拉。
    LaunchedEffect(host.id, host.url, host.profile, query, remoteReload) {
        val k = query.trim()
        val my = remoteSeq.incrementAndGet()
        if (k.isEmpty()) {
            remoteHits = emptyList()
            remoteBusy = false
            remoteErr = false
            return@LaunchedEffect
        }
        remoteHits = emptyList()
        remoteBusy = true
        remoteErr = false
        delay(340)
        try {
            val hits = graph.hubApi.searchSessions(host.url, host.profile, k)
            if (my != remoteSeq.get()) return@LaunchedEffect
            remoteHits = hits
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (my != remoteSeq.get()) return@LaunchedEffect
            remoteHits = emptyList()
            remoteErr = true
        } finally {
            if (my == remoteSeq.get()) remoteBusy = false
        }
    }

    fun loadPeerMessages(open: PeerOpen) {
        val my = peerMsgsSeq.incrementAndGet()
        peerMsgsLoading = true
        peerMsgsResult = null
        scope.launch {
            val res = try {
                graph.hubApi.peerMessages(host.url, host.profile, open.group.ref, open.session.id)
            } catch (e: CancellationException) {
                if (my == peerMsgsSeq.get()) peerMsgsLoading = false
                throw e
            } catch (e: Exception) {
                PeerApi.messagesNetworkError()
            }
            if (my != peerMsgsSeq.get()) return@launch
            peerMsgsResult = res
            peerMsgsLoading = false
        }
    }

    fun openPeer(group: PeerGroup, session: PeerSession) {
        val open = PeerOpen(group, session)
        peerView = open
        loadPeerMessages(open)
    }

    fun closePeer() {
        peerMsgsSeq.incrementAndGet()
        peerView = null
        peerMsgsLoading = false
        peerMsgsResult = null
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
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(AhSpace.s4),
                    verticalArrangement = Arrangement.spacedBy(AhSpace.s2),
                ) {
                    item(key = "local_error_card") {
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
                    if (appliedQuery.isNotBlank()) {
                        peerSectionItems(
                            state = PeerApi.peersUi(peersResult),
                            loading = peersLoading,
                            query = appliedQuery,
                            localIds = emptySet(),
                            onRetry = { peersReload++ },
                            onRelogin = { onRelogin(host.id) },
                            onOpen = { g, s -> openPeer(g, s) },
                        )
                    }
                    remoteSearchItems(
                        query = query,
                        hits = remoteHits,
                        localIds = items.map { it.id }.toSet(),
                        busy = remoteBusy,
                        error = remoteErr,
                        onRetry = { remoteReload++ },
                        onOpen = { hit -> onOpenSession(hit.sessionId, hit.displayTitle) },
                    )
                }
            }
            loaded && items.isEmpty() -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(AhSpace.s4),
                    verticalArrangement = Arrangement.spacedBy(AhSpace.s2),
                ) {
                    item(key = "local_empty_card") {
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
                    if (appliedQuery.isNotBlank()) {
                        peerSectionItems(
                            state = PeerApi.peersUi(peersResult),
                            loading = peersLoading,
                            query = appliedQuery,
                            localIds = emptySet(),
                            onRetry = { peersReload++ },
                            onRelogin = { onRelogin(host.id) },
                            onOpen = { g, s -> openPeer(g, s) },
                        )
                    }
                    remoteSearchItems(
                        query = query,
                        hits = remoteHits,
                        localIds = emptySet(),
                        busy = remoteBusy,
                        error = remoteErr,
                        onRetry = { remoteReload++ },
                        onOpen = { hit -> onOpenSession(hit.sessionId, hit.displayTitle) },
                    )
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
                            peerSectionItems(
                                state = PeerApi.peersUi(peersResult),
                                loading = peersLoading,
                                query = appliedQuery,
                                localIds = items.map { it.id }.toSet(),
                                onRetry = { peersReload++ },
                                onRelogin = { onRelogin(host.id) },
                                onOpen = { g, s -> openPeer(g, s) },
                            )
                            remoteSearchItems(
                                query = query,
                                hits = remoteHits,
                                localIds = items.map { it.id }.toSet(),
                                busy = remoteBusy,
                                error = remoteErr,
                                onRetry = { remoteReload++ },
                                onOpen = { hit -> onOpenSession(hit.sessionId, hit.displayTitle) },
                            )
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

    peerView?.let { open ->
        PeerReadonlyDialog(
            open = open,
            loading = peerMsgsLoading,
            result = peerMsgsResult,
            onRetry = { loadPeerMessages(open) },
            onRelogin = { onRelogin(host.id) },
            onClose = { closePeer() },
        )
    }
}

private data class PeerOpen(val group: PeerGroup, val session: PeerSession)

/**
 * LazyColumn 里的「其他电脑 · 只读」区：按 peer 分组显示名称/状态/不可达原因/会话数与会话行；
 * 加载/空/未配置/旧 Hub 不支持/未登录/重名/出错分开渲染，绝不把失败或未配置显示成空列表。
 */
private fun LazyListScope.peerSectionItems(
    state: PeersUi,
    loading: Boolean,
    query: String,
    localIds: Set<String>,
    onRetry: () -> Unit,
    onRelogin: () -> Unit,
    onOpen: (PeerGroup, PeerSession) -> Unit,
) {
    item(key = "peer_header") {
        val c = AhTheme.colors
        Row(
            modifier = Modifier.padding(start = AhSpace.s1, top = AhSpace.s4, bottom = AhSpace.s1),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("其他电脑 · 只读", style = AhType.section, color = c.ink)
            if (loading) {
                Spacer(Modifier.width(AhSpace.s2))
                Text("读取中…", style = AhType.time, color = c.muted)
            }
        }
    }
    when (state) {
        PeersUi.Loading -> item(key = "peer_loading") {
            PeerNote("正在读取其他电脑会话…")
        }
        PeersUi.Unconfigured -> item(key = "peer_unconfigured") {
            PeerNote("这台电脑的 Hub 还没有配置其他电脑（peers）；在电脑上配置后，这里会显示其他电脑的只读会话。")
        }
        PeersUi.Empty -> item(key = "peer_empty") {
            PeerNote(
                if (query.isNotBlank()) "其他电脑没有匹配「${query.trim()}」的会话。"
                else "其他电脑还没有会话。"
            )
        }
        is PeersUi.Unsupported -> item(key = "peer_unsupported") {
            PeerNote(state.message)
        }
        is PeersUi.Unauthorized -> item(key = "peer_unauthorized") {
            val c = AhTheme.colors
            Column {
                AhErrorBanner(state.message)
                TextButton(onClick = onRelogin) {
                    Text("重新登录", style = AhType.caption, color = c.signal)
                }
            }
        }
        is PeersUi.Ambiguous -> item(key = "peer_ambiguous") {
            val c = AhTheme.colors
            Column {
                AhErrorBanner(state.message)
                if (state.peers.isNotEmpty()) {
                    Text(
                        text = "候选电脑：" + state.peers.joinToString("、") { it.name.ifBlank { it.peerId } },
                        style = AhType.caption,
                        color = c.muted,
                        modifier = Modifier.padding(start = AhSpace.s1, top = AhSpace.s1),
                    )
                }
                TextButton(onClick = onRetry) {
                    Text("重试", style = AhType.caption, color = c.signal)
                }
            }
        }
        is PeersUi.Failed -> item(key = "peer_failed") {
            val c = AhTheme.colors
            Column {
                AhErrorBanner(state.message)
                TextButton(onClick = onRetry) {
                    Text("重试", style = AhType.caption, color = c.signal)
                }
            }
        }
        is PeersUi.Groups -> {
            for (group in state.groups) {
                val visible = PeerApi.visibleSessions(group, query, localIds)
                val groupKey = "${group.ref}|${group.url}"
                item(key = "peer_group_$groupKey") {
                    val c = AhTheme.colors
                    Column(Modifier.padding(start = AhSpace.s1, top = AhSpace.s3)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = group.displayName,
                                style = AhType.row,
                                color = c.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(AhSpace.s2))
                            if (group.ok) {
                                AhBadge("只读", bg = c.tint, fg = c.signal)
                                Spacer(Modifier.width(AhSpace.s1))
                                Text("${visible.size} 条会话", style = AhType.time, color = c.muted)
                            } else {
                                AhBadge(PeerApi.peerStatusLabel(group.status), bg = c.cut, fg = c.danger)
                            }
                        }
                        if (!group.ok) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = group.errorText,
                                style = AhType.caption,
                                color = c.danger,
                            )
                        } else if (!group.effectiveProfile.isNullOrBlank()) {
                            Text("Profile · ${group.effectiveProfile}", style = AhType.time, color = c.muted)
                        }
                    }
                }
                if (group.ok && visible.isEmpty()) {
                    item(key = "peer_group_empty_$groupKey") {
                        PeerNote(
                            if (query.isNotBlank()) "没有匹配「${query.trim()}」的会话。"
                            else "这台电脑还没有会话。"
                        )
                    }
                }
                if (group.ok) {
                    items(visible, key = { "peer_${group.ref}_${it.id}" }) { s ->
                        PeerSessionRow(item = s) { onOpen(group, s) }
                    }
                }
            }
        }
    }
}

@Composable
private fun PeerNote(text: String) {
    val c = AhTheme.colors
    Text(
        text = text,
        style = AhType.caption,
        color = c.muted,
        modifier = Modifier.padding(start = AhSpace.s1, top = AhSpace.s1, bottom = AhSpace.s1),
    )
}

/**
 * LazyColumn 里的「消息内容匹配」区（M18 全文搜索）：
 * - 搜索词为空不显示；
 * - 加载中「正在搜消息内容…」；失败「全文搜索失败，仅显示本地结果」+「重试」；
 * - 命中行：标题 + 折叠空白的 snippet + 「来自消息」标签，点击打开会话；
 * - 空结果不显示区；与本地标题结果同 id 的命中不再重复显示（本地行已展示该会话）。
 */
private fun LazyListScope.remoteSearchItems(
    query: String,
    hits: List<SessionSearchHit>,
    localIds: Set<String>,
    busy: Boolean,
    error: Boolean,
    onRetry: () -> Unit,
    onOpen: (SessionSearchHit) -> Unit,
) {
    if (query.isBlank()) return
    val visible = SessionSearch.visible(hits, localIds)
    if (busy && visible.isEmpty()) {
        item(key = "remote_busy") { PeerNote("正在搜消息内容…") }
    }
    if (error && !busy) {
        item(key = "remote_err") {
            val c = AhTheme.colors
            Row(
                modifier = Modifier.padding(start = AhSpace.s1, top = AhSpace.s1),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "全文搜索失败，仅显示本地结果",
                    style = AhType.caption,
                    color = c.danger,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onRetry) {
                    Text("重试", style = AhType.caption, color = c.signal)
                }
            }
        }
    }
    if (visible.isNotEmpty()) {
        item(key = "remote_header") {
            val c = AhTheme.colors
            Text(
                text = "消息内容匹配",
                style = AhType.section,
                color = c.ink,
                modifier = Modifier.padding(start = AhSpace.s1, top = AhSpace.s4, bottom = AhSpace.s1),
            )
        }
        items(visible, key = { "remote_${it.sessionId}" }) { hit ->
            RemoteHitRow(hit) { onOpen(hit) }
        }
    }
}

@Composable
private fun RemoteHitRow(hit: SessionSearchHit, onClick: () -> Unit) {
    val c = AhTheme.colors
    AhCard(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        Column(modifier = Modifier.padding(AhSpace.s4)) {
            Text(
                text = hit.displayTitle,
                style = AhType.row,
                color = c.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (hit.snippet.isNotBlank()) {
                Spacer(Modifier.height(AhSpace.s1))
                Text(
                    text = hit.snippet,
                    style = AhType.body,
                    color = c.muted,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(AhSpace.s2))
            AhBadge(text = "来自消息", bg = c.tint, fg = c.signal)
        }
    }
}

@Composable
private fun PeerSessionRow(item: PeerSession, onClick: () -> Unit) {
    val c = AhTheme.colors
    AhCard(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        Column(modifier = Modifier.padding(AhSpace.s4)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.displayTitle,
                    style = AhType.row,
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(AhSpace.s2))
                Text("只读", style = AhType.time, color = c.signal)
            }
            Spacer(Modifier.height(AhSpace.s1))
            Text(formatSessionTime(item.lastActiveAt), style = AhType.time, color = c.muted)
            Text(
                text = item.displayPreview,
                style = AhType.caption,
                color = c.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 其他电脑会话的只读正文弹窗：只有消息列表与关闭，没有任何输入/发送入口。 */
@Composable
private fun PeerReadonlyDialog(
    open: PeerOpen,
    loading: Boolean,
    result: PeerMessagesResult?,
    onRetry: () -> Unit,
    onRelogin: () -> Unit,
    onClose: () -> Unit,
) {
    val c = AhTheme.colors
    Dialog(onDismissRequest = onClose) {
        Surface(
            shape = RoundedCornerShape(AhRadius.card),
            color = c.paper,
            contentColor = c.ink,
            modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp),
        ) {
            Column(Modifier.padding(AhSpace.s4)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = open.session.displayTitle,
                            style = AhType.section,
                            color = c.ink,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "${open.group.displayName} · 只读",
                            style = AhType.caption,
                            color = c.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(onClick = onClose) {
                        Text("关闭", style = AhType.ui, color = c.muted)
                    }
                }
                Spacer(Modifier.height(AhSpace.s2))
                when {
                    loading && result == null -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                color = c.signal,
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(AhSpace.s2))
                            Text("正在读取…", style = AhType.caption, color = c.muted)
                        }
                    }
                    result is PeerMessagesResult.Ok -> {
                        val count = result.session?.messageCount ?: open.session.messageCount
                        Text(
                            text = "只读预览：不会发送消息、不会改动${open.group.displayName}。" +
                                if (count > 0) " 共 $count 条消息。" else "",
                            style = AhType.time,
                            color = c.muted,
                        )
                        Spacer(Modifier.height(AhSpace.s2))
                        if (result.messages.isEmpty()) {
                            PeerNote("这段会话没有可显示的文字消息。")
                        } else {
                            LazyColumn(Modifier.weight(1f, fill = false)) {
                                items(result.messages, key = { m -> if (m.id.isNotBlank()) m.id else "m_${m.hashCode()}" }) { m ->
                                    PeerMessageRow(m)
                                }
                            }
                        }
                    }
                    result != null -> {
                        AhErrorBanner(PeerApi.messagesErrorText(result))
                        Spacer(Modifier.height(AhSpace.s2))
                        Row {
                            AhSecondaryButton(text = "重试", onClick = onRetry)
                            if (result is PeerMessagesResult.Unauthorized) {
                                Spacer(Modifier.width(AhSpace.s2))
                                TextButton(onClick = onRelogin) {
                                    Text("重新登录", style = AhType.caption, color = c.signal)
                                }
                            }
                        }
                    }
                    else -> {
                        Text("正在读取…", style = AhType.caption, color = c.muted)
                    }
                }
            }
        }
    }
}

@Composable
private fun PeerMessageRow(m: PeerMessage) {
    val c = AhTheme.colors
    if (m.isUser) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            Text(
                text = "${m.roleLabel} · ${formatSessionTime(m.timestampMillis)}",
                style = AhType.time,
                color = c.muted,
            )
            Spacer(Modifier.height(2.dp))
            Surface(
                color = c.tint,
                shape = RoundedCornerShape(AhRadius.control),
                modifier = Modifier.widthIn(max = 280.dp),
            ) {
                Text(
                    text = m.content,
                    style = AhType.body,
                    color = c.ink,
                    modifier = Modifier.padding(horizontal = AhSpace.s3, vertical = AhSpace.s2),
                )
            }
        }
    } else {
        Column(Modifier.fillMaxWidth()) {
            Text(
                text = "${m.roleLabel} · ${formatSessionTime(m.timestampMillis)}",
                style = AhType.time,
                color = c.muted,
            )
            Spacer(Modifier.height(2.dp))
            Text(text = m.content, style = AhType.body, color = c.ink)
        }
    }
    Spacer(Modifier.height(AhSpace.s3))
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
