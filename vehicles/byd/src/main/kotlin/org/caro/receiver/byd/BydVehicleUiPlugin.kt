package org.caro.receiver.byd

import org.caro.receiver.platform.log.BydResults

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.caro.receiver.platform.log.Log
import org.caro.receiver.projection.api.ProjectionToggleOption
import org.caro.receiver.platform.media.WheelAction
import org.caro.receiver.platform.media.WheelKey
import org.caro.receiver.platform.media.WheelKeyConfigSnapshot
import org.caro.receiver.platform.media.WheelKeyPreset
import org.caro.receiver.platform.vehicleui.VehicleBrandPresetInfo
import org.caro.receiver.platform.vehicleui.VehicleEntryIntents
import org.caro.receiver.platform.vehicleui.VehicleExtensionToggleGroup
import org.caro.receiver.platform.vehicleui.VehicleHomeBanner
import org.caro.receiver.platform.vehicleui.VehicleInstallerUi
import org.caro.receiver.platform.vehicleui.VehicleSettingsCategoryInfo
import org.caro.receiver.platform.vehicleui.VehicleUiHost
import org.caro.receiver.platform.vehicleui.VehicleUiPlugin
import org.caro.receiver.wifi.AdbSwitchResult
import org.caro.receiver.ui.ActionButton
import org.caro.receiver.ui.ActionKind
import org.caro.receiver.ui.AdbConfirmDialog
import org.caro.receiver.ui.BydAdbCheck
import org.caro.receiver.ui.BydAmapManualActions
import org.caro.receiver.ui.BydAmapYieldSwitches
import org.caro.receiver.ui.BydCallPopupSetting
import org.caro.receiver.ui.BydCarSettings
import org.caro.receiver.ui.BydClusterSongSetting
import org.caro.receiver.ui.BydLastResult
import org.caro.receiver.ui.DialogCard
import org.caro.receiver.ui.GroupRow
import org.caro.receiver.ui.RowHeader
import org.caro.receiver.ui.RowNote
import org.caro.receiver.ui.SettingsGroup
import org.caro.receiver.ui.SwitchRow
import com.shilapi.xcertplay.hud.BydNavigationOutputs
import com.shilapi.xcertplay.hud.BydOutputSettings
import org.caro.receiver.vehicle.byd.R as BydR
import org.caro.receiver.vehicle.api.SystemEntry

/** 比亚迪车型 UI/分类贡献：设置分类、启动维护、首页警告、安装权限、诊断能力与品牌预设都由本模块提供。 */
class BydVehicleUiPlugin : VehicleUiPlugin {
    override val vehicleId: String = BydVehicleProvider.id

    override val clusterSongToggleKey: String = "byd_cluster_song"

    override val adbRepairLogTag: String = "CarO-BydRepair"

    override val logProfileTagPrefixes: List<String> = listOf(
        "CarO-BydProbe", "CarO-BydSong", "CarO-BydYield", "CarO-BydCallPopup",
    )

    override fun onAppStart(context: Context) {
        BydBroadcastProbe.register(context, BydDeviceProbe.NAV)
        BydBroadcastProbe.register(context, "byd.intent.action.MEDIA_BUTTON")
        BydBroadcastProbe.register(context, "byd.intent.action.MEDIA_MODE")
        BydBootRepairController.checkAccess(context, false)
        BydDeviceProbe.bluetooth(context)
        BydDeviceProbe.navigation(context)
        BydDeviceProbe.listeners(context)
    }

    override fun onAppStop(context: Context) {
        BydBroadcastProbe.unregisterAll()
    }

    override fun settingsCategory(host: VehicleUiHost): VehicleSettingsCategoryInfo =
        VehicleSettingsCategoryInfo(
            id = vehicleId,
            title = host.context.getString(BydR.string.settings_group_byd),
            subtitle = host.context.getString(BydR.string.settings_subtitle_byd),
        )

    @Composable
    override fun SettingsCategoryContent(host: VehicleUiHost) {
        val context = LocalContext.current
        val outputs = (host.vehicle as? BydVehicle)?.outputs as? BydVehicleOutputs
        val callPopup = outputs?.callPopupShield?.available == true
        val clusterSong = outputs?.clusterSong != null
        val appYield = outputs?.appYield?.let { it.isAnyTargetInstalled || it.hasPendingRestore } == true
        val maintenance = host.vehicle.accessibility != null || host.vehicle.lifecycle?.autostartGuide != null
        SettingsGroup(context.getString(BydR.string.settings_group_byd)) {
            if (maintenance) {
                BydAdbCheck()
                BydCarSettings()
            }
            if (clusterSong) {
                BydClusterSongSetting(host)
                BydLastResult("仪表")
            }
            if (appYield) {
                BydAmapYieldSwitches(host)
                BydAmapManualActions(host)
                BydLastResult("高德")
            }
            if (callPopup) {
                BydCallPopupSetting(host)
                BydLastResult("来电浮窗")
            }
        }
    }

    override fun hasBootMaintenance(host: VehicleUiHost): Boolean = true

    @Composable
    override fun BootMaintenanceContent(host: VehicleUiHost, onRepaired: () -> Unit) {
        val context = LocalContext.current
        val autostart = remember(context) {
            host.vehicle.lifecycle?.autostartGuide?.let { VehicleEntryIntents.toIntent(it) }
        }
        if (autostart != null) {
            AutostartRow {
                val appDetails = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(android.net.Uri.fromParts("package", context.packageName, null))
                openFirst(context, listOf(autostart, appDetails))
            }
        }
        AdbRepairRow(onRepaired)
    }

    override fun homeBanner(
        host: VehicleUiHost,
        bootEnabled: Boolean,
        bootSeenSinceInstall: Boolean,
        appDetailsIntent: Intent,
    ): VehicleHomeBanner? {
        if (!bootEnabled || bootSeenSinceInstall) return null
        val guide = host.vehicle.lifecycle?.autostartGuide ?: return null
        val auto = VehicleEntryIntents.toIntent(guide)
        return VehicleHomeBanner(
            message = host.context.getString(BydR.string.home_banner_byd_autostart),
            actionLabel = host.context.getString(BydR.string.home_banner_byd_autostart_action),
            intents = listOf(auto, appDetailsIntent),
        )
    }

    override fun installerUi(host: VehicleUiHost): VehicleInstallerUi = VehicleInstallerUi(
        restrictedInstaller = true,
        permissionHint = host.context.getString(BydR.string.update_perm_byd_hint),
        dialogTip = host.context.getString(BydR.string.update_dialog_byd_tip),
    )

    override fun extensionToggleGroup(host: VehicleUiHost): VehicleExtensionToggleGroup =
        VehicleExtensionToggleGroup(
            title = host.context.getString(BydR.string.extensions_byd_group_title),
            summary = host.context.getString(BydR.string.extensions_byd_group_summary),
        )

    override fun extensionToggles(protocolId: String, host: VehicleUiHost): List<ProjectionToggleOption> {
        if (protocolId != "carplay") return emptyList()
        val app = host.context.applicationContext
        if (!BydOutputSettings.available(app)) return emptyList()
        return listOf(
            ProjectionToggleOption(
                id = TOGGLE_BYD_NAV_OUTPUT,
                title = "导航投射比亚迪 HUD 与仪表盘",
                summary = "同步 CarPlay 转向箭头图标、距离与路名（DiLink 4/5 免 ADB）",
                description = "开启后，使用苹果地图、高德等 CarPlay 导航时自动同步至比亚迪原车仪表与挡风玻璃 HUD（含完整转向图标），实时生效。",
                checked = BydOutputSettings.enabled(app),
                note = BydOutputSettings.receiverSummary(app),
                noteWarn = false,
                group = ProjectionToggleOption.GROUP_VEHICLE,
            ),
        )
    }

    override fun handleExtensionToggle(
        protocolId: String,
        toggleId: String,
        enabled: Boolean,
        host: VehicleUiHost,
    ): Boolean {
        if (protocolId != "carplay") return false
        val app = host.context.applicationContext
        return when (toggleId) {
            TOGGLE_BYD_NAV_OUTPUT -> {
                BydOutputSettings.setEnabled(app, enabled)
                BydNavigationOutputs.navigationOutputChanged(enabled)
                Log.i("CarO-CarPlay", "CarPlay 比亚迪 HUD/仪表导航输出设为：${if (enabled) "开" else "关"}")
                true
            }
            "byd_cluster_song" -> {
                BydOutputSettings.setClusterSong(app, enabled)
                BydNavigationOutputs.clusterSongChanged(enabled)
                Log.i("CarO-CarPlay", "CarPlay 比亚迪仪表歌名输出设为：${if (enabled) "开" else "关"}")
                true
            }
            else -> false
        }
    }

    override fun hasDiagnosticsCapabilities(host: VehicleUiHost): Boolean = true

    @Composable
    override fun DiagnosticsCapabilitiesContent(host: VehicleUiHost, onDismiss: () -> Unit) {
        DialogCard(
            title = "比亚迪能力检测",
            onDismiss = onDismiss,
            buttons = { ActionButton("关闭", onClick = onDismiss) },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "本机 ADB", "蓝牙名单", "仪表投屏", "HUD",
                    "com.example.amapservice", "com.byd.amapservice", "仪表",
                    "音乐卡片", "高德", "来电浮窗", "开机修复",
                ).forEach { BydLastResult(it) }
            }
        }
    }

    override val brandPresets: List<VehicleBrandPresetInfo> = listOf(
        VehicleBrandPresetInfo("byd_dynasty", "王朝", BydR.raw.caro_brand_icon_byd_dynasty),
        VehicleBrandPresetInfo("byd_ocean", "海洋", BydR.raw.caro_brand_icon_byd_ocean),
        VehicleBrandPresetInfo("byd_fangchengbao", "方程豹", BydR.raw.caro_brand_icon_byd_fangchengbao),
        VehicleBrandPresetInfo("byd_denza", "腾势", BydR.raw.caro_brand_icon_byd_denza),
        VehicleBrandPresetInfo("byd_yangwang", "仰望", BydR.raw.caro_brand_icon_byd_yangwang),
    )

    override val wheelPresets: List<WheelKeyPreset> = listOf(
        WheelKeyPreset(
            id = "byd_nav",
            title = "比亚迪投屏导航",
            summary = "音乐/双击小艺/通话 + 模式键回主页/融合桌面",
            detail = "投屏前台时模式键(289)回融合桌面/主页，单按语音留小迪、双击唤小艺，不抢占车机底栏返回键；可在下方改学任意方向盘键。",
            tag = "推荐",
            tagHighlight = true,
            config = WheelKeyConfigSnapshot(
                mediaKeysEnabled = true,
                voiceKeysEnabled = true,
                doublePressVoice = true,
                voiceLongPressOnly = false,
                blockCarVoiceDuringProjection = false,
                callKeysEnabled = true,
                starGestures = false,
                customBindings = mapOf(WheelAction.NAV_HOME to WheelKey(289)),
            ),
        ),
    )

    override fun fileManagerPackages(host: VehicleUiHost): List<String> = listOf(
        "com.byd.filemanager", "com.byd.filebrowser", "com.byd.file",
    )

    override fun recordMetric(context: Context, feature: String, result: String) {
        BydResults.record(context, feature, result)
    }

    @Composable
    private fun AutostartRow(onOpen: () -> Unit) {
        GroupRow {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RowHeader(
                    stringResource(BydR.string.settings_boot_byd_title),
                    stringResource(BydR.string.settings_boot_byd_note),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                ActionButton(stringResource(BydR.string.settings_boot_open_byd), kind = ActionKind.PRIMARY, onClick = onOpen)
            }
        }
    }

    @Composable
    private fun AdbRepairRow(onRepaired: () -> Unit) {
        val context = LocalContext.current
        val mainHandler = remember { Handler(Looper.getMainLooper()) }
        var running by remember { mutableStateOf(false) }
        var report by remember { mutableStateOf<BydBootRepairController.RepairReport?>(null) }
        val copiedTip = stringResource(BydR.string.settings_boot_adb_repair_copied)
        val noteText = report?.let { r ->
            when (r.access) {
                AdbSwitchResult.DONE -> r.detail
                AdbSwitchResult.ADB_OFF -> stringResource(BydR.string.settings_boot_adb_repair_off)
                AdbSwitchResult.NOT_APPROVED -> stringResource(BydR.string.settings_boot_adb_repair_not_approved)
                AdbSwitchResult.TLS_ONLY -> stringResource(BydR.string.settings_boot_adb_repair_tls_only)
                else -> stringResource(BydR.string.settings_boot_adb_repair_failed)
            }
        }
        val showCopy = report != null && report?.access != AdbSwitchResult.DONE
        GroupRow(spacing = 6.dp) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RowHeader(
                    title = stringResource(BydR.string.settings_boot_adb_repair_title),
                    help = null,
                    summary = stringResource(BydR.string.settings_boot_adb_repair_summary),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (showCopy) {
                        ActionButton(
                            stringResource(BydR.string.settings_boot_adb_repair_copy),
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(
                                    ClipData.newPlainText("CarO ADB", BydBootRepairController.manualShellCommand(context.packageName)),
                                )
                                Log.i("CarO-BydRepair", "手动电脑 ADB 命令已复制，执行结果未知")
                                Toast.makeText(context, copiedTip, Toast.LENGTH_SHORT).show()
                            },
                        )
                    }
                    ActionButton(
                        text = stringResource(
                            if (running) BydR.string.settings_boot_adb_repair_running else BydR.string.settings_boot_adb_repair_action,
                        ),
                        kind = ActionKind.NORMAL,
                        enabled = !running,
                        onClick = {
                            running = true
                            BydBootRepairController.runRepair(context) { res ->
                                mainHandler.post {
                                    running = false
                                    report = res
                                    if (res.access == AdbSwitchResult.DONE) onRepaired()
                                }
                            }
                        },
                    )
                }
            }
            if (!noteText.isNullOrBlank()) RowNote(noteText, warn = report?.allOk != true)
        }
        BydLastResult("开机修复")
    }

    private fun openFirst(context: Context, intents: List<Intent>) {
        val opened = intents.any { intent ->
            try {
                context.startActivity(intent)
                true
            } catch (_: android.content.ActivityNotFoundException) {
                false
            }
        }
        if (!opened) Toast.makeText(context, context.getString(org.caro.receiver.platform.R.string.settings_boot_no_settings_page), Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val TOGGLE_BYD_NAV_OUTPUT = "byd_nav_output"
    }

}
