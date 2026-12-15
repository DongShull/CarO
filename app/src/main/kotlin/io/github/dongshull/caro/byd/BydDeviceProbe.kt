package io.github.dongshull.caro.byd

import android.content.Context
import android.net.Uri
import io.github.dongshull.caro.platform.log.Log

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
                Log.i(TAG, "BluetoothRemoteProvider 根 URI rows=${cursor.count} columns=$columns 未读取行内容")
            } ?: Log.w(TAG, "BluetoothRemoteProvider 根 URI 返回空游标，路径或权限未确认")
        }.onFailure { Log.w(TAG, "BluetoothRemoteProvider 根 URI 查询失败 ${it.javaClass.name}，不修改配对记录") }
    }
}
