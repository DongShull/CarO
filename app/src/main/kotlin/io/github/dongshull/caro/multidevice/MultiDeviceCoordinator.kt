package io.github.dongshull.caro.multidevice

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.OpenHcApp
import io.github.dongshull.caro.connection.DisplayArea
import io.github.dongshull.caro.connection.DisplayPlan
import io.github.dongshull.caro.connection.ResolutionChoice
import io.github.dongshull.caro.input.MediaKeyPreferences
import io.github.dongshull.caro.platform.bluetooth.BluetoothStatus
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.projection.api.ProjectionSessionOptions
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.AudioPreferences
import io.github.dongshull.caro.ui.Palette
import io.github.dongshull.caro.wifi.ScanPausePreferences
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
 * - 单台手机连接超时（默认 15s，可配 10~30s）或遇致命失败时，先安全释放当前协议直至彻底 IDLE，再自动降级尝试下一优先级设备；
 * - 与具体扩展模块零耦合：通过 [ProjectionRegistry] 与 [ProjectionSessionOptions.preferredBluetoothAddress] 驱动 CarPlay 等扩展协议。
 */
internal class MultiDeviceCoordinator(private val app: OpenHcApp) {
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
    private var downgradeNote: String? = null
    private var waitingForIdleBeforeNext: Boolean = false
    private var targetEverBecameActive: Boolean = false
    private var graceRunnable: Runnable? = null
    private var idleWaitRetries: Int = 0

    private val tickRunnable = object : Runnable {
        override fun run() {
            val target = currentTarget ?: return
            if (waitingForIdleBeforeNext) return
            if (isTargetProjecting(target)) {
                onTargetConnected(target)
                return
            }
            remainingSec = (remainingSec - 1).coerceAtLeast(0)
            if (remainingSec <= 0) {
                Log.i(TAG, "多手机降级：#${currentIndex + 1} ${target.displayName} 超时未连上，准备降级下一设备")
                advanceToNext("${target.displayName} 连接超时")
                return
            }
            publishTryingState()
            handler.postDelayed(this, 1_000L)
        }
    }

    private val idlePollRunnable = object : Runnable {
        override fun run() {
            if (!waitingForIdleBeforeNext) return
            if (isAnyProtocolBusyOrStopping() && idleWaitRetries < MAX_IDLE_WAIT_RETRIES) {
                idleWaitRetries++
                handler.postDelayed(this, IDLE_POLL_INTERVAL_MS)
                return
            }
            waitingForIdleBeforeNext = false
            launchCurrentCandidate()
        }
    }

    init {
        refreshConnectedBluetoothSnapshot()
        observeBackends()
    }

    /** 列出车机系统已配对的经典蓝牙设备，供设置页「添加手机」一键选取。 */
    fun listPairedBluetoothCandidates(): List<PairedBluetoothCandidate> {
        val adapter = BluetoothStatus.adapter(app) ?: return emptyList()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val availableProtocols = availableProtocolIds()
        val paired = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        val existingLive = connectedBtSet.toSet()
        return paired.mapNotNull { device ->
            val mac = MultiDeviceLogic.normalizeMac(device.address) ?: return@mapNotNull null
            val name = runCatching { device.name }.getOrNull()?.trim().orEmpty().ifEmpty { mac }
            val connected = mac in existingLive || isBluetoothDeviceConnected(device)
            if (connected) connectedBtSet += mac
            PairedBluetoothCandidate(
                address = mac,
                name = name,
                connected = connected,
                suggestedProtocolId = MultiDeviceLogic.guessProtocolId(name, availableProtocols),
            )
        }.sortedWith(compareByDescending<PairedBluetoothCandidate> { it.connected }.thenBy { it.name })
    }

    // ---------------------------------------------------------------- 配置修改（设置页调用）

    fun setEnabled(enabled: Boolean) = handler.post {
        prefs.enabled = enabled
        if (!enabled) cancelLocked("已关闭多手机优先级调度")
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
            // 添加第 2 台手机时若尚未开启总开关，自动开启方便开箱即用。
            if (current.size >= 2 && !prefs.enabled) {
                prefs.enabled = true
            }
        }
        prefs.profiles = current
        syncState()
    }

    fun removeProfile(id: String) = handler.post {
        prefs.profiles = prefs.profiles.filterNot { it.id == id }
        if (currentTarget?.id == id) cancelLocked("当前目标手机已从列表移除")
        syncState()
    }

    fun setProfileEnabled(id: String, enabled: Boolean) = handler.post {
        prefs.profiles = prefs.profiles.map { if (it.id == id) it.copy(enabled = enabled) else it }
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
     * - 多手机模式开启且命中已保存手机：主优先级立连，备选优先级短等 3 秒防主驾同车上电抢跑后立即直连；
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
                app.wireless.onPhoneBluetooth(false, rawAddress, pendingResult)
                return@post
            }
            // 双向零踢出闭环：只要任意协议正在投屏，绝不打断当前投屏中的手机！
            if (app.hasAnyProjectionActive()) {
                Log.i(TAG, "当前已有手机正在投屏，忽略新连上的蓝牙设备 ${deviceName ?: rawAddress}，绝不踢出")
                runCatching { pendingResult?.finish() }
                return@post
            }
            val matched = if (prefs.enabled && mac != null) {
                prefs.profiles.firstOrNull { it.enabled && MultiDeviceLogic.normalizeMac(it.bluetoothAddress) == mac }
            } else {
                null
            }
            if (matched != null && matched.protocolId in availableProtocolIds()) {
                val priorityIdx = prefs.profiles.filter { it.enabled }.indexOfFirst { it.id == matched.id }
                runCatching { pendingResult?.finish() }
                if (currentTarget != null) {
                    // 已在按优先级尝试中：若刚连上的是更高优先级设备且当前还在等待，切过去尝试。
                    val curIdx = prefs.profiles.filter { it.enabled }.indexOfFirst { it.id == currentTarget?.id }
                    if (priorityIdx in 0 until curIdx) {
                        Log.i(TAG, "更高优先级手机 ${matched.displayName} 蓝牙上线，调整为优先尝试")
                        startPrioritySequenceLocked("高优先级蓝牙上线：${matched.displayName}")
                    }
                    return@post
                }
                if (priorityIdx <= 0) {
                    Log.i(TAG, "首选手机 ${matched.displayName}（${matched.protocolId}）蓝牙已连上，立即启动连接")
                    startPrioritySequenceLocked("首选手机蓝牙上线")
                } else {
                    // 非首选手机先连上车机蓝牙：给第 1 优先级预留 3 秒宽限期（防止主副驾同时上车蓝牙回连先后差 1~2 秒）。
                    cancelGraceLocked()
                    Log.i(TAG, "备选手机 #${priorityIdx + 1} ${matched.displayName} 蓝牙上线，等待 3 秒看首选手机是否在车内")
                    val runnable = Runnable {
                        graceRunnable = null
                        if (!app.hasAnyProjectionActive() && currentTarget == null) {
                            startPrioritySequenceLocked("备选手机蓝牙上线：${matched.displayName}")
                        }
                    }
                    graceRunnable = runnable
                    handler.postDelayed(runnable, MultiDeviceLogic.GRACE_WAIT_FOR_HIGHER_PRIORITY_MS)
                }
                return@post
            }

            // 未开启多手机模式（或未在列表中）：若明显是 iPhone 且 CarPlay 已启用且设为默认协议，直接拉起 CarPlay 而不误触发 HiCar。
            val settings = AppSettings(app)
            val carplayAvailable = MultiDeviceLogic.PROTOCOL_CARPLAY in availableProtocolIds()
            val isKnownHiCar = mac != null && MultiDeviceLogic.normalizeMac(app.wirelessPrefs.lastPhone) == mac
            if (carplayAvailable &&
                !isKnownHiCar &&
                MultiDeviceLogic.isLikelyAppleDevice(deviceName) &&
                settings.defaultProtocolId == MultiDeviceLogic.PROTOCOL_CARPLAY
            ) {
                Log.i(TAG, "检测到 iPhone 蓝牙连上（${deviceName ?: rawAddress}），直接启动 CarPlay 连接")
                runCatching { pendingResult?.finish() }
                startSingleProtocolWithMac(MultiDeviceLogic.PROTOCOL_CARPLAY, mac, deviceName)
                return@post
            }

            // 其余情况沿用原有华为 HiCar 蓝牙触发逻辑。
            app.wireless.onPhoneBluetooth(true, rawAddress, pendingResult)
        }
    }

    /** 按优先级队列启动自动连接与超时降级（首页按钮 / 开机自启 / 蓝牙触发均可调用）。 */
    fun startPrioritySequence(reason: String = "用户手动触发") = handler.post {
        startPrioritySequenceLocked(reason)
    }

    /** 用户手动点选某一台已配置手机进行直连（若当前正在投屏且 forceSwitch=false 则不打断）。 */
    fun connectSpecificProfile(profileId: String, forceSwitch: Boolean = false) = handler.post {
        if (!forceSwitch && app.hasAnyProjectionActive()) {
            Log.i(TAG, "已有手机正在投屏，未允许强制切换，忽略直连 $profileId")
            return@post
        }
        val target = prefs.profiles.firstOrNull { it.id == profileId } ?: return@post
        if (target.protocolId !in availableProtocolIds()) return@post
        cancelLocked("切换为手动直连 ${target.displayName}")
        if (forceSwitch) {
            stopAllActiveProtocols()
        }
        queue = listOf(target)
        currentIndex = 0
        downgradeNote = null
        beginWaitingForIdleThenLaunch()
    }

    /** 尝试中用户点击「立即降级下一台」，跳过当前剩余倒计时直接试下一顺位设备。 */
    fun skipToNext() = handler.post {
        val target = currentTarget ?: return@post
        Log.i(TAG, "用户手动跳过 ${target.displayName}，立即降级尝试下一台设备")
        advanceToNext("已跳过 ${target.displayName}")
    }

    /** 取消正在进行的多手机轮询与降级（同时停止当前正在尝试但未连上的协议）。 */
    fun cancel(reason: String = "用户取消") = handler.post {
        val hadTarget = currentTarget != null
        cancelLocked(reason)
        if (hadTarget && !app.hasAnyProjectionActive()) {
            stopAllActiveProtocols()
        }
        syncState()
    }

    // ---------------------------------------------------------------- 内部状态机实现

    private fun startPrioritySequenceLocked(reason: String) {
        if (app.hasAnyProjectionActive()) {
            Log.i(TAG, "当前已有手机正在投屏，跳过多手机优先级启动（$reason）")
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
            syncState(statusMessage = "请先在「设置 → 多手机优先级」添加手机")
            return
        }
        Log.i(
            TAG,
            "启动多手机优先级连接（$reason），候选顺序：${candidates.mapIndexed { i, p -> "#${i + 1} ${p.displayName}(${p.protocolId})" }.joinToString(" → ")}",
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
        val target = queue[currentIndex]
        currentTarget = target
        targetEverBecameActive = false
        remainingSec = prefs.failoverTimeoutSec
        publishTryingState()
        Log.i(
            TAG,
            "多手机调度：开始尝试第 ${currentIndex + 1}/${queue.size} 台「${target.displayName}」（${target.protocolId}，超时 ${remainingSec}s）",
        )
        startSingleProtocolWithMac(target.protocolId, target.bluetoothAddress, target.displayName)
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, 1_000L)
    }

    private fun startSingleProtocolWithMac(protocolId: String, bluetoothAddress: String?, displayName: String?) {
        if (protocolId == MultiDeviceLogic.PROTOCOL_HICAR) {
            val mac = MultiDeviceLogic.normalizeMac(bluetoothAddress)
            if (mac != null) {
                app.wireless.connectSpecificPhone(mac, displayName)
            } else {
                app.wireless.start()
            }
            return
        }
        val backend = app.projectionRegistry.backend(protocolId) ?: return
        backend.updateSessionOptions(buildSessionOptionsForExtension(bluetoothAddress))
        app.projectionRegistry.activateExtension(protocolId)
    }

    private fun advanceToNext(reason: String) {
        handler.removeCallbacks(tickRunnable)
        val failedTarget = currentTarget
        currentTarget = null
        stopAllActiveProtocols()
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
        Log.i(TAG, downgradeNote ?: reason)
        currentIndex = nextIdx
        beginWaitingForIdleThenLaunch()
    }

    private fun onTargetConnected(target: SavedPhoneProfile) {
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(idlePollRunnable)
        waitingForIdleBeforeNext = false
        val note = downgradeNote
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
        waitingForIdleBeforeNext = false
        val tried = queue.size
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
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(idlePollRunnable)
        waitingForIdleBeforeNext = false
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

    private fun stopAllActiveProtocols() {
        app.projectionRegistryIfCreated?.stopAllExtensions()
        val wireless = app.wirelessIfCreated
        if (wireless != null && wireless.state.value.active && wireless.state.value.phase != WirelessPhase.PROJECTING) {
            wireless.yieldToOtherProtocol()
        }
    }

    private fun isAnyProtocolBusyOrStopping(): Boolean {
        val extActive = app.projectionRegistryIfCreated?.hasActiveExtension() == true
        val wirelessActive = app.wirelessIfCreated?.state?.value?.active == true
        return extActive || wirelessActive
    }

    private fun isTargetProjecting(target: SavedPhoneProfile): Boolean =
        if (target.protocolId == MultiDeviceLogic.PROTOCOL_HICAR) {
            app.wirelessIfCreated?.state?.value?.phase == WirelessPhase.PROJECTING
        } else {
            app.projectionRegistryIfCreated?.backend(target.protocolId)?.state?.isProjecting == true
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
                val target = currentTarget ?: return@collect
                if (waitingForIdleBeforeNext || target.protocolId == MultiDeviceLogic.PROTOCOL_HICAR) return@collect
                val snap = list.firstOrNull { it.protocol.id == target.protocolId } ?: return@collect
                when {
                    snap.state.isProjecting -> onTargetConnected(target)
                    snap.state.isActive -> targetEverBecameActive = true
                    targetEverBecameActive && snap.state.phase == ProjectionPhase.IDLE -> {
                        val err = snap.state.errorMessage ?: snap.state.statusDetail ?: "连接失败"
                        advanceToNext(err)
                    }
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
                val target = currentTarget ?: return@collect
                if (waitingForIdleBeforeNext || target.protocolId != MultiDeviceLogic.PROTOCOL_HICAR) return@collect
                when {
                    ws.phase == WirelessPhase.PROJECTING -> onTargetConnected(target)
                    ws.active -> targetEverBecameActive = true
                    targetEverBecameActive && ws.phase == WirelessPhase.IDLE -> {
                        advanceToNext("HiCar 未响应")
                    }
                }
            }
        }
    }

    private fun recordLearnedPhone(protocolId: String, mac: String, name: String?) {
        val updated = MultiDeviceLogic.upsertLearnedPhone(
            profiles = prefs.profiles,
            protocolId = protocolId,
            bluetoothAddress = mac,
            displayName = name,
            nowMs = System.currentTimeMillis(),
        )
        if (updated != prefs.profiles) {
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

    private fun buildSessionOptionsForExtension(preferredBluetoothAddress: String?): ProjectionSessionOptions {
        val settings = AppSettings(app)
        val audioPrefs = AudioPreferences(app)
        val keyPrefs = MediaKeyPreferences(app)
        val scanPausePrefs = ScanPausePreferences(app)
        val fullScreen = settings.fullScreen
        val screenSpec = DisplayArea.screenFor(app, fullScreen)
        val display = try {
            DisplayPlan.resolve(screenSpec, ResolutionChoice.Auto, settings.fps, settings.uiScalePercent)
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
        )
    }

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
            if (isBluetoothDeviceConnected(dev)) {
                connectedBtSet += mac
            }
        }
    }

    private fun resolveBluetoothName(mac: String): String? {
        val adapter = BluetoothStatus.adapter(app) ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return runCatching { adapter.getRemoteDevice(mac)?.name }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun isBluetoothDeviceConnected(device: BluetoothDevice): Boolean = runCatching {
        val method = device.javaClass.getMethod("isConnected")
        method.invoke(device) as? Boolean ?: false
    }.getOrDefault(false)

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
        private const val IDLE_POLL_INTERVAL_MS = 250L
        private const val MAX_IDLE_WAIT_RETRIES = 12 // 最多等 3 秒旧协议彻底释放
    }
}
