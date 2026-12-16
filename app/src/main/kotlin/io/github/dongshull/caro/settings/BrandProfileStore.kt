package io.github.dongshull.caro.settings

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.R
import io.github.dongshull.caro.core.common.identity.HostIdentity
import io.github.dongshull.caro.core.common.identity.IdentityAssets
import io.github.dongshull.caro.platform.log.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * HiCar 502 品牌图标与品牌文字两层优先级管理器（统一状态源，供设置页与 HiCar 规范页 502 卡片双入口共用）：
 * - 第 1 层（user）：用户自定义图标 / 自定义品牌文字（非空且合法），优先使用；
 * - 第 2 层（default）：未设置或点击「恢复默认」后，回退到 CarO 内置默认 PNG 图标与 `caro-identity.json` 默认品牌名。
 *
 * 502 图标格式、尺寸与大小规范（实车已验证 + 工程限制说明）：
 * - **传输格式**：必须为原始 **PNG 二进制字节流**（非 JSON、非 Base64），开头须包含 8 字节 PNG 魔数 `89 50 4E 47 0D 0A 1A 0A`。
 * - **默认内置图标**（`res/raw/caro_brand_icon_default.png`）：**192 × 192 px（1:1 方形）、8-bit 索引色（colormap）、非交错 PNG、1,253 字节（≈ 1.22 KiB）**，
 *   已在 BYD DiLink 3.0 + 华为 HarmonyOS 5 / HiCar 15.2 实车验证可正常渲染。
 * - **允许尺寸与大小上限**：华为官方文档仅要求格式为 PNG，未规定像素尺寸与体积上限；
 *   受 DMSDP 控制通道单帧硬上限 **65,508 字节**（`DeviceRecords.MAX_SEND_DATA`）约束，CarO 工程限定：
 *   - 像素尺寸：仅放行 **192 × 192 px** 或 **256 × 256 px**（1:1 方形，见 `IMPORT_SIZE_LADDER`）；
 *   - 文件大小：目标上限 **≤ 48 KiB（49,152 字节，见 `TARGET_ICON_MAX_BYTES`）**，协议单帧硬上限 **65,508 字节**（建议精简至 ≤ 10 KiB 更稳妥）。
 * - **配套品牌文字**（握手 `CAR_BRAND`）：默认 `"CarO"`，UTF-8 **≤ 64 字节**（对齐华为 Linux SDK `CAR_BRAND_MAX_LEN = 64`）；502 拔出时声明 `"notsupport"`。
 */
object BrandProfileStore {
    const val SOURCE_USER = "user"
    const val SOURCE_DEFAULT = "default"
    const val DEFAULT_BRAND_NAME = "CarO"

    /** 品牌文字工程上限：UTF-8 ≤ 64 字节（对齐华为 Linux SDK `CAR_BRAND_MAX_LEN = 64`）。 */
    const val MAX_BRAND_UTF8_BYTES = 64

    /** 502 PNG 图标工程体积上限：48 KiB（49,152 字节）；远低于 DMSDP 单帧硬上限 65,508 字节。 */
    const val TARGET_ICON_MAX_BYTES = 48 * 1024

    /** 502 PNG 校验上限（与 [TARGET_ICON_MAX_BYTES] 一致为 49,152 字节；底层 DMSDP 协议单帧硬上限为 65,508 字节）。 */
    const val HARD_ICON_MAX_BYTES = TARGET_ICON_MAX_BYTES

    private const val PREFS_NAME = "caro_brand_profile"
    private const val KEY_CUSTOM_BRAND = "custom_brand_name"
    private const val KEY_ICON_VERSION = "custom_icon_version"
    private const val USER_ICON_FILE_NAME = "brand_icon_user.png"
    private const val TAG = "CarO-502"

    /** 502 图标允许的方形 PNG 像素尺寸（宽=高）：256×256 px 或 192×192 px，单帧体积须 ≤ 48 KiB。 */
    private val IMPORT_SIZE_LADDER = intArrayOf(256, 192)
    /** 502 内置默认图标像素尺寸：192×192 px（1:1 方形 PNG，`res/raw/caro_brand_icon_default.png` 体积 1,253 字节）。 */
    private const val DEFAULT_ICON_SIZE = 192

    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    data class State(
        val customBrandName: String? = null,
        val hasCustomIcon: Boolean = false,
        val iconWidth: Int = DEFAULT_ICON_SIZE,
        val iconHeight: Int = DEFAULT_ICON_SIZE,
        val iconBytes: Int = 0,
        val iconVersion: Long = 0L,
    ) {
        val brandSource: String get() = if (customBrandName != null) SOURCE_USER else SOURCE_DEFAULT
        val iconSource: String get() = if (hasCustomIcon) SOURCE_USER else SOURCE_DEFAULT
        val hasAnyCustom: Boolean get() = customBrandName != null || hasCustomIcon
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
        return "$brand#$version"
    }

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

    internal fun isUsableIcon(bytes: ByteArray): Boolean {
        if (!isValidPng(bytes) || bytes.size < 24) return false
        val header = java.nio.ByteBuffer.wrap(bytes, 16, 8)
        val width = header.int
        return width in IMPORT_SIZE_LADDER && header.int == width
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

    /** 收到 502 请求或 UI 预览时调用：按两层优先级返回合法 PNG 字节与 source=user/default。 */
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
            Log.w(TAG, "用户自定义 502 图标文件损坏或超限，已回退默认图标（source=$SOURCE_DEFAULT）")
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

    /** 导入用户图片（PNG/JPG/WebP），自动居中裁切为方形并压缩至 ≤48KB PNG 存私有目录。 */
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
                    val targetDim = dim
                    val outBitmap = Bitmap.createBitmap(targetDim, targetDim, Bitmap.Config.ARGB_8888)
                    val pngBytes = try {
                        val canvas = Canvas(outBitmap)
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                        canvas.drawBitmap(decoded, srcRect, Rect(0, 0, targetDim, targetDim), paint)
                        val baos = ByteArrayOutputStream()
                        check(outBitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)) { "PNG 编码失败" }
                        baos.toByteArray()
                    } finally {
                        outBitmap.recycle()
                    }
                    if (pngBytes.size <= TARGET_ICON_MAX_BYTES && isValidPng(pngBytes)) {
                        chosenBytes = pngBytes
                        chosenDim = targetDim
                        break
                    }
                }
                val finalBytes = chosenBytes ?: error("192/256 方形 PNG 仍超出 48KB 工程限制，请更换简洁图标")
                val targetFile = userIconFile(app)
                val tmpFile = File(app.filesDir, "$USER_ICON_FILE_NAME.tmp")
                tmpFile.writeBytes(finalBytes)
                if (targetFile.exists()) targetFile.delete()
                check(tmpFile.renameTo(targetFile)) { "保存图标文件失败" }
                synchronized(lock) {
                    val nextVer = prefs(app).getLong(KEY_ICON_VERSION, 0L) + 1L
                    prefs(app).edit().putLong(KEY_ICON_VERSION, nextVer).apply()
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

    /** 一键恢复默认：同时清除用户图标与自定义品牌文字，统一回退到 source=default。 */
    fun resetToDefault(context: Context, entryPoint: String) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            val file = userIconFile(app)
            if (file.exists()) file.delete()
            val nextVer = prefs(app).getLong(KEY_ICON_VERSION, 0L) + 1L
            prefs(app).edit()
                .remove(KEY_CUSTOM_BRAND)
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
        val (w, h, size) = if (userBytes != null) {
            val (pw, ph) = readPngDimensions(userBytes)
            Triple(pw, ph, userBytes.size)
        } else {
            val def = runCatching { loadOrBuildDefaultIcon(app) }.getOrNull()
            Triple(def?.width ?: DEFAULT_ICON_SIZE, def?.height ?: DEFAULT_ICON_SIZE, def?.bytes?.size ?: 0)
        }
        _state.value = State(
            customBrandName = validBrand,
            hasCustomIcon = userBytes != null,
            iconWidth = w,
            iconHeight = h,
            iconBytes = size,
            iconVersion = sp.getLong(KEY_ICON_VERSION, 0L),
        )
    }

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
            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
            baos.toByteArray()
        } finally {
            bitmap.recycle()
        }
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
