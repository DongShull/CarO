package io.github.dongshull.caro.device

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecList
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES10
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.dongshull.caro.platform.device.ActiveDeviceTier
import io.github.dongshull.caro.platform.device.DeviceProfilePolicy
import io.github.dongshull.caro.platform.device.DeviceTierParams
import io.github.dongshull.caro.platform.device.DynamicTierController
import io.github.dongshull.caro.platform.device.PerformanceTier
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 车机性能画像不可变快照（供 Compose `LocalDeviceProfile` 与首页 `HardwareInfoCard` 零阻塞只读消费）。
 */
internal data class DeviceProfileSnapshot(
    val sampled: Boolean = false,
    val fromCache: Boolean = false,
    val hardwareTier: PerformanceTier = PerformanceTier.LOW,
    val effectiveTier: PerformanceTier = PerformanceTier.LOW,
    /** 自动判档结果（不含手动覆盖），供设置页「自动（当前：X）」展示。 */
    val autoTier: PerformanceTier = PerformanceTier.LOW,
    /** 用户手动覆盖档位（null 表示自动）。 */
    val manualTierOverride: PerformanceTier? = null,
    /** 是否允许协商 60fps（受硬件硬解能力、投屏实测校准与手动覆盖共同决定）。 */
    val allow60Fps: Boolean = false,
    val memoryPressureTrimmed: Boolean = false,
    val disableHeavyGpuEffects: Boolean = false,
    val source: DeviceProfilePolicy.ClassificationSource = DeviceProfilePolicy.ClassificationSource.CONSERVATIVE_DEFAULT,
    val score: Int = 50,
    val reason: String = "等待后台解码基准…",
    val sample: DeviceProfilePolicy.HardwareSample = DeviceProfilePolicy.HardwareSample(),
) {
    val hardwareParams: DeviceTierParams get() = DeviceTierParams.forTier(hardwareTier)
    val effectiveParams: DeviceTierParams get() = DeviceTierParams.forTier(effectiveTier)

    /** 实际可协商的最大帧率上限（考虑 `allow60Fps` 硬件/实测门控）。 */
    val effectiveMaxFps: Int
        get() = if (allow60Fps) effectiveParams.maxFps else minOf(effectiveParams.maxFps, 30)

    /** 动效总开关：LOW 档、内存紧张降档或低端 GPU 时统一关闭呼吸/循环/重动效，换静态值。 */
    val enableUiAnimations: Boolean
        get() = effectiveParams.enableUiAnimations && !disableHeavyGpuEffects && !memoryPressureTrimmed

    /** 车主易读的芯片中文名（例如 `高通骁龙 662 / SM6115（trinket）`）。 */
    val socDisplayName: String
        get() = DeviceProfilePolicy.formatSocDisplayName(
            socModel = sample.socModel,
            hardware = sample.hardware,
            board = sample.board,
        )

    /** 带 GPU 型号的芯片完整中文名（例如 `高通骁龙 662 / SM6115（trinket，Adreno 610）`）。 */
    val socDisplayNameWithGpu: String
        get() = DeviceProfilePolicy.formatSocDisplayName(
            socModel = sample.socModel,
            hardware = sample.hardware,
            board = sample.board,
            gpuRenderer = sample.gpuRenderer,
            includeGpu = true,
        )

    /** 首页折叠态单行摘要：`高通骁龙 662 / SM6115（trinket） · 8核 · 7.4G`。 */
    val compactSummary: String
        get() {
            val ram = DeviceProfilePolicy.formatMemoryGb(sample.totalMemBytes)
            return "$socDisplayName · ${sample.cpuCores}核 · $ram"
        }
}

/** 当前活跃投屏的实时轻量遥测（供首页车机信息卡折叠第二行展示，空闲时自动回落为档位上限）。 */
internal data class ProjectionTelemetry(
    val active: Boolean = false,
    val fps: Int = 0,
    val bitrateBps: Int = 0,
    val linkSummary: String = "",
)

/** Compose 根级 CompositionLocal：子组件只读缓存态，严禁在组合期现场读 `/proc` / Binder / GL。 */
internal val LocalDeviceProfile = staticCompositionLocalOf { DeviceProfileSnapshot() }

/**
 * 车机设备性能画像与动态流畅度调优单例（0.3.50/0.3.53 实测校准版）：
 * - 采样在启动预热后台线程异步执行（含安全离屏 1x1 EGL14 上下文读取 `GL_RENDERER` 与 `VideoCapabilities` 1080p@60 硬解探测），绝不阻塞主线程；
 * - 硬件画像按 `Build.FINGERPRINT` + `CACHE_SCHEMA_VERSION` 持久缓存 30 天（结构升级时自动失效重采）；
 * - 支持设置页手动档位覆盖（即时更新 UI/缓存策略，画布上限下次连接生效）与投屏实测遥测自校准（绝不中途重建解码器）；
 * - 采样与判档日志写入 `CarO-DeviceProfile`（含中英对照芯片名），自动进入 `DiagnosticsLogPipeline` 便于排查。
 */
internal object DeviceProfile {
    private const val TAG = "CarO-DeviceProfile"
    private const val PREFS_NAME = "caro-device-profile"
    private const val CACHE_SCHEMA_VERSION = 2
    private const val KEY_CACHE_VERSION = "cache_schema_version"
    private const val KEY_SAMPLED_AT = "sampled_at_ms"
    private const val KEY_FINGERPRINT = "build_fingerprint"
    private const val KEY_SOC = "soc_model"
    private const val KEY_HARDWARE = "hardware"
    private const val KEY_BOARD = "board"
    private const val KEY_CPU_CORES = "cpu_cores"
    private const val KEY_MAX_FREQ_KHZ = "max_freq_khz"
    private const val KEY_BIG_CORES = "big_cores"
    private const val KEY_TOTAL_MEM = "total_mem_bytes"
    private const val KEY_GPU = "gpu_renderer"
    private const val KEY_HW_1080P = "hw_1080p_avc"
    private const val KEY_HW_1080P_60 = "hw_1080p60_avc"
    private const val KEY_HW_1080P_MAX_FPS = "hw_1080p_max_fps"
    private const val KEY_SCREEN_W = "screen_w"
    private const val KEY_SCREEN_H = "screen_h"
    private const val KEY_REFRESH_HZ = "refresh_hz"
    private const val KEY_RUNTIME_CALIBRATION = "runtime_calibration_presentation_v2"
    private const val KEY_RUNTIME_CALIBRATION_FP = "runtime_calibration_fp"

    private data class HardwareCodecProbe(
        val supports1080p: Boolean,
        val supports1080p60: Boolean,
        val max1080pFps: Int,
    )

    private const val BENCHMARK_CACHE_KEY = "decode_benchmark_v2"
    private const val BENCHMARK_CACHE_TIME = "decode_benchmark_v2_at"
    private val benchmarkWorkerActive = AtomicBoolean(false)
    private val benchmarkRetryAfter = java.util.concurrent.atomic.AtomicLong(0L)
    private val benchmarkRunning = MutableStateFlow(false)
    val isBenchmarkRunning: StateFlow<Boolean> = benchmarkRunning.asStateFlow()

    private val warmed = AtomicBoolean(false)
    private val controller = DynamicTierController(hardwareTier = PerformanceTier.LOW)
    private val dynamicListeners = CopyOnWriteArraySet<() -> Unit>()

    private val _snapshot = MutableStateFlow(DeviceProfileSnapshot())
    val snapshot: StateFlow<DeviceProfileSnapshot> = _snapshot.asStateFlow()

    private val _telemetry = MutableStateFlow(ProjectionTelemetry())
    val telemetry: StateFlow<ProjectionTelemetry> = _telemetry.asStateFlow()

    val current: DeviceProfileSnapshot get() = _snapshot.value

    fun updateProjectionTelemetry(fps: Int, bitrateBps: Int, linkSummary: String = "") {
        _telemetry.value = ProjectionTelemetry(
            active = true,
            fps = fps.coerceAtLeast(0),
            bitrateBps = bitrateBps.coerceAtLeast(0),
            linkSummary = linkSummary,
        )
    }

    fun clearProjectionTelemetry() {
        if (_telemetry.value.active) {
            _telemetry.value = ProjectionTelemetry()
        }
    }

    fun addDynamicTierListener(listener: () -> Unit) {
        dynamicListeners += listener
    }

    fun removeDynamicTierListener(listener: () -> Unit) {
        dynamicListeners -= listener
    }

    /** 启动预热后台线程调用：优先命中 30 天持久缓存（校验 schema 版本与系统指纹），否则后台全量采样并落盘。 */
    fun warmUpOnBackgroundThread(context: Context) {
        runWarmUpOnce {
            val app = context.applicationContext ?: context
            val cached = loadCachedSample(app)
            val fromCache = cached != null
            val baseSample = cached ?: sampleHardwareOnBackground(app).also { saveCachedSample(app, it) }
            val sample = synchronized(this) {
                val merged = baseSample.copy(
                    benchmarkTier = _snapshot.value.sample.benchmarkTier,
                    runtimeCalibration = loadRuntimeCalibration(app),
                )
                applyClassificationLocked(
                    sample = merged,
                    manualOverride = AppSettings(app).performanceTierOverride,
                    fromCache = fromCache,
                    sampled = true,
                )
                merged
            }

            val snap = _snapshot.value
            val fpsCapNote = if (sample.hardware1080pMaxFps > 0) "，上限=${sample.hardware1080pMaxFps}fps" else ""
            Log.i(
                TAG,
                "车机性能画像就绪（${if (fromCache) "30天缓存" else "首次采样"}）：" +
                    "档位=${snap.hardwareTier.label}（来源=${snap.source.label}，评分=${snap.score}，允许60fps=${snap.allow60Fps}），" +
                    "SoC=${snap.socDisplayNameWithGpu}，CPU=${sample.cpuCores}核" +
                    "（大核=${sample.bigCoreCount}，最高=${sample.maxCpuFreqKhz / 1000L}MHz），" +
                    "内存=${DeviceProfilePolicy.formatMemoryGb(sample.totalMemBytes)}，" +
                    "GPU=${sample.gpuRenderer.ifBlank { "未知" }}（弱GPU=${snap.disableHeavyGpuEffects}），" +
                    "1080p硬解=${sample.hasHardware1080pAvc}（1080p@60=${sample.hasHardware1080p60Avc}$fpsCapNote），" +
                    "实测校准=${sample.runtimeCalibration.label}，" +
                    "屏幕=${sample.screenWidthPx}x${sample.screenHeightPx}@${sample.refreshRateHz.toInt()}Hz；" +
                    "判档依据：${snap.reason}",
            )
        }
    }

    /** 启动、连接入口和设置共用一个后台实例。成功后即时发布新档位。 */
    fun ensureDecodeBenchmark(context: Context, force: Boolean = false) {
        if (force && _telemetry.value.active) {
            Log.w(TAG, "投屏中不重测解码基准，避免第二路硬解与投屏抢资源")
            return
        }
        if (!force && _snapshot.value.sample.benchmarkTier != null) return
        if (!force && SystemClock.elapsedRealtime() < benchmarkRetryAfter.get()) return
        if (benchmarkWorkerActive.get()) {
            if (force) Log.w(TAG, "上一轮基准的系统解码器仍未释放")
            return
        }
        if (!benchmarkRunning.compareAndSet(false, true)) return
        val app = context.applicationContext ?: context
        Thread({
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val cached = cachedBenchmarkTier(
                    prefs.getString(BENCHMARK_CACHE_KEY, null), Build.FINGERPRINT,
                    prefs.getLong(BENCHMARK_CACHE_TIME, 0L), System.currentTimeMillis(),
                )
                val tier = if (!force && cached != null) cached else {
                    val task = FutureTask { DecodeBenchmark.run(app) }
                    benchmarkWorkerActive.set(true)
                    Thread({
                        try {
                            task.run()
                        } finally {
                            benchmarkWorkerActive.set(false)
                        }
                    }, "CarO-DecodeMeasurement").apply { isDaemon = true }.start()
                    try {
                        task.get(15, TimeUnit.SECONDS)
                    } catch (e: TimeoutException) {
                        task.cancel(true)
                        Log.w(TAG, "视频解码基准超过 15 秒，沿用校准或硬件估档")
                        null
                    }
                }
                if (tier == null) {
                    benchmarkRetryAfter.set(SystemClock.elapsedRealtime() + 60_000L)
                    Log.w(TAG, "视频解码基准无结果，沿用当前校准或硬件估档")
                    return@Thread
                }
                if (tier == PerformanceTier.LOW) {
                    prefs.edit().remove(BENCHMARK_CACHE_KEY).remove(BENCHMARK_CACHE_TIME).apply()
                } else if (force || cached == null) {
                    prefs.edit().putString(BENCHMARK_CACHE_KEY, "${Build.FINGERPRINT}:${tier.name}")
                        .putLong(BENCHMARK_CACHE_TIME, System.currentTimeMillis()).apply()
                }
                synchronized(this) {
                    val current = _snapshot.value
                    applyClassificationLocked(
                        sample = current.sample.copy(benchmarkTier = tier, runtimeCalibration = loadRuntimeCalibration(app)),
                        manualOverride = AppSettings(app).performanceTierOverride,
                        fromCache = current.fromCache,
                        sampled = current.sampled,
                    )
                }
                Log.i(TAG, "视频解码基准档位：${tier.label}")
                notifyDynamicListeners()
            } catch (e: Exception) {
                benchmarkRetryAfter.set(SystemClock.elapsedRealtime() + 60_000L)
                Log.w(TAG, "视频解码基准未完成，沿用当前校准或硬件估档", e)
            } finally {
                benchmarkRunning.value = false
            }
        }, "CarO-DecodeBenchmark").apply { isDaemon = true }.start()
    }

    internal fun cachedBenchmarkTier(key: String?, fingerprint: String, savedAt: Long, now: Long): PerformanceTier? {
        if (savedAt <= 0L || now - savedAt !in 0L..DeviceProfilePolicy.CACHE_TTL_MS) return null
        return PerformanceTier.entries.firstOrNull { it != PerformanceTier.LOW && key == "$fingerprint:${it.name}" }
    }

    /**
     * 单次预热门控：若采样或初始化过程中抛出异常，复位 [flag] 以允许后续重试，避免画像永久停留在未采样态。
     */
    internal fun runWarmUpOnce(
        flag: AtomicBoolean = warmed,
        onError: (Throwable) -> Unit = { t ->
            Log.w(TAG, "车机硬件画像采样失败，已复位标记允许重试：${t.javaClass.simpleName}：${t.message}")
        },
        block: () -> Unit,
    ): Boolean {
        if (!flag.compareAndSet(false, true)) return false
        return try {
            block()
            true
        } catch (t: Throwable) {
            flag.set(false)
            onError(t)
            false
        }
    }

    /** 设置页切换「投屏画质档位」覆盖时即时生效（动效/首页徽章立刻更新，画布上限下次连接生效）。 */
    @Synchronized
    fun applyManualTierOverride(context: Context, override: PerformanceTier?) {
        val app = context.applicationContext ?: context
        AppSettings(app).performanceTierOverride = override
        val cur = _snapshot.value
        applyClassificationLocked(
            sample = cur.sample,
            manualOverride = override,
            fromCache = cur.fromCache,
            sampled = cur.sampled,
        )
        val updated = _snapshot.value
        Log.i(
            TAG,
            "用户切换投屏画质档位：覆盖=${override?.label ?: "自动"} -> 生效档位=${updated.hardwareTier.label}" +
                "（来源=${updated.source.label}，允许60fps=${updated.allow60Fps}）；依据：${updated.reason}",
        )
        notifyDynamicListeners()
    }

    /**
     * 投屏解码实测校准回调（由 `VideoPerformanceCalibrator` 触发）：
     * 按 `Build.FINGERPRINT` 持久化结论并刷新档位，供运行期视频提示及新连接协商使用。
     */
    @Synchronized
    fun recordRuntimeCalibration(
        context: Context,
        calibration: DeviceProfilePolicy.RuntimeCalibration,
        detail: String,
    ) {
        val cur = _snapshot.value
        if (cur.sample.runtimeCalibration == calibration) return
        val app = context.applicationContext ?: context
        saveRuntimeCalibration(app, calibration)
        val updatedSample = cur.sample.copy(runtimeCalibration = calibration)
        val prevTier = cur.hardwareTier
        val prevAllow60 = cur.allow60Fps
        applyClassificationLocked(
            sample = updatedSample,
            manualOverride = cur.manualTierOverride,
            fromCache = cur.fromCache,
            sampled = cur.sampled,
        )
        val next = _snapshot.value
        Log.i(
            TAG,
            "投屏性能实测校准已落盘：${calibration.label}（$detail）；" +
                "基线档位 ${prevTier.label}(60fps=$prevAllow60) -> ${next.hardwareTier.label}(60fps=${next.allow60Fps})，" +
                "来源=${next.source.label}",
        )
        if (prevTier != next.hardwareTier) {
            notifyDynamicListeners()
        }
    }

    /** 响应 `Application.onTrimMemory(level)`：触发运行时快速降档（丢动效、缩缓冲，不重建解码器）。 */
    fun onTrimMemory(level: Int, lowMemory: Boolean = false) {
        val transition = controller.onMemoryTrim(
            level = level,
            nowMs = SystemClock.elapsedRealtime(),
            lowMemory = lowMemory,
        )
        if (transition.changed) {
            publishDynamicTransition(transition)
        }
    }

    /** 后台线程执行恢复检测（供 Activity `onResume` 无阻塞调用；未处于降档/内存收紧状态时直接跳过 Binder 查询）。 */
    fun checkMemoryRecoveryAsync(context: Context) {
        if (!controller.memoryPressureTrimmed && controller.effectiveTier == controller.hardwareTier) {
            return
        }
        val app = context.applicationContext ?: context
        Thread(
            { runCatching { checkMemoryRecovery(app) } },
            "CarO-DeviceRecovery",
        ).apply { isDaemon = true }.start()
    }

    /** 前台恢复或投屏健康时上报一次内存健康检查（读取 `MemoryInfo.lowMemory`），满足 30 秒滞回窗口后逐级缓升回档。 */
    fun checkMemoryRecovery(context: Context) {
        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val info = ActivityManager.MemoryInfo()
        runCatching { am.getMemoryInfo(info) }
        val now = SystemClock.elapsedRealtime()
        val transition = if (info.lowMemory) {
            controller.onMemoryTrim(DynamicTierController.TRIM_RUNNING_CRITICAL, now, lowMemory = true)
        } else {
            controller.onMemoryHealthy(now)
        }
        if (transition.changed) {
            publishDynamicTransition(transition)
        }
    }

    @Synchronized
    private fun applyClassificationLocked(
        sample: DeviceProfilePolicy.HardwareSample,
        manualOverride: PerformanceTier?,
        fromCache: Boolean,
        sampled: Boolean,
    ) {
        val autoResult = DeviceProfilePolicy.classify(sample, manualOverride = null)
        val effectiveResult = if (manualOverride != null) {
            DeviceProfilePolicy.classify(sample, manualOverride = manualOverride)
        } else {
            autoResult
        }
        controller.updateHardwareTier(effectiveResult.tier)
        ActiveDeviceTier.hardwareTier = effectiveResult.tier
        ActiveDeviceTier.effectiveTier = controller.effectiveTier
        ActiveDeviceTier.allow60Fps = effectiveResult.allow60Fps
        ActiveDeviceTier.memoryPressureTrimmed = controller.memoryPressureTrimmed
        _snapshot.value = DeviceProfileSnapshot(
            sampled = sampled,
            fromCache = fromCache,
            hardwareTier = effectiveResult.tier,
            effectiveTier = controller.effectiveTier,
            autoTier = autoResult.tier,
            manualTierOverride = manualOverride,
            allow60Fps = effectiveResult.allow60Fps,
            memoryPressureTrimmed = controller.memoryPressureTrimmed,
            disableHeavyGpuEffects = effectiveResult.disableHeavyGpuEffects,
            source = effectiveResult.source,
            score = effectiveResult.score,
            reason = effectiveResult.reason,
            sample = sample,
        )
    }

    private fun publishDynamicTransition(transition: DynamicTierController.Transition) {
        ActiveDeviceTier.hardwareTier = controller.hardwareTier
        ActiveDeviceTier.effectiveTier = transition.currentTier
        ActiveDeviceTier.memoryPressureTrimmed = transition.memoryPressureTrimmed
        val cur = _snapshot.value
        _snapshot.value = cur.copy(
            hardwareTier = controller.hardwareTier,
            effectiveTier = transition.currentTier,
            memoryPressureTrimmed = transition.memoryPressureTrimmed,
        )
        Log.i(
            TAG,
            "动态性能档位变更：${transition.previousTier.label} -> ${transition.currentTier.label}" +
                "（内存收紧=${transition.memoryPressureTrimmed}）：${transition.reason}",
        )
        notifyDynamicListeners()
    }

    private fun notifyDynamicListeners() {
        for (listener in dynamicListeners) {
            runCatching { listener() }
        }
    }

    // -------------------------------------------------------------------------
    // 硬件采样（仅在后台预热线程调用）
    // -------------------------------------------------------------------------

    private fun sampleHardwareOnBackground(app: Context): DeviceProfilePolicy.HardwareSample {
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.orEmpty().takeUnless { it.equals("unknown", ignoreCase = true) }.orEmpty()
        } else {
            readSystemProperty("ro.board.platform").orEmpty()
        }
        val hardware = Build.HARDWARE.orEmpty()
        val board = Build.BOARD.orEmpty()
        val (cores, maxFreqKhz, bigCores) = readCpuTopology()
        val totalMem = readTotalMemoryBytes(app)
        val gpuRenderer = readGlRendererOffscreen()
        val codecProbe = probeHardware1080pAvcCapability()
        val (w, h, hz) = readDisplaySpec(app)
        return DeviceProfilePolicy.HardwareSample(
            socModel = socModel,
            hardware = hardware,
            board = board,
            cpuCores = cores,
            maxCpuFreqKhz = maxFreqKhz,
            bigCoreCount = bigCores,
            totalMemBytes = totalMem,
            gpuRenderer = gpuRenderer,
            hasHardware1080pAvc = codecProbe.supports1080p,
            screenWidthPx = w,
            screenHeightPx = h,
            refreshRateHz = hz,
            sdkInt = Build.VERSION.SDK_INT,
            hasHardware1080p60Avc = codecProbe.supports1080p60,
            hardware1080pMaxFps = codecProbe.max1080pFps,
        )
    }

    private fun readCpuTopology(): Triple<Int, Long, Int> {
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val freqs = LongArray(cores)
        var maxFreq = 0L
        var minFreq = Long.MAX_VALUE
        for (i in 0 until cores) {
            val f = runCatching {
                File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            }.getOrDefault(0L)
            freqs[i] = f
            if (f > 0L) {
                if (f > maxFreq) maxFreq = f
                if (f < minFreq) minFreq = f
            }
        }
        val bigCores = if (maxFreq > 0L && minFreq < maxFreq) {
            val threshold = maxFreq - (maxFreq - minFreq) / 4L
            freqs.count { it >= threshold }
        } else {
            0
        }
        return Triple(cores, maxFreq, bigCores)
    }

    private fun readTotalMemoryBytes(app: Context): Long {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0L
        val info = ActivityManager.MemoryInfo()
        return runCatching {
            am.getMemoryInfo(info)
            info.totalMem
        }.getOrDefault(0L)
    }

    /**
     * 在后台线程创建极小 1x1 离屏 EGL14 Pbuffer 上下文安全读取 `GL_RENDERER`。
     * 仅销毁本线程创建的 surface/context 并释放当前线程 EGL 状态，绝不对进程级共享的
     * `EGL_DEFAULT_DISPLAY` 调用 `eglTerminate`，以免破坏 HWUI/Compose RenderThread 的首帧渲染资源。
     */
    private fun readGlRendererOffscreen(): String {
        var display = EGL14.EGL_NO_DISPLAY
        var initialized = false
        var surface = EGL14.EGL_NO_SURFACE
        var context = EGL14.EGL_NO_CONTEXT
        return try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return ""
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return ""
            initialized = true
            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0
            ) {
                return ""
            }
            val chosenConfig = configs[0] ?: return ""
            val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            surface = EGL14.eglCreatePbufferSurface(display, chosenConfig, pbufferAttribs, 0)
            if (surface == null || surface == EGL14.EGL_NO_SURFACE) return ""
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, chosenConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (context == null || context == EGL14.EGL_NO_CONTEXT) return ""
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return ""
            GLES10.glGetString(GLES10.GL_RENDERER).orEmpty().trim()
        } catch (_: Throwable) {
            ""
        } finally {
            if (display != EGL14.EGL_NO_DISPLAY) {
                if (initialized) {
                    runCatching { EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
                }
                if (surface != null && surface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(display, surface) }
                if (context != null && context != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(display, context) }
                runCatching { EGL14.eglReleaseThread() }
            }
        }
    }

    /** 探测设备 H.264 硬件解码器真实 1080p 与 1080p@60fps 支持能力（零解码开销，不占 OMX 实例）。 */
    private fun probeHardware1080pAvcCapability(): HardwareCodecProbe = runCatching {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        var supports1080p = false
        var supports1080p60 = false
        var max1080pFps = 0
        for (info in list.codecInfos) {
            if (info.isEncoder) continue
            val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                !info.isSoftwareOnly
            } else {
                val lower = info.name.lowercase(java.util.Locale.ROOT)
                !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.") && !lower.contains("sw")
            }
            if (!isHw) continue
            val supportsAvc = info.supportedTypes.any { it.equals("video/avc", ignoreCase = true) }
            if (!supportsAvc) continue
            val caps = runCatching { info.getCapabilitiesForType("video/avc").videoCapabilities }.getOrNull() ?: continue
            val landscapeOk = runCatching { caps.isSizeSupported(1920, 1080) }.getOrDefault(false)
            val portraitOk = !landscapeOk && runCatching { caps.isSizeSupported(1080, 1920) }.getOrDefault(false)
            if (!landscapeOk && !portraitOk) continue
            supports1080p = true
            val w = if (landscapeOk) 1920 else 1080
            val h = if (landscapeOk) 1080 else 1920
            val ok60 = runCatching { caps.areSizeAndRateSupported(w, h, 60.0) }.getOrDefault(false)
            if (ok60) supports1080p60 = true
            val upperFps = runCatching { caps.getSupportedFrameRatesFor(w, h).upper.toInt() }.getOrDefault(0)
            if (upperFps > max1080pFps) max1080pFps = upperFps
        }
        HardwareCodecProbe(
            supports1080p = supports1080p,
            supports1080p60 = supports1080p60 || max1080pFps >= 58,
            max1080pFps = max1080pFps,
        )
    }.getOrDefault(HardwareCodecProbe(supports1080p = false, supports1080p60 = false, max1080pFps = 0))

    @Suppress("DEPRECATION")
    private fun readDisplaySpec(app: Context): Triple<Int, Int, Float> {
        val dm = app.resources.displayMetrics
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val hz = runCatching { wm?.defaultDisplay?.refreshRate ?: 60f }.getOrDefault(60f)
        return Triple(dm.widthPixels, dm.heightPixels, hz)
    }

    @android.annotation.SuppressLint("PrivateApi")
    private fun readSystemProperty(key: String): String? = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val method = cls.getMethod("get", String::class.java)
        (method.invoke(null, key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    // -------------------------------------------------------------------------
    // 30 天持久缓存（schema v2 含 1080p@60 硬解探测）与实测校准存储
    // -------------------------------------------------------------------------

    private fun loadCachedSample(app: Context): DeviceProfilePolicy.HardwareSample? {
        val p = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (p.getInt(KEY_CACHE_VERSION, 0) != CACHE_SCHEMA_VERSION) return null
        val sampledAt = p.getLong(KEY_SAMPLED_AT, 0L)
        if (sampledAt <= 0L) return null
        if ((System.currentTimeMillis() - sampledAt) !in 0L..DeviceProfilePolicy.CACHE_TTL_MS) return null
        if (p.getString(KEY_FINGERPRINT, null) != Build.FINGERPRINT) return null
        val cores = p.getInt(KEY_CPU_CORES, 0)
        if (cores <= 0) return null
        return DeviceProfilePolicy.HardwareSample(
            socModel = p.getString(KEY_SOC, "").orEmpty(),
            hardware = p.getString(KEY_HARDWARE, "").orEmpty(),
            board = p.getString(KEY_BOARD, "").orEmpty(),
            cpuCores = cores,
            maxCpuFreqKhz = p.getLong(KEY_MAX_FREQ_KHZ, 0L),
            bigCoreCount = p.getInt(KEY_BIG_CORES, 0),
            totalMemBytes = p.getLong(KEY_TOTAL_MEM, 0L),
            gpuRenderer = p.getString(KEY_GPU, "").orEmpty(),
            hasHardware1080pAvc = p.getBoolean(KEY_HW_1080P, true),
            screenWidthPx = p.getInt(KEY_SCREEN_W, 1280),
            screenHeightPx = p.getInt(KEY_SCREEN_H, 720),
            refreshRateHz = p.getFloat(KEY_REFRESH_HZ, 60f),
            sdkInt = Build.VERSION.SDK_INT,
            hasHardware1080p60Avc = p.getBoolean(KEY_HW_1080P_60, false),
            hardware1080pMaxFps = p.getInt(KEY_HW_1080P_MAX_FPS, 0),
        )
    }

    private fun saveCachedSample(app: Context, sample: DeviceProfilePolicy.HardwareSample) {
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_CACHE_VERSION, CACHE_SCHEMA_VERSION)
            .putLong(KEY_SAMPLED_AT, System.currentTimeMillis())
            .putString(KEY_FINGERPRINT, Build.FINGERPRINT)
            .putString(KEY_SOC, sample.socModel)
            .putString(KEY_HARDWARE, sample.hardware)
            .putString(KEY_BOARD, sample.board)
            .putInt(KEY_CPU_CORES, sample.cpuCores)
            .putLong(KEY_MAX_FREQ_KHZ, sample.maxCpuFreqKhz)
            .putInt(KEY_BIG_CORES, sample.bigCoreCount)
            .putLong(KEY_TOTAL_MEM, sample.totalMemBytes)
            .putString(KEY_GPU, sample.gpuRenderer)
            .putBoolean(KEY_HW_1080P, sample.hasHardware1080pAvc)
            .putBoolean(KEY_HW_1080P_60, sample.hasHardware1080p60Avc)
            .putInt(KEY_HW_1080P_MAX_FPS, sample.hardware1080pMaxFps)
            .putInt(KEY_SCREEN_W, sample.screenWidthPx)
            .putInt(KEY_SCREEN_H, sample.screenHeightPx)
            .putFloat(KEY_REFRESH_HZ, sample.refreshRateHz)
            .apply()
    }

    private fun loadRuntimeCalibration(app: Context): DeviceProfilePolicy.RuntimeCalibration {
        val p = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (p.getString(KEY_RUNTIME_CALIBRATION_FP, null) != Build.FINGERPRINT) {
            return DeviceProfilePolicy.RuntimeCalibration.NONE
        }
        return DeviceProfilePolicy.RuntimeCalibration.fromNameOrNull(
            p.getString(KEY_RUNTIME_CALIBRATION, null),
        ) ?: DeviceProfilePolicy.RuntimeCalibration.NONE
    }

    private fun saveRuntimeCalibration(app: Context, calibration: DeviceProfilePolicy.RuntimeCalibration) {
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_RUNTIME_CALIBRATION_FP, Build.FINGERPRINT)
            .putString(KEY_RUNTIME_CALIBRATION, calibration.name)
            .apply()
    }
}
