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

/** 身份码解析结果（不含任何原始原料值）。 */
internal data class DeviceIdentityResolution(
    val code: CaroIdentityCode.Result,
    /** 身份码建立在现生成的临时随机 ID 上（连已持久化的降级 ID 都拿不到）：不保证跨启动一致，必须打降级日志。 */
    val usedEphemeralFallback: Boolean,
    /** 解析途中失败过的环节：环节名 + 异常类名，不含原始值，由调用方逐条写日志。 */
    val failures: List<String>,
)

/**
 * 身份码兜底决策。纯函数，不碰安卓类：三个读取动作由调用方注入，都可能抛异常。
 * - 正常：用读到的原料算；
 * - 读原料失败或计算失败：一律改用**已持久化**的随机降级 ID，按空原料重算；
 * - 连已持久化的降级 ID 都拿不到（抛异常、为空或是坏值）：才现生成一个临时随机 ID 顶上，
 *   并标记 [DeviceIdentityResolution.usedEphemeralFallback]，由调用方打日志说明本次 ID 不保证跨启动一致。
 *
 * 回归的问题：旧实现在「读取原料失败」「计算失败」两条异常路径上各自 `UUID.randomUUID()` 现生成，
 * 每次启动身份码都不一样。
 */
internal fun resolveIdentityCode(
    readMaterials: () -> ResolvedIdentityMaterials,
    readPersistedFallbackId: () -> String,
    ephemeralFallbackId: () -> String,
): DeviceIdentityResolution {
    val failures = mutableListOf<String>()

    val resolved = runCatching(readMaterials)
        .onFailure { failures += "读取安卓身份原料失败（${it.javaClass.simpleName}），改用随机降级身份" }
        .getOrNull()
    var code = resolved?.let { computeOrNull(it.materials, it.fallbackId, failures) }

    // 读原料失败或计算失败：改用已持久化的随机降级 ID。计算是纯函数，会失败只可能是降级 ID 是坏值。
    if (code == null) {
        val persistedFallbackId = runCatching(readPersistedFallbackId)
            .onFailure { failures += "读取已持久化的随机降级 ID 失败（${it.javaClass.simpleName}）" }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        code = persistedFallbackId?.let { computeOrNull(CaroIdentityCode.Materials(), it, failures) }
    }

    // 连已持久化的降级 ID 都没有（或不可用）：才现生成临时随机 ID。这一步按空原料算，结果必然是降级身份。
    var usedEphemeralFallback = false
    if (code == null) {
        usedEphemeralFallback = true
        code = CaroIdentityCode.compute(CaroIdentityCode.Materials(), ephemeralFallbackId())
    }
    return DeviceIdentityResolution(checkNotNull(code), usedEphemeralFallback, failures.toList())
}

private fun computeOrNull(
    materials: CaroIdentityCode.Materials,
    fallbackId: String,
    failures: MutableList<String>,
): CaroIdentityCode.Result? =
    runCatching { CaroIdentityCode.compute(materials, fallbackId) }
        .onFailure { failures += "身份码计算失败（${it.javaClass.simpleName}），退回随机降级身份" }
        .getOrNull()

internal object DeviceIdentity {
    private const val TAG = AndroidIdentityMaterials.LOG_TAG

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
                Log.i(
                    TAG,
                    "身份码为降级身份：序列号/AndroidID/Widevine 均不可用，使用随机降级 ID（双份存储）；" +
                        "实际选中层级=${snapshot.layersSummary}",
                )
            }
        }.onFailure { e ->
            Log.w(TAG, "身份码启动记录失败：${e.javaClass.simpleName}")
        }
    }

    private fun build(app: Context): DeviceIdentitySnapshot {
        val resolution = resolveIdentityCode(
            readMaterials = { AndroidIdentityMaterials.read(app) },
            readPersistedFallbackId = { AndroidIdentityMaterials.ensureFallbackId(app) },
            ephemeralFallbackId = { UUID.randomUUID().toString() },
        )
        // 失败原因逐条留日志：只记环节、异常类名和实际选中的层级（改后只有一层），不记任何原始值。
        for (failure in resolution.failures) {
            Log.w(TAG, "$failure；实际选中层级=${resolution.code.layersSummary}")
        }
        if (resolution.usedEphemeralFallback) {
            Log.w(
                TAG,
                "已持久化的随机降级 ID 不可用，本次用临时随机 ID 计算身份码：不保证跨启动一致；" +
                    "实际选中层级=${resolution.code.layersSummary}",
            )
        }
        val labels = resolveLabels(app)
        return DeviceIdentitySnapshot(resolution.code, labels.first, labels.second)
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
