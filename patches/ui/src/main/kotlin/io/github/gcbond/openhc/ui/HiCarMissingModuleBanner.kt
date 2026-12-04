package io.github.gcbond.openhc.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gcbond.openhc.host.CarOHostLocator
import io.github.gcbond.openhc.host.HotPatchUiState
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 尚未下载 `hicar` 独立热更协议模块时，在首页 HiCar 卡片顶部展示的一键按需下载横幅。
 */
@Composable
internal fun HiCarMissingModuleBanner(
    onInstallHiCar: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val host = remember(context) { CarOHostLocator.hostOrNull(context) }
    val fallback = remember { MutableStateFlow(HotPatchUiState()) }
    val hp by (host?.hotPatch?.state ?: fallback).collectAsState()
    val downloading = hp.downloadingModule == "hicar"
    val pending = hp.modules.firstOrNull { it.module == "hicar" }?.pendingVersion != null || hp.pendingColdRestart

    CardBox(
        modifier = modifier.fillMaxWidth(),
        color = Palette.TileActive,
        border = Palette.TileActiveBorder,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            androidx.compose.foundation.layout.Column(
                Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = if (pending) "华为 HiCar 模块已下载就绪" else "尚未安装华为 HiCar 协议模块",
                    style = UiType.status,
                    color = Palette.Text,
                )
                Text(
                    text = when {
                        downloading -> "正在下载并校验 hicar 补丁包：${hp.downloadPercent}%"
                        pending -> "点击右侧「立即重启生效」即可激活华为 HiCar 有线与无线投屏"
                        else -> "超轻主壳不含协议本体，可按需一键下载华为 HiCar 模块（不影响已安装的 CarPlay 等其他协议）"
                    },
                    style = UiType.hint,
                    color = Palette.Muted,
                )
            }
            if (pending) {
                PillButton(
                    text = "立即重启生效",
                    onClick = { host?.hotPatch?.restartAppNow(context) },
                )
            } else {
                PillButton(
                    text = if (downloading) "下载中 ${hp.downloadPercent}%" else "下载 HiCar 模块",
                    onClick = { if (!downloading) onInstallHiCar() },
                )
            }
        }
    }
}
