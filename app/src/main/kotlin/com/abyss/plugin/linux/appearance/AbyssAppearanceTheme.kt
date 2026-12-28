package com.abyss.plugin.linux.appearance

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.abyss.plugin.linux.R

/**
 * N-APR-001 · 唯一主题入口（abyss-appearance-v1，插件侧）。
 *
 * 色板 / 字阶 / 形状全部由宿主「已生效外观快照」重建（36 角色 / 15 角色 /
 * 8 阶梯 + 切角旗）；任何失败态（无宿主 / 校验失败 / 过期 / 版本过旧）稳定
 * 落 **BASE 冻结色板**（与宿主原始主题同表 —— 契约镜像 BASE_DARK_ARGB /
 * BASE_LIGHT_ARGB），明暗取缓存快照的结论，无任何数据时深色优先（深渊
 * 原始观感）。
 *
 * 红线（门禁 appearance_follow_gate.py M3）：本文件是插件内唯一允许出现
 * darkColorScheme / lightColorScheme 构造调用的文件 —— 全仓禁止
 * isSystemInDarkTheme 与 dynamic*ColorScheme 裸调（零第二事实源，宿主快照
 * 是唯一外观事实源）。
 */
@Composable
fun AbyssAppearanceTheme(
    client: AppearanceClient,
    content: @Composable () -> Unit,
) {
    val snapshot = (client.state as? AppearanceUiState.Data)?.snapshot
    val scheme = if (snapshot != null) colorSchemeOf(snapshot) else baseFallbackScheme(
        dark = client.cachedDarkTheme ?: true,
    )
    val typography = if (snapshot != null) typographyOf(snapshot) else Typography()
    val shapes = if (snapshot != null) shapesOf(snapshot) else Shapes()
    MaterialTheme(
        colorScheme = scheme,
        typography = typography,
        shapes = shapes,
        content = content,
    )
}

// ── 快照 → Material3 三件套（逐角色重建，零猜测）─────────────────────

internal fun colorSchemeOf(snapshot: AppearanceSnapshot): ColorScheme {
    fun c(role: String): Color = Color(snapshot.colors.getValue(role).toLong(16).toInt())
    val base = if (snapshot.darkTheme) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = c("primary"),
        onPrimary = c("onPrimary"),
        primaryContainer = c("primaryContainer"),
        onPrimaryContainer = c("onPrimaryContainer"),
        inversePrimary = c("inversePrimary"),
        secondary = c("secondary"),
        onSecondary = c("onSecondary"),
        secondaryContainer = c("secondaryContainer"),
        onSecondaryContainer = c("onSecondaryContainer"),
        tertiary = c("tertiary"),
        onTertiary = c("onTertiary"),
        tertiaryContainer = c("tertiaryContainer"),
        onTertiaryContainer = c("onTertiaryContainer"),
        background = c("background"),
        onBackground = c("onBackground"),
        surface = c("surface"),
        onSurface = c("onSurface"),
        surfaceVariant = c("surfaceVariant"),
        onSurfaceVariant = c("onSurfaceVariant"),
        surfaceTint = c("surfaceTint"),
        inverseSurface = c("inverseSurface"),
        inverseOnSurface = c("inverseOnSurface"),
        error = c("error"),
        onError = c("onError"),
        errorContainer = c("errorContainer"),
        onErrorContainer = c("onErrorContainer"),
        outline = c("outline"),
        outlineVariant = c("outlineVariant"),
        scrim = c("scrim"),
        surfaceDim = c("surfaceDim"),
        surfaceBright = c("surfaceBright"),
        surfaceContainerLowest = c("surfaceContainerLowest"),
        surfaceContainerLow = c("surfaceContainerLow"),
        surfaceContainer = c("surfaceContainer"),
        surfaceContainerHigh = c("surfaceContainerHigh"),
        surfaceContainerHighest = c("surfaceContainerHighest"),
    )
}

internal fun baseFallbackScheme(dark: Boolean): ColorScheme {
    // BASE 冻结表与宿主 Theme.kt 同源构造（32/29 显式角色，其余走基线缺省 ——
    // 与宿主 BASE 档逐值一致，FR-004 原始主题回归）。
    val table = if (dark) AppearanceContract.BASE_DARK_ARGB else AppearanceContract.BASE_LIGHT_ARGB
    fun c(role: String): Color = Color(table.getValue(role).toInt())
    return if (dark) {
        darkColorScheme(
            primary = c("primary"), onPrimary = c("onPrimary"),
            primaryContainer = c("primaryContainer"), onPrimaryContainer = c("onPrimaryContainer"),
            secondary = c("secondary"), onSecondary = c("onSecondary"),
            secondaryContainer = c("secondaryContainer"), onSecondaryContainer = c("onSecondaryContainer"),
            tertiary = c("tertiary"), onTertiary = c("onTertiary"),
            tertiaryContainer = c("tertiaryContainer"), onTertiaryContainer = c("onTertiaryContainer"),
            error = c("error"), onError = c("onError"),
            errorContainer = c("errorContainer"), onErrorContainer = c("onErrorContainer"),
            background = c("background"), onBackground = c("onBackground"),
            surface = c("surface"), onSurface = c("onSurface"),
            surfaceContainerLowest = c("surfaceContainerLowest"), surfaceContainerLow = c("surfaceContainerLow"),
            surfaceContainer = c("surfaceContainer"), surfaceContainerHigh = c("surfaceContainerHigh"),
            surfaceContainerHighest = c("surfaceContainerHighest"),
            surfaceVariant = c("surfaceVariant"), onSurfaceVariant = c("onSurfaceVariant"),
            outline = c("outline"), outlineVariant = c("outlineVariant"),
            inverseSurface = c("inverseSurface"), inverseOnSurface = c("inverseOnSurface"),
            inversePrimary = c("inversePrimary"),
        )
    } else {
        lightColorScheme(
            primary = c("primary"), onPrimary = c("onPrimary"),
            primaryContainer = c("primaryContainer"), onPrimaryContainer = c("onPrimaryContainer"),
            secondary = c("secondary"), onSecondary = c("onSecondary"),
            secondaryContainer = c("secondaryContainer"), onSecondaryContainer = c("onSecondaryContainer"),
            tertiary = c("tertiary"), onTertiary = c("onTertiary"),
            tertiaryContainer = c("tertiaryContainer"), onTertiaryContainer = c("onTertiaryContainer"),
            error = c("error"), onError = c("onError"),
            errorContainer = c("errorContainer"), onErrorContainer = c("onErrorContainer"),
            background = c("background"), onBackground = c("onBackground"),
            surface = c("surface"), onSurface = c("onSurface"),
            surfaceContainerLowest = c("surfaceContainerLowest"), surfaceContainerLow = c("surfaceContainerLow"),
            surfaceContainer = c("surfaceContainer"), surfaceContainerHigh = c("surfaceContainerHigh"),
            surfaceContainerHighest = c("surfaceContainerHighest"),
            surfaceVariant = c("surfaceVariant"), onSurfaceVariant = c("onSurfaceVariant"),
            outline = c("outline"), outlineVariant = c("outlineVariant"),
        )
    }
}

internal fun typographyOf(snapshot: AppearanceSnapshot): Typography {
    fun style(role: String): TextStyle {
        val spec = snapshot.typography.getValue(role)
        return TextStyle(
            fontSize = spec.fontSizeSp.sp,
            lineHeight = spec.lineHeightSp?.sp ?: TextUnit.Unspecified,
            fontWeight = spec.fontWeight?.let { FontWeight(it) },
            letterSpacing = spec.letterSpacingSp?.sp ?: TextUnit.Unspecified,
            fontFamily = familyOf(spec.fontFamilyId),
        )
    }
    return Typography(
        displayLarge = style("displayLarge"),
        displayMedium = style("displayMedium"),
        displaySmall = style("displaySmall"),
        headlineLarge = style("headlineLarge"),
        headlineMedium = style("headlineMedium"),
        headlineSmall = style("headlineSmall"),
        titleLarge = style("titleLarge"),
        titleMedium = style("titleMedium"),
        titleSmall = style("titleSmall"),
        bodyLarge = style("bodyLarge"),
        bodyMedium = style("bodyMedium"),
        bodySmall = style("bodySmall"),
        labelLarge = style("labelLarge"),
        labelMedium = style("labelMedium"),
        labelSmall = style("labelSmall"),
    )
}

/** 字族 id → 随包 11 个 OFL 子集（与宿主 core:designsystem 同资产，哈希夹具钉死）。 */
private fun familyOf(id: AppearanceFontFamilyId): FontFamily = when (id) {
    AppearanceFontFamilyId.DEFAULT -> FontFamily.Default
    AppearanceFontFamilyId.SANS_SERIF -> FontFamily.SansSerif
    AppearanceFontFamilyId.SERIF -> FontFamily.Serif
    AppearanceFontFamilyId.MONOSPACE -> FontFamily.Monospace
    AppearanceFontFamilyId.RAJDHANI -> FontFamily(
        Font(R.font.rajdhani_regular, weight = FontWeight.Normal),
        Font(R.font.rajdhani_semibold, weight = FontWeight.SemiBold),
        Font(R.font.rajdhani_bold, weight = FontWeight.Bold),
    )
    AppearanceFontFamilyId.BALOO2 -> FontFamily(
        Font(R.font.baloo2_semibold, weight = FontWeight.SemiBold),
        Font(R.font.baloo2_bold, weight = FontWeight.Bold),
        Font(R.font.baloo2_extrabold, weight = FontWeight.ExtraBold),
    )
    AppearanceFontFamilyId.ARCHIVO_BLACK -> FontFamily(
        Font(R.font.archivo_black, weight = FontWeight.Black),
    )
    AppearanceFontFamilyId.JETBRAINS_MONO -> FontFamily(
        Font(R.font.jetbrainsmono_regular, weight = FontWeight.Normal),
        Font(R.font.jetbrainsmono_medium, weight = FontWeight.Medium),
        Font(R.font.jetbrainsmono_semibold, weight = FontWeight.SemiBold),
        Font(R.font.jetbrainsmono_bold, weight = FontWeight.Bold),
    )
}

internal fun shapesOf(snapshot: AppearanceSnapshot): Shapes {
    fun shape(role: String): CornerBasedShape {
        val radius = snapshot.shapes.getValue(role).dp
        // shapeCut = true → HUD 赛博档切角阶梯（与宿主 HudNoRoundShapes 同语义）。
        // 返回类型钉 CornerBasedShape：Shapes 构造参数即该类型。
        return if (snapshot.shapeCut) CutCornerShape(radius) else RoundedCornerShape(radius)
    }
    // material3 1.4 的 8 参构造与 Expressive 槽位（largeIncreased 等）均为
    // internal：五个基础槽位逐角色重建（经典 M3 组件的全部消费面），三个
    // Expressive 槽位沿用库缺省 —— 契约仍携带全 8 槽位（快照前向兼容），
    // 插件升级 material3 1.5 后可切换到全量重建。
    return Shapes(
        extraSmall = shape("extraSmall"),
        small = shape("small"),
        medium = shape("medium"),
        large = shape("large"),
        extraLarge = shape("extraLarge"),
    )
}
