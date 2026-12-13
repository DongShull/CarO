package io.github.dongshull.caro.connection

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.core.common.adb.AdbClient
import io.github.dongshull.caro.core.common.identity.BluetoothAddress
import io.github.dongshull.caro.platform.bluetooth.BluetoothStatus
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.wifi.LocalAdbRunner
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/** 只读本机适配器地址。每个来源独立失败，日志只记录来源和结果。 */
internal object HostBluetoothAddress {
    private const val TAG = "CarO-BtAddress"
    private const val MAX_FILE_BYTES = 32 * 1024
    private val probe = BluetoothAddressProbe(SystemClock::elapsedRealtime, 60_000) { source, result ->
        Log.i(TAG, "$source：$result")
    }

    private val getProperty by lazy { runCatching { findPropertyReader() } }

    @SuppressLint("PrivateApi")
    private fun findPropertyReader() =
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)

    fun read(context: Context): String? {
        val app = context.applicationContext ?: context
        val canConnect = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        return probe.read(canConnect) { paths(app, canConnect) }
    }

    private fun paths(app: Context, canConnect: Boolean) = sequence {
        val adapter = lazy { BluetoothStatus.adapter(app) }
        fun requireConnect() {
            if (!canConnect) throw SecurityException("BLUETOOTH_CONNECT")
        }
        yield(BluetoothAddressProbe.Path("BluetoothAdapter.getAddress") {
            requireConnect()
            adapter.value?.let { readAdapterAddress(it) }
        })
        yield(BluetoothAddressProbe.Path("反射 BluetoothAdapter.getAddress") {
            requireConnect()
            adapter.value?.let { addressMethod(it) }
        })
        yield(BluetoothAddressProbe.Path("反射 IBluetooth.getAddress") {
            requireConnect()
            val service = adapter.value?.let {
                it.javaClass.getDeclaredField("mService").apply { isAccessible = true }.get(it)
            }
            service?.let(::addressMethod)
        })
        yield(BluetoothAddressProbe.Path("Settings.Secure.bluetooth_address") {
            Settings.Secure.getString(app.contentResolver, "bluetooth_address")
        })
        for (key in BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS) {
            yield(BluetoothAddressProbe.Path("系统属性 $key") { property(key) })
        }
        for (file in listOf("/sys/class/bluetooth/hci0/address", "/sys/devices/virtual/bluetooth/hci0/address")) {
            yield(BluetoothAddressProbe.Path(file) { readSmallFile(File(file)).toString(Charsets.US_ASCII).trim() })
        }
        yield(BluetoothAddressProbe.Path("系统属性 ro.bt.bdaddr_path 指向的地址文件") {
            val file = property("ro.bt.bdaddr_path")?.trim()?.takeIf { it.startsWith("/") }?.let(::File)
            file?.let {
                val bytes = readSmallFile(it)
                // 只有明确的文本地址或恰好六字节的独立地址记录才可用于配对身份。
                if (bytes.size == 6 && bytes.any { (it.toInt() and 0xff) !in 32..126 }) {
                    BluetoothAddress.format(bytes)
                } else bytes.toString(Charsets.US_ASCII).trim()
            }
        })
        for (file in listOf("/data/misc/bluedroid/bt_config.conf", "/data/misc/bluetooth/bt_config.conf")) {
            yield(BluetoothAddressProbe.Path("$file [Adapter]") {
                BluetoothAddressParsers.adapterConfig(readSmallFile(File(file), allowPrefix = true).toString(Charsets.UTF_8))
            })
        }
        yield(BluetoothAddressProbe.Path("本机已授权 ADB bluetooth_manager") { readAuthorizedAdb(app) })
    }

    // 权限在每个适配器探针开始前检查；ROM 仍可能只返回占位地址。
    @SuppressLint("HardwareIds", "MissingPermission")
    private fun readAdapterAddress(adapter: android.bluetooth.BluetoothAdapter): String? = adapter.address

    private fun addressMethod(target: Any): String? =
        target.javaClass.getMethod("getAddress").apply { isAccessible = true }.invoke(target) as? String

    private fun property(key: String): String? = getProperty.getOrThrow().invoke(null, key) as? String

    private fun readSmallFile(file: File, allowPrefix: Boolean = false): ByteArray {
        if (!file.isFile) return ByteArray(0)
        return file.inputStream().buffered().use { input ->
            val bytes = ByteArray(MAX_FILE_BYTES + 1)
            var size = 0
            while (size < bytes.size) {
                val count = input.read(bytes, size, bytes.size - size)
                if (count <= 0) break
                size += count
            }
            if (size > MAX_FILE_BYTES) {
                if (!allowPrefix) throw IOException("地址文件过大")
                // 配置头位于文件开头，截断的最后一行不能参与解析。
                size = bytes.indexOfLast { it == '\n'.code.toByte() }.coerceAtLeast(0)
            }
            bytes.copyOf(size)
        }
    }

    private fun readAuthorizedAdb(app: Context): String? {
        val keys = LocalAdbRunner.loadExistingKeys(app) ?: return null
        return Socket().use { socket ->
            socket.connect(InetSocketAddress(LocalAdbRunner.LOCALHOST, LocalAdbRunner.PORT), 500)
            socket.soTimeout = 1_000
            val client = AdbClient(socket.getInputStream().buffered(), socket.getOutputStream(), keys, LocalAdbRunner.KEY_COMMENT)
            val access = client.connect(mayAsk = false)
            if (access != AdbClient.Access.READY) {
                Log.i(TAG, "本机 ADB 授权状态：$access")
                return null
            }
            BluetoothAddressParsers.managerDump(client.shell("dumpsys -t 2 bluetooth_manager"))
        }
    }
}

/** 只接受明确属于本机的字段，避免误把已配对手机的地址当成本机地址。 */
internal object BluetoothAddressParsers {
    private val configAddress = Regex("""^Address\s*=\s*(\S+)\s*$""", RegexOption.IGNORE_CASE)
    private val dumpAddress = Regex("""^Address\s*:\s*(\S+)\s*$""", RegexOption.IGNORE_CASE)

    fun adapterConfig(config: String): String? {
        var adapter = false
        for (line in config.lineSequence().map(String::trim)) {
            if (line.startsWith('[')) adapter = line.equals("[Adapter]", ignoreCase = true)
            if (adapter) configAddress.matchEntire(line)?.let { return it.groupValues[1] }
        }
        return null
    }

    fun managerDump(dump: String): String? {
        val status = dump.lineSequence().map(String::trim)
            .dropWhile { !it.equals("Bluetooth Status", ignoreCase = true) && !it.equals("Bluetooth Status:", ignoreCase = true) }
            .drop(1)
            .dropWhile(String::isBlank)
            .takeWhile(String::isNotBlank)
        return status.firstNotNullOfOrNull { dumpAddress.matchEntire(it)?.groupValues?.get(1) }
    }
}
