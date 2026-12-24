package org.caro.receiver.vehicle

import android.content.Context
import org.caro.receiver.byd.BydBootRepairController
import org.caro.receiver.platform.log.Log
import org.caro.receiver.vehicle.api.AdbChannelResult
import org.caro.receiver.vehicle.api.VehicleAdbChannel
import org.caro.receiver.vehicle.api.VehicleAdbShell
import org.caro.receiver.vehicle.api.VehicleHost
import org.caro.receiver.vehicle.api.VehicleLog
import org.caro.receiver.wifi.AdbSwitchResult

/**
 * 底座交给车型适配的运行环境：宿主上下文、本机网络 ADB 通道、日志通道。
 *
 * ADB 钥匙是底座（[org.caro.receiver.wifi.LocalAdbRunner]）的那一把；车型适配只拿到已经认证好的通道，
 * 不接触密钥。通道的握手、授权等待与超时沿用既有的实现，这里只做接口转发。
 */
internal class CaroVehicleHost(context: Context) : VehicleHost {
    private val app = context.applicationContext

    override val applicationContext: Any get() = app

    override val adb: VehicleAdbChannel get() = LocalVehicleAdbChannel(app)

    override val log: VehicleLog = VehicleLog { tag, message -> Log.i(tag, message) }
}

/** 本机网络 ADB 通道：当前转发到既有的比亚迪授权修复通道（同一把底座钥匙）。 */
private class LocalVehicleAdbChannel(private val app: Context) : VehicleAdbChannel {
    override fun <T> run(ask: Boolean, block: (VehicleAdbShell) -> T): AdbChannelResult<T> {
        val holder = arrayOfNulls<Any?>(1)
        val report = BydBootRepairController.runWithAdb(app, ask = ask) { client ->
            holder[0] = block(AdbShellAdapter(client))
            BydBootRepairController.RepairReport(AdbSwitchResult.READY)
        }
        @Suppress("UNCHECKED_CAST")
        return when (report.access) {
            AdbSwitchResult.READY -> AdbChannelResult.Ok(holder[0] as T)
            AdbSwitchResult.ADB_OFF -> AdbChannelResult.AdbOff
            AdbSwitchResult.NOT_APPROVED -> AdbChannelResult.NotApproved
            AdbSwitchResult.TLS_ONLY -> AdbChannelResult.TlsOnly
            else -> AdbChannelResult.Failed()
        }
    }
}

/** 把 ADB 客户端包成契约里的通道：只暴露跑命令，不暴露钥匙与握手。 */
private class AdbShellAdapter(private val client: org.caro.receiver.core.common.adb.AdbClient) : VehicleAdbShell {
    override fun shell(command: String): String = client.shell(command)

    override fun stream(command: String, onOutput: (String) -> Unit) {
        client.streamShell(command) { chunk -> onOutput(chunk.toString(Charsets.UTF_8)) }
    }
}
