package io.github.dongshull.caro.wifi

import io.github.dongshull.caro.platform.wifi.CarHotspotPreparation
import io.github.dongshull.caro.platform.wifi.CarHotspotSettings
import io.github.dongshull.caro.platform.wifi.WifiBand

internal data class HotspotCacheKey(
    val preferredBand: WifiBand,
    val allowAutoOpen: Boolean,
    val manualFingerprint: Int,
)

internal enum class HotspotCacheInvalidation(val label: String) {
    NO_CACHE("尚无预探测缓存"),
    EXPIRED("缓存已过期"),
    PREFS_CHANGED("热点偏好或自动打开开关已变更"),
    AP_STATE_CHANGED("宿主机热点开关状态已变化"),
    MANUAL_INVALIDATED("设置变更主动失效"),
}

internal sealed interface HotspotCacheLookup {
    data class Hit(
        val preparation: CarHotspotPreparation,
        val ageMillis: Long,
        val autoConfigured: Boolean,
    ) : HotspotCacheLookup

    data class Miss(val reason: HotspotCacheInvalidation) : HotspotCacheLookup
}

/**
 * 宿主机热点探测结果缓存策略（纯 JVM 可测）：
 * - 命中条件：未过期 + 偏好/开关/手动回退未变 + 本地快查 AP 开关状态未与缓存矛盾；
 * - 失效条件：
 *   1. 无缓存（未完成预探测或设置变更触发 [invalidate]）；
 *   2. 过期（[CarHotspotPreparation.Ready] 默认 5 分钟，[CarHotspotPreparation.Blocked] 默认 30 秒）；
 *   3. 期望频段、「自动打开车机热点」开关、手动回退配置任意变化；
 *   4. 接入瞬间本地轻量快查发现宿主机热点开关状态（开/关）与缓存快照不一致。
 */
internal class HostHotspotCache(
    private val readyTtlMillis: Long = DEFAULT_READY_TTL_MS,
    private val blockedTtlMillis: Long = DEFAULT_BLOCKED_TTL_MS,
) {
    private data class Entry(
        val key: HotspotCacheKey,
        val preparation: CarHotspotPreparation,
        val apActiveSnapshot: Boolean?,
        val autoConfigured: Boolean,
        val probedAtMillis: Long,
        val ttlMillis: Long,
    )

    private var entry: Entry? = null
    private var lastInvalidation: HotspotCacheInvalidation? = null

    fun lookup(
        key: HotspotCacheKey,
        currentApActive: Boolean?,
        nowMillis: Long,
    ): HotspotCacheLookup {
        val current = entry ?: return HotspotCacheLookup.Miss(lastInvalidation ?: HotspotCacheInvalidation.NO_CACHE)
        val age = nowMillis - current.probedAtMillis
        if (age < 0L || age >= current.ttlMillis) {
            return HotspotCacheLookup.Miss(HotspotCacheInvalidation.EXPIRED)
        }
        if (current.key != key) {
            return HotspotCacheLookup.Miss(HotspotCacheInvalidation.PREFS_CHANGED)
        }
        if (currentApActive != null) {
            if (current.apActiveSnapshot != null && currentApActive != current.apActiveSnapshot) {
                return HotspotCacheLookup.Miss(HotspotCacheInvalidation.AP_STATE_CHANGED)
            }
            if (current.preparation is CarHotspotPreparation.Ready && currentApActive != current.preparation.alreadyOn) {
                return HotspotCacheLookup.Miss(HotspotCacheInvalidation.AP_STATE_CHANGED)
            }
        }
        return HotspotCacheLookup.Hit(current.preparation, age, current.autoConfigured)
    }

    fun store(
        key: HotspotCacheKey,
        preparation: CarHotspotPreparation,
        apActiveSnapshot: Boolean?,
        autoConfigured: Boolean,
        nowMillis: Long,
    ) {
        val ttl = if (preparation is CarHotspotPreparation.Ready) readyTtlMillis else blockedTtlMillis
        entry = Entry(
            key = key,
            preparation = preparation,
            apActiveSnapshot = apActiveSnapshot,
            autoConfigured = autoConfigured,
            probedAtMillis = nowMillis,
            ttlMillis = ttl,
        )
        lastInvalidation = null
    }

    /** 主动使缓存失效；之前存在缓存时返回 true。 */
    fun invalidate(reason: HotspotCacheInvalidation = HotspotCacheInvalidation.MANUAL_INVALIDATED): Boolean {
        val had = entry != null
        entry = null
        lastInvalidation = reason
        return had
    }

    fun hasEntry(): Boolean = entry != null

    companion object {
        const val DEFAULT_READY_TTL_MS = 5 * 60_000L
        const val DEFAULT_BLOCKED_TTL_MS = 30_000L

        /** 计算手动回退配置的摘要指纹（不暴露明文密码）。 */
        fun manualFingerprint(manual: CarHotspotSettings?): Int {
            if (manual == null) return 0
            var h = manual.networkName.hashCode()
            h = 31 * h + manual.passphrase.hashCode()
            h = 31 * h + manual.band.ordinal
            return h
        }
    }
}
