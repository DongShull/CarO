package io.github.dongshull.caro.connection

/**
 * 5 GHz 能力判定：设备 API 会骗人（投影仪已连 5180MHz，`is5GHzBandSupported()` 仍返回 false），
 * 因此以「API 支持、当前连接频率在 5GHz、扫描到 5GHz AP」任一为支持证据；只有 API 明确否定且没有反证时才说不支持。
 */
internal object WifiBandPolicy {
    /** 5GHz 频段（不含 5925MHz 起的 6GHz）。 */
    private const val MIN_5GHZ_MHZ = 4_900
    private const val MAX_5GHZ_MHZ_EXCLUSIVE = 5_925

    fun isFiveGigahertz(frequencyMHz: Int?): Boolean =
        frequencyMHz != null && frequencyMHz in MIN_5GHZ_MHZ until MAX_5GHZ_MHZ_EXCLUSIVE

    /**
     * @return true=支持，false=确证不支持，null=证据不足（界面不写支持/不支持，只显示频率）。
     */
    fun supportsFiveGigahertz(
        apiSupported: Boolean?,
        frequencyMHz: Int?,
        scanHasFiveGigahertz: Boolean?,
    ): Boolean? = when {
        apiSupported == true || isFiveGigahertz(frequencyMHz) || scanHasFiveGigahertz == true -> true
        apiSupported == false -> false
        else -> null
    }
}
