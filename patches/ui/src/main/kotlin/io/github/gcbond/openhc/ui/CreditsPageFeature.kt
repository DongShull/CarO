package io.github.gcbond.openhc.ui

import androidx.compose.runtime.Composable
import io.github.gcbond.openhc.host.R

/**
 * 打包开关（开启态）：由 Gradle `openhc.includeCredits=true` 编入安装包，
 * 在设置页「诊断」下方提供独立的「开源致谢」页面。
 */
internal object CreditsPageFeature {
    const val ENABLED: Boolean = true
    val labelRes: Int = R.string.settings_group_credits
    val subtitleRes: Int = R.string.settings_subtitle_credits

    @Composable
    fun Content() {
        CreditsSettingsSection()
    }
}
