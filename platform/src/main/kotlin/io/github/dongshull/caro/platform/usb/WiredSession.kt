package io.github.dongshull.caro.platform.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.os.SystemClock
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.net.EthernetEndpoint
import io.github.dongshull.caro.platform.net.NcmDataPath
import io.github.dongshull.caro.platform.net.NtbPort
import io.github.dongshull.caro.platform.net.TunSpec
import io.github.dongshull.caro.platform.net.VpnConsent
import io.github.dongshull.caro.platform.net.VpnTunnel
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 一次有线（USB 数据线）连接，从等手机插上到链路断开：
 * ```
 * 等手机 → USB 授权 → 发 carInfo → 等手机切成 USB 网卡 → 再次 USB 授权（同时建 TUN）
 *       → 抢占网卡接口 → onNetworkReady（调用方 bind 监听）→ 开始收发 → … → Ended
 * ```
 * 每个等待阶段都有上限（[WiredTimeouts]），任何时候都可以 [stop]。会话结束后不会自己重来：
 * 手机每次插入只响应一次 carInfo，再连要拔线重插（见 [WiredState.Ended.replugRequired]），由应用层决定何时开新会话。
 *
 * 线程：所有状态变化、广播、超时都在会话自己的工作线程上串行处理，回调也在这个线程上调用。
 * 同一进程里同时只能有一个会话（共用一个 VpnService）；前一个进入 [WiredState.Ended] 之后才能开下一个。
 *
 * 开始之前应用层要准备好：VPN 授权（[VpnConsent]）；清单里的 VpnService 由本模块的清单声明，合并后自动带上。
 */
class WiredSession(
    context: Context,
    private val config: WiredSessionConfig,
    private val callback: Callback,
) {

    interface Callback {
        /** 状态变化。通常在会话工作线程上调用；线程无法启动时由 start 的调用线程通知。 */
        fun onStateChanged(state: WiredState)

        /**
         * USB 网卡和 TUN 都就绪、开始收发之前，在会话工作线程上同步调用一次。
         *
         * 在这里 bind 监听（[WiredNetwork.bindServerSocket]，端口与 carInfo 里的一致），返回之后才开始收发：
         * 手机收到 ARP 应答后几毫秒就发起 TCP 连接，那时还没人监听的话内核会直接回绝（实测）。
         * 如果开会话前已经在通配地址上 bind 好了监听，这里什么都不用做。
         * 可以做阻塞操作，但手机切成 USB 网卡后约 19 秒内没人连上就会放弃，别耽搁太久。
         * 抛异常会让会话以 [WiredEndReason.ERROR] 结束，这次插入的 carInfo 也就用掉了。
         */
        fun onNetworkReady(network: WiredNetwork) {}

        /** 用户态协议栈模式下 USB 网卡就绪时调用，将 [NtbPort] 链路交由上层运行 TCP 协议栈。 */
        fun onUsbLinkReady(network: WiredNetwork, link: NtbPort) {}

        /** 用户态协议栈模式下关闭底层 USB 连接之前同步回调，供上层先停止读写线程再关 fd。 */
        fun onUsbLinkClosing() {}
    }

    private enum class Phase { IDLE, WAIT_PHONE, PERMISSION_PHONE, WAIT_NCM, PERMISSION_NCM, CONNECTED, ENDED }

    private val app: Context = context.applicationContext ?: context
    private val permissionAction = app.packageName + ".caro.WIRED_USB_PERMISSION"
    private val started = AtomicBoolean(false)

    @Volatile
    private var stopRequested = false

    @Volatile
    private var vpnRevoked = false

    @Volatile
    private var handler: Handler? = null

    /** 当前状态（任意线程可读）。 */
    @Volatile
    var state: WiredState = WiredState.Idle
        private set

    // ---------------------------------------------------------------- 以下只在工作线程上访问

    private var thread: HandlerThread? = null
    private var usbManager: UsbManager? = null
    private var phase = Phase.IDLE

    /** 每次换阶段加一；延迟任务到点时核对，阶段变过就作废。 */
    private var phaseToken = 0

    /** 当前关注的设备（设备节点路径，每次插入、每次重新枚举都会变）。 */
    private var target: String? = null
    private var onGranted: ((UsbDevice) -> Unit)? = null
    private var carInfoSent = false

    private var ncmSwitch: NcmSwitch? = null
    private var receiverRegistered = false
    private var vpnTunnel: VpnTunnel? = null
    private var tunnelOpening = false
    private var authorizedNcmDevice: UsbDevice? = null

    @Volatile
    private var tunnelCancelled = false
    private var usbLink: NcmUsbLink? = null
    private var dataPath: NcmDataPath? = null

    /** 开始会话，立即返回。只能调一次。 */
    @Synchronized
    fun start() {
        check(started.compareAndSet(false, true)) { "会话只能启动一次" }
        try {
            val worker = HandlerThread("CarO-Wired")
            thread = worker
            worker.start()
            val h = object : Handler(checkNotNull(worker.looper)) {
                override fun dispatchMessage(msg: Message) {
                    try {
                        super.dispatchMessage(msg)
                    } catch (e: Exception) {
                        failSession(e)
                    }
                }
            }
            handler = h
            check(h.post { begin() }) { "会话线程已退出" }
        } catch (e: Exception) {
            failSession(e)
        } catch (e: OutOfMemoryError) {
            failSession(e)
        }
    }

    /** 结束会话，立即返回；收尾完成后状态变为 [WiredState.Ended]。可在任意线程、重复调用。 */
    @Synchronized
    fun stop() {
        stopRequested = true
        handler?.post { end(WiredEndReason.STOPPED) }
    }

    // ---------------------------------------------------------------- 阶段推进

    private fun begin() {
        if (phase != Phase.IDLE) return
        if (!ACTIVE.compareAndSet(null, this)) return end(WiredEndReason.BUSY)
        if (stopRequested) return end(WiredEndReason.STOPPED)
        val usb = app.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return end(WiredEndReason.USB_HOST_UNSUPPORTED)
        usbManager = usb
        if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) {
            log("系统没有声明支持 USB 主机模式，照常尝试")
        }
        // 先确认 VPN 授权再发 carInfo；用户态协议栈模式免 VPN，直接跳过。
        if (config.networkMode == WiredSessionConfig.NetworkMode.VPN_TUN) {
            when (val consent = VpnConsent.check(app)) {
                VpnConsent.Status.Granted -> Unit
                is VpnConsent.Status.NeedsUserConsent -> return end(WiredEndReason.VPN_CONSENT_REQUIRED)
                is VpnConsent.Status.Unavailable -> return end(WiredEndReason.VPN_UNAVAILABLE, consent.reason)
            }
        }
        registerReceiver()
        enterPhase(Phase.WAIT_PHONE)
        val phoneWaitMs = config.timeouts.phoneWaitMs
        if (phoneWaitMs > 0) {
            handler?.postDelayed({
                if (!carInfoSent && (phase == Phase.WAIT_PHONE || phase == Phase.PERMISSION_PHONE)) {
                    end(WiredEndReason.PHONE_NOT_FOUND)
                }
            }, phoneWaitMs)
        }
        scanDevices()
        handler?.postDelayed(poll, POLL_INTERVAL_MS)
    }

    /**
     * 按当前设备列表推进。插拔广播之外每秒也查一次：有的车机系统不发插入广播，或者广播在注册之前就发过了。
     */
    private fun scanDevices() {
        if (phase == Phase.CONNECTED && dataPath?.isReceiveStalled() == true) {
            return end(WiredEndReason.LINK_LOST, "长时间未收到有效 NTB")
        }
        val usb = usbManager ?: return
        val deviceMap = try {
            usb.deviceList
        } catch (e: RuntimeException) {
            return
        }
        when (phase) {
            Phase.WAIT_PHONE -> {
                var normal: UsbDevice? = null
                var debugging = false
                for (device in deviceMap.values) {
                    when (UsbDescriber.phoneMode(device)) {
                        PhoneUsbMode.NORMAL -> {
                            normal = device
                            break
                        }
                        PhoneUsbMode.USB_DEBUGGING -> debugging = true
                        else -> Unit
                    }
                }
                when {
                    normal != null -> beginPhonePermission(normal)
                    debugging -> {
                        setState(WiredState.UsbDebuggingOn)
                        logWaitingDevices(deviceMap.values)
                    }
                    else -> {
                        setState(WiredState.WaitingForPhone)
                        logWaitingDevices(deviceMap.values)
                    }
                }
            }
            Phase.PERMISSION_PHONE -> {
                val device = deviceMap[target]
                if (device == null) backToWaitPhone("授权前手机被拔掉")
                else pollPermission(usb, device)
            }
            Phase.WAIT_NCM -> {
                val path = ncmSwitch?.candidate(deviceMap.mapValues { UsbDescriber.describe(it.value) },
                    SystemClock.uptimeMillis()) ?: return
                deviceMap[path]?.let { onNcmDevice(it) }
            }
            Phase.PERMISSION_NCM, Phase.CONNECTED -> {
                val device = deviceMap[target]
                if (device == null) end(WiredEndReason.PHONE_UNPLUGGED)
                else if (phase == Phase.PERMISSION_NCM) pollPermission(usb, device)
            }
            Phase.IDLE, Phase.ENDED -> Unit
        }
    }

    private fun beginPhonePermission(device: UsbDevice) {
        target = device.deviceName
        enterPhase(Phase.PERMISSION_PHONE)
        log("发现手机 ${UsbDescriber.summary(device)} ${device.deviceName}")
        awaitPermission(device, UsbStage.PHONE, config.timeouts.phonePermissionMs) { sendCarInfo(it) }
    }

    private fun backToWaitPhone(reason: String) {
        log(reason)
        target = null
        onGranted = null
        enterPhase(Phase.WAIT_PHONE)
        setState(WiredState.WaitingForPhone)
        scanDevices()
    }

    private fun sendCarInfo(device: UsbDevice) {
        val usb = usbManager ?: return
        setState(WiredState.SendingCarInfo)
        ncmSwitch = NcmSwitch(
            device.deviceName,
            UsbDescriber.describe(device),
            usb.deviceList.mapValues { UsbDescriber.describe(it.value) },
            FAST_POLL_INTERVAL_MS,
        )
        val expected = config.carInfo.size
        var result = 0
        for (attempt in 1..CAR_INFO_ATTEMPTS) {
            if (stopRequested) return end(WiredEndReason.STOPPED)
            if (!isPresent(usb, device)) return backToWaitPhone("发 carInfo 前手机被拔掉")
            result = CarInfoSender.send(usb, device, config.carInfoRequest, config.carInfo)
            if (result == expected) break
            // 发送失败（手机还没准备好等）不算用掉了这次插入，可以重发。
            log("carInfo 第 $attempt 次发送失败（返回 $result）")
            if (attempt < CAR_INFO_ATTEMPTS) SystemClock.sleep(CAR_INFO_RETRY_DELAY_MS)
        }
        if (result != expected) return end(WiredEndReason.CAR_INFO_FAILED, "控制传输返回 $result，应为 $expected")
        carInfoSent = true
        log("carInfo 已发出（$result 字节），等手机切成 USB 网卡")
        enterPhase(Phase.WAIT_NCM)
        setState(WiredState.WaitingForPhoneSwitch(slow = false))
        timeout(config.timeouts.phoneSwitchHintMs) { setState(WiredState.WaitingForPhoneSwitch(slow = true)) }
        timeout(config.timeouts.phoneSwitchMs) { end(WiredEndReason.PHONE_DID_NOT_SWITCH) }
        scanDevices()
        if (phase == Phase.WAIT_NCM) {
            handler?.removeCallbacks(poll)
            handler?.postDelayed(poll, FAST_POLL_INTERVAL_MS)
        }
    }

    private fun onNcmDevice(device: UsbDevice) {
        target = device.deviceName
        enterPhase(Phase.PERMISSION_NCM)
        log("手机已切成 USB 网卡 ${UsbDescriber.summary(device)} ${device.deviceName}")
        setState(WiredState.OpeningNetwork)
        awaitPermission(device, UsbStage.USB_NETWORK, config.timeouts.usbNetworkPermissionMs) { granted ->
            authorizedNcmDevice = granted
            if (!tunnelOpening) openNetwork(granted)
        }
        if (config.networkMode == WiredSessionConfig.NetworkMode.VPN_TUN) startTunnel()
    }

    private fun startTunnel() {
        // 单独的 Handler 保证 end 清除权限任务时，TUN 结果仍能交回会话线程收尾。
        val completion = Handler(checkNotNull(handler).looper)
        val spec = TunSpec(
            address = config.carAddress,
            prefixLength = config.prefixLength,
            network = config.networkAddress,
            mtu = TUN_MTU,
            sessionName = config.vpnSessionName,
            configureIntent = config.vpnConfigureIntent,
        )
        tunnelOpening = true
        try {
            Thread({
                val result = try {
                    Result.success(VpnTunnel.open(app, spec, config.timeouts.vpnEstablishMs, { stopRequested || tunnelCancelled }) {
                        vpnRevoked = true
                        completion.post { end(WiredEndReason.VPN_REVOKED) }
                    })
                } catch (e: Exception) {
                    Result.failure(e)
                }
                completion.post {
                    tunnelOpening = false
                    vpnTunnel = result.getOrNull()
                    if (phase == Phase.ENDED) return@post
                    if (stopRequested) return@post end(WiredEndReason.STOPPED)
                    if (vpnRevoked) return@post end(WiredEndReason.VPN_REVOKED)
                    result.exceptionOrNull()?.let { return@post end(WiredEndReason.VPN_FAILED, it.message) }
                    log("TUN 已建好：${config.carAddress.hostAddress}/${config.prefixLength}，只路由这个网段，只对本应用生效")
                    authorizedNcmDevice?.let { openNetwork(it) }
                }
            }, "CarO-WiredTun").start()
        } catch (e: Throwable) {
            tunnelOpening = false
            throw e
        }
    }

    private fun openNetwork(device: UsbDevice) {
        val usb = usbManager ?: return
        val tunnel = if (config.networkMode == WiredSessionConfig.NetworkMode.VPN_TUN) {
            vpnTunnel ?: return end(WiredEndReason.VPN_FAILED, "TUN 还没建好")
        } else {
            null
        }
        setState(WiredState.OpeningNetwork)
        val link = try {
            NcmUsbLink.open(usb, device, Build.VERSION.SDK_INT) { log(it) }
        } catch (e: IOException) {
            return end(WiredEndReason.USB_NETWORK_UNUSABLE, e.message)
        }
        usbLink = link
        if (tunnel == null) {
            return openUserStack(link)
        }
        val endpoint = EthernetEndpoint(config.carAddress.address, config.carMac, config.prefixLength)
        val path = NcmDataPath(link, tunnel.tunnel, endpoint, dataPathListener)
        dataPath = path
        val network = WiredNetwork(config.carAddress, config.prefixLength, { endpoint.phoneAddress }, { path.stats() })
        try {
            callback.onNetworkReady(network)
        } catch (e: Exception) {
            return end(WiredEndReason.ERROR, "onNetworkReady 出错: ${e.javaClass.simpleName}: ${e.message}")
        }
        if (stopRequested) return end(WiredEndReason.STOPPED)
        try {
            path.start()
        } catch (e: OutOfMemoryError) {
            return failSession(e)
        }
        enterPhase(Phase.CONNECTED)
        log("开始收发")
        setState(WiredState.Connected(network))
        scheduleStatsLog()
    }

    /** 用户态协议栈模式：不建 TUN、不碰内核网络栈，将 USB NCM 链路直接交由上层运行 TCP。 */
    private fun openUserStack(link: NtbPort) {
        val endpoint = EthernetEndpoint(config.carAddress.address, config.carMac, config.prefixLength)
        val network = WiredNetwork(
            config.carAddress,
            config.prefixLength,
            { endpoint.phoneAddress },
            { NcmDataPath.Stats.EMPTY },
        )
        try {
            callback.onUsbLinkReady(network, link)
        } catch (e: Exception) {
            return end(WiredEndReason.ERROR, "onUsbLinkReady 出错: ${e.javaClass.simpleName}: ${e.message}")
        }
        if (stopRequested) return end(WiredEndReason.STOPPED)
        enterPhase(Phase.CONNECTED)
        log("用户态协议栈模式：链路已交给上层，不建 TUN")
        setState(WiredState.Connected(network))
    }

    private var lastWaitingDevices: String? = null

    /** 等待插线/关调试时把当前 USB 设备 VID:PID 列表记入诊断日志（仅列表变化时记录，不含序列号）。 */
    private fun logWaitingDevices(devices: Collection<UsbDevice>) {
        val text = if (devices.isEmpty()) {
            "USB 设备列表为空"
        } else {
            "USB 设备：" + devices.joinToString(" ") { "${it.vendorId.toString(16)}:${it.productId.toString(16)}" }
        }
        if (text == lastWaitingDevices) return
        lastWaitingDevices = text
        log(text)
    }

    // ---------------------------------------------------------------- USB 授权

    /**
     * 拿到 [device] 的 USB 授权后调用 [granted]（总是经工作线程排队调用，不会在本方法里直接调）。
     * 没有授权时先等 [WiredTimeouts.permissionGraceMs] 看系统会不会自动授权，再弹授权框。
     */
    private fun awaitPermission(device: UsbDevice, stage: UsbStage, timeoutMs: Long, granted: (UsbDevice) -> Unit) {
        val usb = usbManager ?: return
        onGranted = granted
        val token = phaseToken
        val graceUntil = SystemClock.uptimeMillis() + config.timeouts.permissionGraceMs
        val check = object : Runnable {
            override fun run() {
                if (phaseToken != token) return
                if (hasPermission(usb, device)) return permissionGranted(device)
                if (SystemClock.uptimeMillis() < graceUntil) {
                    handler?.postDelayed(this, GRACE_POLL_MS)
                    return
                }
                setState(WiredState.WaitingForUsbPermission(stage))
                log("请求 USB 授权（$stage）")
                try {
                    usb.requestPermission(device, UsbCompat.permissionIntent(app, permissionAction))
                } catch (e: RuntimeException) {
                    end(WiredEndReason.ERROR, "请求 USB 授权失败: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }
        handler?.post(check)
        timeout(timeoutMs) { if (onGranted != null) end(WiredEndReason.USB_PERMISSION_TIMEOUT) }
    }

    private fun onPermissionResult(device: UsbDevice, granted: Boolean) {
        if (onGranted == null || device.deviceName != target) return
        val usb = usbManager ?: return
        when (UsbCompat.permissionResult(Build.VERSION.SDK_INT, hasPermission(usb, device), granted)) {
            UsbCompat.PermissionResult.GRANTED -> permissionGranted(device)
            UsbCompat.PermissionResult.DENIED -> end(WiredEndReason.USB_PERMISSION_DENIED)
            UsbCompat.PermissionResult.WAIT -> Unit
        }
    }

    private fun pollPermission(usb: UsbManager, device: UsbDevice) {
        // 安卓 13 前的授权广播可能来自其他应用。轮询系统授权，拒绝则由原有超时收尾。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && onGranted != null && hasPermission(usb, device)) {
            permissionGranted(device)
        }
    }

    private fun permissionGranted(device: UsbDevice) {
        val next = onGranted ?: return
        onGranted = null
        next(device)
    }

    // ---------------------------------------------------------------- 事件

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // 注册时指定了工作线程的 Handler，这里就在工作线程上。
            if (phase == Phase.ENDED) return
            val device = UsbCompat.deviceExtra(intent) ?: return
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scanDevices()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> onDetached(device)
                permissionAction -> {
                    val granted = UsbCompat.permissionGrantedExtra(intent) ?: return
                    onPermissionResult(device, granted)
                }
            }
        }
    }

    private fun onDetached(device: UsbDevice) {
        if (phase == Phase.WAIT_NCM) {
            ncmSwitch?.detached(device.deviceName, UsbDescriber.describe(device))
            scanDevices()
            return
        }
        if (device.deviceName != target) {
            if (phase == Phase.WAIT_PHONE) scanDevices()
            return
        }
        when (phase) {
            Phase.PERMISSION_PHONE -> backToWaitPhone("授权前手机被拔掉")
            Phase.PERMISSION_NCM, Phase.CONNECTED -> end(WiredEndReason.PHONE_UNPLUGGED)
            Phase.IDLE, Phase.WAIT_PHONE, Phase.WAIT_NCM, Phase.ENDED -> Unit
        }
    }

    private val dataPathListener = object : NcmDataPath.Listener {
        override fun onLinkDown(reason: NcmDataPath.LinkDown) {
            // 在搬运线程上被调用，转到工作线程收尾（收尾要等搬运线程退出）。
            handler?.post {
                if (phase != Phase.CONNECTED) return@post
                when (reason) {
                    NcmDataPath.LinkDown.USB_LINK_LOST -> end(WiredEndReason.LINK_LOST)
                    NcmDataPath.LinkDown.TUNNEL_CLOSED ->
                        end(if (vpnRevoked) WiredEndReason.VPN_REVOKED else WiredEndReason.TUNNEL_CLOSED)
                    NcmDataPath.LinkDown.INTERNAL_ERROR -> end(WiredEndReason.ERROR, "搬运线程出错")
                }
            }
        }

        override fun onMilestone(milestone: NcmDataPath.Milestone, detail: String) {
            log("数据面 $milestone $detail")
        }
    }

    private val poll: Runnable = object : Runnable {
        override fun run() {
            if (phase == Phase.ENDED) return
            scanDevices()
            if (phase == Phase.ENDED) return
            val delay = if (phase == Phase.WAIT_NCM) FAST_POLL_INTERVAL_MS else POLL_INTERVAL_MS
            // scanDevices 可能在轮询获得权限后进入 WAIT_NCM，并已排下一次轮询。
            handler?.removeCallbacks(this)
            handler?.postDelayed(this, delay)
        }
    }

    // ---------------------------------------------------------------- 收尾

    private fun failSession(error: Throwable) {
        Log.e(TAG, "有线会话出错", error)
        end(WiredEndReason.ERROR, "${error.javaClass.simpleName}: ${error.message}")
    }

    private fun end(reason: WiredEndReason, detail: String? = null) {
        if (phase == Phase.ENDED) return
        enterPhase(Phase.ENDED)
        onGranted = null
        authorizedNcmDevice = null
        tunnelCancelled = true
        handler?.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver() }.onFailure { Log.e(TAG, "注销 USB 广播失败", it) }
        finishEnd(reason, detail)
    }

    private fun finishEnd(reason: WiredEndReason, detail: String?) {
        // 搬运线程可能还卡在 OEM 的 USB 调用里。保留资源和 ACTIVE，等退出后再关。
        if (tunnelOpening || dataPath?.stop() == false) {
            handler?.postDelayed({ finishEnd(reason, detail) }, CLEANUP_RETRY_MS)
            return
        }
        dataPath = null
        try {
            if (config.networkMode == WiredSessionConfig.NetworkMode.USER_STACK && usbLink != null) {
                runCatching { callback.onUsbLinkClosing() }.onFailure { Log.e(TAG, "停止用户态协议栈失败", it) }
            }
            runCatching { usbLink?.close() }.onFailure { Log.e(TAG, "关闭 USB 网卡失败", it) }
            runCatching { vpnTunnel?.close() }.onFailure { Log.e(TAG, "关闭 VPN 隧道失败", it) }
        } finally {
            usbLink = null
            vpnTunnel = null
            ACTIVE.compareAndSet(this, null)
            try {
                log("会话结束：$reason${detail?.let { "（$it）" } ?: ""}")
                setState(WiredState.Ended(reason, replugRequired = carInfoSent, detail = detail))
            } finally {
                thread?.quitSafely()
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun enterPhase(next: Phase) {
        phase = next
        phaseToken++
    }

    /** 当前阶段内的延迟任务；阶段变了就不执行。 */
    private fun timeout(delayMs: Long, action: () -> Unit) {
        val token = phaseToken
        handler?.postDelayed({ if (phaseToken == token && phase != Phase.ENDED) action() }, delayMs)
    }

    private fun setState(next: WiredState) {
        if (next == state) return
        state = next
        Log.i(TAG, "状态 $next")
        try {
            callback.onStateChanged(next)
        } catch (e: RuntimeException) {
            Log.e(TAG, "onStateChanged 出错", e)
        }
    }

    private fun scheduleStatsLog() {
        val token = phaseToken
        handler?.postDelayed(object : Runnable {
            override fun run() {
                if (phaseToken != token) return
                dataPath?.let { Log.i(TAG, "流量 ${it.stats()}") }
                handler?.postDelayed(this, STATS_INTERVAL_MS)
            }
        }, STATS_INTERVAL_MS)
    }

    private fun registerReceiver() {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(permissionAction)
        }
        val h = handler ?: return
        UsbCompat.register(app, receiver, filter, h)
        receiverRegistered = true
    }

    private fun unregisterReceiver() {
        if (!receiverRegistered) return
        receiverRegistered = false
        try {
            app.unregisterReceiver(receiver)
        } catch (e: IllegalArgumentException) {
            // 已经注销过。
        }
    }

    private fun hasPermission(usb: UsbManager, device: UsbDevice): Boolean = try {
        usb.hasPermission(device)
    } catch (e: RuntimeException) {
        false
    }

    private fun isPresent(usb: UsbManager, device: UsbDevice): Boolean = try {
        usb.deviceList.containsKey(device.deviceName)
    } catch (e: RuntimeException) {
        false
    }

    private fun log(message: String) {
        Log.i(TAG, message)
    }

    private companion object {
        const val TAG = "CarO-Wired"
        const val POLL_INTERVAL_MS = 1000L
        const val FAST_POLL_INTERVAL_MS = 200L
        const val GRACE_POLL_MS = 50L
        const val CAR_INFO_ATTEMPTS = 3
        const val CAR_INFO_RETRY_DELAY_MS = 300L
        const val CLEANUP_RETRY_MS = 500L
        const val STATS_INTERVAL_MS = 10_000L
        const val TUN_MTU = 1500

        /** 同一进程里正在进行的会话。 */
        val ACTIVE = AtomicReference<WiredSession?>(null)
    }
}
