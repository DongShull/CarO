package io.github.dongshull.caro.settings

import io.github.dongshull.caro.core.common.identity.HostIdentity
import io.github.dongshull.caro.core.common.identity.IdentityAssets

/**
 * ModelId（8 位十六进制完整车型编号）手动覆盖校验与解析规则：
 * - 格式规范：与现有 [HostIdentity] 保持一致，统一转为 **8 位大写十六进制**（`[0-9A-F]{8}`，前 6 位 `modelId` + 后 2 位 `subModelId`；
 *   见 `IdentityAssets.parse` 对 `modelId`/`subModelId` 的 `.uppercase()` 规范与 `HostIdentity` 构造校验）。
 * - 未设置或配置非法时回退身份原值，不改变默认行为（逐字节一致）。
 */
object ModelIdPolicy {
    const val SOURCE_SETTINGS = "设置"
    const val SOURCE_DEFAULT = "身份默认"

    private val HEX8 = Regex("^[0-9a-fA-F]{8}$")

    /** 校验并规范化 8 位十六进制 ModelId；合法返回大写 8 位串，非法或空白返回 null。 */
    fun normalize(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (!HEX8.matches(trimmed)) return null
        return trimmed.uppercase()
    }

    /** 一次连接的 ModelId 解析结果：携带替换后的 [identity]、生效 8 位值 [modelId] 与来源标签 [source]。 */
    data class Resolved(
        val identity: IdentityAssets,
        val modelId: String,
        val source: String,
        val overridden: Boolean,
    )

    /**
     * 解析本次连接生效的身份与 ModelId：
     * - [rawOverride] 非空且合法 8 位十六进制时，按 6+2 拆分为 `modelId`/`subModelId` 替换 [base] 的 [HostIdentity]，
     *   其余身份字段（brand/deviceName/nearbyKeys/authService/authEnvelopeVersion）原样保留；
     * - 否则原样返回 [base]（默认行为逐字节不变）。
     */
    fun resolve(base: IdentityAssets, rawOverride: String?): Resolved {
        val normalized = normalize(rawOverride)
            ?: return Resolved(
                identity = base,
                modelId = base.host.fullModel,
                source = SOURCE_DEFAULT,
                overridden = false,
            )
        val updated = IdentityAssets(
            host = HostIdentity(
                modelId = normalized.substring(0, 6),
                subModelId = normalized.substring(6, 8),
                brand = base.host.brand,
                deviceName = base.host.deviceName,
            ),
            nearbyKeys = base.nearbyKeys,
            authService = base.authService,
            authEnvelopeVersion = base.authEnvelopeVersion,
        )
        return Resolved(
            identity = updated,
            modelId = normalized,
            source = SOURCE_SETTINGS,
            overridden = true,
        )
    }
}
