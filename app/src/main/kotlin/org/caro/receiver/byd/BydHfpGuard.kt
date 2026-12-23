package org.caro.receiver.byd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import org.caro.receiver.platform.log.Log
import java.util.Locale
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 华为 HiCar 官方虚拟通话（523 virtualModem `errorCode=100000`）配套的比亚迪车机 HFP 冲突隔离器：
 *
 * 根因：比亚迪原生 `BluetoothCallService.isHiCarConnected()` 仅读系统级 `SystemProperties`（非系统进程不可写），
 * 因此只要手机与车机的传统蓝牙 HFP（`HeadsetClientService`，Profile=16）仍处于连接态，通话/微信语音期间每秒到达的
 * `AG_CALL_CHANGED` 都会强制重新弹出 `PhoneCallDialog` 并抢占通话音频焦点，导致与 HiCar 虚拟通话及顶部胶囊打架。
 *
 * 策略（严格按华为 HiCar 官方虚拟通话规范）：
 * - 仅在 **HiCar 会话已连接 + `523` 插通（虚拟通话模式）+ 屏蔽比亚迪来电浮窗开关开启** 时，
 *   临时断开**当前连接手机**的 `BluetoothHeadsetClient`（Profile=16）连接（绝不动其他乘客手机，也不改持久化优先级）；
 * - HiCar 断开、用户拔出 `523` 切回蓝牙方案、或关闭屏蔽开关时，自动 `connect` 恢复原车蓝牙 HFP；
 * - 全程不触碰持久化蓝牙配置，即便断电或强杀也不会留下异常状态。
 */
internal class BydHfpGuard(
    private val transport: HfpClientTransport,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
    private val logInfo: (String) -> Unit = { Log.i(TAG, it) },
    private val logWarn: (String) -> Unit = { Log.w(TAG, it) },
) {
    internal interface HfpClientTransport {
        fun startMonitoring(onConnected: (mac: String) -> Unit, onDeferredResult: (mac: String, result: DisconnectResult) -> Unit)
        fun stopMonitoring()
        fun disconnectIfConnected(targetMac: String): DisconnectResult
        fun reconnect(targetMac: String): Boolean
    }

    enum class DisconnectResult {
        DISCONNECTED,
        DEFERRED,
        NOT_CONNECTED,
        UNAVAILABLE,
        FAILED,
    }

    private val lock = Any()
    private var activeOwner: Any? = null
    private var activeMac: String? = null
    private var suspendedMac: String? = null
    private var lastDisconnectAtMs = 0L
    private var sessionDisconnectAttempts = 0

    fun activate(owner: Any, phoneMac: String?) {
        val normalized = normalizeMac(phoneMac) ?: return
        var needDisconnect = false
        synchronized(lock) {
            if (activeOwner === owner && activeMac == normalized) {
                return
            }
            val prevSuspended = suspendedMac
            activeOwner = owner
            activeMac = normalized
            sessionDisconnectAttempts = 0
            lastDisconnectAtMs = 0L
            if (prevSuspended != null && prevSuspended != normalized) {
                suspendedMac = null
                runCatching { transport.reconnect(prevSuspended) }
            }
            needDisconnect = true
        }
        if (needDisconnect) {
            transport.startMonitoring(::onHfpReconnected, ::onDeferredDisconnectResult)
            tryDisconnect(normalized, reason = "HiCar虚拟通话已启用(523=100000)")
        }
    }

    private fun onDeferredDisconnectResult(mac: String, result: DisconnectResult) {
        val normalized = normalizeMac(mac) ?: return
        if (result == DisconnectResult.DISCONNECTED) {
            synchronized(lock) {
                if (activeOwner != null && activeMac == normalized) {
                    suspendedMac = normalized
                }
            }
            logInfo("延迟断开当前手机的比亚迪蓝牙 HFP 成功（mac=${maskMac(normalized)}；断开 HiCar 后自动恢复）")
        }
    }

    fun deactivate(owner: Any? = null, reason: String) {
        val toRestore: String? = synchronized(lock) {
            if (owner != null && activeOwner !== owner) return
            activeOwner = null
            activeMac = null
            sessionDisconnectAttempts = 0
            lastDisconnectAtMs = 0L
            val mac = suspendedMac
            suspendedMac = null
            mac
        }
        transport.stopMonitoring()
        if (toRestore != null) {
            val ok = runCatching { transport.reconnect(toRestore) }.getOrDefault(false)
            logInfo("已恢复原车蓝牙 HFP 连接（$reason，mac=${maskMac(toRestore)}，ok=$ok）")
        }
    }

    private fun onHfpReconnected(mac: String) {
        val normalized = normalizeMac(mac) ?: return
        val shouldRetry = synchronized(lock) {
            if (activeOwner == null || activeMac != normalized) return
            val now = clockMs()
            if (sessionDisconnectAttempts >= MAX_ATTEMPTS_PER_SESSION) {
                logWarn("车机蓝牙 HFP 重连次数达到上限($MAX_ATTEMPTS_PER_SESSION)，停止本会话自动断开（mac=${maskMac(normalized)}）")
                return
            }
            if (now - lastDisconnectAtMs < REDISCONNECT_COOLDOWN_MS) return
            true
        }
        if (shouldRetry) {
            tryDisconnect(normalized, reason = "检测到车机蓝牙 HFP 自动回连")
        }
    }

    private fun tryDisconnect(mac: String, reason: String) {
        val now = clockMs()
        synchronized(lock) {
            if (activeOwner == null || activeMac != mac) return
            lastDisconnectAtMs = now
            sessionDisconnectAttempts++
        }
        val result = runCatching { transport.disconnectIfConnected(mac) }.getOrElse { e ->
            logWarn("断开车机蓝牙 HFP 异常（$reason）：${e.javaClass.simpleName}：${e.message}")
            DisconnectResult.FAILED
        }
        when (result) {
            DisconnectResult.DISCONNECTED -> {
                synchronized(lock) {
                    if (activeOwner != null && activeMac == mac) {
                        suspendedMac = mac
                    }
                }
                logInfo("已临时断开当前手机的比亚迪蓝牙 HFP（$reason，mac=${maskMac(mac)}；断开 HiCar 后自动恢复）")
            }
            DisconnectResult.DEFERRED -> {
                logInfo("正在绑定 BluetoothHeadsetClient 代理，就绪后自动断开当前手机的比亚迪蓝牙 HFP（$reason，mac=${maskMac(mac)}）")
            }
            DisconnectResult.NOT_CONNECTED -> {
                logInfo("当前手机未连接比亚迪蓝牙 HFP，无需断开（$reason，mac=${maskMac(mac)}）")
            }
            DisconnectResult.UNAVAILABLE -> {
                logWarn("车机未提供 BluetoothHeadsetClient(Profile=16) 代理，跳过 HFP 断开（$reason）")
            }
            DisconnectResult.FAILED -> {
                logWarn("临时断开当前手机蓝牙 HFP 失败（$reason，mac=${maskMac(mac)}），保留广播销毁兜底")
            }
        }
    }

    companion object {
        private const val TAG = "CarO-BydHfp"
        internal const val PROFILE_HEADSET_CLIENT = 16
        internal const val ACTION_HFP_CONNECTION_STATE_CHANGED =
            "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED"
        private const val REDISCONNECT_COOLDOWN_MS = 1_500L
        private const val MAX_ATTEMPTS_PER_SESSION = 6

        internal fun normalizeMac(mac: String?): String? {
            val trimmed = mac?.trim()?.uppercase(Locale.ROOT) ?: return null
            if (trimmed.length != 17 || trimmed == "00:00:00:00:00:00" || trimmed == "02:00:00:00:00:00") return null
            return trimmed
        }

        private fun maskMac(mac: String): String =
            if (mac.length >= 17) "${mac.substring(0, 5)}:**:**:${mac.substring(12)}" else mac

        fun createAndroid(context: Context, executor: ScheduledExecutorService): BydHfpGuard =
            BydHfpGuard(AndroidHfpClientTransport(context.applicationContext, executor))
    }

    /** Android 10+ 车载 `BluetoothHeadsetClient`（Profile=16）反射桥接；使用本应用已授权的 `BLUETOOTH_ADMIN`。 */
    private class AndroidHfpClientTransport(
        private val app: Context,
        private val executor: ScheduledExecutorService,
    ) : HfpClientTransport {
        private val proxyLock = Any()
        private var proxy: BluetoothProfile? = null
        private var binding = false
        private var pendingDisconnectMac: String? = null
        private var pendingReconnectMac: String? = null
        private var receiverRegistered = false
        private var onConnectedCallback: ((String) -> Unit)? = null
        private var onDeferredResultCallback: ((String, DisconnectResult) -> Unit)? = null

        private val connectionReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != ACTION_HFP_CONNECTION_STATE_CHANGED) return
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
                if (state != BluetoothProfile.STATE_CONNECTED) return
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                val mac = runCatching { device.address }.getOrNull() ?: return
                val cb = synchronized(proxyLock) { onConnectedCallback } ?: return
                executor.execute { cb(mac) }
            }
        }

        private val serviceListener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, service: BluetoothProfile) {
                if (profile != PROFILE_HEADSET_CLIENT) return
                val disconnectTarget: String?
                val reconnectTarget: String?
                synchronized(proxyLock) {
                    proxy = service
                    binding = false
                    disconnectTarget = pendingDisconnectMac
                    pendingDisconnectMac = null
                    reconnectTarget = pendingReconnectMac
                    pendingReconnectMac = null
                }
                executor.execute {
                    if (disconnectTarget != null) {
                        val res = disconnectOnProxy(service, disconnectTarget)
                        Log.i(TAG, "BluetoothHeadsetClient 代理就绪，补执行断开 mac=${maskMac(disconnectTarget)} -> $res")
                        val cb = synchronized(proxyLock) { onDeferredResultCallback }
                        cb?.invoke(disconnectTarget, res)
                    } else if (reconnectTarget != null) {
                        val ok = reconnectOnProxy(service, reconnectTarget)
                        Log.i(TAG, "BluetoothHeadsetClient 代理就绪，补执行恢复 mac=${maskMac(reconnectTarget)} -> ok=$ok")
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                if (profile != PROFILE_HEADSET_CLIENT) return
                synchronized(proxyLock) {
                    proxy = null
                    binding = false
                }
            }
        }

        override fun startMonitoring(
            onConnected: (mac: String) -> Unit,
            onDeferredResult: (mac: String, result: DisconnectResult) -> Unit,
        ) {
            synchronized(proxyLock) {
                onConnectedCallback = onConnected
                onDeferredResultCallback = onDeferredResult
                if (!receiverRegistered) {
                    val filter = IntentFilter(ACTION_HFP_CONNECTION_STATE_CHANGED)
                    runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            app.registerReceiver(connectionReceiver, filter, Context.RECEIVER_EXPORTED)
                        } else {
                            app.registerReceiver(connectionReceiver, filter)
                        }
                        receiverRegistered = true
                    }.onFailure { e ->
                        Log.w(TAG, "注册 HFP 连接监听失败：${e.javaClass.simpleName}：${e.message}")
                    }
                }
            }
            ensureProxyBound()
        }

        override fun stopMonitoring() {
            synchronized(proxyLock) {
                onConnectedCallback = null
                onDeferredResultCallback = null
                pendingDisconnectMac = null
                if (receiverRegistered) {
                    runCatching { app.unregisterReceiver(connectionReceiver) }
                    receiverRegistered = false
                }
            }
        }

        override fun disconnectIfConnected(targetMac: String): DisconnectResult {
            val currentProxy = synchronized(proxyLock) { proxy }
            if (currentProxy != null) {
                return disconnectOnProxy(currentProxy, targetMac)
            }
            synchronized(proxyLock) {
                pendingDisconnectMac = targetMac
                pendingReconnectMac = null
            }
            if (!ensureProxyBound()) return DisconnectResult.UNAVAILABLE
            // 同步等最多 600ms 拿代理，避免来电前错过首次断开；超时则由 onServiceConnected 补执行。
            val deadline = SystemClock.elapsedRealtime() + 600L
            while (SystemClock.elapsedRealtime() < deadline) {
                val ready = synchronized(proxyLock) { proxy }
                if (ready != null) {
                    synchronized(proxyLock) { pendingDisconnectMac = null }
                    return disconnectOnProxy(ready, targetMac)
                }
                runCatching { Thread.sleep(40L) }
            }
            return DisconnectResult.DEFERRED
        }

        override fun reconnect(targetMac: String): Boolean {
            val currentProxy = synchronized(proxyLock) { proxy }
            if (currentProxy != null) {
                val ok = reconnectOnProxy(currentProxy, targetMac)
                // 延迟 2 秒关闭代理，避免刚发起异步 connect 就解绑。
                executor.schedule(::closeProxyIfIdle, 2L, TimeUnit.SECONDS)
                return ok
            }
            synchronized(proxyLock) {
                pendingReconnectMac = targetMac
                pendingDisconnectMac = null
            }
            return ensureProxyBound()
        }

        @SuppressLint("MissingPermission")
        private fun adapter(): BluetoothAdapter? =
            runCatching { (app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter }
                .getOrNull()
                ?: runCatching { @Suppress("DEPRECATION") BluetoothAdapter.getDefaultAdapter() }.getOrNull()

        private fun ensureProxyBound(): Boolean {
            synchronized(proxyLock) {
                if (proxy != null || binding) return true
                binding = true
            }
            val bt = adapter()
            if (bt == null || !bt.isEnabled) {
                synchronized(proxyLock) { binding = false }
                return false
            }
            val ok = runCatching { bt.getProfileProxy(app, serviceListener, PROFILE_HEADSET_CLIENT) }
                .onFailure { e -> Log.w(TAG, "获取 BluetoothHeadsetClient 代理失败：${e.javaClass.simpleName}：${e.message}") }
                .getOrDefault(false)
            if (!ok) synchronized(proxyLock) { binding = false }
            return ok
        }

        private fun closeProxyIfIdle() {
            val toClose: BluetoothProfile? = synchronized(proxyLock) {
                if (onConnectedCallback != null || pendingDisconnectMac != null || pendingReconnectMac != null) {
                    null
                } else {
                    val p = proxy
                    proxy = null
                    binding = false
                    p
                }
            }
            if (toClose != null) {
                runCatching { adapter()?.closeProfileProxy(PROFILE_HEADSET_CLIENT, toClose) }
            }
        }

        @SuppressLint("MissingPermission", "PrivateApi")
        private fun disconnectOnProxy(service: BluetoothProfile, targetMac: String): DisconnectResult {
            val devices = runCatching { service.connectedDevices }.getOrElse { e ->
                Log.w(TAG, "读取 HFP 已连设备失败：${e.javaClass.simpleName}：${e.message}")
                return DisconnectResult.FAILED
            }
            val matched = devices.firstOrNull { dev ->
                normalizeMac(runCatching { dev.address }.getOrNull()) == targetMac
            } ?: return DisconnectResult.NOT_CONNECTED
            return try {
                val method = service.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
                val ok = (method.invoke(service, matched) as? Boolean) == true
                if (ok) DisconnectResult.DISCONNECTED else DisconnectResult.FAILED
            } catch (e: Throwable) {
                Log.w(TAG, "调用 BluetoothHeadsetClient.disconnect 失败：${e.javaClass.simpleName}：${e.message}")
                DisconnectResult.FAILED
            }
        }

        @SuppressLint("MissingPermission", "PrivateApi")
        private fun reconnectOnProxy(service: BluetoothProfile, targetMac: String): Boolean {
            val bt = adapter() ?: return false
            val device = runCatching { bt.getRemoteDevice(targetMac) }.getOrNull() ?: return false
            return try {
                val method = service.javaClass.getMethod("connect", BluetoothDevice::class.java)
                (method.invoke(service, device) as? Boolean) == true
            } catch (e: Throwable) {
                Log.w(TAG, "调用 BluetoothHeadsetClient.connect 失败：${e.javaClass.simpleName}：${e.message}")
                false
            }
        }
    }
}
