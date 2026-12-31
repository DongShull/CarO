package org.caro.receiver.platform.vehicleui

import android.content.Context
import org.caro.receiver.platform.log.Log
import org.caro.receiver.vehicle.api.AdbChannelResult
import org.caro.receiver.vehicle.api.VehicleAdbConnection
import org.caro.receiver.wifi.AdbSwitchResult
import org.caro.receiver.wifi.LocalAdbChannel
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.concurrent.Executors

/**
 * 通过本机网络 ADB 启用/补齐本应用无障碍服务（通用底座能力；日志 tag 由车型插件按历史契约传入）。
 * 逻辑与原实现保持一致：保留已有其他无障碍服务条目、先移除同名旧条目再追加，回读 CARO_A11Y_OK。
 */
object AdbAccessibilityEnabler {
    private val SAFE_COMPONENT = Regex("^[A-Za-z0-9._/$]+$")
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarO-AdbA11y").apply { isDaemon = true }
    }

    fun enableAccessibilityService(
        context: Context,
        componentName: String,
        ask: Boolean,
        logTag: String,
        onComplete: (AdbSwitchResult) -> Unit,
    ) {
        val app = context.applicationContext ?: context
        worker.execute {
            val outcome = try {
                LocalAdbChannel.shared(app).run(
                    ask = ask,
                    onAuthorizationRequested = { Log.i(logTag, "已向车机发起 ADB 授权请求，等待车主点击「允许」") },
                ) { client -> updateAccessibility(client, componentName, logTag) }
            } catch (e: GeneralSecurityException) {
                Log.w(logTag, "读取 ADB 钥匙失败：${(e.cause ?: e).javaClass.simpleName}")
                AdbChannelResult.Failed()
            } catch (e: IOException) {
                Log.w(logTag, "本地 ADB 执行异常：${e.javaClass.simpleName}")
                AdbChannelResult.Failed()
            }
            val result = when (outcome) {
                is AdbChannelResult.Ok -> outcome.value
                AdbChannelResult.AdbOff -> AdbSwitchResult.ADB_OFF
                AdbChannelResult.NotApproved -> AdbSwitchResult.NOT_APPROVED
                AdbChannelResult.TlsOnly -> AdbSwitchResult.TLS_ONLY
                is AdbChannelResult.Failed -> AdbSwitchResult.FAILED
            }
            onComplete(result)
        }
    }

    private fun updateAccessibility(client: VehicleAdbConnection, componentName: String, logTag: String): AdbSwitchResult {
        val current = client.shell("settings get secure enabled_accessibility_services").trim()
        val existing = current
            .takeUnless { it.isEmpty() || it == "null" }
            ?.split(':')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && SAFE_COMPONENT.matches(it) }
            ?.toMutableList()
            ?: mutableListOf()
        val targetComp = android.content.ComponentName.unflattenFromString(componentName)
        val matchesTarget: (String) -> Boolean = { entry ->
            entry.equals(componentName, ignoreCase = true) ||
                (targetComp != null && android.content.ComponentName.unflattenFromString(entry) == targetComp)
        }
        if (existing.any(matchesTarget)) {
            val without = existing.filterNot(matchesTarget).joinToString(":")
            if (without.isEmpty()) {
                client.shell("settings delete secure enabled_accessibility_services")
            } else {
                client.shell("settings put secure enabled_accessibility_services '$without'")
            }
            runCatching { Thread.sleep(1_000L) }
            existing.removeAll(matchesTarget)
            existing.add(componentName)
        } else {
            existing.add(componentName)
        }
        val merged = existing.distinct().joinToString(":")
        val out = client.shell(
            "settings put secure enabled_accessibility_services '$merged' && " +
                "settings put secure accessibility_enabled 1 && echo CARO_A11Y_OK",
        )
        val ok = out.contains("CARO_A11Y_OK")
        Log.i(logTag, "ADB 启用方向盘按键无障碍服务（$componentName）：${if (ok) "成功" else "失败（${out.trim()}）"}")
        return if (ok) AdbSwitchResult.DONE else AdbSwitchResult.FAILED
    }
}
