package io.github.gcbond.openhc.patch.hicar

import io.github.gcbond.openhc.core.auth.KotlinAccessoryAuthenticator
import io.github.gcbond.openhc.core.dmsdp.DmsdpMessage
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.core.nearby.NearbySession
import io.github.gcbond.openhc.core.session.ReceiverSession
import io.github.gcbond.openhc.projection.api.ProjectionBackend
import io.github.gcbond.openhc.projection.api.ProjectionBackendState
import io.github.gcbond.openhc.projection.api.ProjectionExtensionProvider
import io.github.gcbond.openhc.projection.api.ProjectionInput
import io.github.gcbond.openhc.projection.api.ProjectionProtocol
import io.github.gcbond.openhc.projection.api.ProjectionTransport

/**
 * 华为 HiCar 独立热更补丁入口（打包进 `hicar-v<ver>.hcp`）：
 * - 与 `:core:nearby` / `:core:auth` / `:core:dmsdp` / `:core:hisight` / `:core:session` 共同编译为纯内存 `.dex`；
 * - 由主壳 `HotPatchDexLoader` 通过 Ed25519 验签 + 看门狗加载并在启动时预热认证曲线与校验协议层字节码完整性。
 */
class CarOHiCarPatchEntry : ProjectionExtensionProvider {

    override val protocol: ProjectionProtocol = ProjectionProtocol(
        id = "hicar",
        displayName = "华为 HiCar",
        summary = "华为 HiCar 协议核心热更补丁（有线 USB + 无线投屏协议层）",
        transports = setOf(ProjectionTransport.WIRED, ProjectionTransport.WIRELESS),
        builtIn = true,
    )

    override fun createBackend(hostContext: Any): ProjectionBackend {
        // 触发热更补丁内 HiCar 协议核心类加载与曲线预热，确保看门狗能第一时间发现任何字节码异常。
        KotlinAccessoryAuthenticator.warmUp()
        val loadedCores = listOf(
            NearbySession::class.java.simpleName,
            DmsdpMessage::class.java.simpleName,
            HiSightInput::class.java.simpleName,
            ReceiverSession::class.java.simpleName,
        )
        return HiCarPatchBackend(protocol, loadedCores.joinToString(","))
    }

    private class HiCarPatchBackend(
        override val protocol: ProjectionProtocol,
        private val coreSummary: String,
    ) : ProjectionBackend {
        override val state: ProjectionBackendState = ProjectionBackendState(
            protocolId = protocol.id,
            statusDetail = "HiCar 协议补丁已就绪（$coreSummary）",
        )

        override fun addStateListener(listener: (ProjectionBackendState) -> Unit) = Unit
        override fun removeStateListener(listener: (ProjectionBackendState) -> Unit) = Unit
        override fun start() = Unit
        override fun stop() = Unit
        override fun sendInput(input: ProjectionInput) = Unit
    }
}
