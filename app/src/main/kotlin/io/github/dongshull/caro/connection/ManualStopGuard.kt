package io.github.dongshull.caro.connection

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import androidx.core.content.edit
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.startup.BootStartPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

internal data class ManualStopState(
    val suppressed: Boolean = false,
    val stoppedAtMs: Long = 0L,
    val reason: String = "",
)

/**
 * 进程级 + 持久化手动停止抑制控制器（0.3.54 改进 1）：
 * - 持久化至 `caro-manual-stop` SharedPreferences，跨熄火/断电不丢失；
 * - 仅允许在「手动连接/恢复」或「车主重启 CarO App（新进程非哨兵冷启动）」两条路径清除；
 * - 蓝牙唤醒哨兵拉活（带 `from_sentinel=true` / `caro_sentinel_wake=true`）恢复 App 活性但不清除抑制；
 * - 通过 [state] StateFlow 实时驱动首页状态徽章/副标题、设置页提示与桌面小组件刷新。
 */
internal object ManualStopGuard {
    private const val TAG = "CarO-ManualStop"
    private const val PREFS_FILE = "caro-manual-stop"
    private const val KEY_USER_STOPPED = "user_stopped"
    private const val KEY_PROCESS_TOKEN = "stopped_process_token"
    private const val KEY_STOPPED_AT = "stopped_at_ms"
    private const val KEY_STOPPED_REASON = "stopped_reason"

    /** 本次进程唯一标识：区分「同进程回前台」与「真正杀进程重启 App」。 */
    private val currentProcessToken: String = UUID.randomUUID().toString()

    @Volatile
    private var loadedFromDisk = false

    @Volatile
    private var coldStartResolved = false

    private val listeners = CopyOnWriteArraySet<(ManualStopState) -> Unit>()
    private val _state = MutableStateFlow(ManualStopState())
    val state: StateFlow<ManualStopState> = _state.asStateFlow()

    fun addListener(listener: (ManualStopState) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (ManualStopState) -> Unit) {
        listeners -= listener
    }

    /** 确保已从磁盘加载最新持久化状态（任意线程安全）。 */
    fun ensureLoaded(context: Context): ManualStopState {
        if (loadedFromDisk) return _state.value
        synchronized(this) {
            if (!loadedFromDisk) {
                val p = prefs(context)
                val next = ManualStopState(
                    suppressed = p.getBoolean(KEY_USER_STOPPED, false),
                    stoppedAtMs = p.getLong(KEY_STOPPED_AT, 0L),
                    reason = p.getString(KEY_STOPPED_REASON, "").orEmpty(),
                )
                _state.value = next
                loadedFromDisk = true
            }
            return _state.value
        }
    }

    /** 当前是否处于手动停止抑制自动重连状态。 */
    fun isSuppressed(context: Context): Boolean = ensureLoaded(context).suppressed

    /** 统一打印自动重连被跳过的 DEBUG 诊断日志。 */
    fun logSuppressed(tag: String, trigger: String) {
        Log.d(tag, "用户已手动停止，跳过自动重连（触发源=$trigger）")
    }

    /** 车主手动点「停止」（首页/投屏页/通知栏/小组件/设置页）时置位并持久化。 */
    fun markUserStopped(context: Context, reason: String) {
        val app = context.applicationContext ?: context
        val now = System.currentTimeMillis()
        val next = ManualStopState(suppressed = true, stoppedAtMs = now, reason = reason)
        synchronized(this) {
            loadedFromDisk = true
            coldStartResolved = true
            prefs(app).edit {
                putBoolean(KEY_USER_STOPPED, true)
                putString(KEY_PROCESS_TOKEN, currentProcessToken)
                putLong(KEY_STOPPED_AT, now)
                putString(KEY_STOPPED_REASON, reason)
            }
            _state.value = next
        }
        Log.i(TAG, "已置位手动停止抑制（来源=$reason）：后续自动重连全部跳过，直到手动连接或重启 CarO")
        notifyListeners(next)
    }

    /** 车主手动点「连接」/「恢复投屏」/ 设置页「恢复自动连接」时清除抑制标记。 */
    fun clearUserStopped(context: Context, reason: String) {
        val app = context.applicationContext ?: context
        val wasSuppressed = ensureLoaded(app).suppressed
        val next = ManualStopState(suppressed = false, stoppedAtMs = 0L, reason = "")
        synchronized(this) {
            loadedFromDisk = true
            prefs(app).edit {
                putBoolean(KEY_USER_STOPPED, false)
                remove(KEY_PROCESS_TOKEN)
                remove(KEY_STOPPED_AT)
                remove(KEY_STOPPED_REASON)
            }
            _state.value = next
        }
        if (wasSuppressed) {
            Log.i(TAG, "已解除手动停止抑制（原因=$reason）：自动连接能力恢复生效")
            notifyListeners(next)
        }
    }

    /**
     * `MainActivity` 启动或 `onNewIntent` 时调用：
     * - 仅当「本次是新进程首次启动」且「非哨兵拉活/非开机广播/非自动弹屏/非 USB 接入」时，视为车主重启 CarO App 并清除抑制；
     * - 蓝牙哨兵拉活（`from_sentinel=true` / `caro_sentinel_wake=true`）保留抑制，只恢复 App 活性，绝不自动连。
     */
    fun onMainActivityLaunched(context: Context, intent: Intent?) {
        val app = context.applicationContext ?: context
        val current = ensureLoaded(app)
        val isSentinel = intent != null && ManualStopPolicy.isSentinelIntent(
            caroSentinelWake = intent.getBooleanExtra(ManualStopPolicy.EXTRA_CARO_SENTINEL_WAKE, false),
            fromSentinel = intent.getBooleanExtra(ManualStopPolicy.EXTRA_FROM_SENTINEL, false),
        )
        val isWidgetConnect = intent?.getBooleanExtra(ManualStopPolicy.EXTRA_WIDGET_CONNECT, false) == true
        if (isWidgetConnect) {
            clearUserStopped(app, "桌面小组件点击连接")
            return
        }
        val source = when {
            isSentinel -> ManualStopPolicy.LaunchSource.SENTINEL_WAKE
            BootStart.isBootLaunch(intent) -> ManualStopPolicy.LaunchSource.BOOT_LAUNCH
            intent?.action == BootStartPolicy.ACTION_SHOW_PROJECTION -> ManualStopPolicy.LaunchSource.SHOW_PROJECTION
            intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED -> ManualStopPolicy.LaunchSource.USB_ATTACH
            coldStartResolved -> ManualStopPolicy.LaunchSource.SAME_PROCESS_RESUME
            else -> ManualStopPolicy.LaunchSource.USER_COLD_START
        }
        val persistedToken = prefs(app).getString(KEY_PROCESS_TOKEN, null)
        val isNewProcess = persistedToken != currentProcessToken
        val shouldClear = ManualStopPolicy.shouldClearOnLaunch(
            userStopped = current.suppressed,
            isNewProcess = isNewProcess,
            source = source,
        )
        coldStartResolved = true
        if (shouldClear) {
            clearUserStopped(app, "车主重启 CarO App（冷启动）")
        } else if (current.suppressed && isSentinel) {
            Log.i(TAG, "蓝牙唤醒哨兵已拉活 CarO 进程；当前仍处于手动停止抑制态，保持活性但不发起自动连接")
        }
    }

    private fun notifyListeners(next: ManualStopState) {
        for (listener in listeners) {
            runCatching { listener(next) }
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
}
