package org.caro.receiver.vehicle

import android.content.Context
import org.caro.receiver.platform.host.HostRuntimeCallbacks
import org.caro.receiver.vehicle.api.AccessibilityKeepAlive
import org.caro.receiver.vehicle.api.DefaultMirrorFrameSpec
import org.caro.receiver.vehicle.api.MediaCard
import org.caro.receiver.vehicle.api.MirrorFrameSpec
import org.caro.receiver.vehicle.api.SystemEntry
import org.caro.receiver.vehicle.api.Vehicle
import org.caro.receiver.vehicle.api.VehicleDisplay
import org.caro.receiver.vehicle.api.VehicleIdentityProvider
import org.caro.receiver.vehicle.api.VehicleLifecycle
import org.caro.receiver.vehicle.api.VehicleInsets
import org.caro.receiver.vehicle.api.VehicleOutputs
import org.caro.receiver.vehicle.api.VehicleSetting
import org.caro.receiver.vehicle.api.VehicleSignals
import org.caro.receiver.vehicle.api.VehicleSize
import org.caro.receiver.vehicle.api.VehicleWheelKeys

/**
 * 底座中转：协议侧出来的中性事件 → 当前车型的车辆输出；车型给的车辆信号 → 协议侧。
 *
 * 这是全应用唯一同时认识「协议契约」和「车型契约」的地方（HiCar 506 的档位上报在协议手指里，
 * 但档位读数是从这里拿 [VehicleSignals] 给它的）。协议代码不直接引用任何车型类，车型适配也不认识任何协议：
 * 歌名 → 仪表、通话链路 → 来电浮窗屏蔽、投屏认证 → 应用让位、车辆数据报文 → 车型探测，都在这里转手。
 *
 * 车型没有某项能力（对应插槽是 null）时什么都不做；要「没建过就不建」的几处由车型适配自己判断。
 */
object VehicleBridge {
    /** 当前的车型输出（当前车型没有车辆输出时为 null）。 */
    fun outputs(context: Context): VehicleOutputs? = ((HostRuntimeCallbacks.currentVehicle?.invoke(context) ?: error("车型运行时尚未装配"))).outputs

    /** 当前的车辆信号源（当前车型没有时为 null）。 */
    fun signals(context: Context): VehicleSignals? = ((HostRuntimeCallbacks.currentVehicle?.invoke(context) ?: error("车型运行时尚未装配"))).signals

    /** 当前车型的方控差异（键码表 / 广播）；当前车型没有时为 null。 */
    fun wheelKeys(context: Context): VehicleWheelKeys? = ((HostRuntimeCallbacks.currentVehicle?.invoke(context) ?: error("车型运行时尚未装配"))).wheelKeys

    /** 当前车型的显示差异；当前车型没有时为 null。 */
    fun display(context: Context): VehicleDisplay? = ((HostRuntimeCallbacks.currentVehicle?.invoke(context) ?: error("车型运行时尚未装配"))).display

    /** 当前车型的镜像小窗几何默认值；车型没提供时用通用安卓默认值。 */
    fun mirrorFrame(context: Context): MirrorFrameSpec =
        display(context)?.mirrorFrame ?: DefaultMirrorFrameSpec

    /** 当前车型的投屏 DPI 策略；未提供或返回默认值时不变。 */
    fun preferredDpi(context: Context, screen: VehicleSize, defaultDpi: Int): Int =
        display(context)?.preferredDpi(screen, defaultDpi) ?: defaultDpi

    /** 当前车型的投屏安全区（状态栏/导航栏/刘海以外）；车型不额外留安全区时为 null。 */
    fun safeInsets(
        context: Context,
        screen: VehicleSize,
        density: Float,
        statusBarPx: Int,
        navigationBarPx: Int,
    ): VehicleInsets? = display(context)?.safeInsetsPx(screen, density, statusBarPx, navigationBarPx)

    /** 当前车型的生命周期差异（自启引导深链 / 开机点火钩子）；当前车型没有时为 null。 */
    fun lifecycle(context: Context): VehicleLifecycle? = ((HostRuntimeCallbacks.currentVehicle?.invoke(context) ?: error("车型运行时尚未装配"))).lifecycle

    /** 当前车型的无障碍保活能力（真绑定状态 / 自愈 / 设置入口）；当前车型没有时为 null。 */
    fun accessibility(context: Context): AccessibilityKeepAlive? = ((HostRuntimeCallbacks.currentVehicle?.invoke(context) ?: error("车型运行时尚未装配"))).accessibility

    /** 当前车型给的无障碍开关页入口候选（按优先级）；没有车型适配时为空。 */
    fun accessibilityEntries(context: Context): List<SystemEntry> = accessibility(context)?.settingsEntries.orEmpty()

    @Volatile
    private var plugListener: ((Int, Boolean) -> Unit)? = null

    /** 应用启动及手动切换车型时调用：把协议侧的状态变化接到当前车型的输出上（先摘掉旧车型监听）。 */
    fun attach(context: Context) {
        plugListener?.let { old -> runCatching { org.caro.receiver.platform.host.HostRuntimeCallbacks.removeCapabilityPlugListener?.invoke(old) } }
        plugListener = null
        val shield = outputs(context)?.callPopupShield ?: return
        shield.setCallLinkModeQuery { callLinkVirtualModem() }
        // 规范页插拔 523 这一项：原车蓝牙 HFP 要不要让位跟着变。只转发，不为它创建车型侧的后台资源。
        val listener: (Int, Boolean) -> Unit = { type, plugged ->
            if (type == 523) shield.onCallLinkModeChanged(plugged && callLinkVirtualModem())
        }
        plugListener = listener
        org.caro.receiver.platform.host.HostRuntimeCallbacks.addCapabilityPlugListener?.invoke(listener)
    }

    /** 手机的虚拟调制解调器通道现在通不通：523 插着且通话探针选的是虚拟通话。 */
    private fun callLinkVirtualModem(): Boolean =
        org.caro.receiver.platform.host.HostRuntimeCallbacks.isCapabilityPlugged?.invoke(523) == true && org.caro.receiver.platform.host.HostRuntimeCallbacks.isVirtualModemProbe?.invoke() == true

    /** 协议收到曲目信息（例如 HiCar 515）：交给车型写仪表。 */
    fun showClusterSong(
        context: Context,
        title: String?,
        artist: String?,
        playing: Boolean,
        positionSec: Int? = null,
        durationSec: Int? = null,
    ) {
        outputs(context)?.clusterSong?.show(MediaCard(title, artist, playing, positionSec, durationSec))
    }

    /** 协议会话结束：清掉仪表上的曲目（车型侧没建过仪表输出时什么都不做）。 */
    fun clearClusterSong(context: Context) {
        outputs(context)?.clusterSong?.clear()
    }

    /** 协议的通话音频链路开始 / 结束。 */
    fun callLinkChanged(context: Context, sessionOwner: Any, active: Boolean, phoneAddress: String?) {
        outputs(context)?.callPopupShield?.onCallLinkChanged(sessionOwner, active, phoneAddress)
    }

    /** 协议里的通话开始 / 结束（[urgent] 为 true 表示要立刻处理，不做节流）。 */
    fun callStateChanged(context: Context, active: Boolean, reason: String, urgent: Boolean = false) {
        outputs(context)?.callPopupShield?.onCallStateChanged(active, reason, urgent)
    }

    /** 某个界面或协议进入前台投屏：申请来电浮窗屏蔽租约。 */
    fun acquireCallPopupShield(context: Context, owner: Any, stillProjecting: () -> Boolean) {
        outputs(context)?.callPopupShield?.acquire(owner, stillProjecting)
    }

    /** 离开前台投屏或断连：释放来电浮窗屏蔽租约。 */
    fun releaseCallPopupShield(context: Context, owner: Any) {
        outputs(context)?.callPopupShield?.release(owner)
    }

    /** 某个协议开始投屏认证：按用户设置让车机应用让位。 */
    fun appYieldAuthenticated(context: Context, source: String, manual: Boolean = false) {
        outputs(context)?.appYield?.onProjectionAuthenticated(source, manual)
    }

    /** 某个协议投屏结束：没有别的协议在投屏时恢复被让位的应用。 */
    fun appYieldEnded(context: Context, source: String, anyProjectionActive: () -> Boolean) {
        outputs(context)?.appYield?.onProjectionEnded(source, anyProjectionActive)
    }

    /** 应用或前台服务退出：兜底恢复被让位的应用。 */
    fun appYieldExit(context: Context, reason: String, anyProjectionActive: () -> Boolean) {
        outputs(context)?.appYield?.onAppOrServiceExit(reason, anyProjectionActive)
    }

    /** 应用冷启动：补恢复上次没恢复完的让位。 */
    fun appYieldRecover(context: Context, reason: String) {
        outputs(context)?.appYield?.recoverOnStartup(reason)
    }

    /** 协议下发、但协议暂未解析的车辆数据报文：交给车型探测与记日志。 */
    fun noteVehicleData(
        context: Context,
        module: Long,
        type: Int,
        data: ByteArray,
        label: String = "未解析消息",
        reply: String? = null,
    ) {
        signals(context)?.onVehicleData(module, type, data, label, reply)
    }

    /** 当前车型的身份分类标签（只用于上报目录/日志头；缺失或异常时返回 null，由调用方退回 generic）。 */
    fun identityProvider(context: Context): VehicleIdentityProvider? =
        ((HostRuntimeCallbacks.currentVehicle?.invoke(context) ?: error("车型运行时尚未装配"))).identityProvider

    /** 当前车型（只读，供需要整只车型对象的地方用）。 */
    fun vehicle(context: Context): Vehicle = (HostRuntimeCallbacks.currentVehicle?.invoke(context) ?: error("车型运行时尚未装配"))

    /** 某项车型联动开关当前生效值（车型适配自己读存量偏好）；车型不提供时返回 null。 */
    fun setting(context: Context, setting: VehicleSetting): Boolean? =
        ((HostRuntimeCallbacks.currentVehicle?.invoke(context) ?: error("车型运行时尚未装配"))).currentSetting(setting)

    /** 网络 ROM 差异：投屏时是否暂停 WiFi 扫描（依据车型契约 + 用户设置）。 */
    fun scanPauseWanted(context: Context, userEnabled: Boolean): Boolean =
        ((HostRuntimeCallbacks.currentVehicle?.invoke(context) ?: error("车型运行时尚未装配"))).network?.scanPauseWanted(userEnabled) ?: userEnabled
}
