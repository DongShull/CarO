package com.shilapi.xcertplay.glance

import com.shilapi.xcertplay.iap2.wire.Iap2Frame

/** 裁剪掉 BYD Glance 小组件后的空垫片。 */
internal object CarPlayGlance {
    fun setConnected(connected: Boolean) {}
    fun onFrame(frame: Iap2Frame) {}
}
