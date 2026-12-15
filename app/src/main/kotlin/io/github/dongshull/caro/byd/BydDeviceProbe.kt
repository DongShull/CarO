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
        listOf("PANORAMA_COMMON", "BODYWORK_COMMON", "PANORAMA_GET").forEach {
            Log.i(TAG, "BYDAUTO_$it granted=${app.checkSelfPermission("android.permission.BYDAUTO_$it") == android.content.pm.PackageManager.PERMISSION_GRANTED}")
        }
        listOf("gearbox.BYDAutoGearboxDevice", "panorama.BYDAutoPanoramaDevice", "bodywork.BYDAutoBodyworkDevice").forEach { name ->
            runCatching {
                val type = Class.forName("android.hardware.bydauto.$name", false, app.classLoader)
                val methods = type.methods.filter { it.declaringClass != Any::class.java }
                val listeners = methods.filter { it.name.startsWith("register") && it.name.contains("Listener") }
                Log.i(TAG, "$name register*Listener 数量=${listeners.size}，只枚举")
                listeners.forEach { Log.i(TAG, it.toString()) }
                if (name.startsWith("gearbox.")) methods.filter { it.name.contains("Parking") || it.name.contains("AutoMode") }.forEach { Log.i(TAG, "档位 API $it") }
                if (name.startsWith("panorama.")) methods.map { it.name }.distinct().chunked(12).forEach {
                    Log.i(TAG, "AVM 方法=$it")
                }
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

    private val samples = mutableSetOf<Pair<Long, Int>>()
    @Synchronized
    fun deviceData(module: Long, type: Int, size: Int) {
        if (samples.size < 32 && samples.add(module to type)) {
            Log.i(TAG, "HiCar 未解析消息 module=$module type=$type bytes=$size，导航字段待核实")
        }
    }
}
