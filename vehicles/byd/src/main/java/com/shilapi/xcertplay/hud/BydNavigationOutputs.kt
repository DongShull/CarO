package com.shilapi.xcertplay.hud

import android.content.Context
import com.shilapi.xcertplay.telecom.PhoneAudioRoute
import org.caro.receiver.vehicle.api.VehicleAdbChannel
import org.caro.receiver.vehicle.api.VehicleCallPhase
import org.caro.receiver.vehicle.api.VehicleMediaMetadata
import org.caro.receiver.vehicle.api.VehicleNavigationGuidance

/**
 * 比亚迪协议输出调度（零阻塞：每个外部服务独立单线程队列，不阻塞协议主线程）：
 * - 中性导航引导 -> 挡风玻璃 HUD（SOME/IP）+ 原车仪表盘（高德适配广播），DiLink 4/5 零 ADB；
 * - 中性媒体卡片 -> 原车仪表盘歌名卡片（可选网络 ADB，默认关）；
 * - 通话阶段 -> 车机原厂通话通道；日志挂接、导航开关热更新。
 */
internal object BydNavigationOutputs {
    enum class CallPhase { RINGING, DIALING, ACTIVE }

    private val hud = NavigationOutputWorker("caro-hud-output", BydHudBridge::clear)
    private val cluster = NavigationOutputWorker("caro-cluster-output", BydClusterBridge::clear)
    private val callLock = Any()
    private var currentCall: CallPhase? = null

    fun start(context: Context, adb: VehicleAdbChannel) {
        val app = context.applicationContext
        hud.start { BydHudBridge.initialize(app) }
        cluster.start { BydClusterBridge.initialize(app) }
        BydClusterSong.attach(app, adb)
        PhoneAudioRoute.attach(app)
    }

    fun currentCallPhase(): CallPhase? = currentCall

    fun endNow(preserveTurnOverlay: Boolean = false) {
        hud.clear()
        cluster.clear()
        BydClusterSong.end()
        synchronized(callLock) {
            currentCall = null
        }
        PhoneAudioRoute.carPlayCall(false)
    }

    fun teardown() {
        endNow()
        BydClusterSong.teardown()
        BydHudBridge.clear()
        BydClusterBridge.clear()
    }

    fun onNavigationGuidance(guidance: VehicleNavigationGuidance?) {
        hud.submit { BydHudBridge.onGuidance(guidance) }
        cluster.submit { BydClusterBridge.onGuidance(guidance) }
    }

    fun onMediaCard(card: VehicleMediaMetadata?) {
        BydClusterSong.onMetadata(card)
    }

    fun onCallPhase(phase: VehicleCallPhase?) {
        val nextPhase = when (phase) {
            VehicleCallPhase.RINGING -> CallPhase.RINGING
            VehicleCallPhase.DIALING -> CallPhase.DIALING
            VehicleCallPhase.ACTIVE -> CallPhase.ACTIVE
            else -> null
        }
        val changed = synchronized(callLock) {
            if (nextPhase == currentCall) false else {
                currentCall = nextPhase
                true
            }
        }
        if (changed) PhoneAudioRoute.carPlayCall(nextPhase != null)
    }

    fun attachLog(owner: Any, sink: (String) -> Unit) = NavigationOutputLog.attach(owner, sink)

    fun detachLog(owner: Any) = NavigationOutputLog.detach(owner)

    fun navigationOutputChanged(enabled: Boolean) {
        if (!enabled) {
            hud.clear()
            cluster.clear()
        }
    }

    fun clusterSongChanged(enabled: Boolean) = BydClusterSong.settingChanged(enabled)
}
