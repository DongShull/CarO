package org.caro.receiver.platform.vehicleui

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import org.caro.receiver.projection.api.ProjectionToggleOption
import org.caro.receiver.vehicle.api.Vehicle
import org.caro.receiver.platform.log.Log
import org.caro.receiver.platform.media.WheelKeyPreset
import java.util.ServiceLoader

/** 运行时交给车型 UI 插件的宿主环境（底座上下文 + 当前车型实例 + 跨协议状态查询）。 */
data class VehicleUiHost(
    val context: Context,
    val vehicle: Vehicle,
    val isAnyProjectionActive: () -> Boolean = { false },
)

/** 车型在设置页贡献的一级分类（标题/副标题完全由车型模块提供，底座不内置任何车型文案）。 */
data class VehicleSettingsCategoryInfo(
    val id: String,
    val title: String,
    val subtitle: String,
)

/** 车型对系统安装权限流程的差异描述（如限制未知来源页的魔改系统）。 */
data class VehicleInstallerUi(
    val restrictedInstaller: Boolean = false,
    val permissionHint: String? = null,
    val permissionActionLabel: String? = null,
    val dialogTip: String? = null,
)

/** 协议扩展里「车型联动」开关分组标题/摘要（由车型模块按需提供，不做车型时底座用中性文案）。 */
data class VehicleExtensionToggleGroup(
    val title: String,
    val summary: String,
)

/** 首页车型自启横幅（文案与候选 Intent 由车型模块提供，底座只负责渲染与拉起）。 */
data class VehicleHomeBanner(
    val message: String,
    val actionLabel: String,
    val intents: List<Intent>,
)

/** 车型提供的品牌图标预设（原始 drawable 资源 ID 由车型模块自己的 R 提供）。 */
data class VehicleBrandPresetInfo(
    val id: String,
    val label: String,
    val rawRes: Int,
)

/**
 * 车型 UI / 分类贡献 SPI：放在 base/platform（安卓适配层），由 vehicles/<车型> 通过 ServiceLoader 提供。
 *
 * 底座不点名任何车型：启动认到哪个车型，就只加载并渲染该车型插件贡献的设置分类、启动维护行、
 * 首页提示、诊断能力、品牌预设等；未知/generic 设备没有插件，只剩通用设置。
 * 身份码、日志、上报等通用能力不依赖本插件的存在。
 */
interface VehicleUiPlugin {
    /** 对应车型 id（与 VehicleProvider.id 一致）；底座按当前车型 id 匹配插件。 */
    val vehicleId: String

    /** 应用启动或切换到该车型时车型自己的后台预热/探针注册（如私有广播接收器、设备能力探测）。 */
    fun onAppStart(context: Context) {}

    /** 切换离开该车型时的停止钩子（撤销 onAppStart 注册的广播/探针等）。 */
    fun onAppStop(context: Context) {}

    /** 仪表歌名联动开关对应的扩展协议开关键；返回 null 时底座用中性键。 */
    val clusterSongToggleKey: String? get() = null

    /** 车型 ADB 修复相关日志沿用的历史 tag；返回 null 时底座用中性 tag。 */
    val adbRepairLogTag: String? get() = null

    /** 首页自启警告横幅；没有车型差异/不需要提示时返回 null。 */
    fun homeBanner(
        host: VehicleUiHost,
        bootEnabled: Boolean,
        bootSeenSinceInstall: Boolean,
        appDetailsIntent: Intent,
    ): VehicleHomeBanner? = null

    /** 该车型在设置页的一级分类；返回 null 表示不贡献额外分类。 */
    fun settingsCategory(host: VehicleUiHost): VehicleSettingsCategoryInfo? = null

    @Composable
    fun SettingsCategoryContent(host: VehicleUiHost) {}

    /** 开机自启维护区是否由车型贡献额外行（例如放行入口、ADB 后台保活修复）。 */
    fun hasBootMaintenance(host: VehicleUiHost): Boolean = false

    @Composable
    fun BootMaintenanceContent(host: VehicleUiHost, onRepaired: () -> Unit) {}

    /** 首页自启警告横幅；没有车型差异时不渲染任何内容。 */
    @Composable
    fun HomeBannerContent(host: VehicleUiHost, bootEnabled: Boolean) {}

    /** 安装权限界面差异；返回 null 表示走通用安卓流程。 */
    fun installerUi(host: VehicleUiHost): VehicleInstallerUi? = null

    /** 协议扩展的车型联动开关分组标题/摘要；返回 null 时底座使用中性文案。 */
    fun extensionToggleGroup(host: VehicleUiHost): VehicleExtensionToggleGroup? = null

    /** 车型为某个扩展协议贡献的附加开关（例如车型专属 HUD / 仪表 / 通话通道开关）；无能力时返回空列表。 */
    fun extensionToggles(protocolId: String, host: VehicleUiHost): List<ProjectionToggleOption> = emptyList()

    /**
     * 处理车型贡献的扩展开关（含未显示但由底座同步的联动键，如仪表歌名键）。
     * 返回 true 表示该车型已接管此开关；返回 false 时由协议后端自行处理。
     */
    fun handleExtensionToggle(
        protocolId: String,
        toggleId: String,
        enabled: Boolean,
        host: VehicleUiHost,
    ): Boolean = false

    /** 诊断页是否有该车型专属的能力检测入口。 */
    fun hasDiagnosticsCapabilities(host: VehicleUiHost): Boolean = false

    @Composable
    fun DiagnosticsCapabilitiesContent(host: VehicleUiHost, onDismiss: () -> Unit) {}

    /** 该车型日志使用的 HiCar 标签前缀（只供日志分类过滤，不改日志 tag）。 */
    val logProfileTagPrefixes: List<String> get() = emptyList()

    /** 该车型在设置页提供的品牌图标预设（设置页按当前车型插件过滤展示）。 */
    val brandPresets: List<VehicleBrandPresetInfo> get() = emptyList()

    /** 该车型专属的方向盘预设（与通用预设合并展示；通用构建下不出现车型专属预设）。 */
    val wheelPresets: List<WheelKeyPreset> get() = emptyList()

    /** 该车型可打开的文件管理器包名候选（系统文件管理通用候选由底座补充）。 */
    fun fileManagerPackages(host: VehicleUiHost): List<String> = emptyList()

    /** 底座协议层记录车型诊断结果（如 HiCar 514/535、仪表、高德等）；不改日志 tag/偏好文件名。 */
    fun recordMetric(context: Context, feature: String, result: String) {}
}

/** 通过 ServiceLoader 发现编入安装包的车型 UI 插件。 */
object VehicleUiPlugins {
    private const val TAG = "CarO-App"

    private val plugins: List<VehicleUiPlugin> by lazy {
        val out = mutableListOf<VehicleUiPlugin>()
        val iterator = runCatching {
            ServiceLoader.load(VehicleUiPlugin::class.java, VehicleUiPlugin::class.java.classLoader).iterator()
        }.onFailure {
            Log.w(TAG, "车型 UI 插件枚举失败，按无车型插件处理：${it.javaClass.simpleName}")
        }.getOrNull()
        if (iterator != null) {
            while (true) {
                val hasNext = try {
                    iterator.hasNext()
                } catch (e: Throwable) {
                    Log.w(TAG, "车型 UI 插件列表枚举异常，停止继续发现：${e.javaClass.simpleName}")
                    break
                }
                if (!hasNext) break
                val plugin = try {
                    iterator.next()
                } catch (e: Throwable) {
                    Log.w(TAG, "车型 UI 插件构造失败，已跳过并保持其它插件可用：${e.javaClass.simpleName}")
                    continue
                }
                if (plugin.vehicleId.isNotBlank()) out += plugin
            }
        }
        out
    }

    /** 当前生效的车型 id；由底座运行时在选出车型/手动切换时写入。 */
    @Volatile
    private var activeVehicleId: String? = null

    fun setActiveVehicle(vehicleId: String?) {
        activeVehicleId = vehicleId?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun activeVehicleId(): String? = activeVehicleId

    /** 当前车型对应的 UI 插件；当前车型是 generic 或还没选定时为 null。 */
    fun activePlugin(): VehicleUiPlugin? = activePluginOf(activeVehicleId, plugins)

    fun forVehicle(vehicleId: String): VehicleUiPlugin? =
        plugins.firstOrNull { it.vehicleId == vehicleId }

    fun all(): List<VehicleUiPlugin> = plugins
}

/** 纯选择规则：只有当前生效车型 id 与插件声明的车型 id 一致时才启用该插件；generic/未选定时为 null。 */
internal fun activePluginOf(vehicleId: String?, plugins: List<VehicleUiPlugin>): VehicleUiPlugin? {
    val wanted = vehicleId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return plugins.firstOrNull { it.vehicleId == wanted }
}
