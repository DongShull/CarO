package io.github.dongshull.caro.platform.device

import java.util.Locale

/**
 * 车机硬件采样与性能判档纯 JVM 规则层（0.3.53 实测能力校准升级版）：
 * 1. **手动档位覆盖最高优先**：用户在设置页显式指定「高/中/低」档时无条件尊重选择；
 * 2. **内存硬底线与低配白名单安全兜底**：<2GB 内存或明确低配芯片（RK3228/全志 A33 等）强制 LOW 档（720p30/4Mbps）；
 * 3. **中配白名单仅作初始保守默认，实测硬件/投屏校准可自动升档**：
 *    - 命中 `MID_CHIPS`（如 `trinket` / `sm6115` 骁龙 662）后，绝不盲目锁死 30fps；
 *    - 结合 `MediaCodec` 真实 1080p@60 硬解探测、内存/刷新率/GPU/启发式评分硬件证据，以及投屏实测遥测自校准：
 *      达标自动校准升档 `HIGH`；未升档时只要硬解支持 1080p@60 且未被实测降级，MID 档亦允许 60fps（配合丢帧动态降码率）；
 * 4. **芯片中文易读命名**：将高通/联发科/瑞芯微/展锐/麒麟常见车机代号转为中英对照名称，供日志与首页硬件卡展示；
 * 5. **GPU 动效门控与隐私脱敏**：Adreno 5xx 以下或入门级 Mali GPU 自动关闭重动效；蓝牙 MAC 默认中段打码。
 */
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
    )

    enum class ClassificationSource(val label: String) {
        WHITELIST("芯片白名单"),
        HARDWARE_CALIBRATED("实测硬件校准"),
        RUNTIME_CALIBRATED("投屏实测校准"),
        MANUAL_OVERRIDE("手动档位覆盖"),
        HEURISTIC("启发式评分"),
        RAM_FLOOR_CAP("内存底线降档"),
    }

    data class ClassificationResult(
        val tier: PerformanceTier,
        val source: ClassificationSource,
        val score: Int,
        val matchedChip: String? = null,
        val disableHeavyGpuEffects: Boolean = false,
        /** 是否允许协商 60fps（LOW 档、硬解明确上限 <55fps 或投屏实测过载降级时为 false）。 */
        val allow60Fps: Boolean = tier != PerformanceTier.LOW,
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

    /** 综合手动覆盖、内存硬底线、芯片参考白名单、实测硬件证据与投屏遥测校准输出最终档位。 */
    fun classify(
        sample: HardwareSample,
        manualOverride: PerformanceTier? = null,
    ): ClassificationResult {
        val score = computeHeuristicScore(sample)
        val weakGpu = isWeakGpu(sample.gpuRenderer)
        val chipText = listOf(sample.socModel, sample.hardware, sample.board)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .lowercase(Locale.ROOT)
        val matchedKnownChip = if (chipText.isNotEmpty()) {
            LOW_CHIPS.firstOrNull { it in chipText }
                ?: MID_CHIPS.firstOrNull { it in chipText }
                ?: HIGH_CHIPS.firstOrNull { it in chipText }
        } else {
            null
        }

        // 0. 用户手动指定档位：最高优先级，跳过白名单/启发式限制。
        if (manualOverride != null) {
            return ClassificationResult(
                tier = manualOverride,
                source = ClassificationSource.MANUAL_OVERRIDE,
                score = score,
                matchedChip = matchedKnownChip,
                disableHeavyGpuEffects = manualOverride == PerformanceTier.LOW || weakGpu,
                allow60Fps = manualOverride != PerformanceTier.LOW,
                reason = "用户手动指定投屏画质档位：${manualOverride.label}（跳过自动压档）",
            )
        }

        val ramKnown = sample.totalMemBytes > 0L
        val ramBelow2G = ramKnown && sample.totalMemBytes < LOW_RAM_THRESHOLD_BYTES
        val hasMidRam = ramKnown && sample.totalMemBytes >= MID_RAM_THRESHOLD_BYTES
        val hasHighRam = ramKnown && sample.totalMemBytes >= HIGH_RAM_CALIBRATION_BYTES
        val runtimeDemoted = sample.runtimeCalibration == RuntimeCalibration.DEMOTED_30FPS
        val runtimeVerified60 = sample.runtimeCalibration == RuntimeCalibration.VERIFIED_60FPS
        val codecExplicitlyCaps30 = sample.hardware1080pMaxFps in 1..54 && !sample.hasHardware1080p60Avc
        val codecAllows60 = sample.hasHardware1080pAvc && !codecExplicitlyCaps30

        // 1. 内存硬底线：<2GB 一律走 LOW，避免白名单误判把低配车机卡死。
        if (ramBelow2G) {
            return ClassificationResult(
                tier = PerformanceTier.LOW,
                source = ClassificationSource.RAM_FLOOR_CAP,
                score = score,
                matchedChip = matchedKnownChip,
                disableHeavyGpuEffects = true,
                allow60Fps = false,
                reason = "总内存不足 2GB（${formatMemoryGb(sample.totalMemBytes)}），触发低配内存硬底线",
            )
        }

        // 2. 芯片白名单（LOW 硬兜底；MID 仅作初始保守默认，实测硬件/投屏校准达标即可升档 HIGH）。
        if (chipText.isNotEmpty()) {
            LOW_CHIPS.firstOrNull { it in chipText }?.let { hit ->
                val chipLabel = formatChipLabel(hit)
                return ClassificationResult(
                    tier = PerformanceTier.LOW,
                    source = ClassificationSource.WHITELIST,
                    score = score,
                    matchedChip = hit,
                    disableHeavyGpuEffects = true,
                    allow60Fps = false,
                    reason = "命中低配芯片白名单（$chipLabel）",
                )
            }
            MID_CHIPS.firstOrNull { it in chipText }?.let { hit ->
                val chipLabel = formatChipLabel(hit)
                if (runtimeDemoted) {
                    return ClassificationResult(
                        tier = PerformanceTier.MID,
                        source = ClassificationSource.RUNTIME_CALIBRATED,
                        score = score,
                        matchedChip = hit,
                        disableHeavyGpuEffects = weakGpu,
                        allow60Fps = false,
                        reason = "命中中配参考表（$chipLabel），且实测 60fps 解码持续过载，已校准保护上限 30fps",
                    )
                }
                if (runtimeVerified60 && sample.hasHardware1080pAvc && !weakGpu && hasMidRam) {
                    return ClassificationResult(
                        tier = PerformanceTier.HIGH,
                        source = ClassificationSource.RUNTIME_CALIBRATED,
                        score = score,
                        matchedChip = hit,
                        disableHeavyGpuEffects = false,
                        allow60Fps = true,
                        reason = "初始参考中配（$chipLabel），经真实投屏解码实测 60fps 零压力，自动校准升档 HIGH",
                    )
                }
                val refresh60 = sample.refreshRateHz >= 58f
                val staticHardwarePromotes = sample.hasHardware1080pAvc &&
                    !weakGpu &&
                    refresh60 &&
                    (
                        (hasHighRam && score >= 80) ||
                            (sample.hasHardware1080p60Avc && hasMidRam && sample.cpuCores >= 6 && score >= 76)
                        )
                if (staticHardwarePromotes) {
                    val codecTag = if (sample.hasHardware1080p60Avc) "1080p@60硬解" else "1080p硬解"
                    return ClassificationResult(
                        tier = PerformanceTier.HIGH,
                        source = ClassificationSource.HARDWARE_CALIBRATED,
                        score = score,
                        matchedChip = hit,
                        disableHeavyGpuEffects = false,
                        allow60Fps = true,
                        reason = "初始参考中配（$chipLabel），实测硬件达标（$codecTag/内存${formatMemoryGb(sample.totalMemBytes)}/${sample.refreshRateHz.toInt()}Hz/评分$score），自动校准升档 HIGH",
                    )
                }
                val midAllow60 = codecAllows60
                val fpsNote = if (midAllow60) "支持 60fps（丢帧自动降码率）" else "硬解 1080p 上限 ${sample.hardware1080pMaxFps}fps，保守封顶 30fps"
                return ClassificationResult(
                    tier = PerformanceTier.MID,
                    source = ClassificationSource.WHITELIST,
                    score = score,
                    matchedChip = hit,
                    disableHeavyGpuEffects = weakGpu,
                    allow60Fps = midAllow60,
                    reason = "命中中配芯片参考表（$chipLabel），$fpsNote",
                )
            }
            HIGH_CHIPS.firstOrNull { it in chipText }?.let { hit ->
                val chipLabel = formatChipLabel(hit)
                // 白名单命中 HIGH 但总内存明确小于 3.5 GiB（如 2~3GB 简配版）时保守降为 MID。
                val cappedTier = if (ramKnown && sample.totalMemBytes < MID_RAM_THRESHOLD_BYTES) {
                    PerformanceTier.MID
                } else {
                    PerformanceTier.HIGH
                }
                val allow60 = !runtimeDemoted && (cappedTier == PerformanceTier.HIGH || codecAllows60)
                val source = when {
                    runtimeDemoted -> ClassificationSource.RUNTIME_CALIBRATED
                    cappedTier == PerformanceTier.HIGH -> ClassificationSource.WHITELIST
                    else -> ClassificationSource.RAM_FLOOR_CAP
                }
                val reason = when {
                    runtimeDemoted -> "芯片 $chipLabel 命中高配表，但投屏实测 60fps 持续过载，已校准保护上限 30fps"
                    cappedTier == PerformanceTier.HIGH -> "命中高配芯片白名单（$chipLabel）"
                    else -> "芯片 $chipLabel 命中高配表，但内存为 ${formatMemoryGb(sample.totalMemBytes)}（<3.5GB），保守定档 MID"
                }
                return ClassificationResult(
                    tier = cappedTier,
                    source = source,
                    score = score,
                    matchedChip = hit,
                    disableHeavyGpuEffects = weakGpu,
                    allow60Fps = allow60,
                    reason = reason,
                )
            }
        }

        // 3. 白名单未命中 → 启发式评分兜底（绝不默认 HIGH；结合实测硬件与投屏校准）。
        val baseTier = when {
            score < 42 || !sample.hasHardware1080pAvc -> PerformanceTier.LOW
            score >= 76 && hasMidRam && sample.cpuCores >= 6 -> PerformanceTier.HIGH
            else -> PerformanceTier.MID
        }
        val finalTier = when {
            baseTier == PerformanceTier.MID && runtimeVerified60 && sample.hasHardware1080pAvc && !weakGpu && hasMidRam ->
                PerformanceTier.HIGH
            else -> baseTier
        }
        val finalSource = when {
            finalTier != baseTier -> ClassificationSource.RUNTIME_CALIBRATED
            runtimeDemoted && finalTier != PerformanceTier.LOW -> ClassificationSource.RUNTIME_CALIBRATED
            else -> ClassificationSource.HEURISTIC
        }
        val allow60 = finalTier != PerformanceTier.LOW &&
            !runtimeDemoted &&
            (finalTier == PerformanceTier.HIGH || codecAllows60)
        val finalWeakGpu = finalTier == PerformanceTier.LOW || weakGpu
        return ClassificationResult(
            tier = finalTier,
            source = finalSource,
            score = score,
            disableHeavyGpuEffects = finalWeakGpu,
            allow60Fps = allow60,
            reason = when {
                finalTier != baseTier -> "未命中芯片表，经真实投屏解码实测 60fps 达标，自动校准升档 HIGH（评分=$score）"
                runtimeDemoted && finalTier != PerformanceTier.LOW -> "启发式定档 ${finalTier.label}（评分=$score），但投屏实测 60fps 过载，已保护上限 30fps"
                else -> "未命中芯片白名单，按启发式评分=$score（${sample.cpuCores}核/${sample.maxCpuFreqKhz / 1000L}MHz/${formatMemoryGb(sample.totalMemBytes)}/1080p硬解=${sample.hasHardware1080pAvc}）定档 ${finalTier.label}"
            },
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

    /** 将单个芯片代号格式化为中英易读名称（例如 `trinket` → `高通骁龙 662 / SM6115（trinket）`）。 */
    fun formatChipLabel(rawChip: String?): String {
        val cleaned = rawChip?.trim().orEmpty()
        if (cleaned.isEmpty()) return "未知"
        val lower = cleaned.lowercase(Locale.ROOT)
        SOC_FRIENDLY_NAMES.firstOrNull { (key, _) -> key in lower }?.let { (_, label) ->
            return label
        }
        return cleaned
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
