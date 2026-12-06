package io.github.dongshull.caro.ext.carplay

/**
 * 无线 CarPlay 首连提速与 iPhone 蓝牙在场门控纯规则（改进 7，纯 JVM 可单测）：
 * - 当车机尚未检测到任何已配对 iPhone 连上蓝牙（`connectedIPhonesCount == 0` 且未连接目标地址）时，
 *   进入等待门控 [Decision.WaitForIphone]，绝不启动热点/RFCOMM 空跑、绝不消耗重试次数与退避窗口；
 * - 一旦检测到已配对 iPhone 连上车机蓝牙，立即放行 [Decision.ProceedImmediately] 并清零退避计数，
 *   消除前 4 次空跑浪费的约 30 秒。
 */
internal object WirelessPresenceGatePolicy {
    data class Snapshot(
        val bluetoothEnabled: Boolean,
        val bondedIphoneCount: Int,
        val connectedIphoneCount: Int,
        val explicitTargetAddress: String?,
        val explicitTargetConnected: Boolean,
        val permissionMissing: Boolean = false,
    )

    sealed class Decision {
        data class ProceedImmediately(val reason: String) : Decision()
        data class WaitForIphone(val statusDetail: String) : Decision()
    }

    fun evaluate(snapshot: Snapshot): Decision {
        // 缺少蓝牙读取权限时无法判断是否在场，直接放行交给底层控制器给出准确权限提示。
        if (snapshot.permissionMissing) {
            return Decision.ProceedImmediately("缺少蓝牙权限，跳过在场门控直接交由底层检查")
        }
        if (!snapshot.bluetoothEnabled) {
            return Decision.WaitForIphone("车机蓝牙未开启，打开蓝牙并连接 iPhone 后将立即发起 CarPlay")
        }
        if (!snapshot.explicitTargetAddress.isNullOrBlank()) {
            return if (snapshot.explicitTargetConnected) {
                Decision.ProceedImmediately("指定 iPhone（${snapshot.explicitTargetAddress}）蓝牙在场，立即发起无线 CarPlay")
            } else {
                Decision.WaitForIphone("等待指定 iPhone 连上车机蓝牙（在场后立即连接，不空跑退避）")
            }
        }
        if (snapshot.connectedIphoneCount >= 1) {
            return Decision.ProceedImmediately("检测到 ${snapshot.connectedIphoneCount} 台 iPhone 蓝牙已连接，立即发起无线 CarPlay")
        }
        val waitText = if (snapshot.bondedIphoneCount > 0) {
            "等待已配对 iPhone 连上车机蓝牙（已配对 ${snapshot.bondedIphoneCount} 台，连上后立即连接）"
        } else {
            "等待 iPhone 连上车机蓝牙（请先在车机蓝牙中配对并连接 iPhone）"
        }
        return Decision.WaitForIphone(waitText)
    }
}
