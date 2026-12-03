package com.example.batteryprobe.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * 取色板：深空底 + 蓝紫霓虹，全部按渲染图取。
 * UI 固定深色，不跟随系统主题（渲染图只有深色一套）。
 */
object AppColor {
    /** 底色（最暗） */
    val BgDeep = Color(0xFF07090F)
    /** 顶部天光渐变的亮端 */
    val BgTop = Color(0xFF0C1226)
    /** 背景光晕 */
    val GlowBlue = Color(0xFF2A4BC0)
    val GlowViolet = Color(0xFF7C3AED)

    /** 卡片底 */
    val Card = Color(0xFF141926)
    val CardBorder = Color(0x12FFFFFF)
    /** 卡片内的凹槽（日志框） */
    val CardInner = Color(0xFF0C111C)

    val TextPrimary = Color(0xFFF3F6FB)
    val TextSecondary = Color(0xFF7F8AA0)
    val TextTertiary = Color(0xFF5A6376)
    val TextBody = Color(0xFFC3CCDC)

    val Cyan = Color(0xFF35D3F2)
    val Blue = Color(0xFF3B82F6)
    val Violet = Color(0xFF8B5CF6)
    val VioletSoft = Color(0xFFA78BFA)
    val Magenta = Color(0xFFB15CF0)

    val Green = Color(0xFF4ADE80)
    val GreenDim = Color(0xFF7A9E8C)
    val GreenCard = Color(0xFF0F241B)

    val Amber = Color(0xFFF5A34A)
    val AmberCard = Color(0xFF261A0E)
    val Red = Color(0xFFFF7A7A)

    val PillBg = Color(0x14FFFFFF)
    val PillBorder = Color(0x1AFFFFFF)
}

private val DarkScheme = darkColorScheme(
    primary = AppColor.Violet,
    onPrimary = Color.White,
    primaryContainer = AppColor.Violet,
    onPrimaryContainer = Color.White,
    secondary = AppColor.Cyan,
    onSecondary = Color(0xFF04121A),
    background = AppColor.BgDeep,
    onBackground = AppColor.TextPrimary,
    surface = AppColor.Card,
    onSurface = AppColor.TextPrimary,
    surfaceVariant = AppColor.CardInner,
    onSurfaceVariant = AppColor.TextSecondary,
    outline = Color(0xFF2A3244),
    error = AppColor.Red,
    onError = Color(0xFF1A0808),
)

@Composable
fun BatteryProbeTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = DarkScheme, content = content)
}
