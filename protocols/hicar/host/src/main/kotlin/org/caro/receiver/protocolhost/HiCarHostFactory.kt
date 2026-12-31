package org.caro.receiver.protocolhost

import org.caro.receiver.contract.host.HostCapability
import org.caro.receiver.contract.host.HostConnectionState
import org.caro.receiver.contract.host.HostDesktopMode
import org.caro.receiver.contract.host.HostInputEvent
import org.caro.receiver.contract.host.HostKeyEvent
import org.caro.receiver.contract.host.HostServices
import org.caro.receiver.contract.host.HostSessionController
import org.caro.receiver.contract.host.HostStateListener
import org.caro.receiver.contract.host.ProjectionHostFactory
import org.caro.receiver.core.auth.KotlinAccessoryAuthenticator
import org.caro.receiver.core.dmsdp.ModemProbe
import org.caro.receiver.platform.host.HostRuntimeCallbacks

/** HiCar 宿主 ServiceLoader 入口：装配协议侧能力回调并返回宿主会话控制器。 */
class HiCarHostFactory : ProjectionHostFactory {
    override fun protocolId(): String = "hicar"
    override fun displayName(): String = "华为 HiCar"
    override fun capabilities(): Set<HostCapability> = setOf(
        HostCapability.DESKTOP_CLASSIC,
        HostCapability.DESKTOP_FUSION,
        HostCapability.DESKTOP_MIRROR,
        HostCapability.NAVIGATION_MEDIA,
        HostCapability.CALL_AUDIO_ROUTE,
    )

    override fun create(hostServices: HostServices): HostSessionController {
        install(hostServices.context as? android.content.Context)
        return Controller()
    }

    private fun install(context: android.content.Context?) {
        HostRuntimeCallbacks.addCapabilityPlugListener = { ProtocolCapabilityRegistry.addPlugListener(it) }
        HostRuntimeCallbacks.removeCapabilityPlugListener = { ProtocolCapabilityRegistry.removePlugListener(it) }
        HostRuntimeCallbacks.isCapabilityPlugged = { ProtocolCapabilityRegistry.isPlugged(it) }
        HostRuntimeCallbacks.isVirtualModemProbe = { ProtocolCapabilityRegistry.modemProbe == ModemProbe.VIRTUAL }
        HostRuntimeCallbacks.updateCapability = { type, state, evidence, missingSignal, impact, stepRaw, stepTranslated, stepSend, stepAck ->
            runCatching {
                ProtocolCapabilityRegistry.update(
                    type = type,
                    state = ProtocolCapabilityRegistry.Availability.valueOf(state),
                    evidence = evidence,
                    missingSignal = missingSignal,
                    impact = impact,
                    stepRaw = stepRaw,
                    stepTranslated = stepTranslated,
                    stepSend = stepSend,
                    stepAck = stepAck,
                )
            }
        }
        if (context != null) {
            runCatching { ProtocolCapabilityRegistry.init(context) }
            runCatching { KotlinAccessoryAuthenticator.warmUp() }
        }
    }

    private class Controller : HostSessionController {
        private var state = HostConnectionState()
        override fun state(): HostConnectionState = state
        override fun addStateListener(listener: HostStateListener) {}
        override fun removeStateListener(listener: HostStateListener) {}
        override fun start() {}
        override fun stop() {}
        override fun requestDesktopMode(mode: HostDesktopMode) {}
        override fun sendKeyEvent(event: HostKeyEvent) {}
        override fun sendInput(event: HostInputEvent) {}
        override fun capabilities(): Set<HostCapability> = setOf(
            HostCapability.DESKTOP_CLASSIC,
            HostCapability.DESKTOP_FUSION,
            HostCapability.DESKTOP_MIRROR,
            HostCapability.NAVIGATION_MEDIA,
            HostCapability.CALL_AUDIO_ROUTE,
        )
    }
}
