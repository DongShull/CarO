package io.github.dongshull.caro.ui

import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.SolarThemeCalculator

/** 统一切换深浅色档位并按日出日落/车机夜间模式生效（首页顶栏胶囊与设置页「外观 → 深浅色」共用）。 */
internal fun applyThemeModeChoice(
    context: android.content.Context,
    uiMode: Int,
    settings: AppSettings,
    next: Int,
) {
    val switchedToAuto = next == AppSettings.THEME_AUTO
    val window = context.findWindow()
    settings.themeMode = next
    Palette.themeMode = next
    val dark = if (switchedToAuto) {
        val systemNight = isSystemNight(uiMode)
        val resolved = if (systemNight) true else settings.resolveSolar(context).isNight
        val msg = if (systemNight) {
            context.getString(R.string.theme_auto_toast_car_night)
        } else {
            val solar = settings.resolveSolar(context)
            val sourceLabel = context.getString(
                when (solar.source) {
                    SolarThemeCalculator.GeoSource.LOCATION,
                    SolarThemeCalculator.GeoSource.CACHED_LOCATION,
                    -> R.string.theme_auto_source_location
                    SolarThemeCalculator.GeoSource.TIMEZONE -> R.string.theme_auto_source_timezone
                },
            )
            if (solar.sunriseMinutes != null && solar.sunsetMinutes != null) {
                context.getString(
                    R.string.theme_auto_toast_solar,
                    SolarThemeCalculator.formatClockMinutes(solar.sunriseMinutes),
                    SolarThemeCalculator.formatClockMinutes(solar.sunsetMinutes),
                    sourceLabel,
                )
            } else {
                context.getString(
                    if (solar.isNight) R.string.theme_auto_toast_polar_night else R.string.theme_auto_toast_polar_day,
                    sourceLabel,
                )
            }
        }
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        resolved
    } else {
        settings.resolveDark(context)
    }
    applyDark(dark, window)
    (context.applicationContext as? CaroApp)?.projectionRegistryIfCreated?.setNightMode(dark)
}

/** 设置页「通用 → 外观」深浅色分段选择行：自动（按日出日落切换）/ 浅色 / 深色。 */
@Composable
internal fun ThemeModeSettingRow(settings: AppSettings) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val mode = Palette.themeMode
    val selectedIdx = when (mode) {
        AppSettings.THEME_LIGHT -> 1
        AppSettings.THEME_DARK -> 2
        else -> 0
    }
    ChoiceRow(
        title = stringResource(R.string.settings_theme_title),
        summary = stringResource(R.string.settings_theme_summary),
        description = stringResource(R.string.settings_theme_hint),
        options = listOf(
            stringResource(R.string.theme_auto),
            stringResource(R.string.theme_light),
            stringResource(R.string.theme_dark),
        ),
        selected = selectedIdx,
        iconSpec = SettingsItemSpec.THEME_MODE,
    ) { index ->
        val next = when (index) {
            1 -> AppSettings.THEME_LIGHT
            2 -> AppSettings.THEME_DARK
            else -> AppSettings.THEME_AUTO
        }
        applyThemeModeChoice(context, configuration.uiMode, settings, next)
    }
}

/** 丝滑平移胶囊深浅色切换：自动（按定位/时区太阳起落自动切换）、浅色、深色；窄屏可收为 48dp 单圆钮循环切换（U5）。 */
@Composable
internal fun ThemeToggle(
    modifier: Modifier = Modifier,
    compactSingleButton: Boolean = false,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val settings = remember(context) { AppSettings(context) }
    val compact = LocalCompact.current
    val mode = Palette.themeMode
    val pick = { next: Int -> applyThemeModeChoice(context, configuration.uiMode, settings, next) }

    if (compactSingleButton) {
        val nextMode = when (mode) {
            AppSettings.THEME_AUTO -> AppSettings.THEME_LIGHT
            AppSettings.THEME_LIGHT -> AppSettings.THEME_DARK
            else -> AppSettings.THEME_AUTO
        }
        val desc = when (mode) {
            AppSettings.THEME_LIGHT -> stringResource(R.string.theme_light)
            AppSettings.THEME_DARK -> stringResource(R.string.theme_dark)
            else -> stringResource(R.string.theme_auto)
        }
        Box(
            modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(Palette.SegmentBackground)
                .border(0.5.dp, Palette.CardBorder, CircleShape)
                .dpadFocusRing(CircleShape)
                .clickable(role = Role.Button) { pick(nextMode) },
            contentAlignment = Alignment.Center,
        ) {
            when (mode) {
                AppSettings.THEME_LIGHT -> Icon(Glyphs.Sun, contentDescription = desc, tint = Palette.Sun, modifier = Modifier.size(19.dp))
                AppSettings.THEME_DARK -> Icon(Glyphs.Moon, contentDescription = desc, tint = Palette.Moon, modifier = Modifier.size(19.dp))
                else -> Text(
                    text = stringResource(R.string.theme_auto),
                    style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
                    color = Palette.Text,
                    maxLines = 1,
                )
            }
        }
        return
    }
    val autoWidth = if (compact) 48.dp else 54.dp
    val iconWidth = if (compact) 42.dp else 46.dp
    val slotHeight = 42.dp
    val gap = 2.dp

    val targetOffset = when (mode) {
        AppSettings.THEME_LIGHT -> autoWidth + gap
        AppSettings.THEME_DARK -> autoWidth + iconWidth + gap * 2
        else -> 0.dp
    }
    val targetWidth = if (mode == AppSettings.THEME_AUTO) autoWidth else iconWidth
    val springSpec = spring<Dp>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)
    val slideX by animateDpAsState(targetValue = targetOffset, animationSpec = springSpec, label = "theme_slide_x")
    val slideW by animateDpAsState(targetValue = targetWidth, animationSpec = springSpec, label = "theme_slide_w")

    Box(
        modifier
            .clip(CircleShape)
            .background(Palette.SegmentBackground)
            .padding(3.dp),
    ) {
        Box(
            Modifier
                .offset { IntOffset(slideX.roundToPx(), 0) }
                .size(slideW, slotHeight)
                .clip(CircleShape)
                .background(Palette.SegmentSelected)
                .border(0.5.dp, Palette.SegmentSelectedBorder, CircleShape),
        )
        Row(
            Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            ThemeTextChoice(
                label = stringResource(R.string.theme_auto),
                selected = mode == AppSettings.THEME_AUTO,
                width = autoWidth,
                height = slotHeight,
                compact = compact,
            ) { pick(AppSettings.THEME_AUTO) }
            ThemeChoice(
                glyph = Glyphs.Sun,
                label = stringResource(R.string.theme_light),
                selected = mode == AppSettings.THEME_LIGHT,
                selectedTint = Palette.Sun,
                width = iconWidth,
                height = slotHeight,
            ) { pick(AppSettings.THEME_LIGHT) }
            ThemeChoice(
                glyph = Glyphs.Moon,
                label = stringResource(R.string.theme_dark),
                selected = mode == AppSettings.THEME_DARK,
                selectedTint = Palette.Moon,
                width = iconWidth,
                height = slotHeight,
            ) { pick(AppSettings.THEME_DARK) }
        }
    }
}

@Composable
private fun ThemeTextChoice(
    label: String,
    selected: Boolean,
    width: Dp,
    height: Dp,
    compact: Boolean,
    onClick: () -> Unit,
) {
    val textColor by animateColorAsState(
        targetValue = if (selected) Palette.Text else Palette.Muted,
        animationSpec = tween(160),
        label = "theme_text_color",
    )
    Box(
        Modifier
            .size(width, height)
            .clip(CircleShape)
            .dpadFocusRing(CircleShape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = UiType.footer(compact).copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
            color = textColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun ThemeChoice(
    glyph: ImageVector,
    label: String,
    selected: Boolean,
    selectedTint: Color,
    width: Dp,
    height: Dp,
    onClick: () -> Unit,
) {
    val tint by animateColorAsState(
        targetValue = if (selected) selectedTint else Palette.Muted,
        animationSpec = tween(160),
        label = "theme_icon_tint",
    )
    Box(
        Modifier
            .size(width, height)
            .clip(CircleShape)
            .dpadFocusRing(CircleShape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(glyph, contentDescription = label, tint = tint, modifier = Modifier.size(17.dp))
    }
}
