package org.caro.receiver.diagnostics

import android.content.Context
import android.os.Build
import org.caro.receiver.protocol.hicar.host.BuildConfig
import org.caro.receiver.connection.DeviceInfo
import org.caro.receiver.identity.DeviceIdentity
import org.caro.receiver.identity.DeviceIdentitySnapshot
import org.caro.receiver.vehicle.api.VehicleIdentityProvider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 上报分类与日志头：沿用现有 Gitee 诊断仓库通道，只把一键上报/自动上报的目录、文件名、日志头
 * 按车型分类与身份码规范整理：
 * - 目录：`logs/<车型标识>/<短ID>/<YYYY-MM>/`
 * - 文件名：`<YYYYMMDD-HHmmss>_<CarO版本>_<协议>_<短ID>.log`
 * - 日志头：车型标识、车型分类（主板/硬件/型号）、短/长 ID、安卓版本、分辨率、CarO 版本、协议、
 *   上报时间、身份原料层级（是否降级）；不包含任何原始序列号 / Android ID / Widevine 值。
 *
 * 纯格式化函数可单测；[build] 只是把当前快照与时间拼起来。
 */
internal object IdentityReportCatalog {
    data class Target(
        val directory: String,
        val fileName: String,
        val header: String,
        val shortId: String,
        val vehicleId: String,
    ) {
        /** 仓库内完整路径（不含仓库根前缀）。 */
        val relativePath: String get() = "$directory/$fileName"
    }

    fun build(
        context: Context,
        snapshot: DeviceIdentitySnapshot,
        protocol: String,
        nowMillis: Long,
        suffix: String = "",
    ): Target {
        val app = context.applicationContext ?: context
        val dir = directoryPath(snapshot.vehicleId, snapshot.shortId, monthPath(nowMillis))
        val name = fileName(nowMillis, BuildConfig.VERSION_NAME, protocol, snapshot.shortId, suffix)
        val resolution = runCatching {
            val screen = DeviceInfo.screen(app)
            "${screen.width}x${screen.height}"
        }.getOrElse {
            val dm = app.resources.displayMetrics
            "${dm.widthPixels}x${dm.heightPixels}"
        }
        val header = header(
            vehicleId = snapshot.vehicleId,
            vehicleClass = snapshot.vehicleClass.summary,
            shortId = snapshot.shortId,
            longId = snapshot.longId,
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            resolution = resolution,
            appVersion = "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}，${BuildConfig.BUILD_TYPE}）",
            protocol = protocol,
            reportedAt = dateTimeText(nowMillis),
            layers = snapshot.layersSummary,
            degraded = snapshot.degraded,
        )
        return Target(dir, name, header, snapshot.shortId, snapshot.vehicleId)
    }

    fun directoryPath(vehicleId: String, shortId: String, yearMonth: String): String {
        val safeVehicle = VehicleIdentityProvider.sanitizeVehicleId(vehicleId)
        val safeShort = sanitizeShortId(shortId)
        val safeMonth = yearMonth.takeIf { Regex("^\\d{4}-\\d{2}$").matches(it) } ?: "unknown"
        return "logs/$safeVehicle/$safeShort/$safeMonth"
    }

    fun fileName(
        timestampMillis: Long,
        appVersion: String,
        protocol: String,
        shortId: String,
        suffix: String = "",
    ): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(timestampMillis))
        val version = sanitizeSegment(appVersion, "unknown")
        val proto = sanitizeSegment(protocol, "unknown")
        val short = sanitizeShortId(shortId)
        val extra = if (suffix.isBlank()) "" else "_${sanitizeSegment(suffix, "part")}"
        return "${stamp}_${version}_${proto}_${short}${extra}.log"
    }

    fun monthPath(timestampMillis: Long): String =
        SimpleDateFormat("yyyy-MM", Locale.US).format(Date(timestampMillis))

    fun dateTimeText(timestampMillis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timestampMillis))

    fun header(
        vehicleId: String,
        vehicleClass: String,
        shortId: String,
        longId: String,
        androidRelease: String,
        sdkInt: Int,
        resolution: String,
        appVersion: String,
        protocol: String,
        reportedAt: String,
        layers: String,
        degraded: Boolean,
        extraLines: List<String> = emptyList(),
    ): String {
        val safeVehicle = VehicleIdentityProvider.sanitizeVehicleId(vehicleId)
        val lines = mutableListOf(
            "设备身份码：短ID=$shortId 长ID=$longId",
            "车型标识：$safeVehicle",
            "车型分类：$vehicleClass",
            "身份原料层级：$layers",
            "身份降级：${if (degraded) "是（主标识原料全缺，使用随机降级 ID）" else "否"}",
            "安卓版本：Android $androidRelease（API $sdkInt）",
            "分辨率：$resolution",
            "CarO版本：$appVersion",
            "协议：$protocol",
            "上报时间：$reportedAt",
        )
        lines += extraLines.filter { it.isNotBlank() }
        return lines.joinToString("\n") + "\n"
    }

    private fun sanitizeSegment(raw: String?, fallback: String): String =
        raw.orEmpty()
            .trim()
            .replace(Regex("[^A-Za-z0-9._-]+"), "-")
            .trim('-', '.')
            .take(48)
            .ifBlank { fallback }

    private fun sanitizeShortId(raw: String?): String {
        val cleaned = raw.orEmpty().trim().uppercase(Locale.ROOT)
        return if (Regex("^[2-9A-HJ-NP-Z]{4}-[2-9A-HJ-NP-Z]{4}$").matches(cleaned)) cleaned else "unknown"
    }
}
