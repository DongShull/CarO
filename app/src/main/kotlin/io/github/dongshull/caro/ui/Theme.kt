package io.github.dongshull.caro.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.view.Window
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.WindowCompat

/** 车机系统当前是否处于黑夜模式（Configuration.uiMode，大灯/隧道切换时触发配置变更）。 */
internal fun isSystemNight(uiMode: Int): Boolean =
    uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

/** 套用深浅色：同步更新 Palette、窗口底色与状态栏/导航栏图标深浅。 */
internal fun applyDark(dark: Boolean, window: Window?) {
    Palette.dark = dark
    if (window == null) return
    window.setBackgroundDrawable(Palette.Background.toArgb().toDrawable())
    val controller = WindowCompat.getInsetsController(window, window.decorView)
    controller.isAppearanceLightStatusBars = !dark
    controller.isAppearanceLightNavigationBars = !dark
}

/** 顺着 Context 包装找到 Activity 的窗口；不在 Activity 里返回 null。 */
internal fun Context.findWindow(): Window? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current.window
        current = current.baseContext
    }
    return null
}

// ------------------------------------------------------------------ 基础色板原子（单一来源，消除重复硬编码）

private object ThemeTokens {
    // 品牌蓝（与无背景 Logo ic_launcher_symbol.xml 严格一致：渐变 #60A5FA → #4D6BFE，内弧 #2E54D4）
    val BrandBlueStart = Color(0xFF60A5FA)
    val BrandBlue = Color(0xFF4D6BFE)
    val BrandBlueInner = Color(0xFF2E54D4)

    // 纯色/中性原子
    val PureWhite = Color(0xFFFFFFFF)
    val PureBlack = Color(0xFF000000)
    val QrInk = Color(0xFF111111)

    // 深色石墨阶梯
    val DarkBg = Color(0xFF0E1219)
    val DarkLowest = Color(0xFF0B0D11)
    val DarkRail = Color(0xFF101319)
    val DarkSegmentBg = Color(0xFF101218)
    val DarkContainer = Color(0xFF161922)
    val DarkCard = Color(0xFF1A222E)
    val DarkRaised = Color(0xFF1B1E26)
    val DarkCardElevated = Color(0xFF1E222D)
    val DarkPinBox = Color(0xFF20242D)
    val DarkNavSelected = Color(0xFF222631)
    val DarkButton = Color(0xFF232732)
    val DarkSegmentSelected = Color(0xFF2B303C)
    val DarkSwitchOff = Color(0xFF343844)
    val DarkOutline = Color(0xFF6F7685)
    val DarkFaint = Color(0xFF8A97AD)
    val DarkMuted = Color(0xFFAEB8CA)
    val DarkText2 = Color(0xFFB1BACB)
    val DarkText = Color(0xFFF3F4F6)
    val DarkHighlightText = Color(0xFFF8FAFC)
    val DarkPrimaryContainer = Color(0xFF1C2747)
    val DarkTileActive = Color(0xFF172038)
    val DarkTilePositive = Color(0xFF12241C)

    // 浅色陶瓷阶梯
    val LightBg = Color(0xFFEAF0F5)
    val LightRail = Color(0xFFF8F9FC)
    val LightCardElevated = Color(0xFFF4F6FA)
    val LightPinBox = Color(0xFFF3F5F8)
    val LightNavSelected = Color(0xFFEDF0F5)
    val LightButton = Color(0xFFE9ECF2)
    val LightSegmentBg = Color(0xFFE8EBF1)
    val LightSwitchOff = Color(0xFFD4D8E0)
    val LightFaint = Color(0xFF626C7D)
    val LightOutline = Color(0xFF838A98)
    val LightMuted = Color(0xFF5C6473)
    val LightText2 = Color(0xFF4F5665)
    val LightText = Color(0xFF111318)
    val LightPrimaryContainer = Color(0xFFE8EDFF)
    val LightTileActive = Color(0xFFEEF2FF)
    val LightTilePositive = Color(0xFFF0FAF4)

    // 语义状态色
    val DarkPositive = Color(0xFF3DDC84)
    val LightPositive = Color(0xFF0C6C35)
    val LightLanePositive = Color(0xFF0E9F5A)
    val DarkWarn = Color(0xFFFFC879)
    val DarkWarnAccent = Color(0xFFFFB340)
    val LightWarn = Color(0xFF804500)
    val LightWarnAccent = Color(0xFFB86B00)
    val DarkDanger = Color(0xFFC53133)
    val LightDanger = Color(0xFFBB2920)
    val UpdateRed = Color(0xFFFF3B30)
    val DarkSun = Color(0xFFF59E0B)
    val DarkMoon = Color(0xFFFBBF24)
    val LightCelestial = Color(0xFFB45309)

    // 桥梁与设备轮廓色（对照原型 v15 深浅双套）
    val DarkBridgeDeck = Color(0xFF8FB8E8)
    val LightBridgeDeck = Color(0xFF5B84B8)
    val DarkBridgeTower = Color(0xFFC7DCF5)
    val LightBridgeTower = Color(0xFF33506E)
    val DarkBridgeStroke = Color(0xFFA7B2C4)
    val LightBridgeStroke = Color(0xFF55637A)
    val DarkBridgeNodeIdle = Color(0xFF232B3C)
    val LightBridgeNodeIdle = Color(0xFFE2E8F0)
    val DarkBridgeScrim = Color(0xEB0E1422)
    val LightBridgeScrim = Color(0xF7FFFFFF)

    // 磁贴与设置行彩色渐变图标方块（对照原型 v15 彩色渐变方块，单一收口零业务硬编码）
    val TileBlueStart = Color(0xFF4FC3FF)
    val TileBlueEnd = Color(0xFF2E7CF6)
    val TilePurpleStart = Color(0xFFB18CFF)
    val TilePurpleEnd = Color(0xFF7C5CF6)
    val TileGreenStart = Color(0xFF3DDC97)
    val TileGreenEnd = Color(0xFF0E9F5A)
    val TileAmberStart = Color(0xFFFFC65C)
    val TileAmberEnd = Color(0xFFF08A1D)
    val TilePinkStart = Color(0xFFFF9A8B)
    val TilePinkEnd = Color(0xFFFF6A88)
    val TileTealStart = Color(0xFF7FE0C3)
    val TileTealEnd = Color(0xFF12A594)

    // 设置页深色终端日志卡专用阶梯（对照原型 v15 .log-card，深浅双套保持高对比终端质感）
    val DarkTerminalBg = Color(0xC805080D)
    val LightTerminalBg = Color(0xFF10151F)
    val DarkTerminalHeader = Color(0xFF0B1019)
    val LightTerminalHeader = Color(0xFF161E2D)
    val TerminalTitle = Color(0xFFE8EEF7)
    val TerminalText = Color(0xFFD7E3F4)
    val TerminalBody = Color(0xFFB9C9DE)
    val TerminalMuted = Color(0xFF8FA3BC)

    // 边框与半透明发丝基色
    val DarkHairline = PureWhite
    val LightHairline = Color(0xFF0F172A)
    val LightWarnBg = Color(0xFFFFF7E6)
    val LightWarnBorderBase = Color(0xFFD9820B)
    val LightPositiveBgBase = Color(0xFF0F7D3E)
    val LightTilePositiveBorderBase = Color(0xFF18A957)
    val DarkErrorOn = Color(0xFF0C0D10)
}

// CarO 座舱配色：日间浅陶瓷与夜间深石墨，统一品牌强调色到 Logo 蓝 #4D6BFE。

/**
 * 配色。各颜色按 [dark] 取深色或浅色那一套；[dark] 是快照状态，切换后读过它的界面都会重画，
 * 所以只能在组合、布局、绘制时读，不要存进 remember 或顶层常量。
 */
internal object Palette {
    /** 当前是不是深色。由 [MainActivity][io.github.dongshull.caro.MainActivity] 按设置与太阳起落状态写入，[ThemeToggle] 切换。 */
    var dark by mutableStateOf(true)

    /** 当前选中的主题档位（0 自动按太阳起落、1 浅色、2 深色）。 */
    var themeMode by mutableIntStateOf(0)

    private fun pick(dark: Color, light: Color): Color = if (this.dark) dark else light

    /** 品牌 Logo 蓝渐变起止与内弧色（#60A5FA → #4D6BFE，内弧 #2E54D4）。 */
    val BrandStart: Color get() = ThemeTokens.BrandBlueStart
    val BrandPrimary: Color get() = ThemeTokens.BrandBlue
    val BrandInner: Color get() = ThemeTokens.BrandBlueInner
    val VectorInk: Color get() = ThemeTokens.PureBlack

    /** 页面底色：深邃碳黑石墨 / 柔和陶瓷浅灰。 */
    val Background get() = pick(ThemeTokens.DarkBg, ThemeTokens.LightBg)

    val Glass get() = if (dark) DarkGlass else LightGlass

    /** 设置页全高左侧导航栏底色。 */
    val RailBackground get() = pick(ThemeTokens.DarkRail, ThemeTokens.LightRail)

    /** 主卡片、分组框。 */
    val Card get() = pick(ThemeTokens.DarkCard, ThemeTokens.PureWhite)

    /** 卡片内次级面板（子信息块、未选中选项卡）。 */
    val CardElevated get() = pick(ThemeTokens.DarkCardElevated, ThemeTokens.LightCardElevated)

    /** 极轻弱的发丝分隔描边，不抢视觉。 */
    val CardBorder get() = pick(ThemeTokens.DarkHairline.copy(alpha = 0.08f), ThemeTokens.LightHairline.copy(alpha = 0.08f))

    /** 卡片顶部 0.5dp 极细微光高光边，提升层次质感而不花哨。 */
    val CardSheen get() = pick(ThemeTokens.DarkHairline.copy(alpha = 0.12f), ThemeTokens.PureWhite.copy(alpha = 0.80f))

    /** 快捷控制磁贴激活底色与柔和边。 */
    val TileActive get() = pick(ThemeTokens.DarkTileActive, ThemeTokens.LightTileActive)
    val TileActiveBorder get() = pick(ThemeTokens.BrandBlue.copy(alpha = 0.28f), ThemeTokens.BrandBlue.copy(alpha = 0.18f))
    val TilePositive get() = pick(ThemeTokens.DarkTilePositive, ThemeTokens.LightTilePositive)
    val TilePositiveBorder get() = pick(ThemeTokens.DarkPositive.copy(alpha = 0.24f), ThemeTokens.LightTilePositiveBorderBase.copy(alpha = 0.16f))

    val Text get() = pick(ThemeTokens.DarkText, ThemeTokens.LightText)

    /** 比正文淡一档、仍清晰可读的说明文字。 */
    val Text2 get() = pick(ThemeTokens.DarkText2, ThemeTokens.LightText2)

    /** 次要文字：摘要、提示、页脚（满足 WCAG AA ≥4.5:1 车机日间可读对比度）。 */
    val Muted get() = pick(ThemeTokens.DarkMuted, ThemeTokens.LightMuted)

    /** 更轻一级的辅助字色（统计项标签、未亮起的桥塔与站标）。 */
    val Faint get() = pick(ThemeTokens.DarkFaint, ThemeTokens.LightFaint)

    /** 品牌强调蓝（统一到 Logo 蓝 #4D6BFE）。 */
    val Accent get() = ThemeTokens.BrandBlue

    /** 深色下偏亮的强调蓝（细线条/光流/深底小字高可读），浅色保持 #4D6BFE。 */
    val AccentBright get() = pick(ThemeTokens.BrandBlueStart, ThemeTokens.BrandBlue)

    /** 轻柔品牌蓝底。 */
    val Tint get() = pick(ThemeTokens.BrandBlue.copy(alpha = 0.18f), ThemeTokens.BrandBlue.copy(alpha = 0.10f))
    val TintBorder get() = pick(ThemeTokens.BrandBlueStart.copy(alpha = 0.42f), ThemeTokens.BrandBlue.copy(alpha = 0.24f))

    /** 要用户注意的：缺东西、出错、需要重开才生效。 */
    val Warn get() = pick(ThemeTokens.DarkWarn, ThemeTokens.LightWarn)
    val WarnBackground get() = pick(ThemeTokens.DarkWarnAccent.copy(alpha = 0.10f), ThemeTokens.LightWarnBg)
    val WarnBorder get() = pick(ThemeTokens.DarkWarnAccent.copy(alpha = 0.28f), ThemeTokens.LightWarnBorderBase.copy(alpha = 0.28f))

    /** 好的状态（开着、已连上、投屏中；浅色加深满足 WCAG AA）。 */
    val Positive get() = pick(ThemeTokens.DarkPositive, ThemeTokens.LightPositive)
    val OnPositive get() = pick(ThemeTokens.DarkLowest, ThemeTokens.PureWhite)
    val PositiveBackground get() = pick(ThemeTokens.DarkPositive.copy(alpha = 0.12f), ThemeTokens.LightPositiveBgBase.copy(alpha = 0.09f))
    val PositiveBorder get() = pick(ThemeTokens.DarkPositive.copy(alpha = 0.24f), ThemeTokens.LightPositiveBgBase.copy(alpha = 0.20f))

    /** 危险/破坏性操作专用红底白字（对比度 ≥4.5:1）。 */
    val Danger get() = pick(ThemeTokens.DarkDanger, ThemeTokens.LightDanger)
    val OnDanger get() = ThemeTokens.PureWhite

    /** 主按钮与开关开启态（统一品牌蓝 #4D6BFE + 纯白字）。 */
    val On get() = ThemeTokens.BrandBlue
    val OnAccent get() = ThemeTokens.PureWhite
    val SwitchOff get() = pick(ThemeTokens.DarkSwitchOff, ThemeTokens.LightSwitchOff)
    val SwitchKnob get() = ThemeTokens.PureWhite

    /** 次要按钮（「设置」「返回」「停止」、行内小按钮；描边对齐原型 --line）。 */
    val Button get() = pick(ThemeTokens.DarkButton, ThemeTokens.LightButton)
    val ButtonBorder get() = pick(ThemeTokens.DarkHairline.copy(alpha = 0.14f), ThemeTokens.LightHairline.copy(alpha = 0.12f))
    val ButtonText get() = pick(ThemeTokens.DarkText, ThemeTokens.LightText)

    /** 分段选择器底槽与中性高亮滑块。 */
    val SegmentBackground get() = pick(ThemeTokens.DarkSegmentBg, ThemeTokens.LightSegmentBg)
    val SegmentSelected get() = pick(ThemeTokens.DarkSegmentSelected, ThemeTokens.PureWhite)
    val SegmentSelectedBorder get() = pick(ThemeTokens.DarkHairline.copy(alpha = 0.08f), ThemeTokens.LightHairline.copy(alpha = 0.08f))

    /** 行间发丝分隔线。 */
    val Divider get() = pick(ThemeTokens.DarkHairline.copy(alpha = 0.06f), ThemeTokens.LightHairline.copy(alpha = 0.07f))

    /** 连接码方框。 */
    val PinBox get() = pick(ThemeTokens.DarkPinBox, ThemeTokens.LightPinBox)
    val PinText get() = pick(ThemeTokens.DarkHighlightText, ThemeTokens.LightText)

    /** 弹出框底色。 */
    val Raised get() = pick(ThemeTokens.DarkRaised, ThemeTokens.PureWhite)

    /** 设置页左侧导航栏选中项与搜索框。 */
    val NavSelected get() = pick(ThemeTokens.DarkNavSelected, ThemeTokens.PureWhite)
    val NavSelectedBorder get() = pick(ThemeTokens.DarkHairline.copy(alpha = 0.12f), ThemeTokens.LightHairline.copy(alpha = 0.09f))
    val NavSelectedText get() = pick(ThemeTokens.DarkText, ThemeTokens.LightText)
    val SearchFieldBg get() = pick(ThemeTokens.DarkCardElevated, ThemeTokens.PureWhite)
    val SearchFieldBorder get() = pick(ThemeTokens.DarkHairline.copy(alpha = 0.10f), ThemeTokens.LightHairline.copy(alpha = 0.10f))

    // ------------------------------------------------------------------ 日志深色终端卡专用色板
    val TerminalBg get() = pick(ThemeTokens.DarkTerminalBg, ThemeTokens.LightTerminalBg)
    val TerminalHeader get() = pick(ThemeTokens.DarkTerminalHeader, ThemeTokens.LightTerminalHeader)
    val TerminalBorder get() = pick(ThemeTokens.DarkHairline.copy(alpha = 0.10f), ThemeTokens.LightHairline.copy(alpha = 0.16f))
    val TerminalDivider get() = ThemeTokens.PureWhite.copy(alpha = 0.09f)
    val TerminalActionBg get() = ThemeTokens.PureWhite.copy(alpha = 0.09f)
    val TerminalTitle get() = ThemeTokens.TerminalTitle
    val TerminalText get() = ThemeTokens.TerminalText
    val TerminalBody get() = ThemeTokens.TerminalBody
    val TerminalMuted get() = ThemeTokens.TerminalMuted
    val TerminalPositive get() = ThemeTokens.DarkPositive
    val TerminalWarn get() = ThemeTokens.DarkWarnAccent
    val TerminalAccent get() = ThemeTokens.BrandBlueStart

    /** 太阳、月亮选中时的颜色。 */
    val Sun get() = pick(ThemeTokens.DarkSun, ThemeTokens.LightCelestial)
    val Moon get() = pick(ThemeTokens.DarkMoon, ThemeTokens.LightCelestial)

    /** 发现新版本小红点与右上角角标醒目红，及其上的前景字色。 */
    val UpdateDot get() = ThemeTokens.UpdateRed
    val OnUpdateDot get() = ThemeTokens.PureWhite

    /** 遥控器 / 方向键焦点高光框。 */
    val FocusRing get() = pick(ThemeTokens.DarkHighlightText, ThemeTokens.BrandBlue)

    /** 二维码白底黑块（不随深色模式反色）与全屏投屏画布底色。 */
    val QrBackground get() = ThemeTokens.PureWhite
    val QrForeground get() = ThemeTokens.QrInk
    val ProjectionCanvas get() = ThemeTokens.PureBlack

    // ------------------------------------------------------------------ 桥梁主视觉色板
    val BridgeDeck get() = pick(ThemeTokens.DarkBridgeDeck, ThemeTokens.LightBridgeDeck)
    val BridgeTower get() = pick(ThemeTokens.DarkBridgeTower, ThemeTokens.LightBridgeTower)
    val BridgeGlow get() = pick(ThemeTokens.BrandBlue.copy(alpha = 0.30f), ThemeTokens.BrandBlue.copy(alpha = 0.16f))
    val BridgeGlowSecondary get() = pick(ThemeTokens.BrandBlueStart.copy(alpha = 0.18f), ThemeTokens.BrandBlueStart.copy(alpha = 0.14f))
    val BridgeLaneUp get() = pick(ThemeTokens.BrandBlueStart, ThemeTokens.BrandBlue)
    val BridgeLaneDown get() = pick(ThemeTokens.DarkPositive, ThemeTokens.LightLanePositive)
    /** 琥珀警告塔灯与设备呼吸圈专用高饱和琥珀色（深色 #FFB340 / 浅色 #B86B00）。 */
    val BridgeWarnLamp get() = pick(ThemeTokens.DarkWarnAccent, ThemeTokens.LightWarnAccent)
    val BridgeDeviceFill get() = pick(ThemeTokens.DarkHairline.copy(alpha = 0.06f), ThemeTokens.PureWhite.copy(alpha = 0.78f))
    val BridgeDeviceCard get() = pick(ThemeTokens.DarkHairline.copy(alpha = 0.10f), ThemeTokens.PureWhite)
    val BridgeDeviceStroke get() = pick(ThemeTokens.DarkBridgeStroke, ThemeTokens.LightBridgeStroke)
    val BridgeDeviceLine get() = pick(ThemeTokens.DarkHairline.copy(alpha = 0.12f), ThemeTokens.LightHairline.copy(alpha = 0.10f))
    val BridgeNodeIdle get() = pick(ThemeTokens.DarkBridgeNodeIdle, ThemeTokens.LightBridgeNodeIdle)
    val BridgeScrim get() = pick(ThemeTokens.DarkBridgeScrim, ThemeTokens.LightBridgeScrim)

    // ------------------------------------------------------------------ 彩色渐变图标方块 Token（对照原型 v15）
    val TileBlue = TileGradient(ThemeTokens.TileBlueStart, ThemeTokens.TileBlueEnd)
    val TilePurple = TileGradient(ThemeTokens.TilePurpleStart, ThemeTokens.TilePurpleEnd)
    val TileGreen = TileGradient(ThemeTokens.TileGreenStart, ThemeTokens.TileGreenEnd)
    val TileAmber = TileGradient(ThemeTokens.TileAmberStart, ThemeTokens.TileAmberEnd)
    val TilePink = TileGradient(ThemeTokens.TilePinkStart, ThemeTokens.TilePinkEnd)
    val TileTeal = TileGradient(ThemeTokens.TileTealStart, ThemeTokens.TileTealEnd)
}

/** 彩色渐变图标方块起止色对（150° 斜向渐变）。 */
@Immutable
internal data class TileGradient(val start: Color, val end: Color)

/** The glass colors carry their opacity so each layer composites over the one below it. */
internal data class CockpitGlassColors(
    val ambient: Color,
    val body: Color,
    val projectionBody: Color,
    val depth: List<Pair<Float, Color>>,
    val reflection: List<Pair<Float, Color>>,
    val rim: List<Pair<Float, Color>>,
    val stateTintAlpha: Float = 0.32f,
)

private val DarkGlass = CockpitGlassColors(
    ambient = ThemeTokens.BrandBlueInner.copy(alpha = 0.32f),
    body = ThemeTokens.DarkCard.copy(alpha = 0.72f),
    projectionBody = ThemeTokens.DarkCard.copy(alpha = 0.94f),
    depth = listOf(
        0f to ThemeTokens.BrandBlueStart.copy(alpha = 0.08f),
        0.42f to ThemeTokens.BrandBlueStart.copy(alpha = 0f),
        1f to ThemeTokens.DarkLowest.copy(alpha = 0.28f),
    ),
    reflection = listOf(
        0f to ThemeTokens.PureWhite.copy(alpha = 0.10f),
        0.36f to ThemeTokens.BrandBlueStart.copy(alpha = 0.04f),
        1f to ThemeTokens.BrandBlueStart.copy(alpha = 0f),
    ),
    rim = listOf(
        0f to ThemeTokens.PureWhite.copy(alpha = 0.26f),
        0.48f to ThemeTokens.BrandBlueStart.copy(alpha = 0.12f),
        1f to ThemeTokens.BrandBlueStart.copy(alpha = 0.18f),
    ),
)

private val LightGlass = CockpitGlassColors(
    ambient = ThemeTokens.LightPrimaryContainer,
    body = ThemeTokens.PureWhite.copy(alpha = 0.80f),
    projectionBody = ThemeTokens.PureWhite.copy(alpha = 0.96f),
    depth = listOf(
        0f to ThemeTokens.PureWhite.copy(alpha = 0.25f),
        0.46f to ThemeTokens.PureWhite.copy(alpha = 0f),
        1f to ThemeTokens.LightBridgeDeck.copy(alpha = 0.10f),
    ),
    reflection = listOf(
        0f to ThemeTokens.PureWhite.copy(alpha = 0.65f),
        0.36f to ThemeTokens.PureWhite.copy(alpha = 0.20f),
        1f to ThemeTokens.PureWhite.copy(alpha = 0f),
    ),
    rim = listOf(
        0f to ThemeTokens.PureWhite,
        0.48f to ThemeTokens.LightBridgeDeck.copy(alpha = 0.28f),
        1f to ThemeTokens.LightBridgeDeck.copy(alpha = 0.24f),
    ),
)

/** 干净的哑光座舱底色，不做花哨渐变。 */
internal fun Modifier.cockpitBackground(): Modifier = background(Palette.Background)

// ------------------------------------------------------------------ 公共尺寸与等比缩放分档

/** 屏幕宽高比与尺寸分档（对照原型 v15 四种目标屏幕）。 */
internal enum class ScreenTier {
    /** 手机横屏 / 超矮超宽屏（如 844×390，宽高比 ≥ 1.95 或高度 < 450dp）：完整显示不裁切。 */
    ULTRA_WIDE_SHORT,

    /** 思域等油车小横屏（如 1024×600，宽度 < 1120dp 或高度 < 640dp）：紧凑布局。 */
    COMPACT_CAR,

    /** 标准 16:9 车机屏（如 1280×720）：设计基准 1.0x。 */
    STANDARD,

    /** 比亚迪大平板等宽大屏（如 1920×1200，宽高比 ≤ 1.66 且宽大，或 ≥ 1360×760dp）：放大留白。 */
    LARGE_TABLET,
}

/**
 * 基于屏幕宽度的等比缩放度量（1 cqw = widthDp / 100，1280dp 宽为 1.0x 基准）。
 * 扩展既有 [LocalCompact] / [Dimens] 机制：根布局同时提供 [LocalUiScale] 与 [LocalCompact]。
 */
@Immutable
internal data class UiScale(
    val widthDp: Float = BASE_WIDTH_DP,
    val heightDp: Float = BASE_HEIGHT_DP,
    val tier: ScreenTier = ScreenTier.STANDARD,
) {
    val aspectRatio: Float get() = if (heightDp > 0f) widthDp / heightDp else BASE_WIDTH_DP / BASE_HEIGHT_DP

    /** 兼容旧 [LocalCompact] 语义：低于 CompactHeight 或超矮横屏即视为紧凑。 */
    val compact: Boolean get() = heightDp < Dimens.CompactHeight.value || tier == ScreenTier.ULTRA_WIDE_SHORT

    /** 1 cqw 对应的 dp 数值。 */
    val cqwUnit: Float get() = widthDp / 100f

    /** 以屏幕宽度为主、兼顾超矮屏高度保护的等比缩放因子（1280×720 = 1.0f）。 */
    val factor: Float
        get() {
            val byWidth = widthDp / BASE_WIDTH_DP
            val byHeight = heightDp / BASE_HEIGHT_DP
            val raw = when (tier) {
                ScreenTier.ULTRA_WIDE_SHORT -> minOf(byWidth, byHeight * 1.15f)
                ScreenTier.LARGE_TABLET -> minOf(byWidth, byHeight * 1.08f).coerceAtMost(1.32f)
                else -> minOf(byWidth, byHeight * 1.08f)
            }
            return raw.coerceIn(0.56f, 1.32f)
        }

    /** 按原型 cqw 换算 dp，带安全护栏。 */
    fun cqw(value: Float, minDp: Float = 0f, maxDp: Float = Float.MAX_VALUE): Dp =
        (cqwUnit * value).coerceIn(minDp, maxDp).dp

    /** 按 1280dp 基准 dp 值等比缩放。 */
    fun dp(baseAt1280: Float, minDp: Float = 0f, maxDp: Float = Float.MAX_VALUE): Dp =
        (baseAt1280 * factor).coerceIn(minDp, maxDp).dp

    /** 按原型 cqw 换算字号（以 1280dp 为基准，按 [factor] 等比缩放，避免超矮屏裁切与超大屏失控）。 */
    fun sp(cqwAt1280: Float, minSp: Float = 10f, maxSp: Float = 64f): TextUnit =
        (BASE_CQW_DP * cqwAt1280 * factor).coerceIn(minSp, maxSp).sp

    companion object {
        const val BASE_WIDTH_DP = 1280f
        const val BASE_HEIGHT_DP = 720f
        const val BASE_CQW_DP = BASE_WIDTH_DP / 100f

        fun from(widthDp: Float, heightDp: Float): UiScale {
            val w = widthDp.coerceAtLeast(1f)
            val h = heightDp.coerceAtLeast(1f)
            val ratio = w / h
            val tier = when {
                ratio >= 1.95f || h < 450f -> ScreenTier.ULTRA_WIDE_SHORT
                (ratio <= 1.66f && w >= 1100f && h >= 680f) || (w >= 1360f && h >= 760f) -> ScreenTier.LARGE_TABLET
                w < 1120f || h < 640f -> ScreenTier.COMPACT_CAR
                else -> ScreenTier.STANDARD
            }
            return UiScale(widthDp = w, heightDp = h, tier = tier)
        }
    }
}

/** 公共尺寸 Token（统一圆角与间距阶梯，禁止在 ui/ 业务文件里散落硬编码圆角）。 */
/** Corner radii in the v15 phone (120×244) and car screen (300×196) drawing viewports. */
internal object BridgeViewportRadii {
    const val PhoneGlow = 28f
    const val PhoneShell = 26f
    const val PhoneSpeaker = 4.5f
    const val PhoneTile = 6f
    const val PhonePanel = 10f
    const val PhoneRoute = 8f
    const val PhoneIndicator = 2.25f
    const val CarGlow = 22f
    const val CarShell = 20f
    const val CarDisplay = 12f
    const val CarTile = 5f
    const val CarIndicator = 4f
    const val CarRoute = 9f
    const val CarButton = 3.5f
}

internal object Dimens {
    /** 页面左右留白；窄屏（宽不到 [WIDE_PAGE_MIN]）收成 [PageSideNarrow]。 */
    val PageSide = 28.dp
    val PageSideNarrow = 16.dp
    val WIDE_PAGE_MIN = 600.dp

    /** 低于这个高度算矮屏：字号、间距收一档。 */
    val CompactHeight = 560.dp

    // 统一圆角阶梯（对应原型 1280dp 基准 cqw）
    val RadiusMicro = 4.dp     // 日志错误标签等微型徽章
    val RadiusXs = 8.dp        // 轻量小标签、紧凑芯片、命令条
    val RadiusSm = 10.dp       // 图标方块、分段滑块项、紧凑连接码框
    val RadiusMd = 12.dp       // 导航胶囊、信息块、分段底槽、二维码内白卡
    val RadiusLg = 16.dp       // 警告条、子卡片、选项卡片、大号连接码框
    val RadiusXl = 20.dp       // 主卡片、弹框、大图标块、扫码浮层卡
    val RadiusOverlay = 24.dp  // 投屏全屏浮层胶囊

    // 语义别名
    val CardRadius = RadiusXl
    val BannerRadius = RadiusLg
    val SubCardRadius = RadiusLg
    val ChipRadius = RadiusSm

    // 统一间距阶梯
    val SpaceXs = 4.dp
    val SpaceSm = 8.dp
    val SpaceMd = 12.dp
    val SpaceLg = 16.dp
    val SpaceXl = 20.dp
    val Space2Xl = 24.dp
    val CardPadding = 22.dp
    val CardPaddingCompact = 16.dp

    /** 按当前 [UiScale] 取等比缩放的页面侧边距。 */
    fun pageSide(scale: UiScale): Dp = when {
        scale.widthDp < WIDE_PAGE_MIN.value -> PageSideNarrow
        scale.tier == ScreenTier.ULTRA_WIDE_SHORT -> 16.dp
        scale.tier == ScreenTier.LARGE_TABLET -> scale.dp(36f, minDp = 28f, maxDp = 48f)
        else -> scale.dp(28f, minDp = 18f, maxDp = 32f)
    }

    /** 按当前 [UiScale] 取等比缩放的主卡片内边距。 */
    fun cardPadding(scale: UiScale): Dp = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> Dimens.SpaceSm
        ScreenTier.COMPACT_CAR -> 16.dp
        ScreenTier.STANDARD -> 22.dp
        ScreenTier.LARGE_TABLET -> scale.dp(26f, minDp = 22f, maxDp = 34f)
    }
}

/** 当前是不是矮屏（见 [Dimens.CompactHeight]），由各页面的根布局按实际高度提供。 */
internal val LocalCompact = compositionLocalOf { false }

/** 当前屏幕的等比缩放度量与宽高比分档，与 [LocalCompact] 同步提供。 */
internal val LocalUiScale = compositionLocalOf { UiScale() }

/**
 * 各处文字样式。只定字号、粗细，颜色由调用处给；字距一律为 0（中文加字距反而难看）。
 * 字阶按原型拉开：大标题 3.4 cqw（1280dp 下 44sp）≈ 正文 1.25 cqw（16sp）的 3 倍，辅助 1.1 cqw（14sp）。
 */
internal object UiType {
    private val base = TextStyle(letterSpacing = 0.sp)

    // 原型 v15 等比字阶（以 1280dp 为基准：标题 3.4cqw≈44sp / 正文 1.25cqw=16sp / 辅助 1.1cqw≈14sp）
    fun heroTitle(scale: UiScale) = base.copy(
        fontSize = scale.sp(3.4f, minSp = 24f, maxSp = 56f),
        fontWeight = FontWeight.ExtraBold,
        lineHeight = 1.06.em,
    )

    fun heroBody(scale: UiScale) = base.copy(
        fontSize = scale.sp(1.25f, minSp = 12f, maxSp = 19f),
        fontWeight = FontWeight.Medium,
        lineHeight = 1.45.em,
    )

    fun aux(scale: UiScale) = base.copy(
        fontSize = scale.sp(1.1f, minSp = 11f, maxSp = 16f),
        fontWeight = FontWeight.Medium,
        lineHeight = 1.35.em,
    )

    fun brandTitle(scale: UiScale) = base.copy(
        fontSize = scale.sp(1.9f, minSp = 18f, maxSp = 28f),
        fontWeight = FontWeight.ExtraBold,
    )

    fun statValue(scale: UiScale) = base.copy(
        fontSize = scale.sp(2.1f, minSp = 16f, maxSp = 30f),
        fontWeight = FontWeight.ExtraBold,
        fontFeatureSettings = "tnum",
    )

    fun statLabel(scale: UiScale) = base.copy(
        fontSize = scale.sp(0.95f, minSp = 10f, maxSp = 14f),
        fontWeight = FontWeight.SemiBold,
    )

    fun title(compact: Boolean) = base.copy(fontSize = if (compact) 20.sp else 24.sp, fontWeight = FontWeight.ExtraBold)
    val topButton = base.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium)
    val pill = base.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    fun action(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 14.sp, fontWeight = FontWeight.Medium)

    // 首页卡片（1280 基准：44sp ≈ 3 × 15.5sp）
    fun cardTitle(compact: Boolean) = base.copy(
        fontSize = if (compact) 30.sp else 44.sp,
        fontWeight = FontWeight.ExtraBold,
        lineHeight = 1.08.em,
    )

    fun cardText(compact: Boolean) = base.copy(
        fontSize = if (compact) 14.sp else 16.sp,
        lineHeight = 1.5.em,
    )

    fun cardHeader(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 15.sp, fontWeight = FontWeight.SemiBold)
    val status = base.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold)
    val hint = base.copy(fontSize = 14.sp, lineHeight = 1.5.em)
    val hardwareMetricLabel = base.copy(fontSize = 11.sp)
    val hardwareMetricValue = base.copy(fontSize = 12.5.sp)
    val hardwareDetail = base.copy(fontSize = 12.sp)

    fun dialogHint(compact: Boolean) = hint.copy(fontSize = if (compact) 13.5.sp else 14.5.sp)
    fun dialogMessage(compact: Boolean) = hint.copy(fontSize = if (compact) 14.sp else 15.sp)
    fun message(compact: Boolean) = base.copy(fontSize = if (compact) 17.sp else 19.sp, lineHeight = 1.5.em)
    fun footer(compact: Boolean) = base.copy(fontSize = if (compact) 12.sp else 14.sp, lineHeight = 1.4.em)

    // 设置页（对照原型 v15 cqw 等比缩放字阶）
    fun settingsBrandTitle(scale: UiScale) = base.copy(
        fontSize = scale.sp(2.2f, minSp = 17f, maxSp = 30f),
        fontWeight = FontWeight.ExtraBold,
        lineHeight = 1.1.em,
    )

    fun settingsBrandSub(scale: UiScale) = base.copy(
        fontSize = scale.sp(0.95f, minSp = 9.5f, maxSp = 14f),
        fontWeight = FontWeight.Medium,
        lineHeight = 1.25.em,
    )

    fun settingsPaneTitle(scale: UiScale) = base.copy(
        fontSize = scale.sp(2.75f, minSp = 21f, maxSp = 38f),
        fontWeight = FontWeight.ExtraBold,
        lineHeight = 1.08.em,
    )

    fun settingsPaneSub(scale: UiScale) = base.copy(
        fontSize = scale.sp(1.18f, minSp = 11.5f, maxSp = 17f),
        fontWeight = FontWeight.Medium,
        lineHeight = 1.35.em,
    )

    fun settingsGroupHeading(scale: UiScale) = base.copy(
        fontSize = scale.sp(1.06f, minSp = 11f, maxSp = 15f),
        fontWeight = FontWeight.Bold,
        lineHeight = 1.3.em,
    )

    fun settingsNavTitle(scale: UiScale) = base.copy(
        fontSize = scale.sp(1.38f, minSp = 12.5f, maxSp = 19f),
        fontWeight = FontWeight.Bold,
        lineHeight = 1.15.em,
    )

    fun settingsNavSub(scale: UiScale) = base.copy(
        fontSize = scale.sp(0.96f, minSp = 9.5f, maxSp = 13.5f),
        fontWeight = FontWeight.Medium,
        lineHeight = 1.2.em,
    )

    fun settingsRowTitle(scale: UiScale) = base.copy(
        fontSize = scale.sp(1.42f, minSp = 13.5f, maxSp = 20f),
        fontWeight = FontWeight.SemiBold,
        lineHeight = 1.25.em,
    )

    fun settingsRowSub(scale: UiScale) = base.copy(
        fontSize = scale.sp(1.05f, minSp = 11f, maxSp = 15f),
        fontWeight = FontWeight.Normal,
        lineHeight = 1.4.em,
    )

    fun settingsTerminal(scale: UiScale) = base.copy(
        fontSize = scale.sp(1.14f, minSp = 11.5f, maxSp = 15.5f),
        fontFamily = FontFamily.Monospace,
        lineHeight = 1.65.em,
    )

    fun settingsUpdateTitle(scale: UiScale) = base.copy(
        fontSize = scale.sp(1.9f, minSp = 17f, maxSp = 26f),
        fontWeight = FontWeight.ExtraBold,
        lineHeight = 1.15.em,
    )

    fun groupTitle(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 14.sp, fontWeight = FontWeight.SemiBold)
    fun nav(compact: Boolean) = base.copy(fontSize = if (compact) 15.sp else 16.sp)
    fun rowTitle(compact: Boolean) = base.copy(fontSize = if (compact) 15.sp else 16.sp, fontWeight = FontWeight.Medium)
    fun rowSummary(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 14.sp, lineHeight = 1.45.em)
    fun rowDesc(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 14.sp, lineHeight = 1.5.em)
    fun rowNote(compact: Boolean) =
        base.copy(fontSize = if (compact) 13.sp else 14.sp, fontWeight = FontWeight.SemiBold, lineHeight = 1.4.em)

    fun option(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 14.sp)
    fun value(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 14.sp, fontFamily = FontFamily.Monospace)
    fun chevron(compact: Boolean) = base.copy(fontSize = if (compact) 18.sp else 20.sp)
}

private val DarkColorScheme = darkColorScheme(
    primary = ThemeTokens.BrandBlue,
    onPrimary = ThemeTokens.PureWhite,
    primaryContainer = ThemeTokens.DarkPrimaryContainer,
    onPrimaryContainer = ThemeTokens.PureWhite,
    secondary = ThemeTokens.BrandBlueStart,
    onSecondary = ThemeTokens.DarkLowest,
    tertiary = ThemeTokens.DarkPositive,
    background = ThemeTokens.DarkBg,
    onBackground = ThemeTokens.DarkText,
    surface = ThemeTokens.DarkCard,
    onSurface = ThemeTokens.DarkText,
    surfaceVariant = ThemeTokens.DarkButton,
    onSurfaceVariant = ThemeTokens.DarkText2,
    surfaceContainerLowest = ThemeTokens.DarkLowest,
    surfaceContainerLow = ThemeTokens.DarkRail,
    surfaceContainer = ThemeTokens.DarkContainer,
    surfaceContainerHigh = ThemeTokens.DarkCardElevated,
    surfaceContainerHighest = ThemeTokens.DarkSegmentSelected,
    outline = ThemeTokens.DarkOutline,
    outlineVariant = ThemeTokens.DarkSwitchOff,
    error = ThemeTokens.DarkWarnAccent,
    onError = ThemeTokens.DarkErrorOn,
    errorContainer = ThemeTokens.DarkWarnAccent,
    onErrorContainer = ThemeTokens.DarkErrorOn,
)

private val LightColorScheme = lightColorScheme(
    primary = ThemeTokens.BrandBlue,
    onPrimary = ThemeTokens.PureWhite,
    primaryContainer = ThemeTokens.LightPrimaryContainer,
    onPrimaryContainer = ThemeTokens.BrandBlueInner,
    secondary = ThemeTokens.BrandBlueInner,
    onSecondary = ThemeTokens.PureWhite,
    tertiary = ThemeTokens.LightLanePositive,
    background = ThemeTokens.LightBg,
    onBackground = ThemeTokens.LightText,
    surface = ThemeTokens.PureWhite,
    onSurface = ThemeTokens.LightText,
    surfaceVariant = ThemeTokens.LightButton,
    onSurfaceVariant = ThemeTokens.LightText2,
    surfaceContainerLowest = ThemeTokens.PureWhite,
    surfaceContainerLow = ThemeTokens.LightRail,
    surfaceContainer = ThemeTokens.PureWhite,
    surfaceContainerHigh = ThemeTokens.LightCardElevated,
    surfaceContainerHighest = ThemeTokens.LightButton,
    outline = ThemeTokens.LightOutline,
    outlineVariant = ThemeTokens.LightSwitchOff,
    error = ThemeTokens.LightWarnAccent,
    onError = ThemeTokens.PureWhite,
    errorContainer = ThemeTokens.LightWarnBg,
    onErrorContainer = ThemeTokens.LightWarnAccent,
)

private val CaroTypography: Typography = Typography().let { d ->
    Typography(
        bodyLarge = d.bodyLarge.copy(letterSpacing = 0.sp),
        bodyMedium = d.bodyMedium.copy(letterSpacing = 0.sp),
        bodySmall = d.bodySmall.copy(letterSpacing = 0.sp),
        labelLarge = d.labelLarge.copy(letterSpacing = 0.sp),
        labelMedium = d.labelMedium.copy(letterSpacing = 0.sp),
        labelSmall = d.labelSmall.copy(letterSpacing = 0.sp),
        titleMedium = d.titleMedium.copy(letterSpacing = 0.sp),
        titleSmall = d.titleSmall.copy(letterSpacing = 0.sp),
    )
}

/**
 * 全应用的主题：按 [Palette.dark] 用深色石墨或浅色陶瓷。
 */
@Composable
internal fun CaroTheme(content: @Composable () -> Unit) {
    val colors = if (Palette.dark) DarkColorScheme else LightColorScheme
    MaterialTheme(colorScheme = colors, typography = CaroTypography, content = content)
}
