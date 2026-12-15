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
    private val phoneNumberPattern = Regex("""(?<!\d)\d{7,}(?!\d)""")

    @Synchronized
    fun deviceData(module: Long, type: Int, data: ByteArray, tagLabel: String = "未解析消息") {
        val key = module to type
        val count = (sampleCounts[key] ?: 0) + 1
        if (count > 5) return
        sampleCounts[key] = count
        val preview = previewPayload(type, data)
        Log.i(TAG, "HiCar $tagLabel module=$module type=$type bytes=${data.size} (#$count) preview=$preview")
    }

    internal fun previewPayload(type: Int, data: ByteArray): String {
        if (type == 516) return "<516通话元数据已脱敏:${data.size}字节>"
        if (data.isEmpty()) return "<空>"
        val text = data.toString(Charsets.UTF_8)
            .replace(Regex("""[\r\n\t]+"""), " ")
            .replace(Regex("""[\u0000-\u001F\u007F]"""), "?")
        val masked = phoneNumberPattern.replace(text, "<数字已脱敏>")
        return if (masked.length > 200) masked.take(200) + "…" else masked
    }
}
