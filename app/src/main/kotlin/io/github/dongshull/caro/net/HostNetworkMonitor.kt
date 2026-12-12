package io.github.dongshull.caro.net

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.TelephonyManager
import io.github.dongshull.caro.net.HostNetworkLogic.NetworkSnapshot
import io.github.dongshull.caro.BuildConfig
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.update.AppUpdater
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 宿主机网络状态实时监听器：
 * - 实时监听非 VPN 外部网络变化（Wi-Fi / 以太网 / 5G / 4G / 3G / 2G / 断开），无轮询耗电；
 * - 排除本应用有线投屏自建的 VPN 虚拟网卡，避免误判；
 * - 检测到宿主机有外部网络时（启动时或开机后延迟连上网时），自动触发一次静默版本更新检查。
 */
internal object HostNetworkMonitor {
    private const val TAG = "CarO-HostNet"

    private val mutableState = MutableStateFlow(HostNetworkKind.NONE)
    val state: StateFlow<HostNetworkKind> = mutableState.asStateFlow()

    private val started = AtomicBoolean(false)
    private val registerRetries = AtomicInteger(0)
    private val retryPending = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private const val MAX_REGISTER_RETRIES = 3
    private const val REGISTER_RETRY_DELAY_MS = 10_000L

    @Volatile
    private var appContext: Context? = null

    /** 在应用启动或前台恢复时初始化监听；幂等可重复调用，首次注册失败时支持自动与前后台触发重试。 */
    fun start(context: Context) {
        val app = context.applicationContext ?: context
        appContext = app
        refresh(app, triggerUpdateIfOnline = true)
    }

    private fun ensureRegistered(app: Context) {
        if (!started.compareAndSet(false, true)) return

        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            started.set(false)
            scheduleRegisterRetry(app)
            return
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                refresh(app, triggerUpdateIfOnline = true)
            }

            override fun onLost(network: Network) {
                refresh(app, triggerUpdateIfOnline = false)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                refresh(app, triggerUpdateIfOnline = true)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                refresh(app, triggerUpdateIfOnline = false)
            }
        }
        try {
            cm.registerNetworkCallback(request, callback)
            registerRetries.set(0)
        } catch (e: Exception) {
            started.set(false)
            Log.w(TAG, "注册宿主机网络回调失败：${e.message}")
            scheduleRegisterRetry(app)
        }
    }

    private fun scheduleRegisterRetry(app: Context) {
        if (registerRetries.get() >= MAX_REGISTER_RETRIES) return
        if (!retryPending.compareAndSet(false, true)) return
        val attempt = registerRetries.incrementAndGet()
        mainHandler.postDelayed(
            {
                retryPending.set(false)
                if (!started.get()) {
                    Log.i(TAG, "重试注册宿主机网络回调（第 $attempt/$MAX_REGISTER_RETRIES 次）")
                    refresh(app, triggerUpdateIfOnline = true)
                }
            },
            REGISTER_RETRY_DELAY_MS * attempt,
        )
    }

    /** 立即重新采集宿主机当前外部网络状态；在线且尚未检查过更新时可顺带触发静默检查。若回调尚未注册成功则顺带重试。 */
    fun refresh(context: Context? = appContext, triggerUpdateIfOnline: Boolean = false): HostNetworkKind {
        val app = context?.applicationContext ?: context ?: return mutableState.value
        appContext = app
        if (!started.get()) {
            ensureRegistered(app)
        }
        val kind = queryCurrentKind(app)
        val prev = mutableState.value
        if (prev != kind) {
            Log.i(TAG, "宿主机网络变化：$prev -> $kind")
            mutableState.value = kind
        }
        if (triggerUpdateIfOnline && kind.isConnected && BuildConfig.INCLUDE_UPDATER) {
            AppUpdater.loadChannel(app)
            AppUpdater.checkIfNeeded()
        }
        return kind
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun queryCurrentKind(context: Context): HostNetworkKind {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return HostNetworkKind.NONE
        val active = try {
            cm.activeNetwork
        } catch (_: Exception) {
            null
        }
        val networks = LinkedHashSet<Network>()
        if (active != null) networks.add(active)
        try {
            cm.allNetworks?.forEach { networks.add(it) }
        } catch (_: Exception) {
            // 部分精简 ROM 在极端状态下可能抛出异常，已有 activeNetwork 兜底
        }

        val snapshots = ArrayList<NetworkSnapshot>(networks.size)
        for (net in networks) {
            val caps = try {
                cm.getNetworkCapabilities(net)
            } catch (_: Exception) {
                null
            } ?: continue
            val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val isNotSuspended = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
            } else {
                true
            }
            val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val isEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            val isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            val isOther = caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) ||
                (!isWifi && !isEthernet && !isCellular && !isVpn)

            val info = try {
                cm.getNetworkInfo(net)
            } catch (_: Exception) {
                null
            }
            val isConnectedInfo = info?.isConnected ?: true
            val subtype = if (isCellular) {
                resolveCellularSubtype(context, info?.subtype ?: HostNetworkLogic.TYPE_UNKNOWN)
            } else {
                HostNetworkLogic.TYPE_UNKNOWN
            }

            snapshots += NetworkSnapshot(
                hasInternet = hasInternet,
                isVpn = isVpn,
                isValidated = isValidated,
                isNotSuspended = isNotSuspended,
                isConnectedInfo = isConnectedInfo,
                isActive = net == active,
                isWifi = isWifi,
                isEthernet = isEthernet,
                isCellular = isCellular,
                isOtherTransport = isOther,
                cellularSubtype = subtype,
            )
        }
        return HostNetworkLogic.classify(snapshots)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun resolveCellularSubtype(context: Context, networkInfoSubtype: Int): Int {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        if (tm != null) {
            val tmType = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    tm.dataNetworkType
                } else {
                    tm.networkType
                }
            } catch (_: SecurityException) {
                HostNetworkLogic.TYPE_UNKNOWN
            } catch (_: Exception) {
                HostNetworkLogic.TYPE_UNKNOWN
            }
            if (tmType != HostNetworkLogic.TYPE_UNKNOWN) return tmType
        }
        return networkInfoSubtype
    }
}
