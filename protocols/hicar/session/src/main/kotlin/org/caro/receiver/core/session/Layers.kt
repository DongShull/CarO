package org.caro.receiver.core.session

import org.caro.receiver.core.dmsdp.MirrorCommand

import org.caro.receiver.core.auth.AccessoryAuthenticatorFactory
import org.caro.receiver.core.auth.HiCarAuthAction
import org.caro.receiver.core.auth.HiCarAuthSession
import org.caro.receiver.core.auth.KotlinAccessoryAuthenticator
import org.caro.receiver.core.dmsdp.DmsdpChannel
import org.caro.receiver.core.dmsdp.DmsdpOutput
import org.caro.receiver.core.dmsdp.DmsdpSession
import org.caro.receiver.core.dmsdp.audio.AudioStreamListener
import org.caro.receiver.core.dmsdp.audio.CarAudioFocus
import org.caro.receiver.core.dmsdp.audio.MicStreamListener
import org.caro.receiver.core.hisight.AccessUnitSink
import org.caro.receiver.core.hisight.HiSightInput
import org.caro.receiver.core.hisight.HiSightOutput
import org.caro.receiver.core.hisight.HiSightReceiver
import org.caro.receiver.core.nearby.NearbyAction
import org.caro.receiver.core.nearby.NearbyEvent
import org.caro.receiver.core.nearby.NearbySession

/*
 * 编排器看到的各层接口。正式实现原样转给各层的会话对象；单元测试换成假的层，
 * 只验证编排器的交接顺序和异常路径，不依赖各层内部的加密细节。
 * auth、dmsdp、hisight 的输出类型可以直接构造，假层原样复用；nearby 的事件只能由它自己构造，
 * 所以这里转成 [NearbyOutput]。
 */

internal interface Layers {
    /** 手机连上控制通道时创建。 */
    fun nearby(): NearbyLayer

    /** 手机连上认证端口时创建。 */
    fun auth(): AuthLayer

    /** 手机连上业务 20 时创建；[phoneIp] 是这条连接的对端地址。 */
    /** [phoneVersion]：认证时手机报的 HiCar 版本（没有为 null），扬声器按手机记的传输方式时一起比对。 */
    fun dmsdp(sessionKey: ByteArray, phoneIp: String, phoneVersion: String?): DmsdpLayer

    /** 手机通告投屏端口时创建；视频帧同步交给 [sink]。 */
    fun hisight(sessionKey: ByteArray, sink: AccessUnitSink): HiSightLayer
}

internal sealed class NearbyOutput {
    class Send(val bytes: ByteArray) : NearbyOutput()
    class HandshakeCompleted(val encrypted: Boolean) : NearbyOutput()
    object HandshakeTimedOut : NearbyOutput()

    /** 手机请求为某项业务新开 TCP；[handle] 是正式实现里原来的事件，回应时原样交回。 */
    class SocketRequest(val businessId: Int, val channel: Int, val tag: String, val handle: Any?) : NearbyOutput() {
        override fun toString() = "SocketRequest(业务=$businessId, 通道=$channel, 标签=$tag)"
    }

    /** 不影响流程的事件，[text] 可以直接写日志。 */
    class Note(val text: String) : NearbyOutput()
}

internal interface NearbyLayer {
    val nextTickAtMillis: Long?
    fun start(nowMillis: Long): List<NearbyOutput>
    fun feed(data: ByteArray, offset: Int, length: Int): List<NearbyOutput>
    fun onTick(nowMillis: Long): List<NearbyOutput>
    fun accept(request: NearbyOutput.SocketRequest, port: Int): List<NearbyOutput>
    fun reject(request: NearbyOutput.SocketRequest): List<NearbyOutput>
}

internal interface AuthLayer {
    fun feed(data: ByteArray, offset: Int, length: Int): List<HiCarAuthAction>
    fun onConnectionClosed(): List<HiCarAuthAction>
}

internal interface DmsdpLayer {
    val nextTickAtMillis: Long?
    fun feed(channel: DmsdpChannel, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<DmsdpOutput>
    fun controlListenerReady(port: Int): List<DmsdpOutput>
    fun onConnected(channel: DmsdpChannel, nowMillis: Long): List<DmsdpOutput>
    fun onClosed(channel: DmsdpChannel, nowMillis: Long): List<DmsdpOutput>
    fun onDatagram(data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<DmsdpOutput>
    fun onTick(nowMillis: Long): List<DmsdpOutput>
    fun close(): List<DmsdpOutput>

    /** 音频的数据端口开好了。 */
    fun audioListenersReady(port: Int, nowMillis: Long): List<DmsdpOutput> = emptyList()

    /** 音频端口开不了。 */
    fun audioListenersFailed(reason: String): List<DmsdpOutput> = emptyList()

    /** 麦克风数据端口开好了。 */
    fun micListenerReady(port: Int): List<DmsdpOutput> = emptyList()

    /** 麦克风数据端口开不了。 */
    fun micListenerFailed(reason: String): List<DmsdpOutput> = emptyList()

    /** 送一块车机麦克风的声音。 */
    fun sendMicAudio(data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<DmsdpOutput> = emptyList()

    /** 把车机这边的音频焦点变化告诉手机。 */
    fun sendAudioFocus(change: CarAudioFocus): List<DmsdpOutput> = emptyList()

    /** 把车机昼夜模式同步给 HiCar 手机（module 1 / type 501）。 */
    fun sendDayNightMode(night: Boolean): List<DmsdpOutput> = emptyList()

    fun sendDrivingMode(drivingMode: Int, allowWhenUnplugged: Boolean = false): List<DmsdpOutput> = emptyList()

    fun sendBrandIconPng(pngBytes: ByteArray): List<DmsdpOutput> = emptyList()

    fun sendNavFocusPolicy(policy: Int = 2): List<DmsdpOutput> = emptyList()

    fun sendNavFocus(navFocus: String): List<DmsdpOutput> = emptyList()

    fun sendCallAvailable(available: Boolean): List<DmsdpOutput> = emptyList()

    fun sendServiceChannelInfo(
        permission: String,
        carBrand: String,
        carModel: String,
        version: String,
    ): List<DmsdpOutput> = emptyList()

    fun sendServiceChannelDataToApp(dataToApp: String): List<DmsdpOutput> = emptyList()

    fun sendServiceChannelResponse(
        sessionId: String,
        result: String,
        responseInfo: String = "",
        channelInfo: String = "",
    ): List<DmsdpOutput> = emptyList()

    fun sendNetServiceRequest(enable: Boolean, allowWhenUnplugged: Boolean = false): List<DmsdpOutput> = emptyList()

    fun sendShortcutKey(keyCode: String, allowWhenUnplugged: Boolean = false): List<DmsdpOutput> = emptyList()

    fun sendMediaControl(
        command: String,
        seekPositionMs: Long? = null,
        progressPercentage: Double? = null,
    ): List<DmsdpOutput> = emptyList()

    fun sendMediaPlaybackStateQuery(
        action: String = DmsdpSession.MEDIA_PLAYBACK_STATE_ACTION_REGISTER,
        allowWhenUnplugged: Boolean = false,
    ): List<DmsdpOutput> = emptyList()

    fun sendSensorData(
        timestampMs: Long,
        speedKmh: Int? = null,
        illuminationLx: Pair<Int, Int>? = null,
        acc: Triple<Double, Double, Double>? = null,
        gry: Triple<Double, Double, Double>? = null,
    ): List<DmsdpOutput> = emptyList()

    fun sendCodecBlocking(blocking: Boolean, allowWhenUnplugged: Boolean = false): List<DmsdpOutput> = emptyList()

    fun sendMetaDataAbilityRequest(
        abilityMask: Int = DmsdpSession.META_ABILITY_DEFAULT_MASK,
        allowWhenUnplugged: Boolean = false,
    ): List<DmsdpOutput> = emptyList()

    fun sendAppsListRequest(
        requestCaller: String,
        requestData: String = DmsdpSession.APPS_LIST_REQUEST_ALL,
        requestCode: Int? = DmsdpSession.APPS_LIST_REQUEST_CODE_NO_CACHE,
    ): List<DmsdpOutput> = emptyList()

    fun sendAppOperation(
        appPackage: String,
        action: String = DmsdpSession.APP_OP_ACTION_START,
    ): List<DmsdpOutput> = emptyList()

    /** 向 HiCar 手机发送专用语音唤醒指令（module 1 / type 2 DATA_TYPE_HOT_WORD）。 */
    fun sendVoiceWakeup(start: Boolean = true): List<DmsdpOutput> = emptyList()

    /** 发送通用设备控制数据（如 HiCar 融合桌面扩展消息）。 */
    fun sendMirror(command: MirrorCommand): List<DmsdpOutput> = emptyList()
    fun sendDeviceData(module: Long, type: Int, data: ByteArray): List<DmsdpOutput> = emptyList()
}

internal interface HiSightLayer {
    fun start(): List<HiSightOutput>
    fun feedControl(data: ByteArray, offset: Int, length: Int, wallClockMillis: Long): List<HiSightOutput>
    fun onControlClosed(): List<HiSightOutput>
    fun onVideoConnected(): List<HiSightOutput>
    fun onRemoteControlConnected(): List<HiSightOutput>
    val hasPartialVideoFrame: Boolean get() = false
    fun releaseInputs(): List<HiSightOutput> = emptyList()
    fun feedVideo(data: ByteArray, offset: Int, length: Int)
    fun onVideoClosed(): List<HiSightOutput>
    fun feedRemoteControl(data: ByteArray, offset: Int, length: Int)
    fun onRemoteControlClosed(): List<HiSightOutput>
    fun sendVirtualKeyEvent(actionCode: Int): HiSightOutput.Send? = null
    fun sendInput(input: HiSightInput): List<HiSightOutput>
    fun keepAlive(wallClockMillis: Long): List<HiSightOutput> = emptyList()
    fun requestRecovery(wallClockMillis: Long): List<HiSightOutput> = emptyList()
    fun requestBitrate(bitrateBps: Int, wallClockMillis: Long): List<HiSightOutput> = emptyList()
    fun shutdown(): List<HiSightOutput>
}

/** 正式实现：按 [ReceiverConfig] 创建各层的会话对象；音频、麦克风数据会话的出口交给 dmsdp 层。 */
internal class ProductionLayers(
    private val config: ReceiverConfig,
    private val audio: AudioStreamListener = AudioStreamListener.NONE,
    private val mic: MicStreamListener = MicStreamListener.NONE,
) : Layers {
    override fun nearby(): NearbyLayer = NearbyAdapter(
        NearbySession(config.identity.host, config.identity.nearbyKeys, config.bluetoothAddress, config.random),
        onPhoneAddress = { config.desktop?.onPhoneAddress(it) },
    )

    override fun auth(): AuthLayer {
        val factory = AccessoryAuthenticatorFactory { KotlinAccessoryAuthenticator(it, config.trustStore, config.random) }
        val session = HiCarAuthSession(config.authConfig(), factory, config.random) { config.authDeviceInfo(it) }
        return object : AuthLayer {
            override fun feed(data: ByteArray, offset: Int, length: Int) = session.feed(data, offset, length)
            override fun onConnectionClosed() = session.onConnectionClosed()
        }
    }

    override fun dmsdp(sessionKey: ByteArray, phoneIp: String, phoneVersion: String?): DmsdpLayer {
        val session = DmsdpSession(config.dmsdpConfig(phoneIp, phoneVersion), sessionKey, config.random, audio, mic)
        return object : DmsdpLayer {
            override val nextTickAtMillis: Long? get() = session.nextTickAtMillis
            override fun feed(channel: DmsdpChannel, data: ByteArray, offset: Int, length: Int, nowMillis: Long) =
                session.feed(channel, data, offset, length, nowMillis)
            override fun controlListenerReady(port: Int) = session.controlListenerReady(port)
            override fun onConnected(channel: DmsdpChannel, nowMillis: Long) = session.onConnected(channel, nowMillis)
            override fun onClosed(channel: DmsdpChannel, nowMillis: Long) = session.onClosed(channel, nowMillis)
            override fun onDatagram(data: ByteArray, offset: Int, length: Int, nowMillis: Long) =
                session.onDatagram(data, offset, length, nowMillis)
            override fun onTick(nowMillis: Long) = session.onTick(nowMillis)
            override fun close() = session.close()
            override fun audioListenersReady(port: Int, nowMillis: Long) = session.audioListenersReady(port, nowMillis)
            override fun audioListenersFailed(reason: String) = session.audioListenersFailed(reason)
            override fun micListenerReady(port: Int) = session.micListenerReady(port)
            override fun micListenerFailed(reason: String) = session.micListenerFailed(reason)
            override fun sendMicAudio(data: ByteArray, offset: Int, length: Int, nowMillis: Long) =
                session.sendMicAudio(data, offset, length, nowMillis)
            override fun sendAudioFocus(change: CarAudioFocus) = session.sendAudioFocus(change)
            override fun sendDayNightMode(night: Boolean) = session.sendDayNightMode(night)

            override fun sendDrivingMode(drivingMode: Int, allowWhenUnplugged: Boolean) =
                session.sendDrivingMode(drivingMode, allowWhenUnplugged)
            override fun sendBrandIconPng(pngBytes: ByteArray) = session.sendBrandIconPng(pngBytes)
            override fun sendNavFocusPolicy(policy: Int) = session.sendNavFocusPolicy(policy)
            override fun sendNavFocus(navFocus: String) = session.sendNavFocus(navFocus)
            override fun sendCallAvailable(available: Boolean) = session.sendCallAvailable(available)
            override fun sendServiceChannelInfo(
                permission: String,
                carBrand: String,
                carModel: String,
                version: String,
            ) = session.sendServiceChannelInfo(permission, carBrand, carModel, version)
            override fun sendServiceChannelDataToApp(dataToApp: String) = session.sendServiceChannelDataToApp(dataToApp)
            override fun sendServiceChannelResponse(
                sessionId: String,
                result: String,
                responseInfo: String,
                channelInfo: String,
            ) = session.sendServiceChannelResponse(sessionId, result, responseInfo, channelInfo)
            override fun sendNetServiceRequest(enable: Boolean, allowWhenUnplugged: Boolean) =
                session.sendNetServiceRequest(enable, allowWhenUnplugged)
            override fun sendShortcutKey(keyCode: String, allowWhenUnplugged: Boolean) =
                session.sendShortcutKey(keyCode, allowWhenUnplugged)
            override fun sendMediaControl(command: String, seekPositionMs: Long?, progressPercentage: Double?) =
                session.sendMediaControl(command, seekPositionMs, progressPercentage)
            override fun sendMediaPlaybackStateQuery(action: String, allowWhenUnplugged: Boolean) =
                session.sendMediaPlaybackStateQuery(action, allowWhenUnplugged)
            override fun sendSensorData(
                timestampMs: Long,
                speedKmh: Int?,
                illuminationLx: Pair<Int, Int>?,
                acc: Triple<Double, Double, Double>?,
                gry: Triple<Double, Double, Double>?,
            ) = session.sendSensorData(timestampMs, speedKmh, illuminationLx, acc, gry)
            override fun sendCodecBlocking(blocking: Boolean, allowWhenUnplugged: Boolean) =
                session.sendCodecBlocking(blocking, allowWhenUnplugged)
            override fun sendMetaDataAbilityRequest(
                abilityMask: Int,
                allowWhenUnplugged: Boolean,
            ) = session.sendMetaDataAbilityRequest(abilityMask, allowWhenUnplugged)
            override fun sendAppsListRequest(requestCaller: String, requestData: String, requestCode: Int?) =
                session.sendAppsListRequest(requestCaller, requestData, requestCode)
            override fun sendAppOperation(appPackage: String, action: String) =
                session.sendAppOperation(appPackage, action)
            override fun sendVoiceWakeup(start: Boolean) = session.sendVoiceWakeup(start)
            override fun sendMirror(command: MirrorCommand) = session.sendMirror(command)
            override fun sendDeviceData(module: Long, type: Int, data: ByteArray) =
                session.sendDeviceData(module, type, data)
        }
    }

    override fun hisight(sessionKey: ByteArray, sink: AccessUnitSink): HiSightLayer {
        val receiver = HiSightReceiver(sessionKey, config.hisightConfig(), config.random, sink, config.timeZone)
        return object : HiSightLayer {
            override fun start() = receiver.start()
            override fun feedControl(data: ByteArray, offset: Int, length: Int, wallClockMillis: Long) =
                receiver.feedControl(data, offset, length, wallClockMillis)
            override fun onControlClosed() = receiver.onControlClosed()
            override fun onVideoConnected() = receiver.onVideoConnected()
            override fun onRemoteControlConnected() = receiver.onRemoteControlConnected()
            override val hasPartialVideoFrame get() = receiver.hasPartialVideoFrame
            override fun releaseInputs() = receiver.releaseInputs()
            override fun feedVideo(data: ByteArray, offset: Int, length: Int) = receiver.feedVideo(data, offset, length)
            override fun onVideoClosed() = receiver.onVideoClosed()
            override fun feedRemoteControl(data: ByteArray, offset: Int, length: Int) =
                receiver.feedRemoteControl(data, offset, length)
            override fun onRemoteControlClosed() = receiver.onRemoteControlClosed()
            override fun sendVirtualKeyEvent(actionCode: Int) = receiver.sendVirtualKeyEvent(actionCode)
            override fun sendInput(input: HiSightInput) = receiver.sendInput(input)
            override fun keepAlive(wallClockMillis: Long) = receiver.keepAlive(wallClockMillis)
            override fun requestRecovery(wallClockMillis: Long) = receiver.requestRecovery(wallClockMillis)
            override fun requestBitrate(bitrateBps: Int, wallClockMillis: Long) =
                receiver.requestBitrate(bitrateBps, wallClockMillis)
            override fun shutdown() = receiver.shutdown()
        }
    }
}

/** 把 nearby 层的动作和事件转成 [NearbyOutput]。 */
internal class NearbyAdapter(
    private val session: NearbySession,
    private val onPhoneAddress: (String) -> Unit = {},
) : NearbyLayer {
    override val nextTickAtMillis: Long? get() = session.nextTickAtMillis

    override fun start(nowMillis: Long) = convert(session.start(nowMillis))

    override fun feed(data: ByteArray, offset: Int, length: Int) = convert(session.feed(data, offset, length))

    override fun onTick(nowMillis: Long) = convert(session.onTick(nowMillis))

    override fun accept(request: NearbyOutput.SocketRequest, port: Int) =
        convert(session.acceptSocket(request.handle as NearbyEvent.SocketRequested, port))

    override fun reject(request: NearbyOutput.SocketRequest) =
        convert(session.rejectSocket(request.handle as NearbyEvent.SocketRequested))

    private fun convert(actions: List<NearbyAction>): List<NearbyOutput> = actions.map { action ->
        when (action) {
            is NearbyAction.Send -> NearbyOutput.Send(action.frame)
            is NearbyEvent.HandshakeCompleted -> NearbyOutput.HandshakeCompleted(action.encrypted)
            NearbyEvent.HandshakeTimedOut -> NearbyOutput.HandshakeTimedOut
            is NearbyEvent.SocketRequested ->
                NearbyOutput.SocketRequest(action.businessId, action.channel, action.tag, action)
            is NearbyEvent.PeerBluetoothAddress -> {
                onPhoneAddress(action.address)
                NearbyOutput.Note(action.toString())
            }
            // 其余事件（自动拒绝、未处理条目、丢弃的数据）的 toString 都不含设备标识。
            is NearbyEvent -> NearbyOutput.Note(action.toString())
        }
    }
}
