package io.github.dongshull.caro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.IdentityLoader
import io.github.dongshull.caro.R
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.ModelIdPolicy

/**
 * 「连接」分类里的 ModelId 手动配置项（不新开页面、无内置预设列表）：
 * - 展示当前生效值与来源（设置 / 身份默认）；
 * - 展开后仅保留手填输入框（严格 8 位十六进制校验，不合法不保存并当场提示）与「恢复默认」按钮；
 * - 保存统一转为大写（与 [io.github.dongshull.caro.core.common.identity.HostIdentity.fullModel] 一致）；
 * - 保存后下次连接生效、已连接不断开。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModelIdSettingsSection(settings: AppSettings) {
    val context = LocalContext.current
    val defaultModelId = remember(context) {
        when (val loaded = IdentityLoader.load(context)) {
            is IdentityLoader.Result.Loaded -> loaded.assets.host.fullModel
            else -> null
        }
    }
    var savedOverride by remember { mutableStateOf(settings.modelIdOverride) }
    var inputText by remember { mutableStateOf(savedOverride) }
    var editing by rememberSaveable { mutableStateOf(false) }

    val effectiveValue = savedOverride.ifEmpty { defaultModelId ?: "未加载" }
    val effectiveSource = if (savedOverride.isNotEmpty()) ModelIdPolicy.SOURCE_SETTINGS else ModelIdPolicy.SOURCE_DEFAULT

    ValueRow(
        title = stringResource(R.string.settings_model_id),
        summary = "当前来源：$effectiveSource",
        value = effectiveValue,
        description = "当前生效：$effectiveValue（$effectiveSource）\n" +
            "保存后下次连接生效、已连接不断开；填不在白名单的值融合桌面可能黑屏。",
        valueColor = if (savedOverride.isNotEmpty()) Palette.Accent else Palette.Text,
        monospace = true,
    ) { editing = !editing }
    if (!editing) return

    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val fieldFocus = remember { FocusRequester() }
    val saveFocus = remember { FocusRequester() }
    val resetFocus = remember { FocusRequester() }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    GroupRow(spacing = 8.dp) {
        val trimmed = inputText.trim()
        val normalized = ModelIdPolicy.normalize(trimmed)
        val invalid = trimmed.isNotEmpty() && normalized == null
        val canReset = savedOverride.isNotEmpty() || inputText.isNotEmpty()

        val moveOutDown = {
            keyboardController?.hide()
            val moved = runCatching { saveFocus.requestFocus(); true }.getOrDefault(false)
            if (!moved) focusManager.moveFocus(FocusDirection.Down)
        }

        OutlinedTextField(
            value = inputText,
            onValueChange = {
                inputText = it
                feedback = null
            },
            label = { Text("手动填写 8 位十六进制 ModelId（0-9、A-F）") },
            placeholder = { Text(defaultModelId ?: "8 位十六进制（0-9、A-F）") },
            isError = invalid,
            supportingText = if (invalid) {
                { Text("格式不对：必须是 8 位十六进制字符（0-9、a-f、A-F），未保存") }
            } else {
                { Text("保存时统一转为大写（与身份资产 fullModel 格式一致）") }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { moveOutDown() }),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(fieldFocus)
                .focusProperties { down = saveFocus }
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionDown, Key.Tab -> {
                            moveOutDown()
                            true
                        }
                        Key.DirectionUp -> {
                            keyboardController?.hide()
                            focusManager.moveFocus(FocusDirection.Up)
                            true
                        }
                        else -> false
                    }
                },
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ActionButton(
                text = stringResource(R.string.action_save),
                onClick = {
                    val checked = ModelIdPolicy.normalize(inputText)
                    if (checked == null) {
                        feedback = "格式不合法：请输入 8 位十六进制（0-9、a-f、A-F），未保存" to false
                        return@ActionButton
                    }
                    val oldVal = savedOverride.ifEmpty { defaultModelId ?: "未加载" }
                    val oldSource = if (savedOverride.isNotEmpty()) ModelIdPolicy.SOURCE_SETTINGS else ModelIdPolicy.SOURCE_DEFAULT
                    settings.modelIdOverride = checked
                    savedOverride = checked
                    inputText = checked
                    Log.i(
                        "CarO-App",
                        "设置变更：ModelId 保存 $oldVal($oldSource) -> $checked(${ModelIdPolicy.SOURCE_SETTINGS})（下次连接生效）",
                    )
                    feedback = "已保存 ModelId：$checked（下次连接生效、已连接不断开）" to true
                    runCatching { resetFocus.requestFocus() }
                },
                modifier = Modifier
                    .focusRequester(saveFocus)
                    .focusProperties {
                        up = fieldFocus
                        if (canReset) right = resetFocus
                    },
                kind = ActionKind.PRIMARY,
                enabled = trimmed.isNotEmpty(),
            )
            ActionButton(
                text = "恢复默认",
                onClick = {
                    val oldVal = savedOverride.ifEmpty { defaultModelId ?: "未加载" }
                    val oldSource = if (savedOverride.isNotEmpty()) ModelIdPolicy.SOURCE_SETTINGS else ModelIdPolicy.SOURCE_DEFAULT
                    settings.modelIdOverride = ""
                    savedOverride = ""
                    inputText = ""
                    val restored = defaultModelId ?: "身份原值"
                    Log.i(
                        "CarO-App",
                        "设置变更：ModelId 恢复默认 $oldVal($oldSource) -> $restored(${ModelIdPolicy.SOURCE_DEFAULT})（下次连接生效）",
                    )
                    feedback = "已恢复身份默认：$restored（下次连接生效、已连接不断开）" to true
                    runCatching { fieldFocus.requestFocus() }
                },
                modifier = Modifier
                    .focusRequester(resetFocus)
                    .focusProperties {
                        up = fieldFocus
                        left = saveFocus
                    },
                enabled = canReset,
            )
        }
        feedback?.let { (text, positive) ->
            RowDescription(text, color = if (positive) Palette.Positive else Palette.Warn)
        }
    }
}
