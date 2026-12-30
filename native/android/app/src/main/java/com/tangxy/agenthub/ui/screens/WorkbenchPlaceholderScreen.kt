package com.tangxy.agenthub.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import com.tangxy.agenthub.ui.components.AhBadge
import com.tangxy.agenthub.ui.components.AhCard
import com.tangxy.agenthub.ui.components.AhScreenTopBar
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType

/** Placeholder second-level pages for the four workbench entries (M3). */
@Composable
fun WorkbenchPlaceholderScreen(
    entryKey: String,
    title: String,
    onBack: () -> Unit,
) {
    val c = AhTheme.colors
    val detail = when (entryKey) {
        "cron" -> "定时任务的列表、运行记录与触发将在后续里程碑接入。定时任务按电脑时区运行。"
        "files" -> "电脑文件的浏览与预览将在后续里程碑接入。M3 只提供入口占位。"
        "git" -> "Git 改动列表与 diff 核对将在后续里程碑接入。M3 只提供入口占位。"
        "skills" -> "技能库的说明查看、启停与编辑将在后续里程碑接入。M3 只提供入口占位。"
        else -> "该功能将在后续里程碑接入。"
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding(),
    ) {
        AhScreenTopBar(title = title, onBack = onBack)
        Box(
            modifier = Modifier.fillMaxSize().padding(AhSpace.s4),
            contentAlignment = Alignment.Center,
        ) {
            AhCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(AhSpace.s6),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    AhBadge("占位", bg = c.tint, fg = c.signal)
                    Spacer(Modifier.height(AhSpace.s3))
                    Text(title, style = AhType.page, color = c.ink)
                    Spacer(Modifier.height(AhSpace.s2))
                    Text(
                        text = detail,
                        style = AhType.caption,
                        color = c.muted,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(AhSpace.s4))
                    Text("点左上角「‹ 返回」回到工作台", style = AhType.time, color = c.muted)
                }
            }
        }
    }
}
