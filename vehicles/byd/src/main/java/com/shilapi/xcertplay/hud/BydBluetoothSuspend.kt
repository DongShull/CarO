package com.shilapi.xcertplay.hud

import android.bluetooth.BluetoothAdapter
import android.content.Context

/** 保持无侵入空实现：不使用激进的整机蓝牙开关挂起。 */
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
