package org.caro.receiver.settings

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import androidx.core.content.ContextCompat
import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.core.common.identity.HostIdentity
import org.caro.receiver.core.common.identity.IdentityAssets
import org.caro.receiver.platform.log.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/**
 * HiCar 502 品牌图标与品牌文字优先级管理器（统一状态源，供设置页与 HiCar 规范页 502 卡片双入口共用）：
 * - 第 1 层（user）：用户自定义上传图标 / 自定义品牌文字（非空且合法），优先使用；
 * - 第 2 层（preset）：用户选择内置预设图标（比亚迪王朝 / 海洋 / 方程豹 / 腾势 / 仰望），直接使用打包 PNG；
 * - 第 3 层（default）：未设置、选择「CarO 默认」或点击「恢复默认」后，回退到 CarO 内置默认 PNG 图标与 `caro-identity.json` 默认品牌名。
 *
 * 502 图标格式、尺寸与大小规范（实车已验证 + 工程限制说明）：
 * - **传输格式**：必须为原始 **PNG 二进制字节流**（非 JSON、非 Base64），开头须包含 8 字节 PNG 魔数 `89 50 4E 47 0D 0A 1A 0A`。
 * - **实车验证单帧安全上限（核心坑点）**：
 *   - 尽管 CarO 底层 DMSDP 协议帧长度字段为 16 位（理论上限 65,508 字节），但在 BYD DiLink 3.0 + 华为 HarmonyOS 5 / HiCar 15.2 实车二分验证：
 *     发送 **2,914 B**（`wireBytes = 2,944 B`）及 **9.6～10.7 KB** 时，手机端不仅**丢弃 502 图标（退回蓝底白车图）**，
 *     还会导致同一条 DMSDP 控制通道后续车→手报文（如 506 档位上报）**全部无 ACK**；
 *   - 发送 **1,253 B** 8-bit 索引色 PNG（`wireBytes = 1,283 B < 1,460 B` 单 TCP MSS / `< 2 KiB`）时，连续 10+ 次实车连接 **100% 正常渲染且 506 秒回 ACK**。
 *   - 因此 CarO 将 502 PNG 严格控制在 **≤ 1,380 字节**（含 30 B 加密控制帧外壳 `wireBytes ≤ 1,410 B < 1,460 B`），所有 6 套内置预设均为 **8-bit 索引色 PNG（1,020～1,344 B）**，
 *     用户导入图片自动裁切缩放并量化为 8-bit 索引色 PNG 压入 1,380 B 安全区内。
 * - **配套品牌文字**（握手 `CAR_BRAND`）：默认 `"CarO"`，UTF-8 **≤ 64 字节**（对齐华为 Linux SDK `CAR_BRAND_MAX_LEN = 64`）；502 拔出时声明 `"notsupport"`。
 */
object BrandProfileStore {
    const val SOURCE_USER = "user"
    const val SOURCE_PRESET = "preset"
    const val SOURCE_DEFAULT = "default"
    const val DEFAULT_BRAND_NAME = "CarO"

    /** 内置预设占位 ID：选择它表示清除预设与用户图标，回退到 CarO 默认 PNG（不持久化为预设）。 */
    const val DEFAULT_PRESET_ID = "default"

    /** 品牌文字工程上限：UTF-8 ≤ 64 字节（对齐华为 Linux SDK `CAR_BRAND_MAX_LEN = 64`）。 */
    const val MAX_BRAND_UTF8_BYTES = 64

    /** 502 PNG 图标实车安全体积上限：1,380 字节（加 30 B 加密控制帧外壳共 ≤ 1,410 B < 1,460 B 单 TCP MSS，避免触发手机端控制帧超限）。 */
    const val TARGET_ICON_MAX_BYTES = 1_380

    /** 502 PNG 校验上限（与 [TARGET_ICON_MAX_BYTES] 一致为 1,380 字节）。 */
    const val HARD_ICON_MAX_BYTES = TARGET_ICON_MAX_BYTES

    private const val PREFS_NAME = "caro_brand_profile"
    private const val KEY_CUSTOM_BRAND = "custom_brand_name"
    private const val KEY_ICON_VERSION = "custom_icon_version"
    private const val KEY_PRESET_ID = "selected_preset_id"
    private const val USER_ICON_FILE_NAME = "brand_icon_user.png"
    private const val TAG = "CarO-502"

    /** 502 图标放行的方形 PNG 像素尺寸（宽=高），单帧体积须严格 ≤ 1,380 B。 */
    private val ALLOWED_ICON_SIZES = intArrayOf(256, 192, 128, 96, 64)

    /** 导入用户图片时的尺寸压缩阶梯（优先高清 192，若仍超 1,380 B 逐步降尺寸）。 */
    private val IMPORT_SIZE_LADDER = intArrayOf(192, 128, 96, 64)

    /** 8-bit 索引色 PNG 量化色数阶梯。 */
    private val INDEXED_COLOR_LADDER = intArrayOf(64, 32, 16, 12, 8)

    /** 502 内置默认图标像素尺寸：192×192 px（1:1 方形 PNG，`res/raw/caro_brand_icon_default.png` 体积 1,253 字节）。 */
    private const val DEFAULT_ICON_SIZE = 192

    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    /** 内置 502 图标预设：`id` 仅内部持久化，`label` 用于设置页展示，`rawRes` 指向 192×192 px 打包 PNG。 */
    data class BuiltInPreset(
        val id: String,
        val label: String,
        val rawRes: Int,
    )

    private val DEFAULT_PRESET = BuiltInPreset(DEFAULT_PRESET_ID, "CarO 默认", R.raw.caro_brand_icon_default)

    /**
     * 全部已注册预设（含「CarO 默认」第一项）：车型专属图标由当前编入的车型 UI 插件提供，
     * 底座不再内置任何车型品牌文案/资源；generic 构建没有车型插件时只剩默认项。
     */
    val BUILT_IN_PRESETS: List<BuiltInPreset>
        get() {
            val vehiclePresets = org.caro.receiver.platform.vehicleui.VehicleUiPlugins.activePlugin()
                ?.brandPresets.orEmpty()
                .map { BuiltInPreset(it.id, it.label, it.rawRes) }
            return listOf(DEFAULT_PRESET) + vehiclePresets
        }

    /** 当前车型实际应显示的预设（按当前识别到的车型插件过滤，避免非该车型出现别家品牌入口）。 */
    fun builtInPresets(context: Context): List<BuiltInPreset> {
        val plugin = org.caro.receiver.platform.vehicleui.VehicleUiPlugins.activePlugin()
        return listOf(DEFAULT_PRESET) + plugin?.brandPresets.orEmpty().map { BuiltInPreset(it.id, it.label, it.rawRes) }
    }

    data class State(
        val customBrandName: String? = null,
        val hasCustomIcon: Boolean = false,
        val selectedPresetId: String? = null,
        val iconWidth: Int = DEFAULT_ICON_SIZE,
        val iconHeight: Int = DEFAULT_ICON_SIZE,
        val iconBytes: Int = 0,
        val iconVersion: Long = 0L,
    ) {
        val brandSource: String get() = if (customBrandName != null) SOURCE_USER else SOURCE_DEFAULT
        val iconSource: String get() = when {
            hasCustomIcon -> SOURCE_USER
            selectedPresetId != null -> SOURCE_PRESET
            else -> SOURCE_DEFAULT
        }
        val selectedPresetLabel: String?
            get() = selectedPresetId?.let { id -> BUILT_IN_PRESETS.firstOrNull { it.id == id }?.label }
        val hasAnyCustom: Boolean get() = customBrandName != null || hasCustomIcon || selectedPresetId != null
    }

    data class ResolvedIcon(
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        val source: String,
    )

    data class IconImportSummary(
        val srcWidth: Int,
        val srcHeight: Int,
        val outWidth: Int,
        val outHeight: Int,
        val outBytes: Int,
    )

    sealed class BrandNameValidation {
        data class Valid(val cleaned: String, val utf8Bytes: Int) : BrandNameValidation()
        data class Invalid(val reason: String) : BrandNameValidation()
    }

    private val lock = Any()
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile
    private var defaultIconCache: ResolvedIcon? = null

    fun init(context: Context) {
        val app = context.applicationContext ?: context
        refreshState(app)
    }

    fun snapshotForReconnect(context: Context): String {
        val app = context.applicationContext ?: context
        val sp = prefs(app)
        val brand = sp.getString(KEY_CUSTOM_BRAND, null).orEmpty()
        val version = sp.getLong(KEY_ICON_VERSION, 0L)
        val preset = normalizePresetId(sp.getString(KEY_PRESET_ID, null)).orEmpty()
        return "$brand#$preset#$version"
    }

    /** 查找内置预设（含默认占位项）。 */
    fun findPreset(id: String?): BuiltInPreset? =
        id?.let { key -> BUILT_IN_PRESETS.firstOrNull { it.id == key } }

    /** 规范化可选预设 ID：仅接受真实的非默认预设；`default`/空/未知值均视为 `null`（默认层）。 */
    fun normalizePresetId(raw: String?): String? =
        raw?.takeIf { key -> key != DEFAULT_PRESET_ID && BUILT_IN_PRESETS.any { it.id == key } }

    /** 纯函数：清理控制字符并 trim。 */
    fun sanitizeBrandName(raw: String): String =
        raw.filterNot { it == '\r' || it == '\n' || it == '\t' || it.isISOControl() }.trim()

    /** 纯函数：校验品牌名称（非空且 UTF-8 ≤ 64 字节）。 */
    fun validateBrandName(raw: String): BrandNameValidation {
        val cleaned = sanitizeBrandName(raw)
        if (cleaned.isEmpty()) {
            return BrandNameValidation.Invalid("品牌名称不能为空")
        }
        val bytes = cleaned.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_BRAND_UTF8_BYTES) {
            return BrandNameValidation.Invalid("品牌名称 UTF-8 为 $bytes 字节，超出工程上限 $MAX_BRAND_UTF8_BYTES 字节")
        }
        return BrandNameValidation.Valid(cleaned, bytes)
    }

    /** 纯函数：校验 PNG 8 字节文件头魔数与协议帧硬上限。 */
    fun isValidPng(bytes: ByteArray): Boolean {
        if (bytes.size < PNG_MAGIC.size || bytes.size > TARGET_ICON_MAX_BYTES) return false
        for (i in PNG_MAGIC.indices) {
            if (bytes[i] != PNG_MAGIC[i]) return false
        }
        return true
    }

    fun isUsableIcon(bytes: ByteArray): Boolean {
        if (!isValidPng(bytes) || bytes.size < 24) return false
        val header = java.nio.ByteBuffer.wrap(bytes, 16, 8)
        val width = header.int
        return width in ALLOWED_ICON_SIZES && header.int == width
    }

    /** 校验手机 502 请求中的 brandIconData 格式字段（兼容大小写 PNG，拒绝其他格式或空值）。 */
    fun isSupportedRequestFormat(format: String?): Boolean = format.equals("PNG", ignoreCase = true)

    /** 纯函数：两层优先级解析车机身份（图标与品牌文字共用同一 user/default 层级）。 */
    fun resolveHostIdentity(base: IdentityAssets, customBrand: String?): Pair<IdentityAssets, String> {
        val valid = customBrand?.let { validateBrandName(it) as? BrandNameValidation.Valid }
        if (valid == null) {
            val defaultBrand = if (base.host.brand.isBlank() || base.host.brand.equals("car", ignoreCase = true)) {
                DEFAULT_BRAND_NAME
            } else {
                base.host.brand
            }
            val defaultDeviceName = if (
                base.host.deviceName.isBlank() ||
                base.host.deviceName.equals("OpenHC", ignoreCase = true)
            ) {
                defaultBrand
            } else {
                base.host.deviceName
            }
            if (defaultBrand == base.host.brand && defaultDeviceName == base.host.deviceName) {
                return base to SOURCE_DEFAULT
            }
            val updatedDefault = IdentityAssets(
                host = HostIdentity(
                    modelId = base.host.modelId,
                    subModelId = base.host.subModelId,
                    brand = defaultBrand,
                    deviceName = defaultDeviceName,
                ),
                nearbyKeys = base.nearbyKeys,
                authService = base.authService,
                authEnvelopeVersion = base.authEnvelopeVersion,
            )
            return updatedDefault to SOURCE_DEFAULT
        }
        val effectiveBrand = valid.cleaned
        val effectiveDeviceName = effectiveBrand.ifBlank { base.host.deviceName }
        val updated = IdentityAssets(
            host = HostIdentity(
                modelId = base.host.modelId,
                subModelId = base.host.subModelId,
                brand = effectiveBrand,
                deviceName = effectiveDeviceName,
            ),
            nearbyKeys = base.nearbyKeys,
            authService = base.authService,
            authEnvelopeVersion = base.authEnvelopeVersion,
        )
        return updated to SOURCE_USER
    }

    /** 连接初始化时调用：按两层优先级解析 CAR_BRAND 并记录全量日志（source=user/default）。 */
    fun resolveIdentity(context: Context, base: IdentityAssets): Pair<IdentityAssets, String> {
        val app = context.applicationContext ?: context
        val custom = prefs(app).getString(KEY_CUSTOM_BRAND, null)
        val (effective, source) = resolveHostIdentity(base, custom)
        val utf8Bytes = effective.host.brand.toByteArray(Charsets.UTF_8).size
        Log.i(
            TAG,
            "CAR_BRAND 初始化声明解析：source=$source brand=${effective.host.brand} deviceName=${effective.host.deviceName} " +
                "utf8Bytes=$utf8Bytes（101/认证初始化随 CAR_BRAND 下发）",
        )
        return effective to source
    }

    /** 收到 502 请求或 UI 预览时调用：按 user > preset > default 优先级返回合法 PNG 字节与 source。 */
    fun resolveIconPng(context: Context): ResolvedIcon {
        val app = context.applicationContext ?: context
        val file = userIconFile(app)
        if (file.isFile) {
            val bytes = runCatching { file.readBytes() }.getOrNull()
            if (bytes != null && isUsableIcon(bytes)) {
                val (w, h) = readPngDimensions(bytes)
                Log.i(TAG, "502 图标解析命中用户自定义：source=$SOURCE_USER dim=${w}x$h bytes=${bytes.size}")
                return ResolvedIcon(bytes, w, h, SOURCE_USER)
            }
            Log.w(TAG, "用户自定义 502 图标文件损坏或超限，已尝试回退内置图标")
        }
        val presetId = normalizePresetId(prefs(app).getString(KEY_PRESET_ID, null))
        val preset = presetId?.let(::findPreset)
        if (preset != null) {
            val bytes = loadPresetIconBytes(app, preset.rawRes)
            if (bytes != null && isUsableIcon(bytes)) {
                val (w, h) = readPngDimensions(bytes)
                Log.i(TAG, "502 图标解析命中内置预设：source=$SOURCE_PRESET preset=${preset.id} label=${preset.label} dim=${w}x$h bytes=${bytes.size}")
                return ResolvedIcon(bytes, w, h, SOURCE_PRESET)
            }
            Log.w(TAG, "内置预设 502 图标异常或超限（preset=${preset.id}），已回退默认图标（source=$SOURCE_DEFAULT）")
        }
        return loadOrBuildDefaultIcon(app).also {
            Log.i(TAG, "502 图标解析使用默认兜底：source=${it.source} dim=${it.width}x${it.height} bytes=${it.bytes.size}")
        }
    }

    /** 保存用户自定义品牌文字（同一优先级层 source=user）。 */
    fun setBrandName(context: Context, rawInput: String, entryPoint: String): Result<String> {
        val app = context.applicationContext ?: context
        return when (val v = validateBrandName(rawInput)) {
            is BrandNameValidation.Invalid -> {
                Log.w(TAG, "[点击] $entryPoint 保存品牌名被拒：${v.reason}")
                Result.failure(IllegalArgumentException(v.reason))
            }
            is BrandNameValidation.Valid -> {
                synchronized(lock) {
                    prefs(app).edit().putString(KEY_CUSTOM_BRAND, v.cleaned).apply()
                    refreshStateLocked(app)
                }
                Log.i(
                    TAG,
                    "[点击] $entryPoint 保存自定义品牌名：source=$SOURCE_USER brand=${v.cleaned} utf8Bytes=${v.utf8Bytes}",
                )
                Result.success(v.cleaned)
            }
        }
    }

    /** 导入用户图片（PNG/JPG/WebP），自动居中裁切为方形并压缩至 ≤4,000 B（8-bit 索引色 PNG 优先）存私有目录。 */
    fun importIcon(context: Context, uri: Uri, entryPoint: String): Result<IconImportSummary> {
        val app = context.applicationContext ?: context
        return runCatching {
            val rawBytes = app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("无法读取所选图片文件")
            if (rawBytes.isEmpty()) error("图片文件为空")
            val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
                ?: error("图片解码失败，请选择有效的 PNG/JPG/WebP 图片")
            try {
                val srcW = decoded.width
                val srcH = decoded.height
                val side = minOf(srcW, srcH)
                if (side <= 0) error("图片尺寸无效(${srcW}x$srcH)")
                val left = (srcW - side) / 2
                val top = (srcH - side) / 2
                val srcRect = Rect(left, top, left + side, top + side)

                var chosenBytes: ByteArray? = null
                var chosenDim = 0
                for (dim in IMPORT_SIZE_LADDER) {
                    val outBitmap = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
                    val compressed = try {
                        val canvas = Canvas(outBitmap)
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                        canvas.drawBitmap(decoded, srcRect, Rect(0, 0, dim, dim), paint)
                        compressSquareBitmapWithinLimit(outBitmap, dim)
                    } finally {
                        outBitmap.recycle()
                    }
                    if (compressed != null) {
                        chosenBytes = compressed
                        chosenDim = dim
                        break
                    }
                }
                val finalBytes = chosenBytes ?: error("方形 PNG 压缩后仍超出 ${TARGET_ICON_MAX_BYTES} B 控制帧安全上限，请更换更简洁图标")
                val targetFile = userIconFile(app)
                val tmpFile = File(app.filesDir, "$USER_ICON_FILE_NAME.tmp")
                tmpFile.writeBytes(finalBytes)
                // 直接 renameTo 原子覆盖（Android 走 rename(2)），绝不能先 delete 再改名：
                // 两步之间 rename 失败或进程被杀会把旧图标删丢、只留下 .tmp 残留。
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.delete()
                    error("保存图标文件失败")
                }
                synchronized(lock) {
                    val nextVer = prefs(app).getLong(KEY_ICON_VERSION, 0L) + 1L
                    prefs(app).edit()
                        .remove(KEY_PRESET_ID)
                        .putLong(KEY_ICON_VERSION, nextVer)
                        .apply()
                    refreshStateLocked(app)
                }
                val summary = IconImportSummary(srcW, srcH, chosenDim, chosenDim, finalBytes.size)
                Log.i(
                    TAG,
                    "[点击] $entryPoint 导入自定义品牌图标成功：source=$SOURCE_USER " +
                        "src=${srcW}x$srcH -> out=${chosenDim}x$chosenDim bytes=${finalBytes.size}",
                )
                summary
            } finally {
                decoded.recycle()
            }
        }.onFailure { err ->
            Log.w(TAG, "[点击] $entryPoint 导入自定义品牌图标失败：${err.message}")
        }
    }

    /**
     * 选择内置预设图标：清除用户自定义图标文件并持久化预设 ID（[DEFAULT_PRESET_ID] 或 null 表示 CarO 默认）。
     * 切换预设不修改上方自定义品牌文字，仅影响 502 图标字节；下次重连生效（同时递增 iconVersion 供重连提醒比对）。
     */
    fun selectPreset(context: Context, presetId: String?, entryPoint: String): Result<String> {
        val app = context.applicationContext ?: context
        if (presetId != null && presetId != DEFAULT_PRESET_ID && findPreset(presetId) == null) {
            Log.w(TAG, "[点击] $entryPoint 选择内置 502 预设被拒：未知 preset=$presetId")
            return Result.failure(IllegalArgumentException("未知的内置图标预设：$presetId"))
        }
        val normalized = normalizePresetId(presetId)
        val label = normalized?.let(::findPreset)?.label ?: "CarO 默认"
        synchronized(lock) {
            val file = userIconFile(app)
            if (file.exists()) file.delete()
            val nextVer = prefs(app).getLong(KEY_ICON_VERSION, 0L) + 1L
            val editor = prefs(app).edit().putLong(KEY_ICON_VERSION, nextVer)
            if (normalized == null) editor.remove(KEY_PRESET_ID) else editor.putString(KEY_PRESET_ID, normalized)
            editor.apply()
            refreshStateLocked(app)
        }
        val source = if (normalized == null) SOURCE_DEFAULT else SOURCE_PRESET
        Log.i(TAG, "[点击] $entryPoint 选择内置 502 预设图标：label=$label preset=${normalized ?: DEFAULT_PRESET_ID} iconSource=$source")
        return Result.success(label)
    }

    /** 一键恢复默认：同时清除用户图标、内置预设选中项与自定义品牌文字，统一回退到 source=default。 */
    fun resetToDefault(context: Context, entryPoint: String) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            val file = userIconFile(app)
            if (file.exists()) file.delete()
            val nextVer = prefs(app).getLong(KEY_ICON_VERSION, 0L) + 1L
            prefs(app).edit()
                .remove(KEY_CUSTOM_BRAND)
                .remove(KEY_PRESET_ID)
                .putLong(KEY_ICON_VERSION, nextVer)
                .apply()
            refreshStateLocked(app)
        }
        Log.i(TAG, "[点击] $entryPoint 恢复默认 502 品牌图标与名称：iconSource=$SOURCE_DEFAULT brandSource=$SOURCE_DEFAULT")
    }

    private fun refreshState(app: Context) {
        synchronized(lock) { refreshStateLocked(app) }
    }

    private fun refreshStateLocked(app: Context) {
        val sp = prefs(app)
        val rawBrand = sp.getString(KEY_CUSTOM_BRAND, null)
        val validBrand = rawBrand?.let { (validateBrandName(it) as? BrandNameValidation.Valid)?.cleaned }
        val file = userIconFile(app)
        val userBytes = if (file.isFile) runCatching { file.readBytes() }.getOrNull()?.takeIf { isUsableIcon(it) } else null
        val presetId = normalizePresetId(sp.getString(KEY_PRESET_ID, null))
        val presetBytes = if (userBytes == null && presetId != null) {
            findPreset(presetId)?.let { loadPresetIconBytes(app, it.rawRes) }?.takeIf { isUsableIcon(it) }
        } else {
            null
        }
        val activePresetId = if (presetBytes != null) presetId else null
        val (w, h, size) = when {
            userBytes != null -> {
                val (pw, ph) = readPngDimensions(userBytes)
                Triple(pw, ph, userBytes.size)
            }
            presetBytes != null -> {
                val (pw, ph) = readPngDimensions(presetBytes)
                Triple(pw, ph, presetBytes.size)
            }
            else -> {
                val def = runCatching { loadOrBuildDefaultIcon(app) }.getOrNull()
                Triple(def?.width ?: DEFAULT_ICON_SIZE, def?.height ?: DEFAULT_ICON_SIZE, def?.bytes?.size ?: 0)
            }
        }
        _state.value = State(
            customBrandName = validBrand,
            hasCustomIcon = userBytes != null,
            selectedPresetId = activePresetId,
            iconWidth = w,
            iconHeight = h,
            iconBytes = size,
            iconVersion = sp.getLong(KEY_ICON_VERSION, 0L),
        )
    }

    private fun loadPresetIconBytes(app: Context, rawRes: Int): ByteArray? =
        runCatching { app.resources.openRawResource(rawRes).use { it.readBytes() } }.getOrNull()

    private fun loadOrBuildDefaultIcon(app: Context): ResolvedIcon {
        defaultIconCache?.let { return it }
        val built = renderDefaultIconPng(app)
        defaultIconCache = built
        return built
    }

    /**
     * 加载 502 默认品牌图标 PNG：
     * 优先读取打包内置的 `res/raw/caro_brand_icon_default.png`（PNG 8-bit 索引色、192×192 px、1,253 字节、非交错），
     * 缺失或异常时才回退为将 launcher drawable 渲染为 192×192 px 方形 ARGB_8888 PNG（≤ 48 KiB）。
     */
    private fun renderDefaultIconPng(app: Context): ResolvedIcon {
        val rawDefault = runCatching {
            app.resources.openRawResource(R.raw.caro_brand_icon_default).use { it.readBytes() }
        }.getOrNull()
        if (rawDefault != null && isUsableIcon(rawDefault)) {
            val (w, h) = readPngDimensions(rawDefault)
            return ResolvedIcon(rawDefault, w, h, SOURCE_DEFAULT)
        }
        val dim = DEFAULT_ICON_SIZE
        val candidates = listOfNotNull(
            ContextCompat.getDrawable(app, R.drawable.ic_launcher),
            ContextCompat.getDrawable(app, R.drawable.ic_launcher_symbol),
        )
        for (drawable in candidates) {
            val bytes = renderDrawableToSquarePng(drawable, dim)
            if (isUsableIcon(bytes)) {
                return ResolvedIcon(bytes, dim, dim, SOURCE_DEFAULT)
            }
            Log.w(TAG, "默认图标候选超出 48KiB 或校验未通过（bytes=${bytes.size}），尝试下一兜底图标")
        }
        val fallbackBytes = renderDrawableToSquarePng(null, dim)
        return ResolvedIcon(fallbackBytes, dim, dim, SOURCE_DEFAULT)
    }

    private fun renderDrawableToSquarePng(drawable: android.graphics.drawable.Drawable?, dim: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            if (drawable != null) {
                drawable.setBounds(0, 0, dim, dim)
                drawable.draw(canvas)
            } else {
                canvas.drawColor(0xFF1F6FEB.toInt())
            }
            compressSquareBitmapWithinLimit(bitmap, dim) ?: run {
                val baos = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
                baos.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** 将方形 ARGB_8888 Bitmap 压入 [TARGET_ICON_MAX_BYTES]：优先原生 PNG，超限时自动量化为 8-bit 索引色 PNG。 */
    private fun compressSquareBitmapWithinLimit(bitmap: Bitmap, dim: Int): ByteArray? {
        val baos = ByteArrayOutputStream()
        if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)) {
            val direct = baos.toByteArray()
            if (direct.size <= TARGET_ICON_MAX_BYTES && isValidPng(direct)) return direct
        }
        val pixels = IntArray(dim * dim)
        bitmap.getPixels(pixels, 0, dim, 0, 0, dim, dim)
        for (colors in INDEXED_COLOR_LADDER) {
            val indexed = encodeIndexedPng(pixels, dim, dim, colors)
            if (indexed.size <= TARGET_ICON_MAX_BYTES && isValidPng(indexed)) return indexed
        }
        return null
    }

    /**
     * 轻量纯 Kotlin 8-bit 索引色 PNG 编码器（IHDR + PLTE + 可选 tRNS + IDAT + IEND）：
     * 对 ARGB 像素做 4-bit/通道直方图流行度量化，选出最多 [maxColors] 种代表色并映射到最近调色板项，
     * 使用 Deflater 最高压缩比输出标准非交错 8-bit colormap PNG，保证用户导入复杂图标也能落入 ≤4,000 B 安全区。
     */
    fun encodeIndexedPng(argbPixels: IntArray, width: Int, height: Int, maxColors: Int): ByteArray {
        require(width > 0 && height > 0 && argbPixels.size == width * height) { "非法像素缓冲区尺寸" }
        val limit = maxColors.coerceIn(2, 256)

        // 1. 4-bit/通道分桶统计流行色（16 位键：aaaa rrrr gggg bbbb）
        val bucketCount = HashMap<Int, Int>(512)
        val bucketSumA = HashMap<Int, Long>(512)
        val bucketSumR = HashMap<Int, Long>(512)
        val bucketSumG = HashMap<Int, Long>(512)
        val bucketSumB = HashMap<Int, Long>(512)
        for (px in argbPixels) {
            val a = (px ushr 24) and 0xFF
            val r = if (a == 0) 0 else (px ushr 16) and 0xFF
            val g = if (a == 0) 0 else (px ushr 8) and 0xFF
            val b = if (a == 0) 0 else px and 0xFF
            val key = ((a ushr 4) shl 12) or ((r ushr 4) shl 8) or ((g ushr 4) shl 4) or (b ushr 4)
            bucketCount[key] = (bucketCount[key] ?: 0) + 1
            bucketSumA[key] = (bucketSumA[key] ?: 0L) + a
            bucketSumR[key] = (bucketSumR[key] ?: 0L) + r
            bucketSumG[key] = (bucketSumG[key] ?: 0L) + g
            bucketSumB[key] = (bucketSumB[key] ?: 0L) + b
        }

        // 2. 按频次降序取前 limit 桶均值作为调色板（含透明桶排在前以缩短 tRNS 块）
        val paletteArgb = bucketCount.entries
            .sortedWith(compareBy<Map.Entry<Int, Int>> { it.value }.reversed())
            .take(limit)
            .map { (key, cnt) ->
                val a = (bucketSumA.getValue(key) / cnt).toInt().coerceIn(0, 255)
                val r = (bucketSumR.getValue(key) / cnt).toInt().coerceIn(0, 255)
                val g = (bucketSumG.getValue(key) / cnt).toInt().coerceIn(0, 255)
                val b = (bucketSumB.getValue(key) / cnt).toInt().coerceIn(0, 255)
                (a shl 24) or (r shl 16) or (g shl 8) or b
            }
            .sortedBy { (it ushr 24) and 0xFF }
            .ifEmpty { listOf(0xFF1F6FEB.toInt()) }

        val palSize = paletteArgb.size
        val palA = IntArray(palSize) { (paletteArgb[it] ushr 24) and 0xFF }
        val palR = IntArray(palSize) { (paletteArgb[it] ushr 16) and 0xFF }
        val palG = IntArray(palSize) { (paletteArgb[it] ushr 8) and 0xFF }
        val palB = IntArray(palSize) { paletteArgb[it] and 0xFF }

        // 3. 将每个像素映射到最近调色板索引（按桶缓存避免重复计算）
        val bucketToIdx = HashMap<Int, Byte>(bucketCount.size * 2)
        val rawScanlines = ByteArray(height * (1 + width))
        var dst = 0
        var src = 0
        for (y in 0 until height) {
            rawScanlines[dst++] = 0 // PNG filter type 0 (None)
            for (x in 0 until width) {
                val px = argbPixels[src++]
                val a = (px ushr 24) and 0xFF
                val r = if (a == 0) 0 else (px ushr 16) and 0xFF
                val g = if (a == 0) 0 else (px ushr 8) and 0xFF
                val b = if (a == 0) 0 else px and 0xFF
                val key = ((a ushr 4) shl 12) or ((r ushr 4) shl 8) or ((g ushr 4) shl 4) or (b ushr 4)
                val idx = bucketToIdx.getOrPut(key) {
                    var best = 0
                    var bestDist = Int.MAX_VALUE
                    for (i in 0 until palSize) {
                        val da = a - palA[i]
                        val dr = r - palR[i]
                        val dg = g - palG[i]
                        val db = b - palB[i]
                        val dist = da * da * 2 + dr * dr + dg * dg + db * db
                        if (dist < bestDist) {
                            bestDist = dist
                            best = i
                            if (dist == 0) break
                        }
                    }
                    best.toByte()
                }
                rawScanlines[dst++] = idx
            }
        }

        // 4. 封装标准 PNG：Signature + IHDR + PLTE + 可选 tRNS + IDAT + IEND
        val out = ByteArrayOutputStream(2048)
        out.write(PNG_MAGIC)

        val ihdr = ByteArrayOutputStream(13).apply {
            DataOutputStream(this).apply {
                writeInt(width)
                writeInt(height)
                writeByte(8) // bit depth = 8
                writeByte(3) // color type = 3 (indexed colormap)
                writeByte(0) // compression = deflate
                writeByte(0) // filter = standard
                writeByte(0) // interlace = none
            }
        }.toByteArray()
        writePngChunk(out, "IHDR", ihdr)

        val plte = ByteArray(palSize * 3)
        for (i in 0 until palSize) {
            plte[i * 3] = palR[i].toByte()
            plte[i * 3 + 1] = palG[i].toByte()
            plte[i * 3 + 2] = palB[i].toByte()
        }
        writePngChunk(out, "PLTE", plte)

        val lastNonOpaque = (palSize - 1 downTo 0).firstOrNull { palA[it] < 255 }
        if (lastNonOpaque != null) {
            val trns = ByteArray(lastNonOpaque + 1) { palA[it].toByte() }
            writePngChunk(out, "tRNS", trns)
        }

        val idat = ByteArrayOutputStream(1024).apply {
            val deflater = Deflater(Deflater.BEST_COMPRESSION)
            try {
                DeflaterOutputStream(this, deflater).use { it.write(rawScanlines) }
            } finally {
                deflater.end()
            }
        }.toByteArray()
        writePngChunk(out, "IDAT", idat)
        writePngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val dos = DataOutputStream(out)
        dos.writeInt(data.size)
        dos.write(typeBytes)
        dos.write(data)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value.toInt()
        dos.writeInt(crc)
    }

    /** 从 PNG IHDR 块读取宽高（偏移 16..23 字节大端 32 位整数）。 */
    fun readPngDimensions(bytes: ByteArray): Pair<Int, Int> {
        if (bytes.size < 24) return 0 to 0
        val w = ((bytes[16].toInt() and 0xFF) shl 24) or
            ((bytes[17].toInt() and 0xFF) shl 16) or
            ((bytes[18].toInt() and 0xFF) shl 8) or
            (bytes[19].toInt() and 0xFF)
        val h = ((bytes[20].toInt() and 0xFF) shl 24) or
            ((bytes[21].toInt() and 0xFF) shl 16) or
            ((bytes[22].toInt() and 0xFF) shl 8) or
            (bytes[23].toInt() and 0xFF)
        return w to h
    }

    private fun userIconFile(app: Context): File = File(app.filesDir, USER_ICON_FILE_NAME)

    private fun prefs(app: Context): SharedPreferences =
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
