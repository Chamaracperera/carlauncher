package com.example.carlauncher.ui.components

import com.example.carlauncher.ui.theme.CarTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun Glass(
    theme: CarTheme,
    modifier: Modifier,
    radius: Dp = 20.dp,
    pad: Dp = 14.dp,
    content: @Composable BoxScope.() -> Unit
) {
    val tint = if (theme.name == "NIGHT") Color.White else Color.Black
    val shape = RoundedCornerShape(radius)
    Box(
        modifier
            .clip(shape)
            .background(Brush.verticalGradient(listOf(tint.copy(alpha = 0.13f), tint.copy(alpha = 0.04f))))
            .background(Brush.horizontalGradient(listOf(theme.accent.copy(alpha = 0.10f), Color.Transparent)))
            .border(
                1.dp,
                Brush.linearGradient(listOf(tint.copy(alpha = 0.32f), tint.copy(alpha = 0.05f), theme.accent.copy(alpha = 0.30f))),
                shape
            )
            .padding(pad),
        content = content
    )
}
