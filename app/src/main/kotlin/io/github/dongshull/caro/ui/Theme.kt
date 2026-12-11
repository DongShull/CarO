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

// CarO 座舱配色：日间冷灰与夜间石墨，冰蓝用于连接状态和主要操作。

/**
 * 配色。各颜色按 [dark] 取深色或浅色那一套；[dark] 是快照状态，切换后读过它的界面都会重画，
 * 所以只能在组合、布局、绘制时读，不要存进 remember 或顶层常量。
 */
internal object Palette {
    /** 当前是不是深色。由 [MainActivity][io.github.dongshull.caro.MainActivity] 按设置与太阳起落状态写入，[ThemeToggle] 切换。 */
    var dark by mutableStateOf(true)

    /** 当前选中的主题档位（0 自动按太阳起落、1 浅色、2 深色）。 */
    var themeMode by mutableIntStateOf(0)

    private fun pick(dark: Long, light: Long) = Color(if (this.dark) dark else light)

    /** 页面底色：深邃碳黑石墨 / 柔和陶瓷浅灰。 */
    val Background get() = pick(0xFF0E1219, 0xFFEAF0F5)

    val Glass get() = if (dark) DarkGlass else LightGlass

    /** 设置页全高左侧导航栏底色。 */
    val RailBackground get() = pick(0xFF101319, 0xFFF8F9FC)

    /** 主卡片、分组框。 */
    val Card get() = pick(0xFF1A222E, 0xFFFFFFFF)

    /** 卡片内次级面板（子信息块、未选中选项卡）。 */
    val CardElevated get() = pick(0xFF1E222D, 0xFFF4F6FA)

    /** 极轻弱的发丝分隔描边，不抢视觉。 */
    val CardBorder get() = if (dark) Color(0x14FFFFFF) else Color(0x140F172A)

    /** 卡片顶部 0.5dp 极细微光高光边，提升层次质感而不花哨。 */
    val CardSheen get() = if (dark) Color(0x1EFFFFFF) else Color(0xCCFFFFFF)

    /** 快捷控制磁贴激活底色与柔和边（避免在浅色模式下显得像硬蓝表单框）。 */
    val TileActive get() = pick(0xFF172233, 0xFFF2F7FF)
    val TileActiveBorder get() = if (dark) Color(0x360A84FF) else Color(0x26007AFF)
    val TilePositive get() = pick(0xFF12241C, 0xFFF0FAF4)
    val TilePositiveBorder get() = if (dark) Color(0x3630D158) else Color(0x2618A957)

    val Text get() = pick(0xFFF3F4F6, 0xFF111318)

    /** 比正文淡一档、仍清晰可读的说明文字。 */
    val Text2 get() = pick(0xFFB1BACB, 0xFF4F5665)

    /** 次要文字：摘要、提示、页脚（U6：满足 WCAG AA ≥4.5:1 车机日间可读对比度）。 */
    val Muted get() = pick(0xFFAEB8CA, 0xFF5C6473)

    /** 品牌强调蓝（克制使用：主操作、开关开启、当前图标高亮）。 */
    val Accent get() = pick(0xFF91DCFF, 0xFF005E91)

    /** 轻柔蓝底（仅用于极少数强调图标或选中面板，不再满屏泛滥）。 */
    val Tint get() = if (dark) Color(0x2391DCFF) else Color(0x14005E91)
    val TintBorder get() = if (dark) Color(0x5091DCFF) else Color(0x33005E91)

    /** 要用户注意的：缺东西、出错、需要重开才生效。 */
    val Warn get() = pick(0xFFFFC879, 0xFF804500)
    val WarnBackground get() = if (dark) Color(0x18FFB340) else Color(0xFFFFF7E6)
    val WarnBorder get() = if (dark) Color(0x45FFB340) else Color(0x45D9820B)

    /** 好的状态（开着、已连上、投屏中；U6：浅色加深满足 WCAG AA）。 */
    val Positive get() = pick(0xFF30D158, 0xFF0C6C35)
    val OnPositive get() = pick(0xFF0B0D11, 0xFFFFFFFF)
    val PositiveBackground get() = if (dark) Color(0x1C30D158) else Color(0x160F7D3E)
    val PositiveBorder get() = if (dark) Color(0x3830D158) else Color(0x330F7D3E)

    /** 危险/破坏性操作专用红底白字（U6：独立于 Warn 琥珀提示色，对比度 ≥4.5:1）。 */
    val Danger get() = pick(0xFFC53133, 0xFFBB2920)
    val OnDanger get() = Color.White

    /** 主按钮与开关开启态。 */
    val On get() = pick(0xFF91DCFF, 0xFF005E91)
    val OnAccent get() = pick(0xFF0C2331, 0xFFFFFFFF)
    val SwitchOff get() = pick(0xFF343844, 0xFFD4D8E0)

    /** 次要按钮（「设置」「返回」「停止」、行内小按钮）。 */
    val Button get() = pick(0xFF232732, 0xFFE9ECF2)
    val ButtonBorder get() = if (dark) Color(0x0DFFFFFF) else Color(0x0F0F172A)
    val ButtonText get() = pick(0xFFF3F4F6, 0xFF111318)

    /** 分段选择器底槽与中性高亮滑块（避免设置页满屏刺眼蓝块）。 */
    val SegmentBackground get() = pick(0xFF101218, 0xFFE8EBF1)
    val SegmentSelected get() = pick(0xFF2B303C, 0xFFFFFFFF)
    val SegmentSelectedBorder get() = if (dark) Color(0x14FFFFFF) else Color(0x140F172A)

    /** 行间发丝分隔线。 */
    val Divider get() = if (dark) Color(0x0FFFFFFF) else Color(0x120F172A)

    /** 连接码方框。 */
    val PinBox get() = pick(0xFF20242D, 0xFFF3F5F8)
    val PinText get() = pick(0xFFF8FAFC, 0xFF111318)

    /** 弹出框底色。 */
    val Raised get() = pick(0xFF1B1E26, 0xFFFFFFFF)

    /** 设置页左侧导航栏选中项：干净的中性高光胶囊。 */
    val NavSelected get() = pick(0xFF222631, 0xFFEDF0F5)
    val NavSelectedText get() = pick(0xFFF5F6F8, 0xFF111318)

    /** 太阳、月亮选中时的颜色（U6：浅色模式加深避免白底低对比）。 */
    val Sun get() = pick(0xFFF59E0B, 0xFFB45309)
    val Moon get() = pick(0xFFFBBF24, 0xFFB45309)

    /** 发现新版本小红点与右上角角标醒目红，及其上的前景字色。 */
    val UpdateDot get() = Color(0xFFFF3B30)
    val OnUpdateDot get() = Color.White

    /** 遥控器 / 方向键焦点高光框（触屏模式下不触发，仅非触屏焦点导航时显示）。 */
    val FocusRing get() = if (dark) Color(0xFFF8FAFC) else Color(0xFF007AFF)
}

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
    ambient = Color(0xFF24354C),
    body = Color(0xAA101B2A),
    projectionBody = Color(0xF0101B2A),
    depth = listOf(
        0f to Color(0x187592B2),
        0.42f to Color(0x007592B2),
        1f to Color(0x40050811),
    ),
    reflection = listOf(
        0f to Color(0x1CFFFFFF),
        0.36f to Color(0x09E0EDFF),
        1f to Color(0x00E0EDFF),
    ),
    rim = listOf(
        0f to Color(0x55EDF7FF),
        0.48f to Color(0x1EABD0FF),
        1f to Color(0x32AEC8EB),
    ),
)

private val LightGlass = CockpitGlassColors(
    ambient = Color(0xFFCDDEF2),
    body = Color(0xCCF8FCFF),
    projectionBody = Color(0xF4F8FCFF),
    depth = listOf(
        0f to Color(0x40FFFFFF),
        0.46f to Color(0x00FFFFFF),
        1f to Color(0x186789B5),
    ),
    reflection = listOf(
        0f to Color(0xA6FFFFFF),
        0.36f to Color(0x36FFFFFF),
        1f to Color(0x00FFFFFF),
    ),
    rim = listOf(
        0f to Color(0xFFFFFFFF),
        0.48f to Color(0x50738EAF),
        1f to Color(0x48738EAF),
    ),
)

/** 干净的哑光座舱底色，不做花哨渐变。 */
internal fun Modifier.cockpitBackground(): Modifier = background(Palette.Background)

/** 公共尺寸。 */
internal object Dimens {
    /** 页面左右留白；窄屏（宽不到 [WIDE_PAGE_MIN]）收成 [PageSideNarrow]。 */
    val PageSide = 28.dp
    val PageSideNarrow = 16.dp
    val WIDE_PAGE_MIN = 600.dp

    /** 低于这个高度算矮屏：字号、间距收一档。 */
    val CompactHeight = 560.dp
    val CardRadius = 18.dp
    val BannerRadius = 16.dp
    val SubCardRadius = 14.dp
    val ChipRadius = 10.dp
    val CardPadding = 22.dp
    val CardPaddingCompact = 16.dp
}

/** 当前是不是矮屏（见 [Dimens.CompactHeight]），由各页面的根布局按实际高度提供。 */
internal val LocalCompact = compositionLocalOf { false }

/** 各处文字样式。只定字号、粗细，颜色由调用处给；字距一律为 0（中文加字距反而难看）。 */
internal object UiType {
    private val base = TextStyle(letterSpacing = 0.sp)

    fun title(compact: Boolean) = base.copy(fontSize = if (compact) 20.sp else 23.sp, fontWeight = FontWeight.Bold)
    val topButton = base.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium)
    val pill = base.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    fun action(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 14.sp, fontWeight = FontWeight.Medium)

    // 首页卡片
    fun cardTitle(compact: Boolean) = base.copy(fontSize = if (compact) 22.sp else 26.sp, fontWeight = FontWeight.Bold)
    fun cardText(compact: Boolean) = base.copy(fontSize = if (compact) 14.sp else 15.sp, lineHeight = 1.5.em)
    fun cardHeader(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 15.sp, fontWeight = FontWeight.SemiBold)
    val status = base.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold)
    val hint = base.copy(fontSize = 13.sp, lineHeight = 1.5.em)
    fun message(compact: Boolean) = base.copy(fontSize = if (compact) 17.sp else 19.sp, lineHeight = 1.5.em)
    fun footer(compact: Boolean) = base.copy(fontSize = if (compact) 12.sp else 13.sp, lineHeight = 1.4.em)

    // 设置页
    fun groupTitle(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 14.sp, fontWeight = FontWeight.SemiBold)
    fun nav(compact: Boolean) = base.copy(fontSize = if (compact) 15.sp else 16.sp)
    fun rowTitle(compact: Boolean) = base.copy(fontSize = if (compact) 15.sp else 16.sp, fontWeight = FontWeight.Medium)
    fun rowSummary(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 13.5.sp, lineHeight = 1.45.em)
    fun rowDesc(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 13.5.sp, lineHeight = 1.5.em)
    fun rowNote(compact: Boolean) =
        base.copy(fontSize = if (compact) 13.sp else 13.5.sp, fontWeight = FontWeight.SemiBold, lineHeight = 1.4.em)
    fun option(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 14.sp)
    fun value(compact: Boolean) = base.copy(fontSize = if (compact) 13.sp else 14.sp, fontFamily = FontFamily.Monospace)
    fun chevron(compact: Boolean) = base.copy(fontSize = if (compact) 18.sp else 20.sp)
}

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF91DCFF),
    onPrimary = Color(0xFF0C2331),
    primaryContainer = Color(0xFF1F2B3D),
    onPrimaryContainer = Color.White,
    secondary = Color(0xFF91DCFF),
    onSecondary = Color(0xFF0C2331),
    tertiary = Color(0xFF30D158),
    background = Color(0xFF0E1219),
    onBackground = Color(0xFFF3F4F6),
    surface = Color(0xFF1A222E),
    onSurface = Color(0xFFF3F4F6),
    surfaceVariant = Color(0xFF232732),
    onSurfaceVariant = Color(0xFFB1BACB),
    surfaceContainerLowest = Color(0xFF0B0D11),
    surfaceContainerLow = Color(0xFF101319),
    surfaceContainer = Color(0xFF161922),
    surfaceContainerHigh = Color(0xFF1E222D),
    surfaceContainerHighest = Color(0xFF2B303C),
    outline = Color(0xFF6F7685),
    outlineVariant = Color(0xFF343844),
    error = Color(0xFFFFB340),
    onError = Color(0xFF0C0D10),
    errorContainer = Color(0xFFFFB340),
    onErrorContainer = Color(0xFF0C0D10),
)

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF005E91),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE5F0FF),
    onPrimaryContainer = Color(0xFF0056B3),
    secondary = Color(0xFF005E91),
    onSecondary = Color.White,
    tertiary = Color(0xFF18A957),
    background = Color(0xFFEAF0F5),
    onBackground = Color(0xFF111318),
    surface = Color.White,
    onSurface = Color(0xFF111318),
    surfaceVariant = Color(0xFFE9ECF2),
    onSurfaceVariant = Color(0xFF4F5665),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF8F9FC),
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color(0xFFF4F6FA),
    surfaceContainerHighest = Color(0xFFE9ECF2),
    outline = Color(0xFF838A98),
    outlineVariant = Color(0xFFD4D8E0),
    error = Color(0xFFB86B00),
    onError = Color.White,
    errorContainer = Color(0xFFFFF7E6),
    onErrorContainer = Color(0xFFB86B00),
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
 * 全应用的主题：按 [Palette.dark] 用深色石墨或浅色纯白。
 */
@Composable
internal fun CaroTheme(content: @Composable () -> Unit) {
    val colors = if (Palette.dark) DarkColorScheme else LightColorScheme
    MaterialTheme(colorScheme = colors, typography = CaroTypography, content = content)
}
