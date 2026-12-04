package io.github.gcbond.openhc.host

import io.github.gcbond.openhc.projection.api.ProjectionLogProfile
import io.github.gcbond.openhc.projection.api.ProjectionProtocol
import io.github.gcbond.openhc.projection.api.ProjectionTransport

/** 华为 HiCar 协议的稳定元信息与日志通道配置（壳、界面补丁与 HiCar 补丁共享）。 */
object HiCarProtocolSpec {
    const val PROTOCOL_ID = "hicar"

    val LOG_PROFILE = ProjectionLogProfile(
        channelId = PROTOCOL_ID,
        badge = "HiCar",
        tagPrefixes = setOf(
            "OpenHC-Wired",
            "OpenHC-Wireless",
            "OpenHC-Connection",
            "OpenHC-Audio",
            "OpenHC-Video",
            "OpenHC-Mic",
            "OpenHC-Keys",
            "OpenHC-LePair",
            "OpenHC-CarHome",
            "CarHotspotAuto",
            "ScanPause",
        ),
    )

    val PROTOCOL = ProjectionProtocol(
        id = PROTOCOL_ID,
        displayName = "华为 HiCar",
        summary = "独立热更协议模块：支持华为与荣耀手机有线 USB 及无线投屏",
        transports = setOf(ProjectionTransport.WIRED, ProjectionTransport.WIRELESS),
        builtIn = true,
        logProfile = LOG_PROFILE,
    )
}
