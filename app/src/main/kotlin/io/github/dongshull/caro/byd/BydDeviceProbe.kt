package io.github.dongshull.caro.byd

import android.content.Context
import android.net.Uri
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.log.BydResults

internal object BydDeviceProbe {
    private const val TAG = "CarO-BydProbe"

    fun bluetooth(app: Context) {
        val uri = Uri.parse("content://com.byd.bluetoothprovider")
        runCatching {
            val provider = app.packageManager.resolveContentProvider(requireNotNull(uri.authority), 0)
            Log.i(TAG, "BluetoothRemoteProvider 可见=${provider != null} readPermission=${provider?.readPermission}")
            app.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val columns = cursor.columnNames.map {
                    if (it.matches(Regex("[A-Za-z_][A-Za-z_0-9]{0,47}")) && !it.contains(Regex("[A-Fa-f0-9]{12}|[0-9]{6}"))) it else "<隐藏>"
                }
                BydResults.record(app, "蓝牙名单", "BluetoothRemoteProvider 根 URI rows=${cursor.count} columns=$columns 未读取行内容")
            } ?: BydResults.record(app, "蓝牙名单", "BluetoothRemoteProvider 根 URI 返回空游标，路径或权限未确认")
        }.onFailure { BydResults.record(app, "蓝牙名单", "BluetoothRemoteProvider 根 URI 查询失败 ${it.javaClass.name}，不修改配对记录") }
    }

    fun listeners(app: Context) {
        listOf("BODYWORK_COMMON").forEach {
            Log.i(TAG, "BYDAUTO_$it granted=${app.checkSelfPermission("android.permission.BYDAUTO_$it") == android.content.pm.PackageManager.PERMISSION_GRANTED}")
        }
        listOf("gearbox.BYDAutoGearboxDevice", "bodywork.BYDAutoBodyworkDevice").forEach { name ->
            runCatching {
                val type = Class.forName("android.hardware.bydauto.$name", false, app.classLoader)
                val methods = type.methods.filter { it.declaringClass != Any::class.java }
                val listeners = methods.filter { it.name.startsWith("register") && it.name.contains("Listener") }
                Log.i(TAG, "$name register*Listener 数量=${listeners.size}，只枚举")
                listeners.forEach { Log.i(TAG, it.toString()) }
                if (name.startsWith("gearbox.")) methods.filter { it.name.contains("Parking") || it.name.contains("AutoMode") }.forEach { Log.i(TAG, "档位 API $it") }
            }.onFailure { Log.w(TAG, "$name 枚举失败 ${it.javaClass.name}: ${it.message}") }
        }
    }

    // CarPlay BydClusterBridge.baseIntent targets a specific adapter. Resolve only, never send.
    const val NAV = "AUTONAVI_STANDARD_BROADCAST_SEND"
    fun navigation(app: Context) {
        val hud = android.content.ComponentName("com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService")
        val gateway = runCatching { app.packageManager.getServiceInfo(hud, 0).enabled }.getOrDefault(false)
        BydResults.record(app, "HUD", "SOME/IP 服务可见且启用=$gateway，CAN 协议未确认，未发送")
        for (pkg in listOf("com.example.amapservice", "com.byd.amapservice")) {
            runCatching {
                val receivers = app.packageManager.queryBroadcastReceivers(android.content.Intent(NAV).setPackage(pkg), 0)
                BydResults.record(app, pkg, "静态接收者=${receivers.size}，动态接收和 HiCar 格式未确认")
            }.onFailure { Log.w(TAG, "导航 $pkg 探测失败 ${it.javaClass.name}") }
        }
    }

    private val sampleCounts = mutableMapOf<Pair<Long, Int>, Int>()

    /** 记录全部控制/设备通道原始报文，源头绝不自行脱敏（脱敏统一由诊断页「眼睛」开关控制）。 */
    @Synchronized
    fun deviceData(module: Long, type: Int, data: ByteArray, tagLabel: String = "未解析消息", replyPayload: String? = null) {
        val key = module to type
        val count = (sampleCounts[key] ?: 0) + 1
        sampleCounts[key] = count
        if (count > 50 && count % 10 != 0) return
        val preview = previewPayload(data)
        val replyPart = if (replyPayload != null) " -> REPLY payload=$replyPayload" else ""
        Log.i(TAG, "HiCar [$tagLabel] RECV module=$module type=$type bytes=${data.size} (#$count) payload=$preview$replyPart")
    }

    internal fun previewPayload(data: ByteArray): String {
        if (data.isEmpty()) return "<空>"
        val text = data.toString(Charsets.UTF_8)
        val nonPrintable = text.count { it.code < 0x20 && it != '\r' && it != '\n' && it != '\t' || it == '\uFFFD' }
        if (nonPrintable * 5 > text.length) {
            val head = data.take(24).joinToString("") { "%02x".format(it) }
            return "<二进制:${data.size}字节 hex=$head${if (data.size > 24) "…" else ""}>"
        }
        val clean = text
            .replace(Regex("""[\r\n\t]+"""), " ")
            .replace(Regex("""[\u0000-\u001F\u007F]"""), "?")
        return if (clean.length > 500) clean.take(500) + "…" else clean
    }
}
