package org.caro.receiver.contract.hostui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import org.caro.receiver.contract.host.HostCapability
import org.caro.receiver.contract.host.HostConnectionState
import org.caro.receiver.contract.host.HostSessionController

/**
 * 协议手指向底座贡献 UI 区域与前台服务入口的通用契约。
 * 底座只摆放位置并传入契约状态/回调，不引用任何协议专属类型；手指实现本接口即可接入首页、设置页、无线页。
 */
interface HostUiEntry {
    @Composable
    fun ProtocolHomeSection(
        session: HostSessionController,
        state: HostConnectionState,
        capabilities: Set<HostCapability>,
        onStart: () -> Unit,
        onStop: () -> Unit,
        modifier: Modifier,
    ) {}

    @Composable
    fun ProtocolSettingsSection(
        session: HostSessionController,
        capabilities: Set<HostCapability>,
        modifier: Modifier,
    ) {}

    @Composable
    fun ProtocolWirelessSection(
        session: HostSessionController,
        state: HostConnectionState,
        capabilities: Set<HostCapability>,
        modifier: Modifier,
    ) {}
}

/** 通用服务/系统事件入口：Service 类本体留在 base/app，组件名不变，内部只转调本契约。 */
interface HostServiceEntry {
    fun startForegroundService(reason: String)
    fun stopForegroundService(reason: String)
    fun onBootReceived(intentAction: String?)
    fun onBluetoothEvent(event: String, detail: String? = null)
    fun onUsbEvent(event: String, detail: String? = null)
    fun onTaskRemoved()
}

/** 协议手指可注册的宿主入口集合（由 ServiceLoader 发现的 Factory 一并提供）。 */
data class HostEntryBundle(
    val protocolId: String,
    val ui: HostUiEntry? = null,
    val service: HostServiceEntry? = null,
)
