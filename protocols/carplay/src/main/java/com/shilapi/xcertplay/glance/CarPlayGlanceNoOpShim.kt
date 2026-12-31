package com.shilapi.xcertplay.glance

import com.shilapi.xcertplay.iap2.wire.Iap2Frame

/** 未启用 Glance 小组件时使用的空实现。 */
internal object CarPlayGlance {
    fun setConnected(connected: Boolean) {}
    fun onFrame(frame: Iap2Frame) {}
}
