package com.tangxy.agenthub.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhBadge
import com.tangxy.agenthub.ui.components.AhCard
import androidx.compose.ui.platform.LocalContext
import com.tangxy.agenthub.data.NotificationTargets
import com.tangxy.agenthub.ui.components.AhPrimaryButton
import com.tangxy.agenthub.ui.components.AhScreenTopBar
import com.tangxy.agenthub.ui.components.AhSecondaryButton
import com.tangxy.agenthub.ui.theme.AhRadius
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType

@Composable
fun HostsScreen(
    graph: AppGraph,
    onAdd: () -> Unit,
    onEdit: (String) -> Unit,
    onOpen: (String) -> Unit,
    onPair: (String) -> Unit = {},
    onBack: (() -> Unit)? = null,
) {
    val c = AhTheme.colors
    val context = LocalContext.current
    var hosts by remember { mutableStateOf(graph.hostRepository.load()) }
    var currentId by remember { mutableStateOf(graph.hostRepository.currentId()) }
    var pendingDelete by remember { mutableStateOf<HostEntry?>(null) }
    var showPairHint by remember { mutableStateOf(false) }

    fun reload() {
        hosts = graph.hostRepository.load()
        currentId = graph.hostRepository.currentId()
    }

    fun select(host: HostEntry) {
        graph.hostRepository.setCurrent(host.id)
        graph.syncGatewayService(context)
        reload()
        onOpen(host.id)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        AhScreenTopBar(
            title = "电脑",
            onBack = onBack,
            actions = {
                TextButton(
                    onClick = {
                        val current = hosts.firstOrNull { it.id == currentId }
                        if (current != null) onPair(current.id) else showPairHint = true
                    },
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text("配对码连接", style = AhType.ui, color = c.signal)
                }
                TextButton(onClick = onAdd, modifier = Modifier.heightIn(min = 44.dp)) {
                    Text("＋ 添加", style = AhType.ui, color = c.signal)
                }
            },
        )

        if (hosts.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(AhSpace.s4),
                contentAlignment = Alignment.Center,
            ) {
                AhCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(AhSpace.s6),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("还没有电脑", style = AhType.section, color = c.ink)
                        Spacer(Modifier.height(AhSpace.s2))
                        Text(
                            text = "添加一台运行 AgentHub Hub 的电脑。\n在添加页会自动扫描局域网；也可以手动输入地址（例如 192.168.1.10:9119）。",
                            style = AhType.caption,
                            color = c.muted,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(AhSpace.s5))
                        AhPrimaryButton(
                            text = "添加电脑",
                            onClick = onAdd,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(AhSpace.s2))
                        AhSecondaryButton(
                            text = "扫描局域网",
                            onClick = onAdd,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(AhSpace.s2))
                        Text("进入添加页后会自动开始局域网扫描", style = AhType.time, color = c.muted)
                    }
                }
            }
        } else {
            val current = hosts.firstOrNull { it.id == currentId }
            val others = hosts.filter { it.id != currentId }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = AhSpace.s4,
                    end = AhSpace.s4,
                    top = AhSpace.s2,
                    bottom = AhSpace.s6,
                ),
                verticalArrangement = Arrangement.spacedBy(AhSpace.s3),
            ) {
                if (current != null) {
                    item(key = "header_current") { SectionLabel("当前电脑") }
                    item(key = "current_${current.id}") {
                        HostCard(
                            host = current,
                            isCurrent = true,
                            onClick = { select(current) },
                            onEdit = { onEdit(current.id) },
                            onDelete = { pendingDelete = current },
                        )
                    }
                }
                if (others.isNotEmpty()) {
                    item(key = "header_others") {
                        SectionLabel(if (current != null) "其他电脑" else "电脑")
                    }
                    items(others, key = { it.id }) { host ->
                        HostCard(
                            host = host,
                            isCurrent = false,
                            onClick = { select(host) },
                            onEdit = { onEdit(host.id) },
                            onDelete = { pendingDelete = host },
                        )
                    }
                }
                item(key = "footer_hint") {
                    Text(
                        text = "点击电脑卡片设为当前并登录；登录状态按地址独立保存。",
                        style = AhType.time,
                        color = c.muted,
                        modifier = Modifier.padding(top = AhSpace.s2),
                    )
                }
            }
        }
    }

    if (showPairHint) {
        AlertDialog(
            onDismissRequest = { showPairHint = false },
            containerColor = c.paper,
            title = { Text("配对码连接", style = AhType.section, color = c.ink) },
            text = {
                Text(
                    "请先在列表中点选一台电脑（设为当前），再点「配对码连接」。添加电脑页也可以直接走配对码流程。",
                    style = AhType.body,
                    color = c.muted,
                )
            },
            confirmButton = {
                TextButton(onClick = { showPairHint = false }) {
                    Text("知道了", style = AhType.ui, color = c.signal)
                }
            },
        )
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = c.paper,
            title = { Text("删除电脑", style = AhType.section, color = c.ink) },
            text = {
                Text(
                    "确定删除「${target.name}」吗？保存的登录状态也会一起清除。",
                    style = AhType.body,
                    color = c.muted,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        graph.hostRepository.delete(target.id)
                        graph.cookieStore.clearOrigin(target.url)
                        graph.sessionCacheStore.clearHost(target.id)
                        graph.clearPendingInboxHost(target.id)
                        graph.pendingNav.load()?.let { pending ->
                            val resolved = NotificationTargets.resolve(pending, graph.hostRepository.load())
                            if (resolved == null || resolved.id == target.id) graph.pendingNav.clear()
                        }
                        // Deleting the current host must also stop the FGS and the global WS.
                        graph.syncGatewayService(context)
                        pendingDelete = null
                        reload()
                    }
                ) {
                    Text("删除", style = AhType.ui, color = c.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text("取消", style = AhType.ui, color = c.muted)
                }
            },
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    val c = AhTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .background(c.signal, androidx.compose.foundation.shape.RoundedCornerShape(AhRadius.pill))
                .padding(horizontal = 2.dp, vertical = 6.dp),
        )
        Spacer(Modifier.height(AhSpace.s1))
        Text(
            text = text,
            style = AhType.caption,
            color = c.muted,
            modifier = Modifier.padding(start = AhSpace.s2),
        )
    }
}

@Composable
private fun HostCard(
    host: HostEntry,
    isCurrent: Boolean,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val c = AhTheme.colors
    AhCard(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        Column(
            modifier = Modifier.padding(
                start = AhSpace.s4,
                end = AhSpace.s2,
                top = AhSpace.s3,
                bottom = AhSpace.s1,
            ),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = host.name,
                    style = AhType.row,
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (isCurrent) {
                    AhBadge("当前", bg = c.tint, fg = c.signal)
                }
            }
            Spacer(Modifier.height(AhSpace.s1))
            Text(text = host.url, style = AhType.code, color = c.ink.copy(alpha = 0.9f))
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Profile · ${host.profile}", style = AhType.caption, color = c.muted)
                if (host.username.isNotBlank()) {
                    Text(
                        "  ·  用户 ${host.username}",
                        style = AhType.caption,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onEdit) {
                    Text("编辑", style = AhType.ui, color = c.signal)
                }
                TextButton(onClick = onDelete) {
                    Text("删除", style = AhType.ui, color = c.danger)
                }
            }
        }
    }
}
