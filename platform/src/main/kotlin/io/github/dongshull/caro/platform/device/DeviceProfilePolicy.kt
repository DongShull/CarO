package io.github.dongshull.caro.platform.device

import java.util.Locale

/**
 * 车机硬件采样与性能判档纯 JVM 规则层（0.3.50 DeviceProfile）：
 * 1. **白名单优先**：命中已知芯片白名单直接定档（同时受 <2GB 内存硬底线保护，白名单误判比漏判更危险）；
 * 2. **启发式评分兜底**：深度定制车机改写 Build 值未命中白名单时，按核数 + 最高频率 + 总内存 + 1080p 硬解能力加权打分，**绝不默认 HIGH**；
 * 3. **GPU 动效门控**：Adreno 5xx 以下或入门级 Mali GPU 自动关闭重动效与光泽特效；
 * 4. **隐私脱敏**：蓝牙/Wi-Fi MAC 默认打码 `AA:BB:••:••:CC`，供首页硬件信息卡片与诊断日志安全展示。
 */
object DeviceProfilePolicy {
    const val ONE_GIB_BYTES = 1024L * 1024L * 1024L
    const val LOW_RAM_THRESHOLD_BYTES = 2L * ONE_GIB_BYTES
    const val MID_RAM_THRESHOLD_BYTES = 3_600L * 1024L * 1024L // ~3.5 GiB（标称 4GB 车机内核保留后常见可用 totalMem 为 3.6~3.8 GiB）
    const val CACHE_TTL_MS = 30L * 24 * 60 * 60 * 1000

    data class HardwareSample(
        val socModel: String = "",
        val hardware: String = "",
        val board: String = "",
        val cpuCores: Int = 4,
        val maxCpuFreqKhz: Long = 0L,
        val bigCoreCount: Int = 0,
        val totalMemBytes: Long = 0L,
        val gpuRenderer: String = "",
        val hasHardware1080pAvc: Boolean = true,
        val screenWidthPx: Int = 1280,
        val screenHeightPx: Int = 720,
        val refreshRateHz: Float = 60f,
        val sdkInt: Int = 29,
    )

    enum class ClassificationSource(val label: String) {
        WHITELIST("芯片白名单"),
        HEURISTIC("启发式评分"),
        RAM_FLOOR_CAP("内存底线降档"),
    }

    data class ClassificationResult(
        val tier: PerformanceTier,
        val source: ClassificationSource,
        val score: Int,
        val matchedChip: String? = null,
        val disableHeavyGpuEffects: Boolean = false,
        val reason: String,
    )

    private val HIGH_CHIPS = listOf(
        "fvp", "sdm660", "sdm670", "sdm710", "sdm845",
        "sm6125", "sm6150", "sm6225", "sm6350", "sm7125", "sm7325",
        "sm8150", "sm8250", "sm8350", "sm8450", "sm8550",
        "sa8155", "sa8195", "sa8255", "sa8295",
        "qcm6125", "qcm6490", "qcs6125", "qcs8250",
        "msmnile", "kona", "lahaina", "taro", "kalama",
        "mt8675", "mt8678", "dimensity", "kirin990", "kirin9000", "rk3588",
    )

    private val MID_CHIPS = listOf(
        "msm8953", "msm8996", "sdm450", "sdm625", "sdm632", "sdm636",
        "sm4250", "sm6115", "bengal", "trinket",
        "mt6765", "mt6771", "mt8666", "mt8667",
        "rk3399", "rk3566", "rk3568", "uis7862", "ums512", "sc9863",
    )

    private val LOW_CHIPS = listOf(
        "rk3228", "rk3229", "rk3128", "rk3126", "rk3188", "rk3326", "rk3328",
        "a33", "sun8i", "sun50i", "allwinner",
        "mt8127", "mt8227", "mt6580", "mt6735", "mt6737",
        "msm8909", "msm8916", "msm8917", "msm8937", "msm8940",
        "sc7731", "sc9832",
    )

    private val ADRENO_REGEX = Regex("""adreno\s*(?:\(tm\)\s*)?(\d{3})""", RegexOption.IGNORE_CASE)
    private val WEAK_GPU_HINTS = listOf(
        "mali-400", "mali-450", "mali-t720", "mali-t820", "mali-t830",
        "powervr sgx", "ge8100", "ge8300", "ge8320", "swiftshader", "llvmpipe",
    )

    /** 综合白名单与启发式打分输出最终硬件档位。 */
    fun classify(sample: HardwareSample): ClassificationResult {
        val score = computeHeuristicScore(sample)
        val ramKnown = sample.totalMemBytes > 0L
        val ramBelow2G = ramKnown && sample.totalMemBytes < LOW_RAM_THRESHOLD_BYTES

        // 1. 内存硬底线：<2GB 一律走 LOW，避免白名单误判把低配车机卡死。
        if (ramBelow2G) {
            return ClassificationResult(
                tier = PerformanceTier.LOW,
                source = ClassificationSource.RAM_FLOOR_CAP,
                score = score,
                disableHeavyGpuEffects = true,
                reason = "总内存不足 2GB（${formatMemoryGb(sample.totalMemBytes)}），触发低配内存硬底线",
            )
        }

        // 2. 芯片白名单优先（检查 SOC_MODEL / HARDWARE / BOARD，LOW 优先于 MID/HIGH 防止子串误判）。
        val chipText = listOf(sample.socModel, sample.hardware, sample.board)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .lowercase(Locale.ROOT)
        if (chipText.isNotEmpty()) {
            LOW_CHIPS.firstOrNull { it in chipText }?.let { hit ->
                return ClassificationResult(
                    tier = PerformanceTier.LOW,
                    source = ClassificationSource.WHITELIST,
                    score = score,
                    matchedChip = hit,
                    disableHeavyGpuEffects = true,
                    reason = "命中低配芯片白名单（$hit）",
                )
            }
            MID_CHIPS.firstOrNull { it in chipText }?.let { hit ->
                val weakGpu = isWeakGpu(sample.gpuRenderer)
                return ClassificationResult(
                    tier = PerformanceTier.MID,
                    source = ClassificationSource.WHITELIST,
                    score = score,
                    matchedChip = hit,
                    disableHeavyGpuEffects = weakGpu,
                    reason = "命中中配芯片白名单（$hit）",
                )
            }
            HIGH_CHIPS.firstOrNull { it in chipText }?.let { hit ->
                // 白名单命中 HIGH 但总内存明确小于 3.5 GiB（如 2~3GB 简配版）时保守降为 MID。
                val cappedTier = if (ramKnown && sample.totalMemBytes < MID_RAM_THRESHOLD_BYTES) {
                    PerformanceTier.MID
                } else {
                    PerformanceTier.HIGH
                }
                val weakGpu = isWeakGpu(sample.gpuRenderer)
                return ClassificationResult(
                    tier = cappedTier,
                    source = if (cappedTier == PerformanceTier.HIGH) ClassificationSource.WHITELIST else ClassificationSource.RAM_FLOOR_CAP,
                    score = score,
                    matchedChip = hit,
                    disableHeavyGpuEffects = weakGpu,
                    reason = if (cappedTier == PerformanceTier.HIGH) {
                        "命中高配芯片白名单（$hit）"
                    } else {
                        "芯片 $hit 命中高配表，但内存为 ${formatMemoryGb(sample.totalMemBytes)}（<3.5GB），保守定档 MID"
                    },
                )
            }
        }

        // 3. 白名单未命中 → 启发式评分兜底（绝不默认 HIGH）。
        val hasHighRam = ramKnown && sample.totalMemBytes >= MID_RAM_THRESHOLD_BYTES
        val tier = when {
            score < 42 || !sample.hasHardware1080pAvc -> PerformanceTier.LOW
            score >= 76 && hasHighRam && sample.cpuCores >= 6 -> PerformanceTier.HIGH
            else -> PerformanceTier.MID
        }
        val weakGpu = tier == PerformanceTier.LOW || isWeakGpu(sample.gpuRenderer)
        return ClassificationResult(
            tier = tier,
            source = ClassificationSource.HEURISTIC,
            score = score,
            disableHeavyGpuEffects = weakGpu,
            reason = "未命中芯片白名单，按启发式评分=$score（${sample.cpuCores}核/${sample.maxCpuFreqKhz / 1000L}MHz/${formatMemoryGb(sample.totalMemBytes)}/1080p硬解=${sample.hasHardware1080pAvc}）定档 ${tier.label}",
        )
    }

    /** 加权启发式评分（0~100）：核数 25 + 最高主频 25 + 总内存 30 + 1080p 硬解能力 20。 */
    fun computeHeuristicScore(sample: HardwareSample): Int {
        val coreScore = when {
            sample.cpuCores >= 8 -> 25
            sample.cpuCores >= 6 -> 20
            sample.cpuCores >= 4 -> 12
            else -> 4
        }
        val freqMhz = sample.maxCpuFreqKhz / 1000L
        val freqScore = when {
            freqMhz >= 2_100L -> 25
            freqMhz >= 1_800L -> 18
            freqMhz >= 1_400L -> 12
            freqMhz > 0L -> 5
            else -> 10 // 读不到 cpufreq 时按保守中值，不给高分
        }
        val memScore = when {
            sample.totalMemBytes >= 5_500L * 1024L * 1024L -> 30
            sample.totalMemBytes >= MID_RAM_THRESHOLD_BYTES -> 25
            sample.totalMemBytes >= LOW_RAM_THRESHOLD_BYTES -> 15
            sample.totalMemBytes > 0L -> 4
            else -> 12
        }
        val codecScore = if (sample.hasHardware1080pAvc) 20 else 0
        val pixelCount = sample.screenWidthPx.toLong() * sample.screenHeightPx.toLong()
        // 超高分屏（>2.5M 像素）但非 8 核时略扣吞吐预算分，防高分低配车机误判 HIGH
        val pixelPenalty = if (pixelCount > 2_500_000L && sample.cpuCores < 8) 8 else 0
        return (coreScore + freqScore + memScore + codecScore - pixelPenalty).coerceIn(0, 100)
    }

    /** Adreno 5xx 以下（如 3xx/4xx）或入门级 Mali/PowerVR GPU 自动禁用重动效。 */
    fun isWeakGpu(gpuRenderer: String?): Boolean {
        if (gpuRenderer.isNullOrBlank()) return false
        val lower = gpuRenderer.lowercase(Locale.ROOT)
        if (WEAK_GPU_HINTS.any { it in lower }) return true
        val adrenoNum = ADRENO_REGEX.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (adrenoNum != null && adrenoNum < 500) return true
        return false
    }

    /** 将字节数格式化为易读内存容量（如 `3.8 GB` / `2.0 GB`）。 */
    fun formatMemoryGb(totalMemBytes: Long): String {
        if (totalMemBytes <= 0L) return "未知"
        val gb = totalMemBytes.toDouble() / ONE_GIB_BYTES.toDouble()
        return String.format(Locale.US, "%.1fG", gb)
    }

    /** 隐私脱敏 MAC：保留前两段与末段，中段以 `••:••` 遮蔽（如 `AA:BB:••:••:EE:FF` 或 `AA:BB:••:••:CC`）。 */
    fun maskMac(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return "未知"
        val parts = text.split(':')
        if (parts.size != 6) return text
        return "${parts[0]}:${parts[1]}:••:••:${parts[4]}:${parts[5]}"
    }
}
