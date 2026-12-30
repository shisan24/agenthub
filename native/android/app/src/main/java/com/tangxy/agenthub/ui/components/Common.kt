package com.tangxy.agenthub.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tangxy.agenthub.ui.theme.AhRadius
import com.tangxy.agenthub.ui.theme.AhSize
import com.tangxy.agenthub.ui.theme.AhSpace
import com.tangxy.agenthub.ui.theme.AhTheme
import com.tangxy.agenthub.ui.theme.AhType

@Composable
fun AhScreenTopBar(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val c = AhTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = AhSize.topbar)
            .padding(horizontal = AhSpace.s4, vertical = AhSpace.s1),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            Text(
                text = "‹ 返回",
                style = AhType.ui,
                color = c.signal,
                modifier = Modifier
                    .heightIn(min = AhSize.touch)
                    .wrapContentHeight(Alignment.CenterVertically)
                    .clickable(onClick = onBack)
                    .padding(end = AhSpace.s3),
            )
        }
        Text(
            text = title,
            style = AhType.section,
            color = c.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        actions()
    }
}

@Composable
fun AhCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = AhTheme.colors
    Surface(
        modifier = if (onClick != null) modifier.clickable(onClick = onClick) else modifier,
        shape = RoundedCornerShape(AhRadius.card),
        color = c.paper,
        contentColor = c.ink,
        border = BorderStroke(AhSize.border, c.line),
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
fun AhBadge(text: String, bg: Color, fg: Color) {
    Box(
        modifier = Modifier
            .background(bg, RoundedCornerShape(AhRadius.pill))
            .padding(horizontal = AhSpace.s2, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, style = AhType.time, color = fg, maxLines = 1)
    }
}

@Composable
fun AhPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false,
) {
    val c = AhTheme.colors
    Button(
        onClick = onClick,
        enabled = enabled && !busy,
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(AhRadius.control),
        colors = ButtonDefaults.buttonColors(
            containerColor = c.ink,
            contentColor = c.onPrimary,
            disabledContainerColor = c.control.copy(alpha = 0.35f),
            disabledContentColor = c.ink.copy(alpha = 0.55f),
        ),
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                color = c.onPrimary,
                strokeWidth = 2.dp,
            )
            Spacer(Modifier.width(AhSpace.s2))
        }
        Text(text = text, style = AhType.ui)
    }
}

@Composable
fun AhSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val c = AhTheme.colors
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(AhRadius.control),
        border = BorderStroke(AhSize.border, c.line),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = c.paper,
            contentColor = c.ink,
            disabledContentColor = c.muted,
        ),
    ) {
        Text(text = text, style = AhType.ui)
    }
}

@Composable
fun AhErrorBanner(message: String, modifier: Modifier = Modifier) {
    val c = AhTheme.colors
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AhRadius.control),
        color = c.cut,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = AhSpace.s3, vertical = AhSpace.s2),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Start,
        ) {
            Text(text = "!", style = AhType.ui, color = c.danger)
            Spacer(Modifier.width(AhSpace.s2))
            Text(text = message, style = AhType.caption, color = c.danger)
        }
    }
}

@Composable
fun ahFieldColors(): TextFieldColors {
    val c = AhTheme.colors
    return OutlinedTextFieldDefaults.colors(
        focusedTextColor = c.ink,
        unfocusedTextColor = c.ink,
        disabledTextColor = c.muted,
        errorTextColor = c.ink,
        focusedContainerColor = c.paper,
        unfocusedContainerColor = c.paper,
        disabledContainerColor = c.soft,
        errorContainerColor = c.paper,
        cursorColor = c.signal,
        focusedBorderColor = c.signal,
        unfocusedBorderColor = c.line,
        disabledBorderColor = c.line,
        errorBorderColor = c.danger,
        focusedLabelColor = c.signal,
        unfocusedLabelColor = c.muted,
        disabledLabelColor = c.muted,
        errorLabelColor = c.danger,
        focusedPlaceholderColor = c.muted.copy(alpha = 0.7f),
        unfocusedPlaceholderColor = c.muted.copy(alpha = 0.7f),
        focusedSupportingTextColor = c.muted,
        unfocusedSupportingTextColor = c.muted,
        errorSupportingTextColor = c.danger,
    )
}
