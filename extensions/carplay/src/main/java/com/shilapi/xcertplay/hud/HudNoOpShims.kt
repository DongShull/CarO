package com.shilapi.xcertplay.hud

import android.bluetooth.BluetoothAdapter
import android.content.Context
import com.shilapi.xcertplay.adb.LocalAdb
import com.shilapi.xcertplay.iap2.wire.Iap2Frame

/**
 * 轻量空实现垫片：OpenHC 的 CarPlay 扩展裁剪了 DiPlay 的比亚迪专属 HUD、原车仪表与蓝牙挂起模块，
 * 保留极简空接口以便零侵入复用核心协议引擎。
 */
internal object BydNavigationOutputs {
    fun start(context: Context) {}
    fun carPlaySessionStarted() {}
    fun endNow(preserveTurnOverlay: Boolean = false) {}
    fun onFrame(frame: Iap2Frame) {}
    fun setClusterStreamControl(control: ((Boolean) -> Unit)?) {}
    fun clearClusterStreamControl(control: ((Boolean) -> Unit)?) {}
}

internal object BydBluetoothSuspend {
    fun suspend(
        context: Context,
        owner: Any,
        delayMillis: Long = 0L,
        log: (String) -> Unit = {},
        stillActive: () -> Boolean = { true },
    ) {}

    fun resume(context: Context, owner: Any, log: (String) -> Unit = {}) {}

    fun resumeAndWait(
        context: Context,
        adapter: BluetoothAdapter?,
        timeoutMillis: Long = 5_000L,
    ): Boolean = true

    fun isSuspendedByUs(context: Context): Boolean = false
}

internal object CarMusicLinkDrop {
    fun start(
        context: Context,
        owner: Any,
        enabled: Boolean,
        carBluetoothAudio: Boolean,
        address: String?,
        stillActive: () -> Boolean,
        log: (String) -> Unit = {},
    ) {}

    fun stop(context: Context, owner: Any, log: (String) -> Unit = {}) {}
}

internal object NavigationOutputLog {
    fun attach(owner: Any, sink: (String) -> Unit) {}
    fun detach(owner: Any) {}
}

internal object BydOutputSettings {
    fun enabled(context: Context): Boolean = false
    fun navigationReceivers(context: Context): List<String> = emptyList()
    fun phoneAudioRoute(context: Context): Boolean = false
    fun phoneAudioRouteApps(context: Context): Boolean = false
}

internal class RouteGuidanceTally {
    fun accept(messageId: Int, payload: ByteArray) {}
    fun finish(navigationOutput: Boolean, receivers: List<String>): String =
        "route guidance output disabled in OpenHC CarPlay extension"
}

internal class BydAdbShell(private val tag: String) {
    @Volatile
    var lastAccess: LocalAdb.Access? = null
        private set

    fun run(context: Context, command: String, readTimeoutMillis: Int? = null): String? {
        lastAccess = LocalAdb.Access.UNSUPPORTED
        return null
    }

    fun close() {}
}
