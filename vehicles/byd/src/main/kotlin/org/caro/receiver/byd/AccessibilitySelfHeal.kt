package org.caro.receiver.byd

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.caro.receiver.input.CaroWheelKeyService
import org.caro.receiver.platform.log.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors

/**
 * 无障碍「假绑定」自愈（WRITE_SECURE_SETTINGS 通道，ADB 一次性授权后免维护）：
 *
 * 背景：比亚迪车机上方向盘按键无障碍服务常见「设置名单里开着、系统却没真绑定」（应用覆盖更新后尤其常见），
 * 表现为特殊键码收不到。现有修复通道是 [BydBootRepairController.enableAccessibilityService]（经车机自身
 * 网络 ADB `settings put`），需要 ADB 开着且已授权；本对象走应用自己的 `WRITE_SECURE_SETTINGS` 权限
 * （开发权限，电脑 ADB `pm grant` 一次授权）在进程内直接改写名单，熄火点火后无需任何人工与网络 ADB。
 *
 * 三方对账（全部记日志）：
 * - 名单方：`Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` 原文 + `ACCESSIBILITY_ENABLED`；
 * - 回调方：[CaroWheelKeyService.connected] 真绑定标志与最后连接/断开时间；
 * - 系统方：尝试读一次 `dumpsys accessibility`（应用进程大概率无 DUMP 权限，只记结果，**判定不依赖它**）。
 *
 * 判定与动作（复用 [CaroWheelKeyService.BindState] 现有语义）：
 * - 名单有 + 真绑定 = 正常，只记一行对账日志；
 * - 名单有 + 未绑定（超过宽限期，进程刚启动时系统可能还没绑完）= 假绑定 → 改写名单触发重绑；
 * - 名单无 = 可能用户从未开启，**不擅自写名单**，只记日志（设置页有开启引导）。
 *
 * 自愈写法（与其他 app 的无障碍服务共存是死线）：读现名单 → 按 `:` 拆分 → 去掉 CarO 旧条目（全名/短名
 * 两种写法都认）→ 其他服务原顺序原样保留 → 先写不含 CarO 的名单，300ms 后写含 CarO 的名单
 * （系统靠名单变化触发解绑/重绑，写同值不触发）→ 回读校验（CarO 在内、其他服务一个不少）→
 * 轮询真绑定标志最长 30 秒。
 *
 * 限频防循环：自愈尝试最小间隔 60 秒；连续失败 3 次熔断 10 分钟；计数与熔断只在进程内，重启清零。
 */
object AccessibilitySelfHeal {

    /** 与 [CaroWheelKeyService] 的无障碍日志共用 tag，实车日志里一个 tag 看全对账链。 */
    private const val TAG = "CarO-WheelKeySvc"

    /** 对账后台线程：写名单与轮询都在这里做，调用方只触发不等待。 */
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarO-A11ySelfHeal").apply { isDaemon = true }
    }

    /** 宽限期日志一次进程只记一条的标记。 */
    private var lastGraceLoggedElapsedMs = -1L
    private var lastAttemptElapsedMs = -1L
    private var consecutiveFailures = 0
    private var circuitOpenUntilElapsedMs = 0L

    /** 进程已运行时长基准：宽限期（防刚启动系统还没绑完就误判）从这里起算。 */
    private val processStartElapsedMs: Long = SystemClockElapsed.elapsedRealtime()

    /** 最近一次对账/自愈结果，设置页据此显示「上次自愈结果与时间」。 */
    data class Report(
        val atMillis: Long,
        val source: String,
        val manual: Boolean,
        /** null = 只对账没动作；true = 自愈成功；false = 自愈失败。 */
        val healed: Boolean?,
        val message: String,
    )

    private val _lastReport = MutableStateFlow<Report?>(null)
    val lastReport = _lastReport.asStateFlow()

    /** 写名单权限是否已授予（设置页状态行与自愈前置检查共用）。 */
    fun writePermissionGranted(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * 触发一次对账（必要时自愈）。任意线程可调，内部转后台执行，绝不阻塞调用方。
     * @param source 触发来源（启动 / 开机 / 前台服务 / 手动），只进日志与结果报告。
     */
    fun reconcile(context: Context, source: String, manual: Boolean = false) {
        val app = context.applicationContext
        worker.execute { doReconcile(app, source, manual) }
    }

    /** 设置页「立即检测并自愈」入口：不受宽限期限制，仍守限频与熔断。 */
    fun reconcileManually(context: Context) = reconcile(context, "手动", manual = true)

    // ---------------------------------------------------------------- 对账

    private fun doReconcile(app: Context, source: String, manual: Boolean) {
        val nowElapsed = SystemClockElapsed.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val rawList = runCatching {
            Settings.Secure.getString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull()
        val a11yEnabled = runCatching {
            Settings.Secure.getInt(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, -1)
        }.getOrDefault(-1)
        val listed = isCaroListed(app, rawList.orEmpty())
        val bound = CaroWheelKeyService.isConnected
        val systemSide = probeDumpsysAccessibility(app)

        fun report(healed: Boolean?, message: String) {
            Log.i(TAG, "对账汇总（来源=$source${if (manual) " · 手动" else ""}）：$message")
            _lastReport.value = Report(nowWall, source, manual, healed, message)
        }

        Log.i(
            TAG,
            "对账开始（来源=$source${if (manual) " · 手动" else ""}）：名单原文=${rawList.orEmpty().ifEmpty { "(空)" }} " +
                "accessibility_enabled=$a11yEnabled 名单含本服务=$listed 真绑定=$bound " +
                "最后连接=${CaroWheelKeyService.lastConnectedAtWallMs?.let { it } ?: "无"} " +
                "最后断开=${CaroWheelKeyService.lastUnboundAtWallMs ?: "无"} $systemSide",
        )

        when {
            bound && listed -> report(null, "正常：名单含本服务且系统已真绑定，不动作")
            !listed && !bound -> {
                // 用户可能从未开启过无障碍：没有「用户开启过」的本地标志，不擅自写名单。
                report(null, "名单不含本服务且未绑定（可能从未开启，不擅自写名单；开启请走系统设置或本页修复按钮）")
            }
            listed && !bound -> {
                val ageMs = nowElapsed - processStartElapsedMs
                if (!manual && ageMs < GRACE_PERIOD_MS) {
                    // 宽限期内不打日志刷屏：一次进程只记一条。
                    if (lastGraceLoggedElapsedMs < 0) {
                        lastGraceLoggedElapsedMs = nowElapsed
                        Log.i(TAG, "进程刚启动 ${ageMs}ms，系统可能还没绑完，宽限 ${GRACE_PERIOD_MS}ms 后再判（来源=$source）")
                    }
                    report(null, "启动宽限期内（${ageMs}ms < ${GRACE_PERIOD_MS}ms），暂不判假绑定")
                    return
                }
                Log.w(TAG, "判定假绑定：名单含本服务但系统未绑定（来源=$source，进程已运行 ${ageMs}ms），准备自愈")
                heal(app, source, manual, rawList.orEmpty(), a11yEnabled, nowElapsed, ::report)
            }
            bound && !listed -> report(null, "异常组合：系统已绑定但名单不含本服务，记录不动作（可能是其他修复通道刚写入）")
        }
    }

    // ---------------------------------------------------------------- 自愈写名单

    private fun heal(
        app: Context,
        source: String,
        manual: Boolean,
        rawList: String,
        a11yEnabled: Int,
        nowElapsed: Long,
        report: (Boolean?, String) -> Unit,
    ) {
        if (!writePermissionGranted(app)) {
            Log.w(TAG, "无 WRITE_SECURE_SETTINGS 写名单权限，跳过自愈（设置页有 ADB 一次性授权引导；来源=$source）")
            report(null, "跳过：无写名单权限（需电脑 ADB 授权一次，见本页引导）")
            return
        }
        if (nowElapsed < circuitOpenUntilElapsedMs) {
            val leftSec = (circuitOpenUntilElapsedMs - nowElapsed) / 1000
            Log.w(TAG, "自愈熔断中（连续失败 $consecutiveFailures 次），剩余 ${leftSec}s，只对账不动作（来源=$source）")
            report(null, "熔断中（连续失败 $consecutiveFailures 次，剩余 ${leftSec}s），暂不自愈")
            return
        }
        if (lastAttemptElapsedMs > 0 && nowElapsed - lastAttemptElapsedMs < MIN_ATTEMPT_INTERVAL_MS) {
            val leftSec = (MIN_ATTEMPT_INTERVAL_MS - (nowElapsed - lastAttemptElapsedMs)) / 1000
            Log.i(TAG, "距上次自愈不足 ${MIN_ATTEMPT_INTERVAL_MS / 1000}s（还差 ${leftSec}s），限频跳过（来源=$source）")
            report(null, "限频跳过（距上次自愈不足 ${MIN_ATTEMPT_INTERVAL_MS / 1000}s）")
            return
        }
        lastAttemptElapsedMs = nowElapsed

        val targetFull = CaroWheelKeyService.componentName(app)
        val targetShort = ComponentName(app.packageName, CaroWheelKeyService::class.java.name)
            .flattenToShortString()
        val targetComp = ComponentName.unflattenFromString(targetFull)
        fun isCaroEntry(entry: String): Boolean =
            entry.equals(targetFull, ignoreCase = true) ||
                entry.equals(targetShort, ignoreCase = true) ||
                (ComponentName.unflattenFromString(entry) == targetComp)

        val others = rawList.split(':').map { it.trim() }
            .filter { it.isNotEmpty() && !isCaroEntry(it) }
            .distinct()
        val withCaro = (others + targetFull).joinToString(":")
        val withoutCaro = others.joinToString(":")

        try {
            // 第一步：写不含 CarO 的名单，让系统把假绑定的旧条目解绑掉。
            Log.i(TAG, "自愈写名单第一步（去掉本服务条目）：写前原文=${rawList.ifEmpty { "(空)" }} 写入=${withoutCaro.ifEmpty { "(删除)" }}")
            Settings.Secure.putString(
                app.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                withoutCaro,
            )
            Thread.sleep(REWRITE_GAP_MS)
            // 第二步：写回含 CarO 的名单（其他服务原顺序保留在前面），系统因名单变化重新绑定。
            Log.i(TAG, "自愈写名单第二步（写回含本服务）：写入=$withCaro")
            Settings.Secure.putString(
                app.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                withCaro,
            )
            if (a11yEnabled != 1) {
                Log.i(TAG, "accessibility_enabled=$a11yEnabled，一并写回 1")
                Settings.Secure.putInt(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }

            // 回读校验：CarO 在内、其他服务一个不少。
            val reread = Settings.Secure.getString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty()
            val verifyOk = isCaroListed(app, reread) &&
                others.all { other -> reread.split(':').map { it.trim() }.any { it.equals(other, ignoreCase = true) } }
            Log.i(TAG, "自愈回读校验：${if (verifyOk) "通过" else "失败"}，读后原文=${reread.ifEmpty { "(空)" }}")
            if (!verifyOk) {
                markFailure()
                report(false, "自愈失败：写后回读校验不过（其他服务清单与预期不符），已进限频")
                return
            }

            // 等系统重绑：每 2 秒查真绑定标志，最长 30 秒。
            val deadline = SystemClockElapsed.elapsedRealtime() + REBIND_WAIT_MS
            while (SystemClockElapsed.elapsedRealtime() < deadline) {
                if (CaroWheelKeyService.isConnected) {
                    val costSec = (REBIND_WAIT_MS - (deadline - SystemClockElapsed.elapsedRealtime()) + 999) / 1000
                    consecutiveFailures = 0
                    Log.i(TAG, "自愈成功：系统已重新绑定本服务（来源=$source，约 ${costSec}s 内完成）")
                    report(true, "自愈成功：无障碍已重新绑定（来源=$source）")
                    return
                }
                Thread.sleep(REBIND_POLL_MS)
            }
            markFailure()
            report(false, "自愈未确认：${REBIND_WAIT_MS / 1000}s 内未收到绑定回调，已进限频（若多次未确认请去系统设置手动关开一次）")
        } catch (t: Throwable) {
            markFailure()
            Log.e(TAG, "自愈写名单异常：${t.javaClass.name}：${t.message}")
            report(false, "自愈异常：${t.javaClass.simpleName}：${t.message?.take(120)}")
        }
    }

    private fun markFailure() {
        consecutiveFailures++
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            circuitOpenUntilElapsedMs = SystemClockElapsed.elapsedRealtime() + CIRCUIT_OPEN_MS
            Log.w(TAG, "连续失败 $consecutiveFailures 次，自愈熔断 ${CIRCUIT_OPEN_MS / 60000} 分钟")
        }
    }

    /** 名单里是否含本服务（全名 / 短名 / unflatten 归一三种比对，与 [CaroWheelKeyService] 判定同口径）。 */
    private fun isCaroListed(app: Context, raw: String): Boolean {
        if (raw.isEmpty()) return false
        val targetFull = CaroWheelKeyService.componentName(app)
        val targetShort = ComponentName(app.packageName, CaroWheelKeyService::class.java.name)
            .flattenToShortString()
        val targetComp = ComponentName.unflattenFromString(targetFull)
        return raw.split(':').map { it.trim() }.any { entry ->
            entry.equals(targetFull, ignoreCase = true) ||
                entry.equals(targetShort, ignoreCase = true) ||
                ComponentName.unflattenFromString(entry) == targetComp
        }
    }

    /**
     * 系统方旁证：尝试读一次 `dumpsys accessibility`。应用进程没有 DUMP 权限时大概率失败，
     * 只记结果供实车排障，**判定逻辑不依赖它**（读不到以回调方为准）。
     */
    private fun probeDumpsysAccessibility(app: Context): String {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("dumpsys", "accessibility"))
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val deadline = System.currentTimeMillis() + DUMPSYS_TIMEOUT_MS
            var boundLine: String? = null
            while (System.currentTimeMillis() < deadline) {
                val line = reader.readLine() ?: break
                if (line.contains(app.packageName) && line.contains("bound", ignoreCase = true)) {
                    boundLine = line.trim().take(160)
                    break
                }
            }
            process.destroy()
            boundLine?.let { "系统方（dumpsys）：$it" } ?: "系统方（dumpsys）：可读但未见本服务绑定行"
        } catch (t: Throwable) {
            "系统方不可用（dumpsys：${t.javaClass.simpleName}），以回调方为准"
        }
    }

    private const val GRACE_PERIOD_MS = 15_000L
    private const val MIN_ATTEMPT_INTERVAL_MS = 60_000L
    private const val MAX_CONSECUTIVE_FAILURES = 3
    private const val CIRCUIT_OPEN_MS = 10 * 60_000L
    private const val REWRITE_GAP_MS = 300L
    private const val REBIND_WAIT_MS = 30_000L
    private const val REBIND_POLL_MS = 2_000L
    private const val DUMPSYS_TIMEOUT_MS = 2_000L
}

/** 单独隔离 SystemClock 读取，方便未来注入假时钟做单元测试。 */
private object SystemClockElapsed {
    fun elapsedRealtime(): Long = android.os.SystemClock.elapsedRealtime()
}
