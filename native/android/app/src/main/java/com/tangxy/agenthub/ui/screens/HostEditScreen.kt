package com.tangxy.agenthub.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.tangxy.agenthub.data.HostEntry
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.net.ScanCandidate
import com.tangxy.agenthub.net.ScanResult
import com.tangxy.agenthub.ui.AppGraph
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private sealed interface ScanUi {
    data object Scanning : ScanUi
    data class Results(val items: List<ScanCandidate>, val hint: String?) : ScanUi
    data class Empty(val hint: String?) : ScanUi
    data class NoNetwork(val message: String) : ScanUi
    data object Cancelled : ScanUi
    data class Error(val message: String) : ScanUi
}

@Composable
fun HostEditScreen(
    graph: AppGraph,
    hostId: String?,
    onBack: () -> Unit,
    onSaved: () -> Unit,
    onPair: (String) -> Unit = {},
) {
    val c = AhTheme.colors
    val context = LocalContext.current
    val existing = remember(hostId) {
        hostId?.let { id -> graph.hostRepository.load().firstOrNull { it.id == id } }
    }
    var url by remember { mutableStateOf(existing?.url ?: "") }
    var name by remember { mutableStateOf(existing?.name ?: "") }
    var profile by remember { mutableStateOf(existing?.profile ?: "default") }
    var username by remember { mutableStateOf(existing?.username ?: "") }
    var error by remember { mutableStateOf<String?>(null) }
    var scanState by remember { mutableStateOf<ScanUi>(ScanUi.Scanning) }
    val scope = rememberCoroutineScope()
    var scanJob by remember { mutableStateOf<Job?>(null) }

    fun startScan() {
        scanJob?.cancel()
        scanState = ScanUi.Scanning
        scanJob = scope.launch {
            try {
                val result = graph.lanScanner.scan()
                scanState = when (result) {
                    is ScanResult.Candidates -> ScanUi.Results(result.items, result.hint)
                    is ScanResult.Empty -> ScanUi.Empty(result.hint)
                    is ScanResult.NoNetwork -> ScanUi.NoNetwork(result.message)
                }
            } catch (e: CancellationException) {
                scanState = ScanUi.Cancelled
                throw e
            } catch (e: Exception) {
                scanState = ScanUi.Error("扫描失败，请检查网络后重试")
            }
        }
    }

    fun cancelScan() {
        scanJob?.cancel()
        scanJob = null
        scanState = ScanUi.Cancelled
    }

    /** Validates and saves the current form; returns the saved entry (or null with [error] set). */
    fun persistHost(): HostEntry? {
        val normalized = HubApi.normalizeBase(url)
        if (normalized == null) {
            error = "地址格式不正确，请填写如 192.168.1.10:9119"
            return null
        }
        val duplicate = graph.hostRepository.load().any { it.url == normalized && it.id != hostId }
        if (duplicate) {
            error = "这台电脑已在列表中，请返回列表编辑"
            return null
        }
        val saved = graph.hostRepository.addOrUpdate(
            HostEntry(
                id = hostId ?: "",
                name = name,
                url = normalized,
                username = username,
                profile = profile,
                lastUsed = existing?.lastUsed ?: 0L,
            )
        )
        if (saved == null) {
            error = "保存失败，请检查地址"
            return null
        }
        // URL/profile edits of the current host must rebuild the global WS.
        graph.syncGatewayService(context)
        return saved
    }

    fun save() {
        if (persistHost() != null) onSaved()
    }

    fun saveAndPair() {
        val saved = persistHost() ?: return
        onPair(saved.id)
    }

    LaunchedEffect(Unit) { startScan() }
    DisposableEffect(Unit) {
        onDispose { scanJob?.cancel() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        AhScreenTopBar(
            title = if (hostId == null) "添加电脑" else "编辑电脑",
            onBack = onBack,
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AhSpace.s4, vertical = AhSpace.s2),
            verticalArrangement = Arrangement.spacedBy(AhSpace.s4),
        ) {
            AhCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(AhSpace.s4)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "局域网扫描",
                            style = AhType.section,
                            color = c.ink,
                            modifier = Modifier.weight(1f),
                        )
                        when (scanState) {
                            ScanUi.Scanning -> TextButton(onClick = { cancelScan() }) {
                                Text("取消", style = AhType.ui, color = c.signal)
                            }
                            else -> TextButton(onClick = { startScan() }) {
                                Text("重新扫描", style = AhType.ui, color = c.signal)
                            }
                        }
                    }
                    Spacer(Modifier.height(AhSpace.s1))
                    when (val s = scanState) {
                        ScanUi.Scanning -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    color = c.signal,
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(AhSpace.s2))
                                Text("正在扫描局域网中的 AgentHub Hub…", style = AhType.caption, color = c.muted)
                            }
                            Spacer(Modifier.height(AhSpace.s2))
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth(),
                                color = c.signal,
                                trackColor = c.soft,
                            )
                            Spacer(Modifier.height(AhSpace.s1))
                            Text(
                                "并发探测 /hub/health，约 6 秒内完成；不会向未确认地址发送业务请求。",
                                style = AhType.time,
                                color = c.muted,
                            )
                        }
                        is ScanUi.Results -> {
                            if (s.hint != null) {
                                Text(s.hint, style = AhType.caption, color = c.warn)
                                Spacer(Modifier.height(AhSpace.s1))
                            }
                            Text(
                                "发现 ${s.items.size} 台电脑，点击填入地址与名称",
                                style = AhType.caption,
                                color = c.muted,
                            )
                            Spacer(Modifier.height(AhSpace.s2))
                            s.items.forEach { item ->
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = AhSpace.s1)
                                        .clickable {
                                            url = item.url
                                            name = item.name
                                            error = null
                                        },
                                    shape = RoundedCornerShape(AhRadius.control),
                                    color = c.soft,
                                    contentColor = c.ink,
                                ) {
                                    Column(modifier = Modifier.padding(AhSpace.s3)) {
                                        Text(item.name, style = AhType.row, color = c.ink)
                                        Spacer(Modifier.height(2.dp))
                                        Text(item.url, style = AhType.code, color = c.signal)
                                    }
                                }
                            }
                        }
                        is ScanUi.Empty -> {
                            Text("未发现局域网内的电脑", style = AhType.row, color = c.ink)
                            if (s.hint != null) {
                                Spacer(Modifier.height(AhSpace.s1))
                                Text(s.hint, style = AhType.caption, color = c.warn)
                            }
                            Spacer(Modifier.height(AhSpace.s1))
                            Text(
                                "请确认电脑和手机在同一 WiFi 且 Hub 正在运行；也可以在下方手动填写地址。",
                                style = AhType.caption,
                                color = c.muted,
                            )
                        }
                        is ScanUi.NoNetwork -> {
                            Text(s.message, style = AhType.caption, color = c.danger)
                            Spacer(Modifier.height(AhSpace.s1))
                            Text(
                                "可以在下方手动输入电脑地址继续。",
                                style = AhType.caption,
                                color = c.muted,
                            )
                        }
                        ScanUi.Cancelled -> {
                            Text(
                                "已取消扫描，可点「重新扫描」或手动填写地址。",
                                style = AhType.caption,
                                color = c.muted,
                            )
                        }
                        is ScanUi.Error -> {
                            Text(s.message, style = AhType.caption, color = c.danger)
                        }
                    }
                }
            }

            AhCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(AhSpace.s4),
                    verticalArrangement = Arrangement.spacedBy(AhSpace.s3),
                ) {
                    Text("电脑信息", style = AhType.section, color = c.ink)
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it; error = null },
                        label = { Text("地址 *") },
                        placeholder = { Text("192.168.1.10:9119") },
                        supportingText = { Text("可填 IP:端口 或完整 origin，自动补 http://") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ahFieldColors(),
                        textStyle = AhType.body.copy(color = c.ink),
                    )
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it; error = null },
                        label = { Text("名称（可选）") },
                        placeholder = { Text("例如 办公室电脑，留空则使用主机名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ahFieldColors(),
                        textStyle = AhType.body.copy(color = c.ink),
                    )
                    OutlinedTextField(
                        value = profile,
                        onValueChange = { profile = it; error = null },
                        label = { Text("Profile") },
                        placeholder = { Text("default") },
                        supportingText = { Text("默认 default；多 profile 机器按此 profile 拉取会话") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ahFieldColors(),
                        textStyle = AhType.body.copy(color = c.ink),
                    )
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it; error = null },
                        label = { Text("用户名（可选）") },
                        placeholder = { Text("登录时使用，可稍后填写") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ahFieldColors(),
                        textStyle = AhType.body.copy(color = c.ink),
                    )
                    if (error != null) {
                        AhErrorBanner(error!!)
                    }
                    Spacer(Modifier.height(AhSpace.s1))
                    AhPrimaryButton(
                        text = if (hostId == null) "保存电脑" else "保存修改",
                        onClick = { save() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AhSecondaryButton(
                        text = "用配对码连接",
                        onClick = { saveAndPair() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "保存地址后输入 6 位配对码（电脑上运行 python -m hermes_hub pair 获取），配对完成后再用账号密码登录。",
                        style = AhType.time,
                        color = c.muted,
                    )
                    AhSecondaryButton(
                        text = "取消",
                        onClick = onBack,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Spacer(Modifier.height(AhSpace.s4))
        }
    }
}
