package com.tangxy.agenthub.ui.screens

import android.widget.Toast
import androidx.activity.compose.BackHandler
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.data.SkillInfo
import com.tangxy.agenthub.data.Skills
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
import java.util.concurrent.atomic.AtomicInteger

/** M5: skill library list/search, read-only SKILL.md viewer, enable/disable toggle (parity §4.12). */
@Composable
fun SkillsScreen(graph: AppGraph, host: HostEntry?, onBack: () -> Unit) {
    val c = AhTheme.colors
    if (host == null) {
        Column(modifier = Modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
            AhScreenTopBar(title = "技能库", onBack = onBack)
            Box(Modifier.fillMaxSize().padding(AhSpace.s4), contentAlignment = Alignment.Center) {
                AhCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "还没有选择电脑，请先返回会话列表选择电脑后再查看技能库。",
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

    var list by remember(host.id, host.profile) { mutableStateOf<List<SkillInfo>>(emptyList()) }
    var loaded by remember(host.id, host.profile) { mutableStateOf(false) }
    var loading by remember(host.id, host.profile) { mutableStateOf(false) }
    var errorMsg by remember(host.id, host.profile) { mutableStateOf<String?>(null) }
    var reloadKey by remember(host.id, host.profile) { mutableIntStateOf(0) }
    val requestSeq = remember(host.id, host.profile) { AtomicInteger(0) }

    var query by rememberSaveable(host.id, host.profile) { mutableStateOf("") }
    var detailName by remember(host.id, host.profile) { mutableStateOf<String?>(null) }
    var content by remember { mutableStateOf("") }
    var contentLoaded by remember { mutableStateOf(false) }
    var contentLoading by remember { mutableStateOf(false) }
    var contentError by remember { mutableStateOf<String?>(null) }
    var contentKey by remember { mutableIntStateOf(0) }
    var toggling by remember { mutableStateOf(false) }
    var toggleError by remember { mutableStateOf<String?>(null) }
    var confirmDisable by remember { mutableStateOf<SkillInfo?>(null) }
    val listState = rememberLazyListState()

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(host.id, host.url, host.profile, reloadKey) {
        val my = requestSeq.incrementAndGet()
        loading = true
        errorMsg = null
        try {
            val result = graph.hubApi.skills(host.url, host.profile)
            if (my != requestSeq.get()) return@LaunchedEffect
            list = result
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: HubException) {
            if (my != requestSeq.get()) return@LaunchedEffect
            errorMsg = if (e.httpCode == 401) "登录已失效，请重新登录" else (e.message ?: "加载技能库失败")
            loaded = true
        } catch (e: Exception) {
            if (my != requestSeq.get()) return@LaunchedEffect
            errorMsg = "加载技能库失败，请稍后重试"
            loaded = true
        } finally {
            if (my == requestSeq.get()) loading = false
        }
    }

    LaunchedEffect(host.id, host.url, host.profile, detailName, contentKey) {
        val name = detailName
        if (name == null) {
            content = ""
            contentLoaded = false
            contentError = null
            contentLoading = false
            toggleError = null
            return@LaunchedEffect
        }
        contentLoading = true
        contentError = null
        contentLoaded = false
        try {
            content = graph.hubApi.skillContent(host.url, host.profile, name)
            contentLoaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: HubException) {
            contentError = if (e.httpCode == 401) "登录已失效，请重新登录" else (e.message ?: "加载技能内容失败")
            contentLoaded = true
        } catch (e: Exception) {
            contentError = "加载技能内容失败，请稍后重试"
            contentLoaded = true
        } finally {
            contentLoading = false
        }
    }

    fun setEnabled(skill: SkillInfo, enabled: Boolean) {
        if (toggling) return
        val before = list
        // Optimistic update; any failure rolls back to the previous list.
        list = list.map { if (it.name == skill.name) it.copy(enabled = enabled) else it }
        toggling = true
        toggleError = null
        scope.launch {
            try {
                graph.hubApi.toggleSkill(host.url, host.profile, skill.name, enabled)
                toast(if (enabled) "已启用技能：${skill.name}" else "已停用技能：${skill.name}")
            } catch (e: CancellationException) {
                list = before
                throw e
            } catch (e: Exception) {
                list = before
                val msg = if (e is HubException) (e.message ?: "切换失败") else "切换失败，请稍后重试"
                val err = "切换失败：$msg"
                toggleError = err
                toast(err)
            } finally {
                toggling = false
            }
        }
    }

    BackHandler(enabled = detailName != null) { detailName = null }

    val detailSkill = detailName?.let { n -> list.firstOrNull { it.name == n } }

    if (detailName != null) {
        if (detailSkill == null) {
            LaunchedEffect(detailName) { detailName = null }
            Box(Modifier.fillMaxSize().background(c.bg), contentAlignment = Alignment.Center) {
                Text("技能已不存在，正在返回列表…", style = AhType.caption, color = c.muted)
            }
        } else {
            SkillDetailView(
                skill = detailSkill,
                content = content,
                contentLoaded = contentLoaded,
                contentLoading = contentLoading,
                contentError = contentError,
                toggleError = toggleError,
                toggling = toggling,
                onBack = { detailName = null },
                onRefreshContent = { contentKey++ },
                onToggle = { want ->
                    if (!want) confirmDisable = detailSkill else setEnabled(detailSkill, true)
                },
            )
        }
        confirmDisable?.let { skill ->
            AlertDialog(
                onDismissRequest = { if (!toggling) confirmDisable = null },
                containerColor = c.paper,
                title = { Text("停用技能", style = AhType.section, color = c.ink) },
                text = {
                    Text(
                        "确定停用「${skill.name}」吗？停用后该技能不会再被加载，可随时在详情里重新启用。",
                        style = AhType.body,
                        color = c.muted,
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmDisable = null
                            setEnabled(skill, false)
                        },
                        enabled = !toggling,
                    ) {
                        Text("确认停用", style = AhType.ui, color = c.danger)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDisable = null }, enabled = !toggling) {
                        Text("取消", style = AhType.ui, color = c.muted)
                    }
                },
            )
        }
        return
    }

    val shown = remember(list, query) { Skills.search(list, query) }
    val enabledCount = remember(list) { list.count { it.enabled } }

    Column(modifier = Modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
        AhScreenTopBar(
            title = "技能库",
            onBack = onBack,
            actions = {
                TextButton(onClick = { reloadKey++ }, enabled = !loading) {
                    Text("刷新", style = AhType.ui, color = if (loading) c.muted else c.signal)
                }
            },
        )
        Column(modifier = Modifier.padding(horizontal = AhSpace.s4)) {
            Text("当前电脑：${host.name} · Profile ${host.profile}", style = AhType.caption, color = c.muted)
            Spacer(Modifier.height(AhSpace.s2))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text("搜索技能名称、描述、分类…", style = AhType.body, color = c.muted) },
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
            Spacer(Modifier.height(AhSpace.s2))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "共 ${list.size} 个技能 · 启用 $enabledCount 个" + if (query.isNotBlank()) " · 匹配 ${shown.size} 个" else "",
                    style = AhType.caption,
                    color = c.muted,
                    modifier = Modifier.weight(1f),
                )
                if (loading && loaded) {
                    Text("更新中…", style = AhType.time, color = c.muted)
                }
            }
            Spacer(Modifier.height(AhSpace.s2))
            if (errorMsg != null && list.isNotEmpty()) {
                AhErrorBanner(errorMsg ?: "")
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
                        Text("正在加载技能库…", style = AhType.caption, color = c.muted)
                    }
                }
            }
            loaded && list.isEmpty() && errorMsg != null -> {
                Box(Modifier.fillMaxSize().padding(AhSpace.s4), contentAlignment = Alignment.Center) {
                    AhCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(AhSpace.s5),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("加载失败", style = AhType.section, color = c.ink)
                            Spacer(Modifier.height(AhSpace.s2))
                            Text(
                                text = errorMsg ?: "",
                                style = AhType.caption,
                                color = c.danger,
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(AhSpace.s4))
                            AhPrimaryButton(
                                text = "重试",
                                onClick = { reloadKey++ },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
            loaded && list.isEmpty() -> {
                Box(Modifier.fillMaxSize().padding(AhSpace.s4), contentAlignment = Alignment.Center) {
                    AhCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(AhSpace.s6),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("没有技能", style = AhType.section, color = c.ink)
                            Spacer(Modifier.height(AhSpace.s2))
                            Text(
                                "这台电脑当前 Profile 下没有可用的技能。",
                                style = AhType.caption,
                                color = c.muted,
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(AhSpace.s4))
                            AhSecondaryButton(
                                text = "刷新",
                                onClick = { reloadKey++ },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
            loaded && shown.isEmpty() -> {
                Box(Modifier.fillMaxSize().padding(AhSpace.s4), contentAlignment = Alignment.Center) {
                    AhCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(AhSpace.s6),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("没有匹配的技能", style = AhType.section, color = c.ink)
                            Spacer(Modifier.height(AhSpace.s2))
                            Text(
                                "没有找到包含「${query.trim()}」的技能。",
                                style = AhType.caption,
                                color = c.muted,
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(AhSpace.s4))
                            AhSecondaryButton(
                                text = "清除搜索",
                                onClick = { query = "" },
                                modifier = Modifier.fillMaxWidth(),
                            )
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
                    items(shown, key = { it.name }) { skill ->
                        SkillRow(skill = skill, onClick = {
                            toggleError = null
                            detailName = skill.name
                        })
                    }
                }
            }
        }
    }
}

@Composable
private fun SkillRow(skill: SkillInfo, onClick: () -> Unit) {
    val c = AhTheme.colors
    AhCard(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        Column(modifier = Modifier.padding(AhSpace.s4)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = skill.name,
                    style = AhType.row,
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(AhSpace.s2))
                if (skill.locked) {
                    AhBadge("锁定", bg = c.soft, fg = c.muted)
                    Spacer(Modifier.width(AhSpace.s1))
                }
                AhBadge(
                    text = if (skill.enabled) "已启用" else "已停用",
                    bg = if (skill.enabled) c.tint else c.soft,
                    fg = if (skill.enabled) c.signal else c.muted,
                )
            }
            if (skill.category.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text("分类 · ${skill.category}", style = AhType.caption, color = c.muted)
            }
            if (skill.description.isNotBlank()) {
                Spacer(Modifier.height(AhSpace.s1))
                Text(
                    text = skill.description,
                    style = AhType.caption,
                    color = c.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (skill.usage > 0) {
                Spacer(Modifier.height(2.dp))
                Text("使用 ${skill.usage} 次", style = AhType.time, color = c.muted)
            }
        }
    }
}

@Composable
private fun SkillDetailView(
    skill: SkillInfo,
    content: String,
    contentLoaded: Boolean,
    contentLoading: Boolean,
    contentError: String?,
    toggleError: String?,
    toggling: Boolean,
    onBack: () -> Unit,
    onRefreshContent: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val c = AhTheme.colors
    Column(modifier = Modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
        AhScreenTopBar(
            title = skill.name,
            onBack = onBack,
            actions = {
                TextButton(onClick = onRefreshContent, enabled = !contentLoading) {
                    Text("刷新", style = AhType.ui, color = if (contentLoading) c.muted else c.signal)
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
            AhCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(AhSpace.s4)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = skill.name,
                            style = AhType.row,
                            color = c.ink,
                            modifier = Modifier.weight(1f),
                        )
                        if (skill.locked) {
                            AhBadge("锁定", bg = c.soft, fg = c.muted)
                            Spacer(Modifier.width(AhSpace.s1))
                        }
                        AhBadge(
                            text = if (skill.enabled) "已启用" else "已停用",
                            bg = if (skill.enabled) c.tint else c.soft,
                            fg = if (skill.enabled) c.signal else c.muted,
                        )
                    }
                    if (skill.category.isNotBlank()) {
                        Spacer(Modifier.height(AhSpace.s1))
                        Text("分类 · ${skill.category}", style = AhType.caption, color = c.muted)
                    }
                    if (skill.usage > 0) {
                        Text("使用 ${skill.usage} 次", style = AhType.caption, color = c.muted)
                    }
                    if (skill.description.isNotBlank()) {
                        Spacer(Modifier.height(AhSpace.s2))
                        Text(skill.description, style = AhType.body, color = c.ink)
                    }
                    Spacer(Modifier.height(AhSpace.s3))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("启用技能", style = AhType.row, color = c.ink)
                            Text(
                                text = when {
                                    skill.locked -> "锁定技能，手机端不可停用"
                                    skill.enabled -> "当前已启用，停用前会二次确认"
                                    else -> "当前已停用，打开开关即可重新启用"
                                },
                                style = AhType.caption,
                                color = c.muted,
                            )
                        }
                        Switch(
                            checked = skill.enabled,
                            onCheckedChange = { want -> onToggle(want) },
                            enabled = !toggling && !skill.locked,
                        )
                    }
                    toggleError?.takeIf { it.isNotBlank() }?.let {
                        Spacer(Modifier.height(AhSpace.s2))
                        AhErrorBanner(it)
                    }
                }
            }

            AhCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(AhSpace.s4)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("SKILL.md", style = AhType.section, color = c.ink, modifier = Modifier.weight(1f))
                        Text("只读", style = AhType.caption, color = c.muted)
                    }
                    Spacer(Modifier.height(AhSpace.s2))
                    when {
                        contentLoading && !contentLoaded -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    color = c.signal,
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(AhSpace.s2))
                                Text("正在加载技能内容…", style = AhType.caption, color = c.muted)
                            }
                        }
                        contentError != null && content.isBlank() -> {
                            AhErrorBanner(contentError)
                            Spacer(Modifier.height(AhSpace.s2))
                            AhSecondaryButton(
                                text = "重试",
                                onClick = onRefreshContent,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        contentLoaded && content.isBlank() -> {
                            Text("这个技能没有正文内容。", style = AhType.caption, color = c.muted)
                        }
                        else -> {
                            if (contentError != null) {
                                AhErrorBanner(contentError)
                                Spacer(Modifier.height(AhSpace.s2))
                            }
                            val (shown, truncated) = Skills.truncate(content)
                            if (truncated) {
                                Text(
                                    "内容较长，仅显示前 ${Skills.MAX_CONTENT_CHARS} 字。",
                                    style = AhType.time,
                                    color = c.warn,
                                )
                                Spacer(Modifier.height(AhSpace.s1))
                            }
                            Text(text = shown, style = AhType.code, color = c.ink)
                            Spacer(Modifier.height(AhSpace.s2))
                            Text(
                                "手机上仅支持只读查看，不提供正文编辑。",
                                style = AhType.time,
                                color = c.muted,
                            )
                        }
                    }
                }
            }
        }
    }
}
