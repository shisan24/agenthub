package com.tangxy.agenthub.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.tangxy.agenthub.data.HubApi
import com.tangxy.agenthub.data.HubException
import com.tangxy.agenthub.ui.AppGraph
import com.tangxy.agenthub.ui.components.AhBadge
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhErrorBanner
import com.tangxy.agenthub.ui.components.AhPrimaryButton
import com.tangxy.agenthub.ui.components.AhScreenTopBar
import com.tangxy.agenthub.ui.components.ahFieldColors
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun LoginScreen(
    graph: AppGraph,
    hostId: String,
    onBack: () -> Unit,
    onLoggedIn: () -> Unit,
    startInPairMode: Boolean = false,
) {
    val c = AhTheme.colors
    val host = remember(hostId) { graph.hostRepository.load().firstOrNull { it.id == hostId } }
    if (host == null) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(c.bg)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            AhScreenTopBar(title = "登录", onBack = onBack)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("这台电脑已被删除", style = AhType.body, color = c.muted)
            }
        }
        return
    }

    var pairMode by remember(hostId) { mutableStateOf(startInPairMode) }
    var username by remember { mutableStateOf(host.username) }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var pairCode by remember { mutableStateOf("") }
    var deviceName by remember { mutableStateOf(HubApi.DEFAULT_PAIR_DEVICE_NAME) }
    var pairNotice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun submit() {
        if (busy) return
        if (username.isBlank()) {
            error = "请输入用户名"
            return
        }
        if (password.isEmpty()) {
            error = "请输入密码"
            return
        }
        busy = true
        error = null
        scope.launch {
            try {
                graph.hubApi.login(host.url, username.trim(), password)
                val updated = host.copy(username = username.trim(), lastUsed = System.currentTimeMillis())
                graph.hostRepository.addOrUpdate(updated)
                graph.hostRepository.setCurrent(host.id)
                password = ""
                pairNotice = null
                busy = false
                onLoggedIn()
            } catch (e: CancellationException) {
                busy = false
                throw e
            } catch (e: HubException) {
                busy = false
                error = e.message ?: "登录失败"
            } catch (e: Exception) {
                busy = false
                error = "登录失败，请稍后重试"
            }
        }
    }

    fun submitPair() {
        if (busy) return
        val code = HubApi.normalizePairCode(pairCode)
        if (code == null) {
            error = "请输入 6 位数字配对码"
            return
        }
        busy = true
        error = null
        pairNotice = null
        scope.launch {
            try {
                graph.hubApi.pair(host.url, code, HubApi.sanitizePairDeviceName(deviceName))
                pairCode = ""
                busy = false
                pairMode = false
                pairNotice = "设备已配对，请输入账号密码完成登录"
                // Pairing only authorizes the device. If an upstream webapp cookie is already
                // stored for this origin (a previous account login), try it before asking again.
                if (graph.cookieStore.hasUpstreamCookiesFor(host.url)) {
                    try {
                        graph.hubApi.sessions(host.url, host.profile)
                        graph.hostRepository.addOrUpdate(host.copy(lastUsed = System.currentTimeMillis()))
                        graph.hostRepository.setCurrent(host.id)
                        onLoggedIn()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        pairNotice = "设备已配对，已保存的上游会话已失效，请输入账号密码登录"
                    }
                }
            } catch (e: CancellationException) {
                busy = false
                throw e
            } catch (e: HubException) {
                busy = false
                error = e.message ?: "配对失败，请重试"
            } catch (e: Exception) {
                busy = false
                error = "配对失败，请检查网络后重试"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        AhScreenTopBar(title = if (pairMode) "配对码连接" else "登录", onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AhSpace.s4),
            verticalArrangement = Arrangement.spacedBy(AhSpace.s4),
        ) {
            AhCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(AhSpace.s4)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = host.name,
                            style = AhType.section,
                            color = c.ink,
                            modifier = Modifier.weight(1f),
                        )
                        AhBadge("当前电脑", bg = c.tint, fg = c.signal)
                    }
                    Spacer(Modifier.height(AhSpace.s2))
                    Text(host.url, style = AhType.code, color = c.ink)
                    Spacer(Modifier.height(2.dp))
                    Text("Profile · ${host.profile}", style = AhType.caption, color = c.muted)
                }
            }

            if (!pairMode && pairNotice != null) {
                AhCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(AhSpace.s3),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AhBadge("已配对", bg = c.tint, fg = c.signal)
                        Spacer(Modifier.width(AhSpace.s2))
                        Text(pairNotice!!, style = AhType.caption, color = c.ink, modifier = Modifier.weight(1f))
                    }
                }
            }

            if (pairMode) {
                OutlinedTextField(
                    value = pairCode,
                    onValueChange = { raw ->
                        pairCode = raw.filter { it in '0'..'9' }.take(6)
                        error = null
                    },
                    label = { Text("6 位配对码") },
                    placeholder = { Text("例如 418302") },
                    supportingText = { Text("配对码在电脑上运行 python -m hermes_hub pair 获取，10 分钟内有效") },
                    singleLine = true,
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                    colors = ahFieldColors(),
                    textStyle = AhType.code.copy(color = c.ink),
                )

                OutlinedTextField(
                    value = deviceName,
                    onValueChange = { deviceName = it; error = null },
                    label = { Text("设备名") },
                    supportingText = { Text("默认「安卓设备」，用于在电脑的配对设备列表里识别本机") },
                    singleLine = true,
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submitPair() }),
                    modifier = Modifier.fillMaxWidth(),
                    colors = ahFieldColors(),
                    textStyle = AhType.body.copy(color = c.ink),
                )

                if (error != null) {
                    AhErrorBanner(error!!)
                }

                AhPrimaryButton(
                    text = "用配对码连接",
                    onClick = { submitPair() },
                    enabled = !busy,
                    busy = busy,
                    modifier = Modifier.fillMaxWidth(),
                )

                Text(
                    text = "配对只完成设备授权，不替代账号密码登录；配对成功后还需输入账号密码才能使用会话。",
                    style = AhType.time,
                    color = c.muted,
                )
            } else {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it; error = null },
                    label = { Text("用户名") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ahFieldColors(),
                    textStyle = AhType.body.copy(color = c.ink),
                )

                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it; error = null },
                    label = { Text("密码") },
                    singleLine = true,
                    enabled = !busy,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    trailingIcon = {
                        TextButton(onClick = { showPassword = !showPassword }) {
                            Text(
                                text = if (showPassword) "隐藏" else "显示",
                                style = AhType.caption,
                                color = c.signal,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ahFieldColors(),
                    textStyle = AhType.body.copy(color = c.ink),
                )

                if (error != null) {
                    AhErrorBanner(error!!)
                }

                AhPrimaryButton(
                    text = "登录",
                    onClick = { submit() },
                    enabled = !busy,
                    busy = busy,
                    modifier = Modifier.fillMaxWidth(),
                )

                Text(
                    text = "登录会同时获取上游会话与设备授权；密码只用于本次请求，不会保存。",
                    style = AhType.time,
                    color = c.muted,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = {
                        pairMode = false
                        error = null
                    },
                ) {
                    Text(
                        text = "账号密码",
                        style = AhType.ui,
                        color = if (!pairMode) c.signal else c.muted,
                    )
                }
                Text("/", style = AhType.caption, color = c.muted)
                TextButton(
                    onClick = {
                        pairMode = true
                        error = null
                    },
                ) {
                    Text(
                        text = "配对码",
                        style = AhType.ui,
                        color = if (pairMode) c.signal else c.muted,
                    )
                }
            }
        }
    }
}
