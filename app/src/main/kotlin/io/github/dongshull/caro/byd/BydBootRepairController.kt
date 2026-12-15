package io.github.dongshull.caro.byd

import android.content.Context
import io.github.dongshull.caro.core.common.adb.AdbClient
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.log.BydResults
import io.github.dongshull.caro.wifi.AdbSwitchResult
import io.github.dongshull.caro.wifi.LocalAdbRunner
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.util.concurrent.Executors

/**
 * 比亚迪 / 车机通用一键本地网络 ADB 授权修复（复用本应用唯一的 `127.0.0.1:5555` RSA 钥匙，HiCar + CarPlay 通用）：
 * - 借鉴 DiPlay 的 `BydBootStartRepair` + `UsbPermissionSetup` + `VpnPreConsent` + `CarHotspotSetup` 机制；
 * - 一键补齐后台运行白名单（`RUN_ANY_IN_BACKGROUND` / `RUN_IN_BACKGROUND` / `deviceidle whitelist`）及悬浮窗、免弹窗 VPN；
 * - 同时提供方向盘按键无障碍服务的一键 ADB 启用与防卡死重建能力；
 * - 仅在用户主动点击按钮时才允许车机弹 ADB 授权窗，后台恢复绝不打扰用户。
 */
internal object BydBootRepairController {
    private const val TAG = "CarO-BydRepair"
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarO-BydRepair").apply { isDaemon = true }
    }

    data class ItemResult(val label: String, val ok: Boolean, val detail: String = "")
    fun checkAccess(app: Context, ask: Boolean, done: () -> Unit = {}) {
        worker.execute {
            val access = runWithAdb(app, ask) { client ->
                runCatching {
                    val dump = client.shell("dumpsys package com.byd.bluetoothcall")
                    val actions = Regex("""Action:\s*"([A-Za-z0-9_.]+)"""").findAll(dump)
                        .map { it.groupValues[1] }.toSet()
                    val matches = actions.filter { it.substringAfterLast('.') == "DIAL_HANGUP" }
                    Log.i(TAG, "bluetoothcall dumpsys actions=${actions.size} DIAL_HANGUP=$matches")
                    matches.forEach { BydBroadcastProbe.register(app, it) }
                }.onFailure { Log.w(TAG, "挂断清单探测失败 ${it.javaClass.name}") }
                // DiPlay BydAmapAdapter and DILINK4_CLUSTER: verify service and display before any mode change.
                runCatching {
                    val service = client.shell("service check AutoContainer").trim()
                    val display = client.shell("dumpsys display | grep -F fission_bg_xdjaVirtualSurface")
                    val size = Regex("""(1920|1280)\s*x\s*(720|480)""").find(display)?.value
                    val present = service.endsWith(": found")
                    BydResults.record(app, "仪表投屏", "AutoContainer=$present，显示面=${size ?: "未核实"}，未切换模式")
                }.onFailure { BydResults.record(app, "仪表投屏", "探测异常 ${it.javaClass.name}") }
                runCatching {
                    val dump = client.shell("dumpsys package com.byd.autovoice")
                    val actions = Regex("""Action:\s*"([A-Za-z0-9_.]+)"""").findAll(dump)
                        .map { it.groupValues[1] }.filter { it.contains("AUTOVOICE", ignoreCase = true) }.toSet()
                    Log.i(TAG, "AUTOVOICE 固件清单命中=$actions，只记录广播")
                    actions.forEach { BydBroadcastProbe.register(app, it) }
                }.onFailure { Log.w(TAG, "AUTOVOICE 清单探测失败 ${it.javaClass.name}") }
                runCatching {
                    val apk = app.applicationInfo.sourceDir
                    require(apk.none { it == '\'' })
                    val output = client.shell("CLASSPATH='$apk' app_process /system/bin ${BydPanoramaProbeMain::class.java.name}")
                    val answer = output.lineSequence().firstOrNull { it.startsWith("AVM ") }
                    BydResults.record(app, "全景 shell", "shell 全景只读探针 ${answer ?: "无有效返回"}")
                }.onFailure { BydResults.record(app, "全景 shell", "shell 全景探测失败 ${it.javaClass.name}") }
                RepairReport(AdbSwitchResult.READY)
            }.access
            if (access != AdbSwitchResult.READY) {
                BydResults.record(app, "仪表投屏", "未探测 ADB=$access")
                BydResults.record(app, "全景 shell", "未探测 ADB=$access")
            }
            if (access != AdbSwitchResult.READY) Log.i(TAG, "跳过挂断清单探测 ADB=$access")
            val result = when (access) {
                AdbSwitchResult.READY -> "已授权"
                AdbSwitchResult.ADB_OFF -> "本机 5555 端口不可达，请开启网络调试"
                AdbSwitchResult.NOT_APPROVED -> "未授权，请点击检查并允许"
                AdbSwitchResult.TLS_ONLY -> "仅支持 TLS，当前连接不可用"
                else -> "检查失败 $access"
            }
            BydResults.record(app, "本机 ADB", "${if (ask) "手动检查" else "启动静默检查"} · $result")
            android.os.Handler(app.mainLooper).post { done() }
        }
    }


    data class RepairReport(
        val access: AdbSwitchResult,
        val items: List<ItemResult> = emptyList(),
        val detail: String = "",
    ) {
        val allOk: Boolean get() = access == AdbSwitchResult.DONE && items.isNotEmpty() && items.all { it.ok }
    }

    /** 供本地网络 ADB 未开启时复制给电脑执行的一行手动命令。 */
    fun manualShellCommand(packageName: String): String =
        "adb shell \"appops set $packageName RUN_ANY_IN_BACKGROUND allow; " +
            "appops set $packageName RUN_IN_BACKGROUND allow; " +
            "cmd deviceidle whitelist +$packageName; " +
            "appops set $packageName SYSTEM_ALERT_WINDOW allow; " +
            "appops set $packageName ACTIVATE_VPN allow\""

    /** 异步执行一键后台保活与系统权限 ADB 修复（允许车机弹一次授权确认框）。 */
    fun runRepair(context: Context, onComplete: (RepairReport) -> Unit) {
        val app = context.applicationContext
        val pkg = app.packageName
        worker.execute {
            val report = runWithAdb(app, ask = true) { client ->
                val results = mutableListOf<ItemResult>()
                results += applyAppOp(client, pkg, "RUN_ANY_IN_BACKGROUND", "后台不限运行")
                results += applyAppOp(client, pkg, "RUN_IN_BACKGROUND", "允许后台运行")
                results += applyDozeWhitelist(client, pkg)
                results += applyAppOp(client, pkg, "SYSTEM_ALERT_WINDOW", "悬浮窗权限")
                results += applyAppOp(client, pkg, "ACTIVATE_VPN", "有线 VPN 免弹窗")
                val okCount = results.count { it.ok }
                val summary = results.joinToString(" · ") { "${if (it.ok) "✓" else "✗"}${it.label}" }
                Log.i(TAG, "一键 ADB 授权修复完成（$okCount/${results.size}）：$summary")
                RepairReport(AdbSwitchResult.DONE, results, summary)
            }
            BydResults.record(app, "开机修复", "本机 ADB ${report.access} ${report.detail}")
            onComplete(report)
        }
    }

    /**
     * 经本地网络 ADB 启用方向盘按键无障碍服务（不覆盖其他已开启的无障碍服务）。
     * 若服务已在列表中但系统未绑定（常见于比亚迪强杀后标志为崩溃），先移除 1 秒再重新写回以触发系统重绑。
     */
    fun enableAccessibilityService(
        context: Context,
        componentName: String,
        ask: Boolean,
        onComplete: (AdbSwitchResult) -> Unit,
    ) {
        val app = context.applicationContext
        worker.execute {
            val report = runWithAdb(app, ask = ask) { client ->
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
                Log.i(TAG, "ADB 启用方向盘按键无障碍服务（$componentName）：${if (ok) "成功" else "失败（${out.trim()}）"}")
                RepairReport(if (ok) AdbSwitchResult.DONE else AdbSwitchResult.FAILED)
            }
            onComplete(report.access)
        }
    }

    internal fun appOpAllowed(output: String, op: String): Boolean {
        val modes = Regex("""(?:^|\s)${Regex.escape(op)}:\s*([a-zA-Z_]+)""")
            .findAll(output).map { it.groupValues[1] }.toList()
        return modes.isNotEmpty() && modes.all { it == "allow" }
    }

    private fun applyAppOp(client: AdbClient, pkg: String, op: String, label: String): ItemResult {
        val setOut = client.shell("appops set $pkg $op allow; echo EXIT:\$?").trim()
        val getOut = client.shell("appops get $pkg $op").trim()
        val ok = setOut.lines().lastOrNull() == "EXIT:0" && appOpAllowed(getOut, op)
        Log.i(TAG, "本机 ADB $op set=${setOut.take(120)} get=${getOut.take(180)} 核验=$ok")
        return ItemResult(label, ok, getOut.lineSequence().firstOrNull().orEmpty())
    }

    private fun applyDozeWhitelist(client: AdbClient, pkg: String): ItemResult {
        client.shell("cmd deviceidle whitelist +$pkg")
        val check = client.shell("dumpsys deviceidle whitelist")
        val ok = check.lineSequence().any { line ->
            val trimmed = line.trim()
            (trimmed.startsWith("system,") || trimmed.startsWith("system-excidle,") || trimmed.startsWith("user,")) &&
                trimmed.contains(",$pkg,")
        }
        Log.i(TAG, "本机 ADB 省电白名单回读=$ok")
        return ItemResult("省电白名单", ok)
    }

    internal fun runWithAdb(app: Context, ask: Boolean, block: (AdbClient) -> RepairReport): RepairReport {
        val keys = try {
            LocalAdbRunner.loadKeys(app)
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "读取 ADB 钥匙失败：${e.javaClass.simpleName}")
            return RepairReport(AdbSwitchResult.FAILED)
        } catch (e: IOException) {
            Log.w(TAG, "读取 ADB 钥匙失败：${e.javaClass.simpleName}")
            return RepairReport(AdbSwitchResult.FAILED)
        }
        if (!ask) return once(keys, mayAsk = false, handshakeMillis = LocalAdbRunner.HANDSHAKE_TIMEOUT_MS, block = block)
        val prompt = openSocket() ?: return RepairReport(AdbSwitchResult.ADB_OFF)
        try {
            val first = executeOn(prompt, keys, mayAsk = true, handshakeMillis = LocalAdbRunner.OFFER_WAIT_MS, block = block)
            if (first.access != AdbSwitchResult.NOT_APPROVED) return first
            Log.i(TAG, "已向车机发起 ADB 授权请求，等待车主点击「允许」")
            val deadline = System.currentTimeMillis() + LocalAdbRunner.APPROVAL_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(LocalAdbRunner.APPROVAL_POLL_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return RepairReport(AdbSwitchResult.FAILED)
                }
                val poll = once(keys, mayAsk = false, handshakeMillis = LocalAdbRunner.HANDSHAKE_TIMEOUT_MS, block = block)
                if (poll.access != AdbSwitchResult.NOT_APPROVED) return poll
            }
            return RepairReport(AdbSwitchResult.NOT_APPROVED)
        } finally {
            runCatching { prompt.close() }
        }
    }

    private fun once(
        keys: KeyPair,
        mayAsk: Boolean,
        handshakeMillis: Int,
        block: (AdbClient) -> RepairReport,
    ): RepairReport {
        val socket = openSocket() ?: return RepairReport(AdbSwitchResult.ADB_OFF)
        return socket.use { executeOn(it, keys, mayAsk, handshakeMillis, block) }
    }

    private fun openSocket(): Socket? {
        val socket = Socket()
        return try {
            socket.connect(
                InetSocketAddress(InetAddress.getByName(LocalAdbRunner.LOCALHOST), LocalAdbRunner.PORT),
                LocalAdbRunner.CONNECT_TIMEOUT_MS,
            )
            socket
        } catch (_: IOException) {
            runCatching { socket.close() }
            null
        }
    }

    private fun executeOn(
        socket: Socket,
        keys: KeyPair,
        mayAsk: Boolean,
        handshakeMillis: Int,
        block: (AdbClient) -> RepairReport,
    ): RepairReport = try {
        socket.tcpNoDelay = true
        socket.soTimeout = handshakeMillis
        val client = AdbClient(BufferedInputStream(socket.getInputStream()), socket.getOutputStream(), keys, LocalAdbRunner.KEY_COMMENT)
        when (client.connect(mayAsk)) {
            AdbClient.Access.READY -> {
                socket.soTimeout = LocalAdbRunner.COMMAND_TIMEOUT_MS
                block(client)
            }
            AdbClient.Access.NOT_APPROVED -> RepairReport(AdbSwitchResult.NOT_APPROVED)
            AdbClient.Access.TLS_ONLY -> RepairReport(AdbSwitchResult.TLS_ONLY)
            AdbClient.Access.FAILED -> RepairReport(AdbSwitchResult.FAILED)
        }
    } catch (e: IOException) {
        Log.w(TAG, "本地 ADB 执行异常：${e.javaClass.simpleName}")
        RepairReport(AdbSwitchResult.FAILED)
    }

    private val SAFE_COMPONENT = Regex("^[A-Za-z0-9._/$]+$")
}
