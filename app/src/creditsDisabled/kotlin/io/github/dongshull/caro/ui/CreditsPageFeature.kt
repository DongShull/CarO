package io.github.dongshull.caro.ui

import androidx.compose.runtime.Composable

/**
 * 打包开关（关闭态）：当 GitHub Actions 传入 `openhc.includeCredits=false` 时编入此空壳，
 * 整个「开源致谢」页面与相关字符串资源不会被编译进 APK。
 */
internal object CreditsPageFeature {
    const val ENABLED: Boolean = false
    val labelRes: Int = 0
    val subtitleRes: Int = 0

    @Composable
    fun Content() = Unit
}
