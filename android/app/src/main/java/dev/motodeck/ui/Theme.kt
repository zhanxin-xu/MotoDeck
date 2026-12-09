// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** 交互设计第 10 节的配色：中性深色底，唯一强调色摩托橙，状态色只表达状态。 */
object Moto {
    val Bg = Color(0xFF0E1013)
    val Card = Color(0xFF171A1F)
    val CardHigh = Color(0xFF20242B)
    val Text = Color(0xFFECEEF1)
    val TextDim = Color(0xFF9AA3AE)
    val Accent = Color(0xFFFF7A1A)
    val Green = Color(0xFF3DD68C)
    val Yellow = Color(0xFFF5B83D)
    val Red = Color(0xFFFF6B5E)
    val Gray = Color(0xFF8A929D)
}

@Composable
fun MotoTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Moto.Accent, onPrimary = Color.Black,
            secondary = Moto.Accent, onSecondary = Color.Black,
            background = Moto.Bg, onBackground = Moto.Text,
            surface = Moto.Bg, onSurface = Moto.Text,
            surfaceVariant = Moto.Card, onSurfaceVariant = Moto.TextDim,
            surfaceContainer = Moto.Card, surfaceContainerHigh = Moto.CardHigh, surfaceContainerLow = Moto.Card,
            outline = Color(0xFF2C3139),
            error = Moto.Red,
        ),
        content = content,
    )
}
