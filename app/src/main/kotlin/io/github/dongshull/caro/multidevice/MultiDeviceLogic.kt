package io.github.dongshull.caro.multidevice

import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.wireless.WirelessPhase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.Locale

/** 单台已配置手机档案（单一车机支持多手机端按优先级连接与自动降级）。 */
data class SavedPhoneProfile(
    val id: String,
    val displayName: String,
    /** `"hicar"` 或扩展协议 id（如 `"carplay"`）。 */
    val protocolId: String,
    /** 规范化大写蓝牙 MAC（`AA:BB:CC:DD:EE:FF`）。 */
    val bluetoothAddress: String,
    val enabled: Boolean = true,
    val lastConnectedAtMs: Long = 0L,
)

enum class MultiDevicePhase {
    IDLE,
    TRYING,
    CONNECTED,
    EXHAUSTED,
}

/** 供首页与设置页订阅的多手机调度只读快照。 */
data class MultiDeviceUiState(
    val enabled: Boolean = false,
    val failoverTimeoutSec: Int = MultiDeviceLogic.DEFAULT_FAILOVER_TIMEOUT_SEC,
    val preferConnectedBluetooth: Boolean = true,
    val autoLearnPhones: Boolean = true,
    val phase: MultiDevicePhase = MultiDevicePhase.IDLE,
    val profiles: List<SavedPhoneProfile> = emptyList(),
    val connectedBluetoothAddresses: Set<String> = emptySet(),
    val activeProfile: SavedPhoneProfile? = null,
    val nextProfile: SavedPhoneProfile? = null,
    val candidateIndex: Int = 0,
    val candidateTotal: Int = 0,
    val remainingSeconds: Int = 0,
    val statusMessage: String? = null,
    val downgradeNote: String? = null,
) {
    val enabledProfiles: List<SavedPhoneProfile> get() = profiles.filter { it.enabled }
    val isTrying: Boolean get() = phase == MultiDevicePhase.TRYING
}

/** 供蓝牙配对选择弹窗展示的候选蓝牙设备。 */
data class PairedBluetoothCandidate(
    val address: String,
    val name: String,
    val connected: Boolean,
    val suggestedProtocolId: String,
)

/**
 * 多手机优先级排序、协议自动识别、降级队列生成与 JSON 序列化（纯 JVM，100% 可单测）。
 */
internal object MultiDeviceLogic {
    const val DEFAULT_FAILOVER_TIMEOUT_SEC = 15
    const val PROTOCOL_HICAR = "hicar"
    const val PROTOCOL_CARPLAY = "carplay"
    const val GRACE_WAIT_FOR_HIGHER_PRIORITY_MS = 3_000L
    const val IDLE_POLL_INTERVAL_MS = 250L
    const val MAX_IDLE_WAIT_RETRIES = 60 // 最多等 15 秒旧协议彻底释放
    val ALLOWED_TIMEOUT_SECONDS = listOf(10, 15, 20, 30)

    enum class IdleWaitDecision { KEEP_WAITING, LAUNCH, EXHAUST_BUSY_TIMEOUT }

    /** 判定空闲等待轮询下一步：旧协议仍在忙碌/收尾时绝不强启新候选，超时后以错误耗尽队列。 */
    fun evaluateIdleWait(
        anyProtocolBusyOrStopping: Boolean,
        retriesSoFar: Int,
        maxRetries: Int = MAX_IDLE_WAIT_RETRIES,
    ): IdleWaitDecision = when {
        !anyProtocolBusyOrStopping -> IdleWaitDecision.LAUNCH
        retriesSoFar < maxRetries -> IdleWaitDecision.KEEP_WAITING
        else -> IdleWaitDecision.EXHAUST_BUSY_TIMEOUT
    }

    private val MAC_REGEX = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")
    private val json = Json { ignoreUnknownKeys = true }

    const val IAP2_IPHONE_UUID = "00000000-deca-fade-deca-deafdecacafe"
    private val APPLE_NAME_HINTS = listOf("iphone", "ios", "apple")
    private val HUAWEI_NAME_HINTS = listOf("huawei", "honor", "mate", "pura", "nova", "magic", "华为", "荣耀")

    fun normalizeMac(raw: String?): String? {
        val cleaned = raw?.trim()?.uppercase(Locale.US) ?: return null
        if (cleaned == "00:00:00:00:00:00" || cleaned == "02:00:00:00:00:00") return null
        return cleaned.takeIf { MAC_REGEX.matches(it) }
    }

    enum class BluetoothAclRoute { IGNORE, PRIORITY, FALLBACK }

    fun bluetoothAclRoute(
        wiredOnly: Boolean,
        multiDeviceEnabled: Boolean,
        profile: SavedPhoneProfile?,
        availableProtocols: Set<String>,
        bluetoothTriggerEnabled: Boolean,
    ): BluetoothAclRoute = when {
        wiredOnly -> BluetoothAclRoute.IGNORE
        profile != null && (!profile.enabled || profile.protocolId !in availableProtocols) -> BluetoothAclRoute.IGNORE
        multiDeviceEnabled && profile != null -> BluetoothAclRoute.PRIORITY
        bluetoothTriggerEnabled -> BluetoothAclRoute.FALLBACK
        else -> BluetoothAclRoute.IGNORE
    }

    fun maskMac(mac: String): String {
        val norm = normalizeMac(mac) ?: return mac
        return "${norm.take(5)}:**:**:${norm.takeLast(5)}"
    }

    /** 根据蓝牙特征（iAP2 UUID + 设备名称）自动猜测目标协议（用户添加后可随时手动切换）。 */
    fun guessProtocolId(
        deviceName: String?,
        availableProtocols: Set<String>,
        fallbackProtocolId: String = PROTOCOL_HICAR,
        hasIap2Uuid: Boolean = false,
    ): String {
        val lower = deviceName?.trim()?.lowercase(Locale.US).orEmpty()
        if (PROTOCOL_CARPLAY in availableProtocols && (hasIap2Uuid || APPLE_NAME_HINTS.any { it in lower })) {
            return PROTOCOL_CARPLAY
        }
        if (PROTOCOL_HICAR in availableProtocols && HUAWEI_NAME_HINTS.any { it in lower }) {
            return PROTOCOL_HICAR
        }
        return if (fallbackProtocolId in availableProtocols) fallbackProtocolId else PROTOCOL_HICAR
    }

    fun isLikelyAppleDevice(deviceName: String?): Boolean {
        val lower = deviceName?.trim()?.lowercase(Locale.US).orEmpty()
        return APPLE_NAME_HINTS.any { it in lower }
    }

    /**
     * 生成本次连接尝试的有序降级队列：
     * - 仅保留 `enabled == true` 且所属协议已启用/可用的设备；
     * - 当 [preferConnectedBluetooth] 开启且存在已连接车机蓝牙的设备时，优先按优先级顺序尝试已连蓝牙的设备，
     *   再尝试其余设备（避免主驾没上车时白等 15 秒才轮到副驾手机；若两台都在车上仍严格按 #1 → #2 顺序执行）。
     */
    fun buildCandidateQueue(
        profiles: List<SavedPhoneProfile>,
        availableProtocols: Set<String>,
        connectedBtMacs: Set<String>,
        preferConnectedBluetooth: Boolean,
    ): List<SavedPhoneProfile> {
        val eligible = profiles.filter { it.enabled && it.protocolId in availableProtocols }
        if (!preferConnectedBluetooth || connectedBtMacs.isEmpty()) return eligible
        val normalizedConnected = connectedBtMacs.mapNotNull(::normalizeMac).toSet()
        val (connected, others) = eligible.partition { normalizeMac(it.bluetoothAddress) in normalizedConnected }
        return connected + others
    }

    /** 上移/下移某台设备的优先级（`delta = -1` 上移，`+1` 下移）。 */
    fun movePriority(profiles: List<SavedPhoneProfile>, id: String, delta: Int): List<SavedPhoneProfile> {
        val idx = profiles.indexOfFirst { it.id == id }
        if (idx < 0) return profiles
        val target = (idx + delta).coerceIn(0, profiles.lastIndex)
        if (target == idx) return profiles
        val mutable = profiles.toMutableList()
        val item = mutable.removeAt(idx)
        mutable.add(target, item)
        return mutable
    }

    /** 一键将指定设备设为第 1 优先级（首选设备）。 */
    fun promoteToFirst(profiles: List<SavedPhoneProfile>, id: String): List<SavedPhoneProfile> {
        val idx = profiles.indexOfFirst { it.id == id }
        if (idx <= 0) return profiles
        val mutable = profiles.toMutableList()
        val item = mutable.removeAt(idx)
        mutable.add(0, item)
        return mutable
    }

    /** 自动学习对同一设备刷新最近连接时间的最小间隔（1 小时），避免高频状态发射反复写 prefs。 */
    const val LEARN_TOUCH_MIN_INTERVAL_MS: Long = 60 * 60 * 1000L

    /** 连接成功后自动学习或更新设备记录（已存在则保留其原有优先级、协议选择与自定义备注名，超过节流窗口再更新最近连接时间）。 */
    fun upsertLearnedPhone(
        profiles: List<SavedPhoneProfile>,
        protocolId: String,
        bluetoothAddress: String,
        displayName: String?,
        nowMs: Long,
    ): List<SavedPhoneProfile> {
        val mac = normalizeMac(bluetoothAddress) ?: return profiles
        val existingIdx = profiles.indexOfFirst { normalizeMac(it.bluetoothAddress) == mac }
        val fallbackName = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (protocolId == PROTOCOL_CARPLAY) "iPhone (${mac.takeLast(5)})" else "华为手机 (${mac.takeLast(5)})"
        if (existingIdx >= 0) {
            val cur = profiles[existingIdx]
            val resolvedName = cur.displayName.ifBlank { fallbackName }
            val resolvedProtocol = cur.protocolId.ifBlank { protocolId }
            val withinCooldown = cur.lastConnectedAtMs > 0L &&
                nowMs - cur.lastConnectedAtMs in 0L until LEARN_TOUCH_MIN_INTERVAL_MS
            if (withinCooldown && resolvedName == cur.displayName && resolvedProtocol == cur.protocolId) {
                return profiles
            }
            val updated = cur.copy(
                protocolId = resolvedProtocol,
                displayName = resolvedName,
                lastConnectedAtMs = nowMs,
            )
            return profiles.toMutableList().apply { set(existingIdx, updated) }
        }
        return profiles + SavedPhoneProfile(
            id = mac,
            displayName = fallbackName,
            protocolId = protocolId,
            bluetoothAddress = mac,
            enabled = true,
            lastConnectedAtMs = nowMs,
        )
    }

    fun encodeProfilesJson(profiles: List<SavedPhoneProfile>): String = buildJsonArray {
        for (p in profiles) {
            add(
                buildJsonObject {
                    put("id", JsonPrimitive(p.id))
                    put("displayName", JsonPrimitive(p.displayName))
                    put("protocolId", JsonPrimitive(p.protocolId))
                    put("bluetoothAddress", JsonPrimitive(p.bluetoothAddress))
                    put("enabled", JsonPrimitive(p.enabled))
                    put("lastConnectedAtMs", JsonPrimitive(p.lastConnectedAtMs))
                },
            )
        }
    }.toString()

    fun decodeProfilesJson(raw: String?): List<SavedPhoneProfile> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = json.parseToJsonElement(raw) as? JsonArray ?: return emptyList()
            arr.mapNotNull { el ->
                val obj = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
                val mac = normalizeMac(obj["bluetoothAddress"]?.jsonPrimitive?.contentOrNull) ?: return@mapNotNull null
                val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { mac }
                val name = obj["displayName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { mac }
                val proto = obj["protocolId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { PROTOCOL_HICAR }
                val enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
                val lastAt = obj["lastConnectedAtMs"]?.jsonPrimitive?.longOrNull ?: 0L
                SavedPhoneProfile(
                    id = id,
                    displayName = name,
                    protocolId = proto,
                    bluetoothAddress = mac,
                    enabled = enabled,
                    lastConnectedAtMs = lastAt,
                )
            }.distinctBy { it.bluetoothAddress }
        }.getOrDefault(emptyList())
    }
}

/**
 * 单次多设备候选启动的代次追踪器（纯 JVM）：
 * - 记录启动前的协议 attempt 基线（[baselineAttempt]），忽略来自旧尝试的活跃/收尾/空闲状态转换；
 * - `targetEverBecameActive`（[becameActive]）仅在观察到属于当前启动且非 STOPPING 的活跃态后才置位；
 * - 兼容 StateFlow 合并（conflation）：若直接观察到新 attempt（`attempt > baselineAttempt`）已落回 IDLE，也判定当前候选结束。
 */
internal class CandidateAttemptTracker(
    val launchGeneration: Long,
    val protocolId: String,
    val baselineAttempt: Int,
) {
    enum class Outcome { IGNORE, ACTIVE, PROJECTING, ENDED }

    var becameActive: Boolean = false
        private set

    fun onWirelessState(phase: WirelessPhase, active: Boolean, attempt: Int): Outcome {
        if (protocolId != MultiDeviceLogic.PROTOCOL_HICAR) return Outcome.IGNORE
        if (attempt <= baselineAttempt) return Outcome.IGNORE
        return when {
            phase == WirelessPhase.PROJECTING -> {
                becameActive = true
                Outcome.PROJECTING
            }
            active && phase != WirelessPhase.STOPPING -> {
                becameActive = true
                Outcome.ACTIVE
            }
            phase == WirelessPhase.IDLE -> Outcome.ENDED
            else -> Outcome.IGNORE
        }
    }

    fun onExtensionState(phase: ProjectionPhase, attempt: Int): Outcome {
        if (protocolId == MultiDeviceLogic.PROTOCOL_HICAR) return Outcome.IGNORE
        if (attempt < baselineAttempt) return Outcome.IGNORE
        val isNewAttempt = attempt > baselineAttempt
        return when {
            phase == ProjectionPhase.PROJECTING -> {
                becameActive = true
                Outcome.PROJECTING
            }
            phase.isActive && phase != ProjectionPhase.STOPPING -> {
                becameActive = true
                Outcome.ACTIVE
            }
            phase == ProjectionPhase.IDLE && (becameActive || isNewAttempt) -> Outcome.ENDED
            else -> Outcome.IGNORE
        }
    }
}
