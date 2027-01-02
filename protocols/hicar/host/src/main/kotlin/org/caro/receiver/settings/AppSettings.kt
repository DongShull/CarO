package org.caro.receiver.settings

import org.caro.receiver.core.dmsdp.IndependentLayout

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableIntStateOf
import org.caro.receiver.platform.log.Log
import androidx.core.content.edit
import org.caro.receiver.connection.BluetoothAddressPolicy
import org.caro.receiver.connection.BluetoothSource
import org.caro.receiver.connection.DisplayPlan
import org.caro.receiver.connection.DisplayArea
import org.caro.receiver.connection.ProjectionDpi
import java.security.SecureRandom
import org.caro.receiver.core.session.DesktopMode
import org.caro.receiver.core.session.DesktopSession
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * 应用设置（SharedPreferences）。连接相关的几项在下一次连接开始时读。任意线程可读写。
 */
@Stable
class AppSettings(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** HiCar 桌面三态档位（经典/融合/镜像），默认经典；首次升级时兼容迁移旧布尔键 hicar_mirror_desktop。 */
    var desktopMode: DesktopMode
        get() {
            val saved = prefs.getString(KEY_DESKTOP_MODE, null)
            if (saved != null) return DesktopMode.fromKey(saved) ?: DesktopMode.CLASSIC
            return if (prefs.getBoolean(KEY_MIRROR_DESKTOP, false)) DesktopMode.MIRROR else DesktopMode.CLASSIC
        }
        set(value) {
            prefs.edit {
                putString(KEY_DESKTOP_MODE, value.key)
                putBoolean(KEY_MIRROR_DESKTOP, value == DesktopMode.MIRROR)
            }
            _meta514RequestMaskState.value = resolveMeta514RequestMask(value).mask
        }

    var expandIndependent: Boolean
        get() = prefs.getBoolean("expand_independent", true)
        set(value) = prefs.edit { putBoolean("expand_independent", value) }

    var independentLayout: IndependentLayout
        get() = IndependentLayout.entries.firstOrNull { it.name == prefs.getString("independent_layout", null) }
            ?: IndependentLayout.STANDARD
        set(value) = prefs.edit { putString("independent_layout", value.name) }

    /** 兼容旧布尔读写：映射到 [desktopMode] 的镜像档与经典档。 */
    var mirrorDesktop: Boolean
        get() = desktopMode == DesktopMode.MIRROR
        set(value) {
            desktopMode = if (value) DesktopMode.MIRROR else DesktopMode.CLASSIC
        }

    /** 仅融合档生效，控制握手中 ENABLE_INTEGRATION 的布尔字符串值，默认开启。 */
    var fusionEnableIntegration: Boolean
        get() = prefs.getBoolean(KEY_FUSION_ENABLE_INTEGRATION, true)
        set(value) = prefs.edit { putBoolean(KEY_FUSION_ENABLE_INTEGRATION, value) }

    /** 融合档默认走单桌面（保留手机官方「智慧桌面」图标，可一键零重连切回经典智慧桌面）。 */
    var fusionOnly: Boolean
        get() = prefs.getBoolean(KEY_FUSION_ONLY, true)
        set(value) = prefs.edit { putBoolean(KEY_FUSION_ONLY, value) }

    var fusionAppOrder: List<String>
        get() = runCatching {
            Json.parseToJsonElement(prefs.getString(KEY_FUSION_APP_ORDER, null) ?: "[]")
                .jsonArray.map { it.jsonPrimitive.content }.filter { it.isNotBlank() }.distinct()
        }.getOrDefault(emptyList())
        set(value) = prefs.edit {
            putString(KEY_FUSION_APP_ORDER, JsonArray(value.distinct().map { JsonPrimitive(it) }).toString())
        }

    // 多个连接入口共享同一偏好文件。只在首次读取时换算旧档位，保留原键供镜像使用。
    fun fusionDpiForConnection(): Int = synchronized(prefs) {
        val values = prefs.all
        val saved = values[KEY_FUSION_DPI]
        if (saved is Int && saved == ProjectionDpi.normalize(saved)) return saved
        // 标准档可能从未写入。升级时沿用经典画面大小，新安装使用共享默认值。
        val upgraded = saved !is Int && runCatching {
            val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            info.lastUpdateTime > info.firstInstallTime
        }.getOrDefault(false)
        val dpi = ProjectionDpi.initial(saved, desktopMode, values[KEY_UI_SCALE], upgraded) {
            DisplayArea.screenFor(appContext, fullScreen)
        }
        prefs.edit { putInt(KEY_FUSION_DPI, dpi) }
        dpi
    }

    private val projectionDpi by lazy { mutableIntStateOf(fusionDpiForConnection()) }
    var fusionDpi: Int
        get() = projectionDpi.intValue
        set(value) {
            val next = ProjectionDpi.normalize(value)
            if (next == fusionDpi) return
            synchronized(prefs) { prefs.edit { putInt(KEY_FUSION_DPI, next) } }
            projectionDpi.intValue = next
        }

    // 设置页和融合页共享 Activity 的 AppSettings。首次使用时读取，滑动即时通知 Compose。
    private val gridColumns by lazy {
        mutableIntStateOf(prefs.getInt(KEY_FUSION_GRID_COLUMNS, DEFAULT_FUSION_COLUMNS).coerceIn(3, 10))
    }
    private val iconSize by lazy {
        mutableIntStateOf(prefs.getInt(KEY_FUSION_ICON_SIZE, DEFAULT_FUSION_ICON_DP).coerceIn(48, 160))
    }

    var fusionGridColumns: Int
        get() = gridColumns.intValue
        set(value) {
            val next = value.coerceIn(3, 10)
            Log.i("CarO-HiCarCaps", "融合列数 $fusionGridColumns → $next")
            prefs.edit { putInt(KEY_FUSION_GRID_COLUMNS, next) }
            gridColumns.intValue = next
        }

    var fusionIconSizeDp: Int
        get() = iconSize.intValue
        set(value) {
            val next = value.coerceIn(48, 160)
            Log.i("CarO-HiCarCaps", "融合图标 $fusionIconSizeDp → ${next}dp")
            prefs.edit { putInt(KEY_FUSION_ICON_SIZE, next) }
            iconSize.intValue = next
        }

    private fun maskKey(mode: DesktopMode) = "${KEY_META_514_MASK}_${mode.key}"

    // 旧版只有一个手动配置，归入升级时选中的桌面，避免融合档的 63 带到经典档。
    init {
        if (prefs.contains(KEY_META_514_MASK)) synchronized(prefs) {
            val old = prefs.all[KEY_META_514_MASK]
            val key = maskKey(desktopMode)
            prefs.edit {
                if (!prefs.contains(key) && old is Int && validMask(old)) putInt(key, old)
                remove(KEY_META_514_MASK)
            }
        }
    }

    private fun validMask(value: Int) = value == META_514_MASK_MEDIA_ONLY || value == META_514_MASK_ALL

    data class Meta514MaskConfig(val mask: Int, val source: String)

    fun resolveMeta514RequestMask(mode: DesktopMode = desktopMode): Meta514MaskConfig {
        val fallback = if (mode == DesktopMode.FUSION) META_514_MASK_ALL else META_514_MASK_MEDIA_ONLY
        val raw = prefs.all[maskKey(mode)]
        if (raw is Int && validMask(raw)) return Meta514MaskConfig(raw, "${mode.label}配置")
        if (raw != null) Log.w("CarO-HiCarCaps", "514 mask config invalid value=$raw fallback=$fallback")
        return Meta514MaskConfig(fallback, "${mode.label}默认")
    }

    /** 按桌面分别保存手动选择，下次连接生效。 */
    var meta514RequestMask: Int
        get() = resolveMeta514RequestMask().mask.also { _meta514RequestMaskState.value = it }
        set(value) {
            val mode = desktopMode
            val key = maskKey(mode)
            prefs.edit {
                if (validMask(value)) putInt(key, value) else remove(key)
            }
            val mask = resolveMeta514RequestMask(mode).mask
            Log.i("CarO-HiCarCaps", "[点击] 华为HiCar规范 ${mode.label} 514 掩码保存为 $mask（下次连接生效）")
            _meta514RequestMaskState.value = mask
        }

    /** 一期探针：仅经典档生效，连接就绪后额外发一包 528 请求验证手机是否回应用列表，默认关。 */
    var classicAppsListProbe: Boolean
        get() = prefs.getBoolean(KEY_CLASSIC_APPS_LIST_PROBE, false)
        set(value) = prefs.edit { putBoolean(KEY_CLASSIC_APPS_LIST_PROBE, value) }

    fun rememberedDesktop(mac: String): Int? =
        prefs.getInt("hicar_desktop_$mac", 0).takeIf { it == 2 || it == 3 }

    fun rememberDesktop(mac: String, current: Int) {
        prefs.edit { putInt("hicar_desktop_$mac", current) }
    }

    /** 声明给手机的帧率；0 表示按屏幕刷新率。 */
    var fps: Int
        get() = prefs.getInt(KEY_FPS, 0).coerceAtLeast(0)
        set(value) = prefs.edit { putInt(KEY_FPS, value.coerceAtLeast(0)) }

    /** 「界面大小」：声明给手机的 DPI 按这个百分比缩小，只认设置页列出的档位，别的值按默认。下次连接生效。 */
    var uiScalePercent: Int
        get() = (prefs.all[KEY_UI_SCALE] as? Int)?.takeIf { it in DisplayPlan.UI_SCALE_CHOICES }
            ?: DisplayPlan.DEFAULT_UI_SCALE
        set(value) = prefs.edit { putInt(KEY_UI_SCALE, value) }

    /**
     * 有线用的本机固定蓝牙地址（系统里读不到、也没手填时用，见 [BluetoothSource.GENERATED]）：第一次要用时生成并存下，
     * 之后一直不变。
     */
    @Synchronized
    fun generatedBluetoothAddress(): String = resolveOrGenerateBluetoothAddress(
        read = { prefs.getString(KEY_GENERATED_BT, null) },
        write = { address -> prefs.edit(commit = true) { putString(KEY_GENERATED_BT, address) } },
    )

    /** 用户手填的车机蓝牙地址（原样保存，用的时候再校验）；没填为 null。 */
    var manualBluetoothAddress: String?
        get() = prefs.getString(KEY_MANUAL_BT, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit {
            if (value.isNullOrBlank()) remove(KEY_MANUAL_BT) else putString(KEY_MANUAL_BT, value.trim())
        }

    /**
     * 应用被「设备接入」拉起过：用户在系统框里同意过用本应用打开手机（勾了「默认」之后系统会自动授权）。
     * 这之后（「插线时不再弹窗」开着时）有线会话先等一会儿看系统会不会自动授权，再自己弹授权框，免掉一个多余的框。
     */
    var usbAttachAccepted: Boolean
        get() = prefs.getBoolean(KEY_USB_ATTACH_ACCEPTED, false)
        set(value) = prefs.edit { putBoolean(KEY_USB_ATTACH_ACCEPTED, value) }

    /**
     * 「全屏显示」：开（默认）时投屏藏起状态栏和底部导航栏、铺满整屏；关时保留底部导航栏，画面让出它的位置，
     * 声明给手机的尺寸也随之变小。下次连接生效。
     */
    var fullScreen: Boolean
        get() = prefs.getBoolean(KEY_FULL_SCREEN, true)
        set(value) = prefs.edit { putBoolean(KEY_FULL_SCREEN, value) }

    /** 界面主题模式：自动（按定位/时区太阳起落切换，默认）、浅色、深色。 */
    var themeMode: Int
        get() {
            if (prefs.contains(KEY_THEME_MODE)) {
                val mode = prefs.getInt(KEY_THEME_MODE, THEME_AUTO)
                if (mode in THEME_AUTO..THEME_DARK) return mode
            }
            if (prefs.contains(KEY_DARK_THEME)) {
                return if (prefs.getBoolean(KEY_DARK_THEME, true)) THEME_DARK else THEME_LIGHT
            }
            return THEME_AUTO
        }
        set(value) = prefs.edit { putInt(KEY_THEME_MODE, value.coerceIn(THEME_AUTO, THEME_DARK)) }

    /** 最近一次读到的定位坐标缓存（用于自动昼夜在无实时 GPS 锁定时维持本地日出日落精度）。 */
    var cachedLocation: SolarThemeCalculator.GeoPoint?
        get() {
            if (!prefs.contains(KEY_LAST_LAT_BITS) || !prefs.contains(KEY_LAST_LON_BITS)) return null
            val lat = Double.fromBits(prefs.getLong(KEY_LAST_LAT_BITS, 0L))
            val lon = Double.fromBits(prefs.getLong(KEY_LAST_LON_BITS, 0L))
            return if (SolarThemeCalculator.isValidCoordinate(lat, lon)) {
                SolarThemeCalculator.GeoPoint(lat, lon)
            } else {
                null
            }
        }
        set(value) = prefs.edit {
            if (value == null || !SolarThemeCalculator.isValidCoordinate(value.latitude, value.longitude)) {
                remove(KEY_LAST_LAT_BITS)
                remove(KEY_LAST_LON_BITS)
            } else {
                putLong(KEY_LAST_LAT_BITS, value.latitude.toRawBits())
                putLong(KEY_LAST_LON_BITS, value.longitude.toRawBits())
            }
        }

    /**
     * 按当前主题模式算出此刻该用深色还是浅色：
     * 自动模式优先跟随车机系统昼夜（[carSystemNight] 为 true 时如钻隧道/开大灯立即切深色；
     * 若车机支持实时切换且主动报白天，也跟随切浅色）；老车机未驱动 uiMode 时自动按定位/时区太阳起落切换。
     */
    fun resolveDark(context: Context, carSystemNight: Boolean? = null): Boolean = when (themeMode) {
        THEME_LIGHT -> false
        THEME_DARK -> true
        else -> when {
            carSystemNight != null -> carSystemNight
            (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES -> true
            else -> resolveSolar(context).isNight
        }
    }

    /** 计算当前设备对应的太阳起落状态（含日出/日落时间与坐标来源）。 */
    fun resolveSolar(context: Context): SolarThemeCalculator.SolarSnapshot =
        SolarThemeResolver.resolve(context, this)

    /** 兼容旧字段：直接读写深浅色时同步更新 [themeMode]。 */
    var darkTheme: Boolean
        get() = themeMode != THEME_LIGHT
        set(value) {
            themeMode = if (value) THEME_DARK else THEME_LIGHT
            prefs.edit { putBoolean(KEY_DARK_THEME, value) }
        }

    /** 安卓 13 起的通知权限问过一次了（拒绝了也不再追问）。 */
    var notificationPermissionAsked: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_NOTIFICATION_ASKED, value) }

    /** 首次启动「车机功能授权检测」弹窗是否已展示过（用户可在设置页随时重新打开检测）。 */
    var authGuideShown: Boolean
        get() = prefs.getBoolean(KEY_AUTH_GUIDE_SHOWN, false)
        set(value) = prefs.edit { putBoolean(KEY_AUTH_GUIDE_SHOWN, value) }

    /** 启动 CarO 首页时默认选中的投屏协议 id（默认 `hicar`，扩展协议禁用或被切割时自动回落到华为 HiCar）。 */
    var defaultProtocolId: String
        get() = prefs.getString(KEY_DEFAULT_PROTOCOL, DEFAULT_PROTOCOL_HICAR)?.takeIf { it.isNotBlank() } ?: DEFAULT_PROTOCOL_HICAR
        set(value) = prefs.edit { putString(KEY_DEFAULT_PROTOCOL, value.ifBlank { DEFAULT_PROTOCOL_HICAR }) }

    /**
     * 车型手动指定：空串 = 不指定，启动时按车机指纹自动选（默认）；也可以填某个车型的 id（例如 `byd`）或 `generic`。
     * 只有对应车型模块编进包里才生效，没编入时退回指纹并在启动日志里写明。改了要重启应用才生效。
     */
    var vehicleOverride: String
        get() = prefs.getString(KEY_VEHICLE_OVERRIDE, "")?.trim() ?: ""
        set(value) = prefs.edit { putString(KEY_VEHICLE_OVERRIDE, value.trim()) }

    /** 诊断日志关键信息脱敏开关（默认开：遮蔽 MAC、IP、SSID、密钥、序列号等；关闭时查看/导出原始日志）。 */
    var redactLogs: Boolean
        get() = prefs.getBoolean(KEY_REDACT_LOGS, true).also { _redactLogsState.value = it }
        set(value) {
            prefs.edit { putBoolean(KEY_REDACT_LOGS, value) }
            _redactLogsState.value = value
        }


    /**
     * 用户手动配置的 8 位十六进制 ModelId 覆盖值（键 `model_id_override`，默认空串 = 使用身份原值）。
     * 保存时统一转为大写（与 [org.caro.receiver.core.common.identity.HostIdentity.fullModel] 一致）；
     * 非法值拒绝保存。下次连接生效，已连接不断开。
     */
    var modelIdOverride: String
        get() = ModelIdPolicy.normalize(prefs.getString(KEY_MODEL_ID_OVERRIDE, "")) ?: ""
        set(value) {
            val trimmed = value.trim()
            if (trimmed.isEmpty()) {
                prefs.edit { remove(KEY_MODEL_ID_OVERRIDE) }
                return
            }
            val normalized = ModelIdPolicy.normalize(trimmed) ?: return
            prefs.edit { putString(KEY_MODEL_ID_OVERRIDE, normalized) }
        }

    companion object {
        private val _redactLogsState = kotlinx.coroutines.flow.MutableStateFlow(true)
        val redactLogsState: kotlinx.coroutines.flow.StateFlow<Boolean> = _redactLogsState

        private val _meta514RequestMaskState = kotlinx.coroutines.flow.MutableStateFlow(META_514_MASK_MEDIA_ONLY)
        val meta514RequestMaskState: kotlinx.coroutines.flow.StateFlow<Int> = _meta514RequestMaskState

        fun observeMeta514RequestMask(context: Context): kotlinx.coroutines.flow.StateFlow<Int> {
            _meta514RequestMaskState.value = AppSettings(context.applicationContext ?: context).meta514RequestMask
            return meta514RequestMaskState
        }

        const val META_514_MASK_MEDIA_ONLY = 1
        const val META_514_MASK_ALL = 63
        const val KEY_META_514_MASK = "meta514_request_mask"
        const val KEY_MODEL_ID_OVERRIDE = "model_id_override"

        /** 读取并同步脱敏眼睛开关的响应式流，供首页/蓝牙设置/规范页/诊断页实时联动。 */
        fun observeRedactLogs(context: Context): kotlinx.coroutines.flow.StateFlow<Boolean> {
            _redactLogsState.value = AppSettings(context.applicationContext ?: context).redactLogs
            return redactLogsState
        }

        const val THEME_AUTO = 0
        const val THEME_LIGHT = 1
        const val THEME_DARK = 2
        const val DEFAULT_PROTOCOL_HICAR = "hicar"

        private const val FILE = "caro-settings"
        private const val KEY_DESKTOP_MODE = "hicar_desktop_mode"
        private const val KEY_MIRROR_DESKTOP = "hicar_mirror_desktop"
        private const val KEY_FUSION_ENABLE_INTEGRATION = "hicar_fusion_enable_integration"
        const val DEFAULT_FUSION_DPI = DesktopSession.DEFAULT_FUSION_DPI
        private const val KEY_FUSION_APP_ORDER = "fusionAppOrder"
        private const val KEY_FUSION_DPI = "fusionDpi"
        const val DEFAULT_FUSION_COLUMNS = 6
        // 原融合页位于 HomeScreen 的 LocalCompact 作用域外，默认图标为 74dp。
        const val DEFAULT_FUSION_ICON_DP = 74
        private const val KEY_FUSION_GRID_COLUMNS = "fusionGridColumns"
        private const val KEY_FUSION_ICON_SIZE = "fusionIconSizeDp"
        private const val KEY_FUSION_ONLY = "hicar_fusion_only"
        private const val KEY_CLASSIC_APPS_LIST_PROBE = "hicar_classic_528_probe"
        private const val KEY_FPS = "fps"
        private const val KEY_UI_SCALE = "ui_scale_percent"
        /**
         * 读取已持久化的有线固定蓝牙地址；缺失或值无效时生成一次并写回，之后复用同一地址。
         */
        internal fun resolveOrGenerateBluetoothAddress(
            read: () -> String?,
            write: (String) -> Unit,
            randomBytes: () -> ByteArray = { ByteArray(6).also { SecureRandom().nextBytes(it) } },
        ): String {
            BluetoothAddressPolicy.normalize(read())?.let { return it }
            val generated = BluetoothAddressPolicy.generate(randomBytes())
            write(generated)
            return generated
        }

        private const val KEY_MANUAL_BT = "manual_bluetooth_address"
        private const val KEY_GENERATED_BT = "generated_bluetooth_address"
        private const val KEY_USB_ATTACH_ACCEPTED = "usb_attach_accepted"
        private const val KEY_NOTIFICATION_ASKED = "notification_permission_asked"
        private const val KEY_AUTH_GUIDE_SHOWN = "auth_guide_shown"
        private const val KEY_FULL_SCREEN = "full_screen"
        private const val KEY_DARK_THEME = "dark_theme"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_LAST_LAT_BITS = "solar_last_lat_bits"
        private const val KEY_LAST_LON_BITS = "solar_last_lon_bits"
        private const val KEY_DEFAULT_PROTOCOL = "default_protocol_id"
        private const val KEY_REDACT_LOGS = "diagnostics_redact_logs"
        private const val KEY_VEHICLE_OVERRIDE = "vehicle_override"
    }
}
