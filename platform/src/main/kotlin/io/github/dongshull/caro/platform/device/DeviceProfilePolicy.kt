package io.github.dongshull.caro.platform.device

import java.util.Locale

/** 根据解码基准及投屏实测定档，硬件标识仅用于展示。 */
object DeviceProfilePolicy {
    const val ONE_GIB_BYTES = 1024L * 1024L * 1024L
    const val LOW_RAM_THRESHOLD_BYTES = 2L * ONE_GIB_BYTES
    const val MID_RAM_THRESHOLD_BYTES = 3_600L * 1024L * 1024L // ~3.5 GiB（标称 4GB 车机内核保留后常见可用 totalMem 为 3.6~3.8 GiB）
    const val HIGH_RAM_CALIBRATION_BYTES = 5_500L * 1024L * 1024L // ~5.4 GiB（标称 6GB/8GB 车机常见可用 totalMem）
    const val CACHE_TTL_MS = 30L * 24 * 60 * 60 * 1000

    /** 真实投屏会话实测校准结论（按 Build.FINGERPRINT 持久化，跨会话生效，绝不中途重建解码器）。 */
    enum class RuntimeCalibration(val label: String) {
        NONE("未校准"),
        VERIFIED_60FPS("实测60fps达标"),
        DEMOTED_30FPS("实测60fps过载回落30fps"),
        ;

        companion object {
            fun fromNameOrNull(raw: String?): RuntimeCalibration? = when (raw?.trim()?.uppercase(Locale.ROOT)) {
                "NONE" -> NONE
                "VERIFIED_60FPS" -> VERIFIED_60FPS
                "DEMOTED_30FPS" -> DEMOTED_30FPS
                else -> null
            }
        }
    }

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
        /** `MediaCodecInfo.VideoCapabilities.areSizeAndRateSupported(1920, 1080, 60.0)` 实测结果。 */
        val hasHardware1080p60Avc: Boolean = false,
        /** 硬件 H.264 解码器在 1080p 下上报的最高支持帧率（0 表示系统未上报范围）。 */
        val hardware1080pMaxFps: Int = 0,
        /** 真实投屏会话统计写入的实测校准标记。 */
        val runtimeCalibration: RuntimeCalibration = RuntimeCalibration.NONE,
        val benchmarkTier: PerformanceTier? = null,
    )

    enum class ClassificationSource(val label: String) {
        CONSERVATIVE_DEFAULT("基准测量前的保守档"),
        HARDWARE_ESTIMATE("硬件能力估算"),
        DECODE_BENCHMARK("解码基准"),
        RUNTIME_CALIBRATED("投屏实测校准"),
        MANUAL_OVERRIDE("手动档位覆盖"),
        RAM_FLOOR_CAP("内存底线降档"),
    }

    data class ClassificationResult(
        val tier: PerformanceTier,
        val source: ClassificationSource,
        val score: Int,
        val disableHeavyGpuEffects: Boolean = false,
        /** 是否允许协商 60fps（LOW 档、硬解明确上限 <55fps 或投屏实测过载降级时为 false）。 */
        val allow60Fps: Boolean = tier != PerformanceTier.LOW,
        val reason: String,
    )

    /** 常见车机芯片代号 -> 中文易读名称（按匹配特异性从高到低排列）。 */
    private val SOC_FRIENDLY_NAMES: List<Pair<String, String>> = listOf(
        "sa8295" to "高通骁龙 8295",
        "sa8255" to "高通骁龙 8255",
        "sa8195" to "高通骁龙 8195",
        "sa8155" to "高通骁龙 8155",
        "msmnile" to "高通骁龙 8155 / SM8150",
        "sm8150" to "高通骁龙 855 / SM8150",
        "sm8250" to "高通骁龙 865 / SM8250",
        "qcs8250" to "高通骁龙 865 / QCS8250",
        "kona" to "高通骁龙 865 / SM8250",
        "sm8350" to "高通骁龙 888 / SM8350",
        "lahaina" to "高通骁龙 888 / SM8350",
        "sm8450" to "高通骁龙 8 Gen 1 / SM8450",
        "taro" to "高通骁龙 8 Gen 1 / SM8450",
        "sm8550" to "高通骁龙 8 Gen 2 / SM8550",
        "kalama" to "高通骁龙 8 Gen 2 / SM8550",
        "qcm6490" to "高通 QCM6490",
        "sm7325" to "高通骁龙 778G / SM7325",
        "sm7125" to "高通骁龙 720G / SM7125",
        "sm6350" to "高通骁龙 690 / SM6350",
        "sm6225" to "高通骁龙 680 / SM6225",
        "sm6150" to "高通骁龙 675 / SM6150",
        "sm6125" to "高通骁龙 665 / SM6125",
        "qcm6125" to "高通骁龙 665 / QCM6125",
        "qcs6125" to "高通骁龙 665 / QCS6125",
        "sm6115" to "高通骁龙 662 / SM6115",
        "trinket" to "高通骁龙 662 / SM6115（trinket）",
        "bengal" to "高通骁龙 662 / SM6115（bengal）",
        "sm4250" to "高通骁龙 460 / SM4250",
        "sdm845" to "高通骁龙 845",
        "sdm710" to "高通骁龙 710",
        "sdm670" to "高通骁龙 670",
        "sdm660" to "高通骁龙 660",
        "sdm636" to "高通骁龙 636",
        "sdm632" to "高通骁龙 632",
        "sdm625" to "高通骁龙 625",
        "msm8953" to "高通骁龙 625 / MSM8953",
        "msm8996" to "高通骁龙 820 / MSM8996",
        "sdm450" to "高通骁龙 450",
        "msm8940" to "高通骁龙 435 / MSM8940",
        "msm8937" to "高通骁龙 430 / MSM8937",
        "msm8917" to "高通骁龙 425 / MSM8917",
        "msm8916" to "高通骁龙 410 / MSM8916",
        "msm8909" to "高通骁龙 210 / MSM8909",
        "kirin9000" to "华为麒麟 9000",
        "kirin990" to "华为麒麟 990",
        "mt8678" to "联发科 MT8678 车规芯片",
        "mt8675" to "联发科 MT8675 车规芯片",
        "mt8667" to "联发科 MT8667 车规芯片",
        "mt8666" to "联发科 MT8666 车规芯片",
        "mt6771" to "联发科 Helio P60 / MT6771",
        "mt6765" to "联发科 Helio P35 / MT6765",
        "mt8227" to "联发科 MT8227L 入门车机芯片",
        "mt8127" to "联发科 MT8127 入门芯片",
        "dimensity" to "联发科天玑系列",
        "rk3588" to "瑞芯微 RK3588",
        "rk3568" to "瑞芯微 RK3568",
        "rk3566" to "瑞芯微 RK3566",
        "rk3399" to "瑞芯微 RK3399",
        "rk3328" to "瑞芯微 RK3328",
        "rk3326" to "瑞芯微 RK3326",
        "rk3229" to "瑞芯微 RK3229",
        "rk3228" to "瑞芯微 RK3228",
        "rk3188" to "瑞芯微 RK3188",
        "uis7862" to "紫光展锐 UIS7862",
        "ums512" to "紫光展锐 UMS512 / T618",
        "sc9863" to "紫光展锐 SC9863A",
        "sc9832" to "紫光展锐 SC9832E",
        "sc7731" to "紫光展锐 SC7731",
        "allwinner" to "全志车机芯片",
        "sun50i" to "全志 64 位芯片（sun50i）",
        "sun8i" to "全志芯片（sun8i）",
        "a33" to "全志 A33",
    )

    private val ADRENO_REGEX = Regex("""adreno\s*(?:\(tm\)\s*)?(\d{3})""", RegexOption.IGNORE_CASE)
    private val WEAK_GPU_HINTS = listOf(
        "mali-400", "mali-450", "mali-t720", "mali-t820", "mali-t830",
        "powervr sgx", "ge8100", "ge8300", "ge8320", "swiftshader", "llvmpipe",
    )

    fun classify(sample: HardwareSample, manualOverride: PerformanceTier? = null): ClassificationResult {
        val weakGpu = isWeakGpu(sample.gpuRenderer)
        val score = computeHeuristicScore(sample)
        val benchmark = sample.benchmarkTier
        val demoted = sample.runtimeCalibration == RuntimeCalibration.DEMOTED_30FPS
        val verified = sample.runtimeCalibration == RuntimeCalibration.VERIFIED_60FPS
        val memoryLimited = sample.totalMemBytes in 1L until LOW_RAM_THRESHOLD_BYTES
        val hardwareCanProbe60 = sample.hasHardware1080pAvc && score >= 75 &&
            (sample.hasHardware1080p60Avc || sample.hardware1080pMaxFps >= 60)
        val canProbe60 = sample.refreshRateHz >= 58f && !demoted && !memoryLimited &&
            (verified || benchmark == PerformanceTier.HIGH || (benchmark == null && hardwareCanProbe60))
        val tier = manualOverride ?: when {
            memoryLimited -> PerformanceTier.LOW
            canProbe60 && verified -> PerformanceTier.HIGH
            demoted || verified -> PerformanceTier.MID
            benchmark != null && benchmark != PerformanceTier.HIGH -> benchmark
            benchmark == PerformanceTier.HIGH || hardwareCanProbe60 -> PerformanceTier.MID
            sample.hasHardware1080pAvc && score >= 65 -> PerformanceTier.MID
            else -> PerformanceTier.LOW
        }
        val source = when {
            manualOverride != null -> ClassificationSource.MANUAL_OVERRIDE
            memoryLimited -> ClassificationSource.RAM_FLOOR_CAP
            demoted || verified -> ClassificationSource.RUNTIME_CALIBRATED
            benchmark != null -> ClassificationSource.DECODE_BENCHMARK
            tier != PerformanceTier.LOW -> ClassificationSource.HARDWARE_ESTIMATE
            else -> ClassificationSource.CONSERVATIVE_DEFAULT
        }
        val reason = when {
            manualOverride != null -> "用户手动指定画质档位"
            memoryLimited -> "内存低于 2GiB，使用保守档"
            demoted -> "投屏实测过载，保护上限 30fps"
            verified -> "采用历史 60fps 上屏实测校准"
            benchmark == null && tier != PerformanceTier.LOW -> "尚无可用基准，按硬解能力与评分估档"
            benchmark == null -> "尚无可用基准，硬件能力不足以提升档位"
            canProbe60 -> "解码基准达到 1080p60，使用中档试跑"
            else -> "采用解码基准档位"
        }
        return ClassificationResult(
            tier = tier,
            source = source,
            score = score,
            disableHeavyGpuEffects = tier == PerformanceTier.LOW || weakGpu,
            allow60Fps = if (manualOverride != null) manualOverride != PerformanceTier.LOW else canProbe60,
            reason = reason,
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
            sample.totalMemBytes >= HIGH_RAM_CALIBRATION_BYTES -> 30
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

    /**
     * 综合 SoC / Hardware / Board 与可选 GPU 名称输出车主易读的芯片中文名：
     * 例如 `trinket` + `Adreno (TM) 610` → `高通骁龙 662 / SM6115（trinket，Adreno 610）`。
     */
    fun formatSocDisplayName(
        socModel: String = "",
        hardware: String = "",
        board: String = "",
        gpuRenderer: String = "",
        includeGpu: Boolean = false,
    ): String {
        val combined = listOf(socModel, hardware, board)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .lowercase(Locale.ROOT)
        val matchedName = if (combined.isNotEmpty()) {
            SOC_FRIENDLY_NAMES.firstOrNull { (key, _) -> key in combined }?.second
        } else {
            null
        }
        val base = matchedName ?: socModel.ifBlank { hardware.ifBlank { board } }.ifBlank { "未知" }
        if (!includeGpu || gpuRenderer.isBlank()) return base
        val cleanGpu = gpuRenderer.replace("(TM)", "", ignoreCase = true)
            .replace(Regex("""\s+"""), " ")
            .trim()
        return if (base.endsWith("）")) {
            "${base.dropLast(1)}，$cleanGpu）"
        } else {
            "$base（$cleanGpu）"
        }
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

    /** 将字节数格式化为易读内存容量（如 `7.4G` / `2.0G`）。 */
    fun formatMemoryGb(totalMemBytes: Long): String {
        if (totalMemBytes <= 0L) return "未知"
        val gb = totalMemBytes.toDouble() / ONE_GIB_BYTES.toDouble()
        return String.format(Locale.US, "%.1fG", gb)
    }

    /** 隐私脱敏 MAC：保留前两段与末段，中段以 `••:••` 遮蔽（如 `AA:BB:••:••:EE:FF`）。 */
    fun maskMac(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return "未知"
        val parts = text.split(':')
        if (parts.size != 6) return text
        return "${parts[0]}:${parts[1]}:••:••:${parts[4]}:${parts[5]}"
    }
}
