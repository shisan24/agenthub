package com.tangxy.agenthub.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.tangxy.agenthub.data.AhThemeMode
import com.tangxy.agenthub.data.DeepLinkAction
import com.tangxy.agenthub.data.DeepLinkCoordinator
import com.tangxy.agenthub.data.NotificationTargets
import com.tangxy.agenthub.data.SessionRouting
import com.tangxy.agenthub.ui.components.AhScreenTopBar
import com.tangxy.agenthub.ui.screens.ChatScreen
import com.tangxy.agenthub.ui.screens.CronScreen
import com.tangxy.agenthub.ui.screens.DevicesScreen
import com.tangxy.agenthub.ui.screens.FilesScreen
import com.tangxy.agenthub.ui.screens.GitScreen
import com.tangxy.agenthub.ui.screens.HostEditScreen
import com.tangxy.agenthub.ui.screens.HostsScreen
import com.tangxy.agenthub.ui.screens.LoginScreen
import com.tangxy.agenthub.ui.screens.SharePanel
import com.tangxy.agenthub.ui.screens.SkillsScreen
import com.tangxy.agenthub.ui.screens.TabsScreen
import com.tangxy.agenthub.ui.screens.WorkbenchPlaceholderScreen
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType

sealed interface Route {
    data object Hosts : Route
    data class HostEdit(val hostId: String?) : Route
    data class Login(val hostId: String, val pairMode: Boolean = false) : Route
    data object Tabs : Route
    data object Devices : Route
    data class SessionDetail(
        val sessionId: String,
        val title: String,
        val hostId: String? = null,
        val profile: String? = null,
    ) : Route
    data class WorkbenchSub(val key: String, val title: String) : Route
}

@Composable
fun AgentHubRoot(
    graph: AppGraph,
    themeMode: AhThemeMode = AhThemeMode.SYSTEM,
    onThemeChange: (AhThemeMode) -> Unit = {},
    deepLinkTick: Int = 0,
    shareTick: Int = 0,
) {
    val context = LocalContext.current
    val stack = remember { mutableStateListOf<Route>(Route.Hosts) }
    val deepLink = remember { DeepLinkCoordinator() }
    var lastDeepLinkTick by remember { mutableIntStateOf(Int.MIN_VALUE) }

    fun push(route: Route) {
        stack.add(route)
    }

    fun pop() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
    }

    fun resetToTabs() {
        stack.clear()
        stack.add(Route.Tabs)
    }

    // Consume a pending notification target exactly once per delivery tick. The persisted target
    // is cleared before acting, so route changes / pressing back can never re-trigger a redirect.
    LaunchedEffect(deepLinkTick) {
        if (lastDeepLinkTick == deepLinkTick) return@LaunchedEffect
        lastDeepLinkTick = deepLinkTick
        val target = graph.pendingNav.load() ?: return@LaunchedEffect
        graph.pendingNav.clear()
        val action = deepLink.decide(target, graph.hostRepository.load()) { host ->
            graph.cookieStore.hasCookiesFor(host.url)
        }
        when (action) {
            DeepLinkAction.None -> Unit
            DeepLinkAction.Invalid -> {
                Toast.makeText(context, "找不到对应的电脑或 Profile，通知跳转已忽略", Toast.LENGTH_SHORT).show()
            }
            is DeepLinkAction.NeedLogin -> {
                stack.clear()
                stack.add(Route.Hosts)
                stack.add(Route.Login(action.hostId))
            }
            is DeepLinkAction.Open -> {
                graph.hostRepository.setCurrent(action.hostId)
                graph.syncGatewayService(context)
                stack.clear()
                stack.add(Route.Tabs)
                stack.add(Route.SessionDetail(action.sessionId, "会话", action.hostId, action.profile))
            }
        }
    }

    BackHandler(enabled = stack.size > 1) { pop() }

    var shareVersion by remember { mutableIntStateOf(0) }
    val pendingShares = remember(shareTick, shareVersion) { graph.shareStore.list() }

    Box(modifier = Modifier.fillMaxSize()) {
        when (val current = stack.last()) {
            is Route.Hosts -> HostsScreen(
                graph = graph,
                onBack = if (stack.size > 1) ({ pop() }) else null,
                onAdd = { push(Route.HostEdit(null)) },
                onEdit = { id -> push(Route.HostEdit(id)) },
                onPair = { id -> push(Route.Login(id, pairMode = true)) },
                onOpen = { id ->
                    // Saved login state skips the login screen (cold start works offline from
                    // the cached session list); 401 inside Tabs still routes to Login explicitly.
                    val host = graph.hostRepository.load().firstOrNull { it.id == id }
                    if (host != null && graph.cookieStore.hasCookiesFor(host.url)) {
                        graph.hostRepository.setCurrent(id)
                        graph.syncGatewayService(context)
                        resetToTabs()
                    } else {
                        push(Route.Login(id))
                    }
                },
            )
            is Route.HostEdit -> HostEditScreen(
                graph = graph,
                hostId = current.hostId,
                onBack = { pop() },
                onSaved = { pop() },
                onPair = { id ->
                    pop()
                    push(Route.Login(id, pairMode = true))
                },
            )
            is Route.Login -> LoginScreen(
                graph = graph,
                hostId = current.hostId,
                startInPairMode = current.pairMode,
                onBack = { pop() },
                onLoggedIn = {
                    graph.syncGatewayService(context)
                    val deferred = deepLink.onLoginSuccess(current.hostId, graph.hostRepository.load())
                    if (deferred != null) {
                        val host = NotificationTargets.resolve(deferred, graph.hostRepository.load())
                        if (host != null) {
                            graph.hostRepository.setCurrent(host.id)
                            graph.syncGatewayService(context)
                            stack.clear()
                            stack.add(Route.Tabs)
                            stack.add(
                                Route.SessionDetail(
                                    deferred.sid,
                                    "会话",
                                    host.id,
                                    deferred.profile,
                                )
                            )
                        } else {
                            resetToTabs()
                        }
                    } else {
                        resetToTabs()
                    }
                },
            )
            Route.Tabs -> TabsScreen(
                graph = graph,
                themeMode = themeMode,
                onThemeChange = onThemeChange,
                onOpenHosts = { push(Route.Hosts) },
                onRelogin = { id -> push(Route.Login(id)) },
                onOpenSession = { id, title, hostId, profile ->
                    push(
                        Route.SessionDetail(
                            id,
                            title,
                            hostId.ifBlank { null },
                            profile.ifBlank { null },
                        )
                    )
                },
                onOpenWorkbench = { key, title -> push(Route.WorkbenchSub(key, title)) },
                onOpenDevices = { push(Route.Devices) },
            )
            Route.Devices -> DevicesScreen(
                graph = graph,
                host = graph.hostRepository.currentHost(),
                onBack = { pop() },
                onSelfRevoked = {
                    stack.clear()
                    stack.add(Route.Hosts)
                },
            )
            is Route.WorkbenchSub -> when (current.key) {
                "cron" -> CronScreen(
                    graph = graph,
                    host = graph.hostRepository.currentHost(),
                    onBack = { pop() },
                )
                "skills" -> SkillsScreen(
                    graph = graph,
                    host = graph.hostRepository.currentHost(),
                    onBack = { pop() },
                )
                "files" -> FilesScreen(
                    graph = graph,
                    host = graph.hostRepository.currentHost(),
                    onBack = { pop() },
                )
                "git" -> GitScreen(
                    graph = graph,
                    host = graph.hostRepository.currentHost(),
                    onBack = { pop() },
                )
                else -> WorkbenchPlaceholderScreen(
                    entryKey = current.key,
                    title = current.title,
                    onBack = { pop() },
                )
            }
            is Route.SessionDetail -> {
                val host = remember(current.sessionId, current.hostId, current.profile) {
                    SessionRouting.resolveHost(
                        hosts = graph.hostRepository.load(),
                        current = graph.hostRepository.currentHost(),
                        hostId = current.hostId,
                        profile = current.profile,
                    )
                }
                if (host == null) {
                    val reason = if (current.hostId != null) {
                        "找不到对应的电脑（可能已被删除），无法打开该会话。"
                    } else {
                        "还没有选择电脑，请返回会话列表重新选择。"
                    }
                    SessionUnavailable(reason = reason, onBack = { pop() })
                } else {
                    DisposableEffect(host.id, host.profile, current.sessionId) {
                        graph.presence.enterSession(host.id, host.profile, current.sessionId)
                        onDispose { graph.presence.leaveSession(host.id, current.sessionId) }
                    }
                    key(current.sessionId, host.id, host.profile) {
                        ChatScreen(
                            graph = graph,
                            host = host,
                            sessionId = current.sessionId,
                            initialTitle = current.title,
                            onBack = {
                                pop()
                                graph.syncGatewayService(context)
                            },
                            onOpenSession = { id, title ->
                                push(Route.SessionDetail(id, title, current.hostId, current.profile))
                            },
                        )
                    }
                }
            }
        }

        val nextShare = pendingShares.firstOrNull()
        if (nextShare != null) {
            SharePanel(
                graph = graph,
                share = nextShare,
                remaining = pendingShares.size - 1,
                onChanged = { shareVersion++ },
                onOpenSession = { id, title ->
                    val h = graph.hostRepository.currentHost()
                    push(Route.SessionDetail(id, title, h?.id, h?.profile))
                },
            )
        }
    }
}

@Composable
private fun SessionUnavailable(reason: String, onBack: () -> Unit) {
    val c = AhTheme.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding(),
    ) {
        AhScreenTopBar(title = "会话", onBack = onBack)
        Text(
            text = reason,
            style = AhType.body,
            color = c.muted,
            modifier = Modifier.padding(AhSpace.s4),
        )
    }
}
