package io.github.dongshull.caro.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** 设置左栏分类项：从 SettingsScreen 拆出，行为与排版不变。 */
@Composable
internal fun NavCategoryItem(
    category: SettingsCategory,
    subtitleRes: Int,
    selected: Boolean,
    showRedDot: Boolean,
    highlightSubtitle: Boolean,
    ultraShort: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scale = LocalUiScale.current
    val radius = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> Dimens.RadiusMd
        ScreenTier.LARGE_TABLET -> Dimens.CardRadius
        else -> Dimens.SubCardRadius
    }
    val shape = RoundedCornerShape(radius)
    val interactionSource = remember { MutableInteractionSource() }
    val bgColor = uiAnimateColor(
        targetValue = if (selected) Palette.NavSelected else Color.Transparent,
        durationMillis = 160,
        label = "nav_bg",
    )
    val borderColor = uiAnimateColor(
        targetValue = if (selected) Palette.NavSelectedBorder else Color.Transparent,
        durationMillis = 160,
        label = "nav_border",
    )
    val titleColor = uiAnimateColor(
        targetValue = if (selected) Palette.NavSelectedText else Palette.Text2,
        durationMillis = 160,
        label = "nav_title",
    )
    val targetIndicatorH = when {
        !selected -> 0.dp
        ultraShort -> 20.dp
        scale.tier == ScreenTier.COMPACT_CAR -> 26.dp
        scale.tier == ScreenTier.LARGE_TABLET -> 36.dp
        else -> 30.dp
    }
    val indicatorHeight = uiAnimateDp(
        targetValue = targetIndicatorH,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "nav_indicator",
    )
    val iconSize = when {
        ultraShort -> 28.dp
        scale.tier == ScreenTier.COMPACT_CAR -> 34.dp
        scale.tier == ScreenTier.LARGE_TABLET -> 44.dp
        else -> 38.dp
    }
    val iconCorner = if (ultraShort) Dimens.RadiusXs else Dimens.RadiusSm
    val minHeight = when {
        ultraShort -> 38.dp
        scale.tier == ScreenTier.COMPACT_CAR -> 52.dp
        scale.tier == ScreenTier.LARGE_TABLET -> 68.dp
        else -> 58.dp
    }
    val padV = when {
        ultraShort -> 4.dp
        scale.tier == ScreenTier.COMPACT_CAR -> 7.dp
        scale.tier == ScreenTier.LARGE_TABLET -> 11.dp
        else -> 9.dp
    }

    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .pressScale(interactionSource, pressedScale = 0.98f)
            .clip(shape)
            .background(bgColor)
            .then(if (selected) Modifier.topEdgeSheen(radius).border(1.dp, borderColor, shape) else Modifier)
            .dpadFocusRing(shape)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Tab,
                onClick = onClick,
            ),
    ) {
        // 左侧品牌蓝渐变竖指示条（对照原型 .nav.on::before）
        if (indicatorHeight > 0.dp) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .width(3.5.dp)
                    .height(indicatorHeight)
                    .clip(CircleShape)
                    .background(Brush.verticalGradient(listOf(Palette.BrandStart, Palette.BrandPrimary))),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.Center)
                .padding(
                    start = if (ultraShort) 9.dp else 13.dp,
                    end = if (ultraShort) 8.dp else 12.dp,
                    top = padV,
                    bottom = padV,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (ultraShort) 8.dp else 11.dp),
        ) {
            GradientIconBadge(
                glyph = category.glyph(),
                gradient = category.gradient(),
                active = true,
                size = iconSize,
                cornerRadius = iconCorner,
                modifier = Modifier.alpha(if (selected) 1f else 0.86f),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (ultraShort) 0.dp else 2.dp)) {
                Text(
                    text = stringResource(category.labelRes),
                    style = UiType.settingsNavTitle(scale).copy(
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    ),
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(subtitleRes),
                    style = UiType.settingsNavSub(scale),
                    color = when {
                        highlightSubtitle -> Palette.AccentBright
                        selected -> Palette.Text2
                        else -> Palette.Muted
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (showRedDot) {
                Box(
                    Modifier
                        .size(if (ultraShort) 11.dp else 13.dp)
                        .clip(CircleShape)
                        .background(Palette.UpdateDot.copy(alpha = 0.24f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(if (ultraShort) 7.dp else 8.dp)
                            .clip(CircleShape)
                            .background(Palette.UpdateDot),
                    )
                }
            }
        }
    }
}
