package io.github.dongshull.caro.byd

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import io.github.dongshull.caro.core.dmsdp.DmsdpConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.hypot

/**
 * 采集车机本机硬件信息，用于融合档 `type=17 cmdId="1"` 扁平 17 键全字符串回包。
 * 每一项均独立异常兜底为空串 `""`，不依赖隐藏权限，不影响连接。
 */
internal object FusionHardwareInfoProvider {
    fun collect(context: Context): DmsdpConfig.HardwareProfile {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        val carModel = buildString {
            val brand = Build.BRAND.orEmpty().trim()
            if (brand.isNotEmpty()) append(brand)
            if (model.isNotEmpty() && !model.startsWith(brand, ignoreCase = true)) {
                if (isNotEmpty()) append(' ')
                append(model)
            } else if (isEmpty()) {
                append(model)
            }
        }
        val osVersion = Build.VERSION.RELEASE.orEmpty().trim()
        val cpu = listOf(Build.HARDWARE, Build.BOARD, Build.SUPPORTED_ABIS?.firstOrNull())
            .firstOrNull { !it.isNullOrBlank() }
            .orEmpty()
            .trim()
        val ram = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            if (am != null) {
                am.getMemoryInfo(mi)
                if (mi.totalMem > 0L) formatGigabytes(mi.totalMem) else ""
            } else {
                ""
            }
        }.getOrDefault("")
        val rom = runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            val total = stat.totalBytes
            if (total > 0L) formatGigabytes(total) else ""
        }.getOrDefault("")
        val compileOsTime = runCatching {
            if (Build.TIME > 0L) {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(Build.TIME))
            } else {
                ""
            }
        }.getOrDefault("")
        val (screenSize, screenMetrics) = runCatching {
            val dm = context.resources.displayMetrics
            val metrics = if (dm.widthPixels > 0 && dm.heightPixels > 0) "${dm.widthPixels}x${dm.heightPixels}" else ""
            val inches = if (dm.xdpi > 0f && dm.ydpi > 0f && dm.widthPixels > 0 && dm.heightPixels > 0) {
                val diag = hypot((dm.widthPixels / dm.xdpi).toDouble(), (dm.heightPixels / dm.ydpi).toDouble())
                String.format(Locale.US, "%.1f", diag)
            } else {
                ""
            }
            inches to metrics
        }.getOrDefault("" to "")
        val linuxKernel = runCatching { System.getProperty("os.version").orEmpty().trim() }.getOrDefault("")

        return DmsdpConfig.HardwareProfile(
            carModel = carModel,
            manufacturer = manufacturer,
            centralControlModel = model,
            osVersion = osVersion,
            cpu = cpu,
            ram = ram,
            rom = rom,
            compileOsTime = compileOsTime,
            screenSize = screenSize,
            screenMetrics = screenMetrics,
            linuxKernel = linuxKernel,
            btChip = "",
            wifiChip = "",
        )
    }

    private fun formatGigabytes(bytes: Long): String {
        val gb = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        return String.format(Locale.US, "%.1fGB", gb)
    }
}
