package org.caro.receiver.identity

import android.content.Context
import android.os.Build
import org.caro.receiver.platform.identity.AndroidIdentityMaterials
import org.caro.receiver.platform.identity.CaroIdentityCode
import org.caro.receiver.platform.identity.ResolvedIdentityMaterials
import org.caro.receiver.platform.log.Log
import org.caro.receiver.vehicle.VehicleBridge
import org.caro.receiver.vehicle.api.VehicleClassInfo
import org.caro.receiver.vehicle.api.VehicleIdentityProvider
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 车机身份码的运行时快照（底座侧）：
 * - 身份码本身只由通用安卓原料计算（见 [CaroIdentityCode]），车型层标签只在算完后附加；
 * - 车型层缺失/异常/识别错误只影响 [vehicleId] 与 [vehicleClass] 标签落 generic，绝不影响 [code]；
 * - 原始序列号 / Android ID / Widevine ID 不进入本快照、不落盘、不写日志、不上报。
 */
internal data class DeviceIdentitySnapshot(
    val code: CaroIdentityCode.Result,
    val vehicleId: String,
    val vehicleClass: VehicleClassInfo,
) {
    val longId: String get() = code.longId
    val shortId: String get() = code.shortId
    val degraded: Boolean get() = code.degraded
    val layersSummary: String get() = code.layersSummary
}

/**
 * 身份码单例：进程内算一次并缓存；启动日志与上报目录/日志头/设置页显示共用同一份快照。
 * 依赖铁律：只看 base/platform 的通用安卓原料 + base/contract 的车型分类标签。
 */
/** 设置页页脚品牌行后的短 ID 展示格式（不含长 ID、不写「设备编号」）。 */
internal fun identityFooterLabel(shortId: String): String = "CarO · $shortId"

internal object DeviceIdentity {
    private const val TAG = "CarO-Identity"

    @Volatile
    private var cached: DeviceIdentitySnapshot? = null
    private val startupLogged = AtomicBoolean(false)

    /** 已经算好时直接拿，不触发原料读取（用于界面首帧）。 */
    fun peek(): DeviceIdentitySnapshot? = cached

    /** 取当前设备身份码；首次调用会读取通用安卓原料并计算（可能触及 MediaDrm，建议后台调用）。 */
    fun get(context: Context): DeviceIdentitySnapshot {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val snapshot = build(context.applicationContext ?: context)
            cached = snapshot
            return snapshot
        }
    }

    /** 启动时记一行身份码日志：原料层级（不记值）、长短 ID、车型类、是否降级。 */
    fun logStartup(context: Context) {
        if (!startupLogged.compareAndSet(false, true)) return
        runCatching {
            val snapshot = get(context)
            Log.i(
                TAG,
                "身份码：短ID=${snapshot.shortId} 长ID=${snapshot.longId} 车型标识=${snapshot.vehicleId} " +
                    "车型类=${snapshot.vehicleClass.summary} 原料层级=${snapshot.layersSummary} " +
                    "降级=${if (snapshot.degraded) "是" else "否"}",
            )
            if (snapshot.degraded) {
                Log.i(TAG, "身份码为降级身份：序列号/AndroidID/Widevine 均不可用，使用随机降级 ID（双份存储）")
            }
        }.onFailure { e ->
            Log.w(TAG, "身份码启动记录失败：${e.javaClass.simpleName}")
        }
    }

    private fun build(app: Context): DeviceIdentitySnapshot {
        val resolved = runCatching { AndroidIdentityMaterials.read(app) }.getOrElse { e ->
            Log.w(TAG, "读取安卓身份原料失败（${e.javaClass.simpleName}），改用随机降级身份")
            ResolvedIdentityMaterials(
                materials = CaroIdentityCode.Materials(
                    board = runCatching { Build.BOARD }.getOrNull(),
                    hardware = runCatching { Build.HARDWARE }.getOrNull(),
                    model = runCatching { Build.MODEL }.getOrNull(),
                ),
                fallbackId = runCatching { AndroidIdentityMaterials.ensureFallbackId(app) }
                    .getOrDefault(UUID.randomUUID().toString()),
            )
        }
        val result = runCatching {
            CaroIdentityCode.compute(resolved.materials, resolved.fallbackId)
        }.getOrElse { e ->
            Log.w(TAG, "身份码计算失败（${e.javaClass.simpleName}），退回随机降级身份")
            CaroIdentityCode.compute(CaroIdentityCode.Materials(), UUID.randomUUID().toString())
        }
        val labels = resolveLabels(app)
        return DeviceIdentitySnapshot(result, labels.first, labels.second)
    }

    /** 车型层只提供分类标签；缺失或异常时退回 generic + 通用安卓 Build 归类，不影响身份码。 */
    private fun resolveLabels(app: Context): Pair<String, VehicleClassInfo> {
        val provider: VehicleIdentityProvider? = runCatching { VehicleBridge.identityProvider(app) }.getOrNull()
        val vehicleId = VehicleIdentityProvider.sanitizeVehicleId(
            runCatching { provider?.vehicleId }.getOrNull(),
        )
        val classInfo = runCatching { provider?.classInfo() }.getOrNull()
            ?: VehicleClassInfo.of(
                board = runCatching { Build.BOARD }.getOrNull(),
                hardware = runCatching { Build.HARDWARE }.getOrNull(),
                model = runCatching { Build.MODEL }.getOrNull(),
            )
        return vehicleId to classInfo
    }
}
