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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 车机性能画像不可变快照（供 Compose `LocalDeviceProfile` 与首页 `HardwareInfoCard` 零阻塞只读消费）。
 */
internal data class DeviceProfileSnapshot(
    val sampled: Boolean = false,
    val fromCache: Boolean = false,
    val hardwareTier: PerformanceTier = PerformanceTier.MID,
    val effectiveTier: PerformanceTier = PerformanceTier.MID,
    val memoryPressureTrimmed: Boolean = false,
    val disableHeavyGpuEffects: Boolean = false,
    val source: DeviceProfilePolicy.ClassificationSource = DeviceProfilePolicy.ClassificationSource.HEURISTIC,
    val score: Int = 50,
    val matchedChip: String? = null,
    val reason: String = "等待后台硬件画像采样…",
    val sample: DeviceProfilePolicy.HardwareSample = DeviceProfilePolicy.HardwareSample(),
) {
    val hardwareParams: DeviceTierParams get() = DeviceTierParams.forTier(hardwareTier)
    val effectiveParams: DeviceTierParams get() = DeviceTierParams.forTier(effectiveTier)

    /** 动效总开关：LOW 档、内存紧张降档或低端 GPU 时统一关闭呼吸/循环/重动效，换静态值。 */
    val enableUiAnimations: Boolean
        get() = effectiveParams.enableUiAnimations && !disableHeavyGpuEffects && !memoryPressureTrimmed

    /** 视觉微特效（如按压微缩弹簧、边缘光泽）开关：LOW 档或低端 GPU 下关闭。 */
    val enableUiEffects: Boolean
        get() = effectiveParams.enableUiEffects && !disableHeavyGpuEffects

    /** 首页折叠态单行摘要：`SoC msm8953 · 4核 · 2.0G`。 */
    val compactSummary: String
        get() {
            val chip = sample.socModel.ifBlank { sample.hardware.ifBlank { sample.board } }.ifBlank { "未知" }
            val ram = DeviceProfilePolicy.formatMemoryGb(sample.totalMemBytes)
            return "SoC $chip · ${sample.cpuCores}核 · $ram"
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
 * 车机设备性能画像与动态流畅度调优单例（0.3.50 DeviceProfile）：
 * - 采样在启动预热后台线程异步执行（含安全离屏 1x1 EGL14 上下文读取 `GL_RENDERER`），绝不阻塞主线程；
 * - 硬件画像按 `Build.FINGERPRINT` 持久缓存 30 天（芯片硬件不变，免重复扫 `/sys` 与创建 EGL）；
 * - 采样与判档日志写入 `CarO-DeviceProfile`，自动进入 `DiagnosticsLogPipeline` 便于排查；
 * - 接收 `CaroApp.onTrimMemory` / `onLowMemory` 与周期恢复信号，通过 [DynamicTierController] 执行「快降缓升」滞回调档，
 *   并回调活跃音频输出平滑收缩/恢复缓冲（投屏中途绝不重建视频解码器）。
 */
internal object DeviceProfile {
    private const val TAG = "CarO-DeviceProfile"
    private const val PREFS_NAME = "caro-device-profile"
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
    private const val KEY_SCREEN_W = "screen_w"
    private const val KEY_SCREEN_H = "screen_h"
    private const val KEY_REFRESH_HZ = "refresh_hz"

    private val warmed = AtomicBoolean(false)
    private val controller = DynamicTierController(hardwareTier = PerformanceTier.MID)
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

    /** 启动预热后台线程调用：优先命中 30 天持久缓存，未命中或系统升级后执行一次全量硬件采样并落盘。 */
    fun warmUpOnBackgroundThread(context: Context) {
        if (!warmed.compareAndSet(false, true)) return
        val app = context.applicationContext ?: context
        val (sample, fromCache) = loadCachedSample(app)?.let { it to true } ?: run {
            val fresh = sampleHardwareOnBackground(app)
            saveCachedSample(app, fresh)
            fresh to false
        }
        val classification = DeviceProfilePolicy.classify(sample)
        controller.updateHardwareTier(classification.tier)
        syncActiveTier(
            sample = sample,
            classification = classification,
            fromCache = fromCache,
        )
        val snap = _snapshot.value
        Log.i(
            TAG,
            "车机性能画像就绪（${if (fromCache) "30天缓存" else "首次采样"}）：" +
                "档位=${snap.hardwareTier.label}（来源=${snap.source.label}，评分=${snap.score}），" +
                "SoC=${sample.socModel.ifBlank { sample.hardware }}，CPU=${sample.cpuCores}核" +
                "（大核=${sample.bigCoreCount}，最高=${sample.maxCpuFreqKhz / 1000L}MHz），" +
                "内存=${DeviceProfilePolicy.formatMemoryGb(sample.totalMemBytes)}，" +
                "GPU=${sample.gpuRenderer.ifBlank { "未知" }}（弱GPU=${snap.disableHeavyGpuEffects}），" +
                "1080p硬解=${sample.hasHardware1080pAvc}，屏幕=${sample.screenWidthPx}x${sample.screenHeightPx}@${sample.refreshRateHz.toInt()}Hz；" +
                "判档依据：${snap.reason}",
        )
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
        for (listener in dynamicListeners) {
            runCatching { listener() }
        }
    }

    private fun syncActiveTier(
        sample: DeviceProfilePolicy.HardwareSample,
        classification: DeviceProfilePolicy.ClassificationResult,
        fromCache: Boolean,
    ) {
        ActiveDeviceTier.hardwareTier = classification.tier
        ActiveDeviceTier.effectiveTier = controller.effectiveTier
        ActiveDeviceTier.memoryPressureTrimmed = controller.memoryPressureTrimmed
        _snapshot.value = DeviceProfileSnapshot(
            sampled = true,
            fromCache = fromCache,
            hardwareTier = classification.tier,
            effectiveTier = controller.effectiveTier,
            memoryPressureTrimmed = controller.memoryPressureTrimmed,
            disableHeavyGpuEffects = classification.disableHeavyGpuEffects,
            source = classification.source,
            score = classification.score,
            matchedChip = classification.matchedChip,
            reason = classification.reason,
            sample = sample,
        )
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
        val has1080pAvc = checkHardware1080pAvcSupport()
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
            hasHardware1080pAvc = has1080pAvc,
            screenWidthPx = w,
            screenHeightPx = h,
            refreshRateHz = hz,
            sdkInt = Build.VERSION.SDK_INT,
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

    /** 在后台线程创建极小 1x1 离屏 EGL14 Pbuffer 上下文安全读取 `GL_RENDERER`，用完立即销毁零泄漏。 */
    private fun readGlRendererOffscreen(): String {
        var display = EGL14.EGL_NO_DISPLAY
        var surface = EGL14.EGL_NO_SURFACE
        var context = EGL14.EGL_NO_CONTEXT
        return try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return ""
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return ""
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
                runCatching { EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
                if (surface != null && surface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(display, surface) }
                if (context != null && context != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(display, context) }
                runCatching { EGL14.eglTerminate(display) }
            }
        }
    }

    /** 检查设备是否具备支持 1080p 的 H.264 硬件解码器。 */
    private fun checkHardware1080pAvcSupport(): Boolean = runCatching {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        list.codecInfos.any { info ->
            if (info.isEncoder) return@any false
            val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                !info.isSoftwareOnly
            } else {
                val lower = info.name.lowercase(java.util.Locale.ROOT)
                !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.") && !lower.contains("sw")
            }
            if (!isHw) return@any false
            val supportsAvc = info.supportedTypes.any { it.equals("video/avc", ignoreCase = true) }
            if (!supportsAvc) return@any false
            val caps = runCatching { info.getCapabilitiesForType("video/avc").videoCapabilities }.getOrNull()
            caps?.isSizeSupported(1920, 1080) == true || caps?.isSizeSupported(1080, 1920) == true
        }
    }.getOrDefault(true)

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
    // 30 天持久缓存
    // -------------------------------------------------------------------------

    private fun loadCachedSample(app: Context): DeviceProfilePolicy.HardwareSample? {
        val p = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val sampledAt = p.getLong(KEY_SAMPLED_AT, 0L)
        if (sampledAt <= 0L) return null
        if ((System.currentTimeMillis() - sampledAt) > DeviceProfilePolicy.CACHE_TTL_MS) return null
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
        )
    }

    private fun saveCachedSample(app: Context, sample: DeviceProfilePolicy.HardwareSample) {
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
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
            .putInt(KEY_SCREEN_W, sample.screenWidthPx)
            .putInt(KEY_SCREEN_H, sample.screenHeightPx)
            .putFloat(KEY_REFRESH_HZ, sample.refreshRateHz)
            .apply()
    }
}
