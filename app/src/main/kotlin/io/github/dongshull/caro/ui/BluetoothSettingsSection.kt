package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.adb.AdbDeviceAutoReader
import io.github.dongshull.caro.connection.BluetoothAddressPolicy
import io.github.dongshull.caro.connection.BluetoothSource
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.wifi.AdbSwitchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「连接方式」组里的车机蓝牙地址：一行「车机蓝牙地址 [当前地址 ›]」，说明里写来源；点它在下面展开手动填写（保存、清除）。
 * 没取到地址时一进来就是展开的。
 *
 * 兼容无触屏电视 / 遥控器方向键：拦截输入框吞掉的上下键与输入法「完成」，把焦点直接交给「保存 / 清除」按钮。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BluetoothAddressSection(settings: AppSettings, systemBluetoothAddress: String?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val savedManual = observePreference(settings.preferenceStore) { settings.manualBluetoothAddress }
    var manualText by rememberSaveable { mutableStateOf(savedManual ?: "") }
    val current = BluetoothAddressPolicy.choose(systemBluetoothAddress, savedManual)
    var editing by rememberSaveable { mutableStateOf(current.source == BluetoothSource.UNAVAILABLE) }
    var autoReading by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    // 一旦后台本机 ADB 自动读取到真实蓝牙地址，立即收起手动输入框。
    LaunchedEffect(systemBluetoothAddress) {
        if (systemBluetoothAddress != null && savedManual == null) {
            editing = false
        }
    }
    // 缺失蓝牙地址时进入设置页自动静默探测一次（不弹窗）。
    if (LocalSettingsQuery.current.isBlank()) LaunchedEffect(systemBluetoothAddress == null) {
        if (systemBluetoothAddress == null) {
            withContext(Dispatchers.IO) {
                AdbDeviceAutoReader.probeBluetoothAddressSync(context, "设置页进入")
            }
        }
    }

    val address = current.address
    ValueRow(
        title = stringResource(R.string.settings_bt),
        summary = stringResource(R.string.settings_bt_summary),
        value = address ?: stringResource(R.string.settings_bt_value_missing),
        description = when (current.source) {
            BluetoothSource.SYSTEM_PROPERTY -> stringResource(R.string.settings_bt_current_property, address ?: "")
            BluetoothSource.MANUAL -> stringResource(R.string.settings_bt_current_manual, address ?: "")
            BluetoothSource.UNAVAILABLE -> stringResource(R.string.settings_bt_current_unavailable)
        } + "\n" + stringResource(R.string.settings_bt_hint),
        valueColor = if (address == null) Palette.Warn else Palette.Text2,
        monospace = address != null,
        iconSpec = SettingsItemSpec.BLUETOOTH_ADDRESS,
    ) { editing = !editing }
    if (!editing) return

    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val fieldFocus = remember { FocusRequester() }
    val saveFocus = remember { FocusRequester() }
    val clearFocus = remember { FocusRequester() }

    GroupRow(spacing = 8.dp) {
        val normalized = BluetoothAddressPolicy.normalize(manualText)
        val invalid = manualText.isNotBlank() && normalized == null
        val canSave = normalized != null && normalized != savedManual
        val canClear = savedManual != null || manualText.isNotEmpty()
        val savedMessage = normalized?.let { stringResource(R.string.settings_bt_saved, it) }
        val clearedMessage = stringResource(R.string.settings_bt_cleared)

        val moveOutDown = {
            keyboardController?.hide()
            val moved = when {
                canSave -> runCatching { saveFocus.requestFocus(); true }.onFailure { android.util.Log.w("CarO-Focus", "方向键焦点移动失败", it) }.getOrDefault(false)
                canClear -> runCatching { clearFocus.requestFocus(); true }.onFailure { android.util.Log.w("CarO-Focus", "方向键焦点移动失败", it) }.getOrDefault(false)
                else -> false
            }
            if (!moved) focusManager.moveFocus(FocusDirection.Down)
        }

        OutlinedTextField(
            value = manualText,
            onValueChange = {
                manualText = it
                feedback = null
            },
            label = { Text(stringResource(R.string.settings_bt_manual_label)) },
            isError = invalid,
            supportingText = if (invalid) {
                { Text(stringResource(R.string.settings_bt_invalid)) }
            } else {
                null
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
                .focusProperties {
                    down = when {
                        canSave -> saveFocus
                        canClear -> clearFocus
                        else -> FocusRequester.Default
                    }
                }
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
        val noSettingsMsg = stringResource(R.string.settings_bt_no_system_settings)
        val autoReadAdbOff = stringResource(R.string.settings_bt_auto_read_adb_off)
        val autoReadNeedAuth = stringResource(R.string.settings_bt_auto_read_need_auth)
        val autoReadUnavailable = stringResource(R.string.settings_bt_auto_read_unavailable)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (systemBluetoothAddress == null) {
                ActionButton(
                    stringResource(if (autoReading) R.string.settings_bt_auto_reading else R.string.settings_bt_auto_read_btn),
                    onClick = {
                        if (autoReading) return@ActionButton
                        autoReading = true
                        feedback = null
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                AdbDeviceAutoReader.probeBluetoothAddressSync(context, "用户手动自动读取")
                            }
                            when (result.outcome) {
                                AdbDeviceAutoReader.Outcome.FOUND -> {
                                    autoReading = false
                                    val found = result.address.orEmpty()
                                    val okMsg = context.getString(R.string.settings_bt_auto_read_ok, found)
                                    feedback = okMsg to true
                                    Toast.makeText(context, okMsg, Toast.LENGTH_SHORT).show()
                                }
                                AdbDeviceAutoReader.Outcome.NOT_APPROVED -> {
                                    feedback = autoReadNeedAuth to false
                                    val adbMgr = (context.applicationContext as? CaroApp)?.localAdbManager
                                    if (adbMgr != null) {
                                        adbMgr.requestAuthorization(reason = "自动读取车机蓝牙地址") { authRes, _ ->
                                            scope.launch {
                                                if (authRes == AdbSwitchResult.DONE) {
                                                    val retry = withContext(Dispatchers.IO) {
                                                        AdbDeviceAutoReader.probeBluetoothAddressSync(context, "授权后自动读取")
                                                    }
                                                    if (retry.outcome == AdbDeviceAutoReader.Outcome.FOUND) {
                                                        val okMsg = context.getString(R.string.settings_bt_auto_read_ok, retry.address.orEmpty())
                                                        feedback = okMsg to true
                                                        Toast.makeText(context, okMsg, Toast.LENGTH_SHORT).show()
                                                    } else {
                                                        feedback = autoReadUnavailable to false
                                                    }
                                                } else if (authRes == AdbSwitchResult.ADB_OFF) {
                                                    feedback = autoReadAdbOff to false
                                                } else {
                                                    feedback = autoReadUnavailable to false
                                                }
                                                autoReading = false
                                            }
                                        }
                                    } else {
                                        autoReading = false
                                    }
                                }
                                AdbDeviceAutoReader.Outcome.ADB_OFF -> {
                                    autoReading = false
                                    feedback = autoReadAdbOff to false
                                }
                                else -> {
                                    autoReading = false
                                    feedback = autoReadUnavailable to false
                                }
                            }
                        }
                    },
                    kind = ActionKind.PRIMARY,
                    enabled = !autoReading,
                )
            }
            ActionButton(
                stringResource(R.string.action_save),
                onClick = {
                    settings.manualBluetoothAddress = normalized

                    manualText = normalized ?: ""
                    feedback = savedMessage?.let { it to true }
                    runCatching { clearFocus.requestFocus() }.onFailure { android.util.Log.w("CarO-Focus", "方向键焦点移动失败", it) }
                },
                modifier = Modifier
                    .focusRequester(saveFocus)
                    .focusProperties {
                        up = fieldFocus
                        if (canClear) right = clearFocus
                    },
                kind = if (systemBluetoothAddress == null) ActionKind.NORMAL else ActionKind.PRIMARY,
                enabled = canSave,
            )
            ActionButton(
                stringResource(R.string.action_clear),
                onClick = {
                    settings.manualBluetoothAddress = null

                    manualText = ""
                    feedback = clearedMessage to false
                    runCatching { fieldFocus.requestFocus() }.onFailure { android.util.Log.w("CarO-Focus", "方向键焦点移动失败", it) }
                },
                modifier = Modifier
                    .focusRequester(clearFocus)
                    .focusProperties {
                        up = fieldFocus
                        if (canSave) left = saveFocus
                    },
                enabled = canClear,
            )
            if (systemBluetoothAddress == null) {
                ActionButton(
                    stringResource(R.string.settings_bt_open_system),
                    onClick = {
                        val intents = listOf(
                            Intent(Settings.ACTION_DEVICE_INFO_SETTINGS),
                            Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                        )
                        val opened = intents.any { intent ->
                            try {
                                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                true
                            } catch (_: ActivityNotFoundException) {
                                false
                            } catch (_: SecurityException) {
                                false
                            }
                        }
                        if (!opened) Toast.makeText(context, noSettingsMsg, Toast.LENGTH_LONG).show()
                    },
                )
            }
        }
        feedback?.let { (text, positive) ->
            RowDescription(text, color = if (positive) Palette.Positive else Palette.Muted)
        }
    }
}
