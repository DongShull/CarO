package io.github.dongshull.caro.multidevice

import io.github.dongshull.caro.root.RootOptions
import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.connection.DisplayArea
import io.github.dongshull.caro.connection.DisplayPlan
import io.github.dongshull.caro.connection.ResolutionChoice
import io.github.dongshull.caro.platform.bluetooth.BluetoothStatus
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.projection.api.ProjectionCoordinator
import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.projection.api.ProjectionSessionOptions
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.AudioPreferences
import io.github.dongshull.caro.settings.MediaKeyPreferences
import io.github.dongshull.caro.ui.Palette
import io.github.dongshull.caro.wifi.ScanPausePreferences
import io.github.dongshull.caro.wireless.BluetoothBroadcastHold
import io.github.dongshull.caro.wireless.BluetoothConnectionReceiver
import io.github.dongshull.caro.wireless.BluetoothTrigger
import io.github.dongshull.caro.wireless.WirelessPermissions
import io.github.dongshull.caro.wireless.WirelessPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * App 层面多手机优先级连接与自动降级协调器（单一车机支持多台华为 / 苹果手机按优先级自动衔接）：
 * - 严格遵守「投屏中绝不踢人」原则：任意手机已进入投屏态时，哪怕第 1 优先级手机蓝牙连上也不会抢占打断；
 * - 空闲态按优先级队列（#1 → #2 → #3…）依次尝试；结合实时蓝牙在线态智能优先尝试当前在车内的手机；
 * - 单台手机连接超时（默认 15s，可配 10~30s）或遇致命失败/缺权限时，先彻底释放当前未投屏尝试直至 IDLE，再自动降级下一设备；
 * - 与具体扩展模块零耦合：通过 [ProjectionRegistry] 与 [ProjectionSessionOptions.preferredBluetoothAddress] 驱动 CarPlay 等扩展协议。
 */
internal class MultiDeviceCoordinator(private val app: CaroApp) {
    private val prefs = MultiDevicePreferences(app)
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val connectedBtSet = LinkedHashSet<String>()
    private val _state = MutableStateFlow(snapshotIdle())
    val state: StateFlow<MultiDeviceUiState> = _state.asStateFlow()

    private var queue: List<SavedPhoneProfile> = emptyList()
    private var currentIndex: Int = -1
    private var currentTarget: SavedPhoneProfile? = null
    private var remainingSec: Int = 0
    private var candidateDeadlineMs = 0L
    private var downgradeNote: String? = null
    private var waitingForIdleBeforeNext: Boolean = false
    private var launchGeneration: Long = 0L
    private var activeLaunch: CandidateAttemptTracker? = null
    private var graceRunnable: Runnable? = null
    private var idleWaitRetries: Int = 0
    private val bluetoothBroadcast = BluetoothBroadcastHold(handler)
    /** 自动学习内存节流：key = "MAC|protocolId"，1 小时内跳过避免主线程反复读/写 prefs JSON。 */
    private val lastLearnedAtMs = HashMap<String, Long>()

    private val tickRunnable = object : Runnable {
        override fun run() {
            val target = currentTarget ?: return
            if (waitingForIdleBeforeNext) return
            if (isTargetProjecting(target)) {
                onTargetConnected(target)
                return
            }
            val remainingMs = (candidateDeadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            remainingSec = ((remainingMs + 999L) / 1_000L).toInt()
            if (remainingSec <= 0) {
                Log.i(TAG, "多手机降级：#${currentIndex + 1} 超时未连上，准备降级下一设备")
                advanceToNext("连接超时")
                return
            }
            publishTryingState()
            handler.postDelayed(this, minOf(remainingMs, 1_000L))
        }
    }

    private val idlePollRunnable = object : Runnable {
        override fun run() {
            if (!waitingForIdleBeforeNext) return
            when (MultiDeviceLogic.evaluateIdleWait(isAnyProtocolBusyOrStopping(), idleWaitRetries, MAX_IDLE_WAIT_RETRIES)) {
                MultiDeviceLogic.IdleWaitDecision.KEEP_WAITING -> {
                    idleWaitRetries++
                    handler.postDelayed(this, IDLE_POLL_INTERVAL_MS)
                }
                MultiDeviceLogic.IdleWaitDecision.EXHAUST_BUSY_TIMEOUT -> {
                    Log.w(TAG, "多手机调度：上一协议 ${MAX_IDLE_WAIT_RETRIES * IDLE_POLL_INTERVAL_MS / 1000} 秒内未彻底释放，中止本轮队列")
                    waitingForIdleBeforeNext = false
                    onAllCandidatesExhausted("上一协议未按时释放")
                }
                MultiDeviceLogic.IdleWaitDecision.LAUNCH -> {
                    waitingForIdleBeforeNext = false
                    launchCurrentCandidate()
                }
            }
        }
    }

    init {
        refreshConnectedBluetoothSnapshot()
        observeBackends()
    }

    /** 列出车机系统已配对的经典蓝牙设备，供设置页与首页弹窗一键选取。 */
    @SuppressLint("MissingPermission")
    fun listPairedBluetoothCandidates(): List<PairedBluetoothCandidate> {
        val adapter = BluetoothStatus.adapter(app) ?: return emptyList()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val availableProtocols = availableProtocolIds()
        val paired = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        val pairedMacs = HashSet<String>(paired.size)
        var anyKnown = false
        val result = paired.mapNotNull { device ->
            val mac = MultiDeviceLogic.normalizeMac(device.address) ?: return@mapNotNull null
            pairedMacs += mac
            val name = runCatching { device.name }.getOrNull()?.trim().orEmpty().ifEmpty { mac }
            val queried = queryBluetoothDeviceConnected(device)
            val connected = when (queried) {
                true -> {
                    anyKnown = true
                    connectedBtSet += mac
                    true
                }
                false -> {
                    anyKnown = true
                    connectedBtSet -= mac
                    false
                }
                null -> mac in connectedBtSet
            }
            PairedBluetoothCandidate(
                address = mac,
                name = name,
                connected = connected,
                suggestedProtocolId = MultiDeviceLogic.guessProtocolId(name, availableProtocols),
            )
        }.sortedWith(compareByDescending<PairedBluetoothCandidate> { it.connected }.thenBy { it.name })
        if (anyKnown) {
            connectedBtSet.retainAll(pairedMacs)
        }
        syncState()
        return result
    }

    // ---------------------------------------------------------------- 配置修改（设置页 / 首页弹窗调用）

    fun setEnabled(enabled: Boolean) = handler.post {
        prefs.enabled = enabled
        syncBluetoothReceiverState()
        if (!enabled) cancelCurrentCandidate("已关闭多手机优先级调度")
        syncState()
    }

    fun setFailoverTimeoutSec(seconds: Int) = handler.post {
        prefs.failoverTimeoutSec = seconds
        syncState()
    }

    fun setPreferConnectedBluetooth(prefer: Boolean) = handler.post {
        prefs.preferConnectedBluetooth = prefer
        syncState()
    }

    fun setAutoLearnPhones(autoLearn: Boolean) = handler.post {
        prefs.autoLearnPhones = autoLearn
        syncState()
    }

    fun addOrUpdateProfile(
        bluetoothAddress: String,
        displayName: String,
        protocolId: String,
    ) = handler.post {
        val mac = MultiDeviceLogic.normalizeMac(bluetoothAddress) ?: return@post
        val cleanName = displayName.trim().ifEmpty { mac }
        val current = prefs.profiles.toMutableList()
        val idx = current.indexOfFirst { MultiDeviceLogic.normalizeMac(it.bluetoothAddress) == mac }
        if (idx >= 0) {
            current[idx] = current[idx].copy(displayName = cleanName, protocolId = protocolId, enabled = true)
        } else {
            current += SavedPhoneProfile(
                id = mac,
                displayName = cleanName,
                protocolId = protocolId,
                bluetoothAddress = mac,
                enabled = true,
            )
            if (current.size >= 2 && !prefs.enabled) {
                prefs.enabled = true
                syncBluetoothReceiverState()
            }
        }
        prefs.profiles = current
        syncState()
    }

    fun removeProfile(id: String) = handler.post {
        prefs.profiles = prefs.profiles.filterNot { it.id == id }
        if (currentTarget?.id == id) cancelCurrentCandidate("当前目标手机已从列表移除")
        syncState()
    }

    fun setProfileEnabled(id: String, enabled: Boolean) = handler.post {
        prefs.profiles = prefs.profiles.map { if (it.id == id) it.copy(enabled = enabled) else it }
        if (!enabled && currentTarget?.id == id) cancelCurrentCandidate("当前目标手机已禁用")
        syncState()
    }

    fun setProfileProtocol(id: String, protocolId: String) = handler.post {
        prefs.profiles = prefs.profiles.map { if (it.id == id) it.copy(protocolId = protocolId) else it }
        syncState()
    }

    fun moveProfile(id: String, delta: Int) = handler.post {
        prefs.profiles = MultiDeviceLogic.movePriority(prefs.profiles, id, delta)
        syncState()
    }

    fun promoteProfileToFirst(id: String) = handler.post {
        prefs.profiles = MultiDeviceLogic.promoteToFirst(prefs.profiles, id)
        syncState()
    }

    // ---------------------------------------------------------------- 调度与蓝牙路由入口

    /**
     * 统一经典蓝牙 ACL 事件入口（由 [BluetoothConnectionReceiver] 调用）：
     * - 记录实时在线蓝牙 MAC；
     * - 若当前已有任意手机正在投屏，严守零踢出原则直接放行结束广播；
     * - 多手机模式开启且命中已保存手机：主优先级立连，备选优先级短等 3 秒防主驾同车上电抢跑后立即直连（全程持有 PendingResult 保活）；
     * - 多手机模式关闭：识别苹果手机且启用 CarPlay 时走 CarPlay，其余走既有华为 HiCar 通道。
     */
    fun onBluetoothAclEvent(
        connected: Boolean,
        rawAddress: String,
        deviceName: String?,
        pendingResult: BroadcastReceiver.PendingResult?,
    ) {
        val mac = MultiDeviceLogic.normalizeMac(rawAddress)
        handler.post {
            if (mac != null) {
                if (connected) connectedBtSet += mac else connectedBtSet -= mac
                syncState()
            }
            if (!connected) {
                // 若宽限期内备选手机已断开且车内无其他已配置的在线手机，取消无效宽限等待。
                val anyEnabledOnline = prefs.profiles.any { it.enabled && it.bluetoothAddress in connectedBtSet }
                if (!anyEnabledOnline) cancelGraceLocked()
                app.wireless.onPhoneBluetooth(false, rawAddress, pendingResult)
                return@post
            }
            // 0.3.54 改进 1：车主手动停止后一律抑制自动重连，直至手动连接或冷启动重启 App。
            if (io.github.dongshull.caro.connection.ManualStopGuard.isSuppressed(app)) {
                io.github.dongshull.caro.connection.ManualStopGuard.logSuppressed(TAG, "蓝牙 ACL 连上 ${mac?.let(MultiDeviceLogic::maskMac) ?: "未知地址"}")
                runCatching { pendingResult?.finish() }
                return@post
            }
            // 双向零踢出闭环：只要任意协议正在投屏，绝不打断当前投屏中的手机！
            if (app.hasAnyProjectionActive()) {
                Log.i(TAG, "当前已有手机正在投屏，忽略新连上的蓝牙设备 ${mac?.let(MultiDeviceLogic::maskMac) ?: "未知地址"}，绝不踢出")
                runCatching { pendingResult?.finish() }
                return@post
            }
            val wp = app.wirelessPrefs
            val available = availableProtocolIds()
            val profile = mac?.let { address ->
                prefs.profiles.firstOrNull { MultiDeviceLogic.normalizeMac(it.bluetoothAddress) == address }
            }
            val route = MultiDeviceLogic.bluetoothAclRoute(
                wiredOnly = wp.wiredOnly,
                multiDeviceEnabled = prefs.enabled,
                profile = profile,
                availableProtocols = available,
                bluetoothTriggerEnabled = BluetoothTrigger.listens(wp.connectOnBluetooth, wp.wiredOnly, wp.bluetoothSilentMode),
            )
            if (route == MultiDeviceLogic.BluetoothAclRoute.IGNORE) {
                runCatching { pendingResult?.finish() }
                return@post
            }
            if (route == MultiDeviceLogic.BluetoothAclRoute.PRIORITY && profile != null) {
                val matched = profile
                val priorityIdx = prefs.profiles.filter { it.enabled }.indexOfFirst { it.id == matched.id }
                if (currentTarget != null) {
                    val curIdx = prefs.profiles.filter { it.enabled }.indexOfFirst { it.id == currentTarget?.id }
                    if (priorityIdx in 0 until curIdx) {
                        bluetoothBroadcast.hold(pendingResult)
                        Log.i(TAG, "更高优先级手机蓝牙上线，终止低优先级等待并抢先尝试")
                        startPrioritySequenceLocked("高优先级蓝牙上线")
                    } else {
                        runCatching { pendingResult?.finish() }
                    }
                    return@post
                }
                bluetoothBroadcast.hold(pendingResult)
                if (priorityIdx <= 0) {
                    Log.i(TAG, "首选手机（${matched.protocolId}）蓝牙已连上，立即启动连接")
                    startPrioritySequenceLocked("首选手机蓝牙上线")
                } else {
                    cancelGraceLocked()
                    Log.i(TAG, "备选手机 #${priorityIdx + 1} 蓝牙上线，等待 3 秒看首选手机是否在车内")
                    val runnable = Runnable {
                        graceRunnable = null
                        if (!app.hasAnyProjectionActive() && currentTarget == null) {
                            startPrioritySequenceLocked("备选手机蓝牙上线")
                        } else {
                            bluetoothBroadcast.finish()
                        }
                    }
                    graceRunnable = runnable
                    handler.postDelayed(runnable, MultiDeviceLogic.GRACE_WAIT_FOR_HIGHER_PRIORITY_MS)
                }
                return@post
            }

            // 未开启多手机模式（或未在列表中）：按「协议连接策略（自动 / HiCar / CarPlay）」平权路由，
            // 自动模式下识别到 iPhone（按 iAP2 UUID 或设备名）自动进 CarPlay、华为/荣耀自动进 HiCar；手动模式覆盖自动判定。
            val settings = AppSettings(app)
            val isKnownHiCar = mac != null && MultiDeviceLogic.normalizeMac(app.wirelessPrefs.lastPhone) == mac
            val hasIap2 = hasBondedIap2Uuid(mac)
            val targetProto = io.github.dongshull.caro.projection.ProtocolSwitchPolicy.resolveBluetoothProtocol(
                protocolMode = settings.protocolMode,
                deviceName = deviceName,
                hasIap2Uuid = hasIap2,
                isKnownHiCarPhone = isKnownHiCar,
                availableProtocols = available,
                fallbackProtocolId = settings.defaultProtocolId,
            )
            if (targetProto == MultiDeviceLogic.PROTOCOL_CARPLAY && MultiDeviceLogic.PROTOCOL_CARPLAY in available) {
                Log.i(TAG, "蓝牙自动路由至 CarPlay（设备=${mac?.let(MultiDeviceLogic::maskMac) ?: "未知地址"}，iAP2=$hasIap2，策略=${settings.protocolMode}）")
                bluetoothBroadcast.hold(pendingResult)
                val failReason = startSingleProtocolWithMac(
                    protocolId = MultiDeviceLogic.PROTOCOL_CARPLAY,
                    bluetoothAddress = mac,
                    displayName = deviceName,
                    disableInternalAutoReconnect = false,
                )
                if (failReason != null) {
                    Log.w(TAG, "蓝牙拉起 CarPlay 未执行：$failReason")
                }
                bluetoothBroadcast.finish()
                return@post
            }

            // 其余情况沿用华为 HiCar 蓝牙触发逻辑。
            app.wireless.onPhoneBluetooth(true, rawAddress, pendingResult)
        }
    }

    /** 开机时处理已经在线、此时可能不再发送 ACL_CONNECTED 的 iPhone。 */
    fun startAutomaticBootWireless() = handler.post {
        if (io.github.dongshull.caro.connection.ManualStopGuard.isSuppressed(app) ||
            isAnyProtocolBusyOrStopping()
        ) return@post
        refreshConnectedBluetoothSnapshot()
        val carPlay = MultiDeviceLogic.PROTOCOL_CARPLAY
        val apple = connectedBtSet.firstOrNull { mac ->
            carPlay in availableProtocolIds() &&
                io.github.dongshull.caro.projection.ProtocolSwitchPolicy.resolveBluetoothProtocol(
                    protocolMode = AppSettings.PROTOCOL_MODE_AUTO,
                    deviceName = resolveBluetoothName(mac),
                    hasIap2Uuid = hasBondedIap2Uuid(mac),
                    isKnownHiCarPhone = MultiDeviceLogic.normalizeMac(app.wirelessPrefs.lastPhone) == mac,
                    availableProtocols = setOf(carPlay, MultiDeviceLogic.PROTOCOL_HICAR),
                    fallbackProtocolId = MultiDeviceLogic.PROTOCOL_HICAR,
                ) == carPlay
        }
        val backend = app.projectionRegistry.backend(carPlay)
        if (apple != null && backend?.selectedModeId != "wired_usb") {
            val failure = startSingleProtocolWithMac(carPlay, apple, resolveBluetoothName(apple), false)
            if (failure == null) return@post
            Log.w(TAG, "开机自动连接 CarPlay 未执行：$failure")
        }
        app.wireless.onAppForeground()
    }

    /** 按优先级队列启动自动连接与超时降级（首页按钮 / 开机自启 / 蓝牙触发均可调用）。 */
    fun startPrioritySequence(reason: String = "用户手动触发") = handler.post {
        startPrioritySequenceLocked(reason)
    }

    /** 用户手动点选某一台已配置手机进行直连（若当前正在投屏且 forceSwitch=false 则不打断）。 */
    fun connectSpecificProfile(profileId: String, forceSwitch: Boolean = false) = handler.post {
        if (!forceSwitch && app.hasAnyProjectionActive()) {
            Log.i(TAG, "已有手机正在投屏，未允许强制切换，忽略直连请求")
            return@post
        }
        val target = prefs.profiles.firstOrNull { it.id == profileId } ?: return@post
        if (target.protocolId !in availableProtocolIds()) return@post
        cancelLocked("切换为手动直连")
        if (forceSwitch) {
            stopAllProtocols(includeProjecting = true)
        } else if (isAnyProtocolBusyOrStopping()) {
            stopAllProtocols(includeProjecting = false)
        }
        queue = listOf(target)
        currentIndex = 0
        downgradeNote = null
        beginWaitingForIdleThenLaunch()
    }

    /** 尝试中用户点击「立即降级下一台」，跳过当前剩余倒计时直接试下一顺位设备。 */
    fun skipToNext() = handler.post {
        if (currentTarget == null) return@post
        Log.i(TAG, "用户手动跳过当前手机，立即降级尝试下一台设备")
        advanceToNext("用户已跳过")
    }

    /** 取消正在进行的多手机轮询与降级（同时停止当前正在尝试但未连上的协议）。 */
    fun cancel(reason: String = "用户取消") = handler.post {
        val hadTarget = currentTarget != null
        cancelLocked(reason)
        if (hadTarget && !app.hasAnyProjectionActive()) {
            stopAllProtocols(includeProjecting = false)
        }
        syncState()
    }

    // ---------------------------------------------------------------- 内部状态机实现

    private fun startPrioritySequenceLocked(reason: String) {
        if (app.hasAnyProjectionActive()) {
            Log.i(TAG, "当前已有手机正在投屏，跳过多手机优先级启动（$reason）")
            bluetoothBroadcast.finish()
            return
        }
        cancelGraceLocked()
        refreshConnectedBluetoothSnapshot()
        val candidates = MultiDeviceLogic.buildCandidateQueue(
            profiles = prefs.profiles,
            availableProtocols = availableProtocolIds(),
            connectedBtMacs = connectedBtSet,
            preferConnectedBluetooth = prefs.preferConnectedBluetooth,
        )
        if (candidates.isEmpty()) {
            Log.i(TAG, "多手机优先级队列为空，未启动（$reason）")
            bluetoothBroadcast.finish()
            syncState(statusMessage = "请先在「设置 → 多手机优先级」添加手机")
            return
        }
        if (isAnyProtocolBusyOrStopping()) {
            stopAllProtocols(includeProjecting = false)
        }
        Log.i(
            TAG,
            "启动多手机优先级连接（$reason），候选顺序：${candidates.mapIndexed { i, p -> "#${i + 1} (${p.protocolId})" }.joinToString(" → ")}",
        )
        queue = candidates
        currentIndex = 0
        downgradeNote = null
        beginWaitingForIdleThenLaunch()
    }

    private fun beginWaitingForIdleThenLaunch() {
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(idlePollRunnable)
        if (isAnyProtocolBusyOrStopping()) {
            waitingForIdleBeforeNext = true
            idleWaitRetries = 0
            handler.postDelayed(idlePollRunnable, IDLE_POLL_INTERVAL_MS)
        } else {
            waitingForIdleBeforeNext = false
            launchCurrentCandidate()
        }
    }

    private fun launchCurrentCandidate() {
        if (currentIndex !in queue.indices) {
            onAllCandidatesExhausted()
            return
        }
        if (isAnyProtocolBusyOrStopping()) {
            beginWaitingForIdleThenLaunch()
            return
        }
        val target = queue[currentIndex]
        val myLaunchGen = ++launchGeneration
        val baselineAttempt = currentAttemptBaseline(target.protocolId)
        currentTarget = target
        activeLaunch = CandidateAttemptTracker(myLaunchGen, target.protocolId, baselineAttempt)
        remainingSec = prefs.failoverTimeoutSec
        candidateDeadlineMs = SystemClock.elapsedRealtime() + remainingSec * 1_000L
        publishTryingState()
        Log.i(
            TAG,
            "多手机调度：开始尝试第 ${currentIndex + 1}/${queue.size} 台（${target.protocolId}，超时 ${remainingSec}s）",
        )
        val immediateFailure = startSingleProtocolWithMac(
            protocolId = target.protocolId,
            bluetoothAddress = target.bluetoothAddress,
            displayName = target.displayName,
            disableInternalAutoReconnect = queue.size > 1,
        )
        bluetoothBroadcast.finish()
        // Dispatchers.Main.immediate 下后端启动可能同步触发 collect 并推进或结束当前代次，若已变化不再覆写。
        if (launchGeneration != myLaunchGen || currentTarget !== target) return
        if (immediateFailure != null) {
            Log.w(TAG, "多手机调度：当前候选无法立即启动（$immediateFailure），快速降级")
            advanceToNext(immediateFailure)
            return
        }
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, 1_000L)
    }

    private fun currentAttemptBaseline(protocolId: String): Int =
        if (protocolId == MultiDeviceLogic.PROTOCOL_HICAR) {
            app.wirelessIfCreated?.state?.value?.attempt ?: 0
        } else {
            app.projectionRegistryIfCreated?.backend(protocolId)?.state?.attempt ?: 0
        }

    /**
     * 启动指定协议连接指定蓝牙设备；若因缺权限、仅数据线、缺 VPN 授权或互斥忙碌无法启动，立即返回中文失败原因供快速降级。
     */
    @SuppressLint("InlinedApi")
    private fun startSingleProtocolWithMac(
        protocolId: String,
        bluetoothAddress: String?,
        displayName: String?,
        disableInternalAutoReconnect: Boolean,
    ): String? {
        if (app.wirelessPrefs.wiredOnly) return "已开启「只用数据线连接」"
        if (protocolId == MultiDeviceLogic.PROTOCOL_HICAR) {
            app.localAdbManager.checkAuthBeforeProjection("多设备/HiCar")
            val missingWirelessPerms = WirelessPermissions.missing(Build.VERSION.SDK_INT) { perm ->
                ContextCompat.checkSelfPermission(app, perm) == PackageManager.PERMISSION_GRANTED
            }
            if (missingWirelessPerms.isNotEmpty()) return "缺少华为 HiCar 无线蓝牙/Wi-Fi 权限"
            val mac = MultiDeviceLogic.normalizeMac(bluetoothAddress)
            if (mac != null) {
                app.wireless.connectSpecificPhone(mac, displayName)
            } else {
                app.wireless.start()
            }
            return null
        }
        val backend = app.projectionRegistry.backend(protocolId) ?: return "协议未安装"
        if (!backend.enabled) return "${backend.protocol.displayName} 扩展已关闭"
        if (!backend.credentialsReady) return "${backend.protocol.displayName} 服务未就绪"
        val wirelessMode = backend.selectedModeId != "wired_usb"
        val missingFatalPerm = backend.requiredPermissions().any { perm ->
            val isFatal = perm == Manifest.permission.BLUETOOTH_CONNECT ||
                perm == Manifest.permission.NEARBY_WIFI_DEVICES ||
                (perm == Manifest.permission.ACCESS_FINE_LOCATION && wirelessMode && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU)
            isFatal && ContextCompat.checkSelfPermission(app, perm) != PackageManager.PERMISSION_GRANTED
        }
        if (missingFatalPerm) return "缺少 ${backend.protocol.displayName} 蓝牙/Wi-Fi 权限"
        if (backend.prepareConsentIntent(app) != null) return "需要有线 VPN 授权，请点主界面按钮确认"
        app.localAdbManager.checkAuthBeforeProjection("多设备/${backend.protocol.displayName}")
        backend.updateSessionOptions(
            buildSessionOptionsForExtension(
                preferredBluetoothAddress = bluetoothAddress,
                disableInternalAutoReconnect = disableInternalAutoReconnect,
            ),
        )
        return when (val result = app.projectionRegistry.activateExtension(protocolId)) {
            ProjectionCoordinator.ActivateResult.Started -> null
            is ProjectionCoordinator.ActivateResult.Busy -> "${result.activeProtocol.displayName} 正在占用通道"
            is ProjectionCoordinator.ActivateResult.Disabled -> "${result.protocol.displayName} 已关闭"
            is ProjectionCoordinator.ActivateResult.NotFound -> "协议未找到"
        }
    }

    private fun advanceToNext(reason: String) {
        handler.removeCallbacks(tickRunnable)
        val failedTarget = currentTarget
        launchGeneration++
        activeLaunch = null
        currentTarget = null
        stopAllProtocols(includeProjecting = false)
        val nextIdx = currentIndex + 1
        if (nextIdx >= queue.size) {
            onAllCandidatesExhausted(reason)
            return
        }
        val next = queue[nextIdx]
        downgradeNote = if (failedTarget != null) {
            "${failedTarget.displayName} 未连上（$reason），已自动降级尝试 ${next.displayName}"
        } else {
            reason
        }
        Log.i(TAG, "候选手机未连上（$reason），已自动降级尝试下一台设备")
        currentIndex = nextIdx
        beginWaitingForIdleThenLaunch()
    }

    private fun onTargetConnected(target: SavedPhoneProfile) {
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(idlePollRunnable)
        bluetoothBroadcast.finish()
        waitingForIdleBeforeNext = false
        val note = downgradeNote
        launchGeneration++
        activeLaunch = null
        currentTarget = null
        queue = emptyList()
        currentIndex = -1
        recordLearnedPhone(target.protocolId, target.bluetoothAddress, target.displayName)
        _state.value = snapshotIdle().copy(
            phase = MultiDevicePhase.CONNECTED,
            activeProfile = target,
            statusMessage = if (note != null) "已降级连接：${target.displayName}" else "已按优先级连接：${target.displayName}",
            downgradeNote = note,
        )
    }

    private fun onAllCandidatesExhausted(lastReason: String? = null) {
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(idlePollRunnable)
        bluetoothBroadcast.finish()
        waitingForIdleBeforeNext = false
        val tried = queue.size
        launchGeneration++
        activeLaunch = null
        currentTarget = null
        queue = emptyList()
        currentIndex = -1
        val msg = "已依次尝试 $tried 台手机均未连上${lastReason?.let { "（$it）" } ?: ""}"
        Log.i(TAG, msg)
        _state.value = snapshotIdle().copy(
            phase = MultiDevicePhase.EXHAUSTED,
            statusMessage = msg,
            downgradeNote = downgradeNote,
        )
    }

    private fun cancelLocked(reason: String) {
        cancelGraceLocked()
        bluetoothBroadcast.finish()
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(idlePollRunnable)
        waitingForIdleBeforeNext = false
        launchGeneration++
        activeLaunch = null
        currentTarget = null
        queue = emptyList()
        currentIndex = -1
        downgradeNote = null
        Log.d(TAG, "多手机调度已复位：$reason")
    }

    private fun cancelGraceLocked() {
        graceRunnable?.let(handler::removeCallbacks)
        graceRunnable = null
    }



    private fun cancelCurrentCandidate(reason: String) {
        val launch = activeLaunch
        cancelLocked(reason)
        if (launch == null) return
        if (launch.protocolId == MultiDeviceLogic.PROTOCOL_HICAR) {
            app.wirelessIfCreated?.abortForMultiDevice(reason, afterAttempt = launch.baselineAttempt)
        } else {
            val registry = app.projectionRegistryIfCreated ?: return
            val state = registry.backend(launch.protocolId)?.state ?: return
            if (state.isActive && !state.isProjecting && state.attempt >= launch.baselineAttempt) {
                registry.stopExtension(launch.protocolId)
            }
        }
    }

    private fun stopAllProtocols(includeProjecting: Boolean) {
        app.projectionRegistryIfCreated?.stopAllExtensions()
        val wireless = app.wirelessIfCreated
        if (wireless != null && wireless.state.value.active) {
            if (includeProjecting) {
                wireless.stop(userInitiated = false)
            } else if (wireless.state.value.phase != WirelessPhase.PROJECTING) {
                wireless.abortForMultiDevice("多手机优先级切换/降级")
            }
        }
        if (includeProjecting) {
            app.connectionIfCreated?.stop(userInitiated = false)
        }
    }

    private fun isAnyProtocolBusyOrStopping(): Boolean {
        val extActive = app.projectionRegistryIfCreated?.hasActiveExtension() == true
        val wirelessActive = app.wirelessIfCreated?.state?.value?.active == true
        return extActive || wirelessActive
    }

    private fun isTargetProjecting(target: SavedPhoneProfile): Boolean {
        val tracker = activeLaunch ?: return false
        if (tracker.protocolId != target.protocolId || tracker.launchGeneration != launchGeneration) return false
        return if (target.protocolId == MultiDeviceLogic.PROTOCOL_HICAR) {
            val ws = app.wirelessIfCreated?.state?.value ?: return false
            ws.phase == WirelessPhase.PROJECTING && ws.attempt > tracker.baselineAttempt
        } else {
            val st = app.projectionRegistryIfCreated?.backend(target.protocolId)?.state ?: return false
            st.isProjecting && st.attempt >= tracker.baselineAttempt
        }
    }

    private fun observeBackends() {
        scope.launch {
            app.projectionRegistry.extensions.collect { list ->
                for (item in list) {
                    if (item.state.isProjecting && prefs.autoLearnPhones) {
                        val mac = item.state.bluetoothAddress
                        if (!mac.isNullOrBlank()) {
                            recordLearnedPhone(item.protocol.id, mac, item.state.deviceName)
                        }
                    }
                }
                val target = currentTarget
                if (target == null) {
                    if (_state.value.phase == MultiDevicePhase.CONNECTED && !app.hasAnyProjectionActive()) {
                        _state.value = snapshotIdle()
                    }
                    return@collect
                }
                val tracker = activeLaunch ?: return@collect
                if (waitingForIdleBeforeNext ||
                    target.protocolId == MultiDeviceLogic.PROTOCOL_HICAR ||
                    tracker.launchGeneration != launchGeneration
                ) {
                    return@collect
                }
                val snap = list.firstOrNull { it.protocol.id == target.protocolId } ?: return@collect
                when (tracker.onExtensionState(snap.state.phase, snap.state.attempt)) {
                    CandidateAttemptTracker.Outcome.PROJECTING -> onTargetConnected(target)
                    CandidateAttemptTracker.Outcome.ENDED -> {
                        val err = snap.state.errorMessage ?: snap.state.statusDetail ?: "连接失败"
                        advanceToNext(err)
                    }
                    CandidateAttemptTracker.Outcome.ACTIVE, CandidateAttemptTracker.Outcome.IGNORE -> Unit
                }
            }
        }
        scope.launch {
            app.wireless.state.collect { ws ->
                if (ws.phase == WirelessPhase.PROJECTING && prefs.autoLearnPhones) {
                    val mac = app.wirelessPrefs.lastPhone
                    if (!mac.isNullOrBlank()) {
                        val name = resolveBluetoothName(mac)
                        recordLearnedPhone(MultiDeviceLogic.PROTOCOL_HICAR, mac, name)
                    }
                }
                val target = currentTarget
                if (target == null) {
                    if (_state.value.phase == MultiDevicePhase.CONNECTED && !app.hasAnyProjectionActive()) {
                        _state.value = snapshotIdle()
                    }
                    return@collect
                }
                val tracker = activeLaunch ?: return@collect
                if (waitingForIdleBeforeNext ||
                    target.protocolId != MultiDeviceLogic.PROTOCOL_HICAR ||
                    tracker.launchGeneration != launchGeneration
                ) {
                    return@collect
                }
                when (tracker.onWirelessState(ws.phase, ws.active, ws.attempt)) {
                    CandidateAttemptTracker.Outcome.PROJECTING -> onTargetConnected(target)
                    CandidateAttemptTracker.Outcome.ENDED -> advanceToNext("HiCar 未响应")
                    CandidateAttemptTracker.Outcome.ACTIVE, CandidateAttemptTracker.Outcome.IGNORE -> Unit
                }
            }
        }
    }

    private fun syncBluetoothReceiverState() {
        val wp = app.wirelessPrefs
        val enable = prefs.enabled ||
            BluetoothTrigger.listens(wp.connectOnBluetooth, wp.wiredOnly, wp.bluetoothSilentMode)
        BluetoothConnectionReceiver.sync(app, enable)
    }

    private fun recordLearnedPhone(protocolId: String, mac: String, name: String?) {
        val normalizedMac = MultiDeviceLogic.normalizeMac(mac) ?: return
        val nowMs = System.currentTimeMillis()
        val key = "$normalizedMac|$protocolId"
        val prev = lastLearnedAtMs[key]
        if (prev != null && nowMs - prev in 0L until MultiDeviceLogic.LEARN_TOUCH_MIN_INTERVAL_MS) {
            return
        }
        val current = prefs.profiles
        val updated = MultiDeviceLogic.upsertLearnedPhone(
            profiles = current,
            protocolId = protocolId,
            bluetoothAddress = normalizedMac,
            displayName = name,
            nowMs = nowMs,
        )
        lastLearnedAtMs[key] = nowMs
        if (updated != current) {
            prefs.profiles = updated
            syncState()
        }
    }

    private fun availableProtocolIds(): Set<String> {
        val ids = LinkedHashSet<String>()
        ids += MultiDeviceLogic.PROTOCOL_HICAR
        app.projectionRegistry.extensions.value
            .filter { it.enabled && it.credentialsReady }
            .forEach { ids += it.protocol.id }
        return ids
    }

    private fun buildSessionOptionsForExtension(
        preferredBluetoothAddress: String?,
        disableInternalAutoReconnect: Boolean,
    ): ProjectionSessionOptions {
        val settings = AppSettings(app)
        val audioPrefs = AudioPreferences(app)
        val keyPrefs = MediaKeyPreferences(app)
        val scanPausePrefs = ScanPausePreferences(app)
        val fullScreen = settings.fullScreen
        val screenSpec = DisplayArea.screenFor(app, fullScreen)
        io.github.dongshull.caro.device.DeviceProfile.ensureDecodeBenchmark(app)
        val display = try {
            val raw = DisplayPlan.resolve(screenSpec, ResolutionChoice.Auto, settings.fps, settings.uiScalePercent)
            DisplayPlan.capByTier(
                raw,
                io.github.dongshull.caro.platform.device.ActiveDeviceTier.hardwareTier,
                io.github.dongshull.caro.platform.device.ActiveDeviceTier.allow60Fps,
                manualFps = settings.fps.takeIf { it > 0 },
                benchmarkLimits = io.github.dongshull.caro.device.DeviceProfile.current.manualTierOverride == null,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
        return ProjectionSessionOptions(
            widthPx = display?.width ?: screenSpec.width,
            heightPx = display?.height ?: screenSpec.height,
            dpi = display?.dpi ?: screenSpec.densityDpi,
            fps = display?.fps ?: screenSpec.autoFps,
            fullScreen = fullScreen,
            audioOutputEnabled = audioPrefs.enabled,
            micEnabled = audioPrefs.micEnabled,
            mediaKeysEnabled = keyPrefs.anyEnabled,
            nightMode = Palette.dark,
            dropCarBluetoothMusic = audioPrefs.dropCarBluetoothMusic,
            dropCarBluetoothCall = audioPrefs.dropCarBluetoothCall,
            bydClusterSong = settings.bydClusterSong,
            preferredBluetoothAddress = preferredBluetoothAddress,
            wifiScanPauseEnabled = scanPausePrefs.enabled,
            audioMediaStream = audioPrefs.mediaStream,
            audioNavigationStream = audioPrefs.navigationStream,
            audioNavigationGainDb = audioPrefs.navigationGainDb,
            audioDelayMillis = audioPrefs.delayMillis,
            disableInternalAutoReconnect = disableInternalAutoReconnect,
            wifiBandPreference = RootOptions.projectionWifiBand(app, settings),
        )
    }

    @SuppressLint("MissingPermission")
    private fun hasBondedIap2Uuid(normalizedMac: String?): Boolean {
        if (normalizedMac.isNullOrBlank()) return false
        val adapter = BluetoothStatus.adapter(app) ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val dev = runCatching {
            adapter.bondedDevices.orEmpty().firstOrNull {
                MultiDeviceLogic.normalizeMac(runCatching { it.address }.getOrNull()) == normalizedMac
            }
        }.getOrNull() ?: return false
        return runCatching {
            dev.uuids?.any { it.uuid.toString().equals(MultiDeviceLogic.IAP2_IPHONE_UUID, ignoreCase = true) } == true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    private fun refreshConnectedBluetoothSnapshot() {
        val adapter = BluetoothStatus.adapter(app) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val paired = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        for (dev in paired) {
            val mac = MultiDeviceLogic.normalizeMac(dev.address) ?: continue
            when (queryBluetoothDeviceConnected(dev)) {
                true -> connectedBtSet += mac
                false -> connectedBtSet -= mac
                null -> Unit // 隐藏接口不可用时未知状态不误当断开，保留 ACL 广播维护的在线记录
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolveBluetoothName(mac: String): String? {
        val adapter = BluetoothStatus.adapter(app) ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return runCatching { adapter.getRemoteDevice(mac)?.name }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** 三态查询经典蓝牙连接状态：true=已连、false=未连、null=隐藏 API 不可用/未知。 */
    private fun queryBluetoothDeviceConnected(device: BluetoothDevice): Boolean? = try {
        val method = device.javaClass.getMethod("isConnected")
        method.invoke(device) as? Boolean
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    private fun publishTryingState() {
        val target = currentTarget ?: return
        val next = queue.getOrNull(currentIndex + 1)
        val suffix = if (next != null) "（剩 ${remainingSec} 秒，未连上自动降级 ${next.displayName}）" else "（剩 ${remainingSec} 秒）"
        _state.value = snapshotIdle().copy(
            phase = MultiDevicePhase.TRYING,
            activeProfile = target,
            nextProfile = next,
            candidateIndex = currentIndex,
            candidateTotal = queue.size,
            remainingSeconds = remainingSec,
            statusMessage = "正在尝试 #${currentIndex + 1} ${target.displayName}$suffix",
            downgradeNote = downgradeNote,
        )
    }

    private fun syncState(statusMessage: String? = null) {
        if (currentTarget != null) {
            publishTryingState()
            return
        }
        val prev = _state.value
        _state.value = snapshotIdle().copy(
            phase = if (prev.phase == MultiDevicePhase.CONNECTED || prev.phase == MultiDevicePhase.EXHAUSTED) prev.phase else MultiDevicePhase.IDLE,
            activeProfile = prev.activeProfile,
            statusMessage = statusMessage ?: prev.statusMessage,
            downgradeNote = prev.downgradeNote,
        )
    }

    private fun snapshotIdle(): MultiDeviceUiState = MultiDeviceUiState(
        enabled = prefs.enabled,
        failoverTimeoutSec = prefs.failoverTimeoutSec,
        preferConnectedBluetooth = prefs.preferConnectedBluetooth,
        autoLearnPhones = prefs.autoLearnPhones,
        phase = MultiDevicePhase.IDLE,
        profiles = prefs.profiles,
        connectedBluetoothAddresses = connectedBtSet.toSet(),
    )

    companion object {
        private const val TAG = "CarO-MultiDevice"
        private const val IDLE_POLL_INTERVAL_MS = MultiDeviceLogic.IDLE_POLL_INTERVAL_MS
        private const val MAX_IDLE_WAIT_RETRIES = MultiDeviceLogic.MAX_IDLE_WAIT_RETRIES // 最多等 15 秒旧协议彻底释放
    }
}
