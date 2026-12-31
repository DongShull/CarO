package org.caro.receiver.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.caro.receiver.IdentityLoader
import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.connection.ConnectionUiState
import org.caro.receiver.connection.Notice

/**
 * 安装包里的连接参数缺少或不能用时显示的首页提示。
 * 连接参数不进仓库，构建时打进安装包（见 app/build.gradle.kts），软件里没有地方填写。
 */
@Composable
internal fun identityHomeWarning(identity: IdentityLoader.Result): HomeWarning? {
    val text = when (identity) {
        is IdentityLoader.Result.Loaded -> return null
        IdentityLoader.Result.Missing -> stringResource(R.string.home_identity_missing)
        is IdentityLoader.Result.Invalid -> stringResource(R.string.home_identity_invalid, identity.reason)
    }
    return HomeWarning(text, title = stringResource(R.string.home_identity_title))
}

/**
 * 身份参数的状态由 [identityHomeWarning] 按当前结果显示，状态卡里不再重复。
 */
internal fun ConnectionUiState.withoutIdentityNotice(): ConnectionUiState =
    if (notice == Notice.IdentityMissing || notice is Notice.IdentityInvalid) copy(notice = null) else this
