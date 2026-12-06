package com.shilapi.xcertplay.hud

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.text.format.DateFormat
import io.github.dongshull.caro.platform.log.Log
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 比亚迪原车挡风玻璃 HUD 桥接（零 ADB，通过 com.ts.car.someip.service 发布导航箭头、距离与路名）。
 */
internal object BydHudBridge {
    private const val TAG = "OpenHC-CarPlay-HUD"
    private const val ICON_ASSET_DIR = "byd-hud-icons"
    const val SOMEIP_PACKAGE = "com.ts.car.someip.service"
    private const val SOMEIP_CLASS = "com.ts.car.someip.service.manager.SomeIpServerService"
    private const val SOMEIP_ACTION = "com.ts.car.someip.SomeIpServerService"
    private const val SOMEIP_TOKEN = "ts.car.someip.sdk.ISomeIpServerInterface"
    private const val CALLBACK_TOKEN = "ts.car.someip.sdk.ISomeIpCallback"
    private const val SERVICE_ID = BydHudProtocol.SERVICE_TOPIC
    private const val HUD_TOPIC = BydHudProtocol.NAVIGATION_TOPIC
    private const val TX_REGISTER_CALLBACK = 1
    private const val TX_START_SERVICE = 4
    private const val TX_FIRE_EVENT = 6

    private val DENZA_N9_FINGERPRINTS = setOf(
        "BYD-AUTO/IVI/IVI:13/TP1A.220624.014/eng.build20260705.011226:user/release-keys",
        "BYD-AUTO/IVI/IVI:13/TP1A.220624.014/eng.build20260902.221210:user/release-keys",
    )

    private val callbacks = Executors.newSingleThreadExecutor { task ->
        Thread(task, "openhc-hud-callback").apply { isDaemon = true }
    }
    private val lock = Any()
    private val route = BydHudRouteState()
    private var context: Context? = null
    private var binder: IBinder? = null
    private var binding = false
    private var started = false
    private var scheduler: java.util.concurrent.ScheduledExecutorService? = null
    private var senderTask: java.util.concurrent.ScheduledFuture<*>? = null
    private var showing = false
    private var icons: Map<Int, ByteArray>? = null
    private var lastSendResult: Int? = null
    private var refusedBinds = 0
    private var nextBindAtMillis = 0L
    private val arrivalEnabled by lazy { Build.FINGERPRINT in DENZA_N9_FINGERPRINTS }

    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = when (code) {
            INTERFACE_TRANSACTION -> {
                reply?.writeString(CALLBACK_TOKEN)
                true
            }
            FIRST_CALL_TRANSACTION -> {
                data.enforceInterface(CALLBACK_TOKEN)
                reply?.writeNoException()
                reply?.writeInt(0)
                true
            }
            FIRST_CALL_TRANSACTION + 1 -> {
                data.enforceInterface(CALLBACK_TOKEN)
                val ready = data.readInt() != 0
                NavigationOutputLog.note(TAG, "hud.hal", "HUD SOME/IP HAL ready=$ready")
                reply?.writeNoException()
                true
            }
            FIRST_CALL_TRANSACTION + 2 -> {
                data.enforceInterface(CALLBACK_TOKEN)
                reply?.writeNoException()
                reply?.writeInt(0)
                reply?.writeInt(0)
                true
            }
            else -> super.onTransact(code, data, reply, flags)
        }
    }

    fun initialize(appContext: Context) = synchronized(lock) {
        if (context == null) context = appContext.applicationContext
        if (!someIpServiceAvailable(appContext)) return@synchronized
        bindLocked()
        if (senderTask == null) {
            val exec = scheduler ?: Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "openhc-byd-hud").apply { isDaemon = true }
            }.also { scheduler = it }
            senderTask = exec.scheduleWithFixedDelay(::tick, BydHudProtocol.REPEAT_MILLIS, BydHudProtocol.REPEAT_MILLIS, TimeUnit.MILLISECONDS)
        }
    }

    fun onFrame(frame: Iap2Frame) = synchronized(lock) {
        if (senderTask == null && scheduler != null) {
            senderTask = scheduler?.scheduleWithFixedDelay(::tick, BydHudProtocol.REPEAT_MILLIS, BydHudProtocol.REPEAT_MILLIS, TimeUnit.MILLISECONDS)
        }
        when (route.accept(frame.messageId, frame.payload)) {
            BydHudRouteChange.GUIDANCE -> sendCurrentLocked()
            BydHudRouteChange.CLEAR -> clearHudLocked()
            BydHudRouteChange.NONE -> Unit
        }
    }

    fun clear() = synchronized(lock) {
        route.clear()
        clearHudLocked()
        senderTask?.cancel(false)
        senderTask = null
    }

    private fun tick() = synchronized(lock) {
        if (binder == null && !binding && SystemClock.elapsedRealtime() >= nextBindAtMillis) bindLocked()
        sendCurrentLocked()
    }

    private fun enabled(): Boolean = context?.let(BydOutputSettings::enabled) ?: false

    private fun sendCurrentLocked() {
        if (binder == null || !started) return
        if (!enabled()) {
            clearHudLocked()
            return
        }
        val guidance = route.current()
        if (guidance == null) {
            clearHudLocked()
            return
        }
        val eta = if (arrivalEnabled) formatArrival(guidance) else ""
        val payload = BydHudPayload.guidance(
            distanceMeters = guidance.distanceMeters,
            maneuver = guidance.maneuver,
            icon = iconFor(guidance.gaode),
            road = guidance.road,
            eta = eta,
        )
        if (!sendLocked(payload)) return
        if (!showing) {
            NavigationOutputLog.note(TAG, "hud.guidance", "HUD SOME/IP 已接收导航引导数据")
        }
        showing = true
    }

    private fun formatArrival(guidance: BydHudGuidance): String {
        val arrivalMillis = when {
            guidance.arrivalEpochSeconds != null && guidance.arrivalEpochSeconds > 0 -> guidance.arrivalEpochSeconds * 1000L
            guidance.remainingSeconds != null && guidance.remainingSeconds >= 0 ->
                (guidance.remainingAtMillis ?: System.currentTimeMillis()) + guidance.remainingSeconds * 1000L
            else -> return ""
        }
        val use24Hour = context?.let { DateFormat.is24HourFormat(it) } ?: true
        val clock = SimpleDateFormat(if (use24Hour) "HH:mm" else "h:mm", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }
        return clock.format(Date(arrivalMillis))
    }

    private fun clearHudLocked() {
        if (!showing) return
        if (!sendLocked(BydHudPayload.clear())) return
        showing = false
        NavigationOutputLog.note(TAG, "hud.guidance", "HUD 导航引导已清除")
    }

    private fun iconFor(gaode: Int): ByteArray? {
        if (gaode <= 0) return null
        val loaded = icons ?: loadIcons().also { icons = it }
        return loaded[gaode]
    }

    private fun loadIcons(): Map<Int, ByteArray> {
        val assets = context?.assets ?: return emptyMap()
        return runCatching {
            assets.list(ICON_ASSET_DIR).orEmpty().mapNotNull { name ->
                val code = name.removePrefix("0x").removeSuffix(".png").toIntOrNull(16) ?: return@mapNotNull null
                code to assets.open("$ICON_ASSET_DIR/$name").use { it.readBytes() }
            }.toMap()
        }.onFailure { Log.w(TAG, "加载 BYD HUD 转向图标失败", it) }.getOrDefault(emptyMap())
    }

    fun someIpServiceAvailable(appContext: Context): Boolean = try {
        appContext.packageManager.getServiceInfo(ComponentName(SOMEIP_PACKAGE, SOMEIP_CLASS), 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    private fun bindLocked() {
        val appContext = context ?: return
        if (binder != null || binding) return
        try {
            // SOME/IP 网关 onUnbind 要求显式 MIME type，不填会导致网关崩溃。
            val intent = Intent(SOMEIP_ACTION).apply {
                setClassName(SOMEIP_PACKAGE, SOMEIP_CLASS)
                type = appContext.packageName
            }
            binding = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            if (binding) {
                NavigationOutputLog.note(TAG, "hud.bind", "HUD SOME/IP 绑定已发起 ($SOMEIP_PACKAGE)")
                refusedBinds = 0
            } else {
                refused()
            }
        } catch (error: Throwable) {
            binding = false
            if (refusedBinds == 0) Log.w(TAG, "无法绑定 SOME/IP 服务", error)
            refused()
        }
    }

    private fun refused() {
        refusedBinds++
        nextBindAtMillis = SystemClock.elapsedRealtime() + BydHudProtocol.bindRetryMillis(refusedBinds)
        if (refusedBinds == 1) {
            NavigationOutputLog.note(TAG, "hud.bind", "HUD SOME/IP 绑定被拒绝，按退避间隔重试")
        }
    }

    private fun onGatewayCallback(action: () -> Unit) {
        callbacks.execute {
            synchronized(lock) {
                runCatching(action).onFailure { Log.w(TAG, "HUD 网关回调异常", it) }
            }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) = onGatewayCallback {
            binder = service
            binding = true
            val registered = transactLocked(TX_REGISTER_CALLBACK, returnsValue = false) { it.writeStrongBinder(callback) }
            val startResult = if (registered == 0) transactLocked(TX_START_SERVICE) { it.writeLong(SERVICE_ID) } else -1
            started = BydHudProtocol.serviceStarted(startResult)
            NavigationOutputLog.note(TAG, "hud.gateway", "HUD SOME/IP 已连接 callback=$registered start=$startResult started=$started")
            showing = false
            sendCurrentLocked()
        }

        override fun onServiceDisconnected(name: ComponentName) = onGatewayCallback {
            binder = null
            started = false
            NavigationOutputLog.note(TAG, "hud.gateway", "HUD SOME/IP 网关断开")
        }

        override fun onBindingDied(name: ComponentName) = onGatewayCallback {
            NavigationOutputLog.note(TAG, "hud.gateway", "HUD SOME/IP 绑定失效")
            resetBindingLocked()
        }

        override fun onNullBinding(name: ComponentName) = onGatewayCallback {
            NavigationOutputLog.note(TAG, "hud.gateway", "HUD SOME/IP 返回空绑定")
            resetBindingLocked()
        }
    }

    private inline fun transactLocked(code: Int, returnsValue: Boolean = true, write: (Parcel) -> Unit): Int {
        val target = binder ?: return -1
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(SOMEIP_TOKEN)
            write(data)
            check(target.transact(code, data, reply, 0)) { "Unsupported transaction $code" }
            reply.readException()
            if (returnsValue) reply.readInt() else 0
        } catch (error: Throwable) {
            Log.w(TAG, "SOME/IP 事务 $code 失败", error)
            -1
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun sendLocked(payload: ByteArray): Boolean {
        if (binder == null) return false
        val result = transactLocked(TX_FIRE_EVENT) {
            it.writeInt(1)
            it.writeLong(HUD_TOPIC)
            it.writeLong(System.currentTimeMillis())
            it.writeInt(payload.size)
            it.writeByteArray(payload)
        }
        if (lastSendResult != result) {
            NavigationOutputLog.note(TAG, "hud.send", "HUD fireEvent result=$result bytes=${payload.size}")
            lastSendResult = result
        }
        if (result != 0 && binder?.isBinderAlive != true) resetBindingLocked()
        return BydHudProtocol.eventAccepted(result)
    }

    private fun resetBindingLocked() {
        val appContext = context
        if (appContext != null && binding) runCatching { appContext.unbindService(connection) }
        binder = null
        binding = false
        started = false
        showing = false
    }
}
