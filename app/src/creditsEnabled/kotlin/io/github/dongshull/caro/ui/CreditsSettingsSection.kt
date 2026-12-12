package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R

private const val UPSTREAM_REPO_URL = "https://github.com/GGBondLab/OpenHC"
private const val FORK_REPO_URL = "https://github.com/DongShull/CarO"
private const val LICENSE_URL = "https://github.com/GGBondLab/OpenHC/blob/main/LICENSE"

/**
 * 独立的「开源致谢与项目来历」设置页（位于侧边栏「诊断」下方）。
 * 仅在构建参数 `caro.includeCredits=true` 时编译进安装包。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CreditsSettingsSection() {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val noBrowser = stringResource(R.string.credits_no_browser)

    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp),
    ) {
        // 1. 致敬原作者与项目来历
        SettingsGroup(stringResource(R.string.credits_section_origin)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (compact) 16.dp else 22.dp, vertical = if (compact) 14.dp else 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        Glyphs.Heart,
                        contentDescription = null,
                        tint = Palette.Accent,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(Dimens.ChipRadius))
                            .background(Palette.Tint)
                            .padding(8.dp),
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.credits_origin_headline),
                            style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                            color = Palette.Text,
                        )
                        Text(
                            text = stringResource(R.string.credits_origin_author_line),
                            style = UiType.footer(compact),
                            color = Palette.Accent,
                        )
                    }
                    Text(
                        text = stringResource(R.string.credits_license_badge),
                        style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
                        color = Palette.Positive,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Palette.PositiveBackground)
                            .padding(horizontal = 10.dp, vertical = 3.dp),
                    )
                }

                Text(
                    text = stringResource(R.string.credits_origin_body_1),
                    style = UiType.rowDesc(compact),
                    color = Palette.Text2,
                )
                Text(
                    text = stringResource(R.string.credits_origin_body_2),
                    style = UiType.rowDesc(compact),
                    color = Palette.Text2,
                )
            }
        }

        // 2. 致谢 DiPlay（CarPlay 协议引擎）
        SettingsGroup(stringResource(R.string.credits_section_diplay)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (compact) 16.dp else 22.dp, vertical = if (compact) 14.dp else 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        Glyphs.CarLink,
                        contentDescription = null,
                        tint = Palette.Accent,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(Dimens.ChipRadius))
                            .background(Palette.Tint)
                            .padding(8.dp),
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.credits_diplay_headline),
                            style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                            color = Palette.Text,
                        )
                        Text(
                            text = stringResource(R.string.credits_diplay_author_line),
                            style = UiType.footer(compact),
                            color = Palette.Accent,
                        )
                    }
                    Text(
                        text = stringResource(R.string.credits_license_badge),
                        style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
                        color = Palette.Positive,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Palette.PositiveBackground)
                            .padding(horizontal = 10.dp, vertical = 3.dp),
                    )
                }

                Text(
                    text = stringResource(R.string.credits_diplay_body_1),
                    style = UiType.rowDesc(compact),
                    color = Palette.Text2,
                )
                Text(
                    text = stringResource(R.string.credits_diplay_body_2),
                    style = UiType.rowDesc(compact),
                    color = Palette.Text2,
                )
            }
        }

        // 3. 二次开发说明与开源原则
        SettingsGroup(stringResource(R.string.credits_section_principles)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (compact) 16.dp else 22.dp, vertical = if (compact) 14.dp else 18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CreditsBullet(
                    title = stringResource(R.string.credits_point_attribution_title),
                    body = stringResource(R.string.credits_point_attribution_body),
                    compact = compact,
                )
                CreditsBullet(
                    title = stringResource(R.string.credits_point_upstream_title),
                    body = stringResource(R.string.credits_point_upstream_body),
                    compact = compact,
                )
                CreditsBullet(
                    title = stringResource(R.string.credits_point_noncommercial_title),
                    body = stringResource(R.string.credits_point_noncommercial_body),
                    compact = compact,
                )

                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ActionButton(
                        text = stringResource(R.string.credits_action_upstream),
                        kind = ActionKind.PRIMARY,
                        onClick = { openExternalUrl(context, UPSTREAM_REPO_URL, noBrowser) },
                    )
                    ActionButton(
                        text = stringResource(R.string.credits_action_fork),
                        onClick = { openExternalUrl(context, FORK_REPO_URL, noBrowser) },
                    )
                    ActionButton(
                        text = stringResource(R.string.credits_action_license),
                        onClick = { openExternalUrl(context, LICENSE_URL, noBrowser) },
                    )
                }
            }
        }
    }
}

@Composable
private fun CreditsBullet(
    title: String,
    body: String,
    compact: Boolean,
) {
    val shape = RoundedCornerShape(Dimens.RadiusMd)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Palette.CardElevated)
            .border(1.dp, Palette.CardBorder, shape)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = title,
            style = UiType.rowSummary(compact).copy(fontWeight = FontWeight.SemiBold),
            color = Palette.Text,
        )
        Text(
            text = body,
            style = UiType.footer(compact),
            color = Palette.Text2,
        )
    }
}

private fun openExternalUrl(context: Context, url: String, fallbackMessage: String) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, fallbackMessage, Toast.LENGTH_LONG).show()
    }
}
