package org.caro.receiver.connection

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import org.caro.receiver.adb.DeviceAdbReadMain
import org.caro.receiver.platform.adb.AdbClient
import org.caro.receiver.core.common.identity.BluetoothAddress
import org.caro.receiver.platform.bluetooth.BluetoothStatus
import org.caro.receiver.platform.log.LocalAdbIdentity
import org.caro.receiver.platform.log.Log
import org.caro.receiver.wifi.LocalAdbRunner
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 只读本机适配器地址。每个来源独立失败，日志只记录来源和结果。 */
object HostBluetoothAddress {
    private const val TAG = "CarO-BtAddress"
    private const val MAX_FILE_BYTES = 32 * 1024
    private const val ROUTE_TIMEOUT_MS = 300L
    private const val TOTAL_TIMEOUT_MS = 2_000L

    /** 磁盘缓存的地址有效期：车机蓝牙地址是出厂值基本不变；超期视为不可信重新探测。 */
    private const val CACHE_TTL_MS = 30L * 24 * 60 * 60 * 1000

    /**
     * 本机 ADB 授权弹窗的最小重复间隔：只在车主主动开始无线连接时发起。实机（vivo）弹窗只停留十几秒、
     * 错过即自动关闭，所以失败后两分钟即可再试；授权成功进入已验证缓存后不再弹。
     */
    private const val ADB_ASK_MIN_INTERVAL_MS = 2L * 60 * 1000

    /** 等车主在车机屏幕上点「允许调试」的窗口：人手操作，给足时间。 */
    private const val ADB_ASK_TIMEOUT_MS = 30_000

    private val routeExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "CarO-BtRouteProbe").apply { isDaemon = true }
    }
    private val probe = BluetoothAddressProbe(SystemClock::elapsedRealtime, 60_000) { source, result ->
        Log.i(TAG, "$source：$result")
    }

    private val getProperty by lazy { runCatching { findPropertyReader() } }

    @SuppressLint("PrivateApi")
    private fun findPropertyReader() =
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)

    private val scheduled = java.util.concurrent.atomic.AtomicBoolean()

    /**
     * 读取车机蓝牙 MAC。[mayAskLocalAdb] 仅在车主主动开始的无线连接路径传真：全部探测路都拿不到地址时，
     * 向本机 adbd 发起一次授权请求（车机屏幕弹「允许调试吗」，车主点一次即可），授权后 dumpsys/settings
     * 等特权路立即给出真实地址。后台复核一律不弹框（开车安全）。
     */
    fun read(context: Context, mayAskLocalAdb: Boolean = false): String? {
        val app = context.applicationContext ?: context
        val canConnect = canConnectBluetooth(app)
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            val snapshot = probe.snapshot()
            if (!snapshot.isVerified && scheduled.compareAndSet(false, true)) {
                routeExecutor.execute {
                    try {
                        persistVerified(app) { probe.read(canConnect) { paths(app, canConnect) } }
                    } finally {
                        scheduled.set(false)
                    }
                }
            }
            return snapshot.address
        }
        val address = persistVerified(app) { probe.read(canConnect) { paths(app, canConnect) } }
        if (address != null) return address
        if (mayAskLocalAdb && askAllowed(app) && ensureLocalAdbApproval(app)) {
            val retried = persistVerified(app) {
                probe.refresh(canConnect, "本机ADB授权后复测蓝牙MAC") { paths(app, canConnect) }.address
            }
            if (retried != null) return retried
        }
        return address
    }

    /** 后台异步复核蓝牙 MAC（蓝牙状态变化或缓存超 5 分钟时调用）；T2 差异绝不推翻已验证缓存；不弹授权框。 */
    fun refresh(context: Context, reason: String): BluetoothProbeSnapshot {
        val app = context.applicationContext ?: context
        val canConnect = canConnectBluetooth(app)
        return probe.refresh(canConnect, reason) { paths(app, canConnect) }.also { persistVerifiedIfAny(app) }
    }

    /** 探测出已验证地址就落盘，下次冷启动全部活路被锁死时靠它兜底（见 rawPaths 的磁盘缓存路）。 */
    private inline fun persistVerified(app: Context, probeOnce: () -> String?): String? {
        val address = probeOnce()
        persistVerifiedIfAny(app)
        return address
    }

    private fun persistVerifiedIfAny(app: Context) {
        val snapshot = probe.snapshot()
        if (snapshot.isVerified) writeAddressCache(app, snapshot.address!!)
    }

    private fun askAllowed(app: Context): Boolean {
        val prefs = app.getSharedPreferences("caro_bt_probe", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("adb_ask_at", 0L) < ADB_ASK_MIN_INTERVAL_MS) return false
        prefs.edit().putLong("adb_ask_at", now).apply()
        return true
    }

    /**
     * 向本机 adbd 请求一次授权：车机屏幕会弹「允许调试吗（CarO）」。返回是否授权成功。
     * 与 [readAuthorizedAdb] 的区别：等待窗口按人手点框给 30 秒，而不是探测路的 1.2 秒。
     */
    private fun ensureLocalAdbApproval(app: Context): Boolean {
        val keys = LocalAdbRunner.loadExistingKeys(app)
            ?: runCatching { LocalAdbIdentity.load(app, create = true) }.getOrNull()
            ?: return false
        val deadlineExpired = AtomicBoolean(false)
        return try {
            Socket().use { socket ->
                val timer = Timer("CarO-BtAdbAsk", true)
                try {
                    timer.schedule(object : TimerTask() {
                        override fun run() {
                            deadlineExpired.set(true)
                            runCatching { socket.close() }
                        }
                    }, (ADB_ASK_TIMEOUT_MS + 2_000).toLong())
                    socket.connect(InetSocketAddress(LocalAdbRunner.LOCALHOST, LocalAdbRunner.PORT), ADB_ASK_TIMEOUT_MS)
                    socket.soTimeout = ADB_ASK_TIMEOUT_MS
                    val client = AdbClient(socket.getInputStream().buffered(), socket.getOutputStream(), keys, LocalAdbRunner.KEY_COMMENT)
                    val access = client.connect(mayAsk = true)
                    Log.i(TAG, "本机ADB授权请求结果：$access${if (deadlineExpired.get()) "（窗口超时）" else ""}")
                    access == AdbClient.Access.READY
                } finally {
                    timer.cancel()
                }
            }
        } catch (e: IOException) {
            Log.i(TAG, "本机ADB授权请求失败：${e.javaClass.simpleName}")
            false
        }
    }

    private fun cacheFile(app: Context) = File(app.noBackupFilesDir, "bt_address_cache.txt")

    /** 只信 30 天内验证过的记录；格式不对、过期一律当没有。 */
    private fun readAddressCache(app: Context): String? {
        val file = cacheFile(app)
        if (!file.isFile) return null
        return runCatching {
            val lines = file.readLines()
            val address = BluetoothAddressPolicy.normalize(lines.getOrNull(0)) ?: return null
            val at = lines.getOrNull(1)?.toLongOrNull() ?: return null
            if (System.currentTimeMillis() - at > CACHE_TTL_MS) return null
            address
        }.getOrNull()
    }

    /** 车机存储写入次数有限：内容没变就不重写。 */
    private fun writeAddressCache(app: Context, address: String) {
        val file = cacheFile(app)
        val existing = if (file.isFile) runCatching { file.readLines().firstOrNull() }.getOrNull() else null
        if (BluetoothAddressPolicy.normalize(existing) == address) return
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText("$address\n${System.currentTimeMillis()}\n")
            Log.i(TAG, "蓝牙 MAC 已落盘缓存（下次冷启动兜底）")
        }
    }

    fun snapshot(): BluetoothProbeSnapshot = probe.snapshot()

    fun needsBackgroundRefresh(): Boolean = probe.needsBackgroundRefresh()

    private fun canConnectBluetooth(app: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun paths(app: Context, canConnect: Boolean): Sequence<BluetoothAddressProbe.Path> {
        val deadline = SystemClock.elapsedRealtime() + TOTAL_TIMEOUT_MS
        return rawPaths(app, canConnect).map { path ->
            BluetoothAddressProbe.Path(path.source, path.evidence) {
                val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                val budget = remaining.coerceAtMost(ROUTE_TIMEOUT_MS)
                if (budget <= 0L) throw SocketTimeoutException("总探测超时")
                val future = routeExecutor.submit(Callable { path.read() })
                try {
                    future.get(budget, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    future.cancel(true)
                    throw SocketTimeoutException("单路超过 ${budget}ms")
                } catch (e: java.util.concurrent.ExecutionException) {
                    val cause = e.cause
                    if (cause is Exception) throw cause
                    if (cause is LinkageError) throw cause
                    throw RuntimeException(cause)
                }
            }
        }
    }

    private fun rawPaths(app: Context, canConnect: Boolean) = sequence {
        val adapter = lazy { BluetoothStatus.adapter(app) }
        // 磁盘缓存兜底路：vivo/BYD10 一类把属性、sysfs、设置表全锁死的系统上，全部活路失败时
        // 用「曾验证过」的落盘地址顶上（T0 权重，但被任何新鲜权威来源裁决）。
        yield(BluetoothAddressProbe.Path("磁盘缓存（曾验证兜底）", BluetoothEvidence.CACHE) { readAddressCache(app) })
        val shell = lazy { readAuthorizedAdb(app) }
        fun shellOutput(command: ShellQuery): String? = shell.value[command]?.getOrThrow()
        fun requireConnect() {
            if (!canConnect) throw SecurityException("BLUETOOTH_CONNECT")
        }
        yield(BluetoothAddressProbe.Path("BluetoothAdapter.getAddress", BluetoothEvidence.ADAPTER) {
            requireConnect()
            adapter.value?.let { readAdapterAddress(it) }
        })
        yield(BluetoothAddressProbe.Path("反射 IBluetooth.getAddress", BluetoothEvidence.REFLECTION) {
            requireConnect()
            val service = adapter.value?.let {
                it.javaClass.getDeclaredField("mService").apply { isAccessible = true }.get(it)
            }
            service?.let(::addressMethod)
        })
        yield(BluetoothAddressProbe.Path("Settings.Secure.bluetooth_address", BluetoothEvidence.SECURE) {
            Settings.Secure.getString(app.contentResolver, "bluetooth_address")
        })
        for (key in BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS) {
            yield(BluetoothAddressProbe.Path("系统属性 $key", BluetoothEvidence.PROPERTY) {
                val raw = property(key)
                if (key == "xgimi.wireless.btinfo") raw?.let(BluetoothAddressParsers::embeddedAddress) else raw
            })
        }
        for (file in listOf("/sys/class/bluetooth/hci0/address", "/sys/devices/virtual/bluetooth/hci0/address")) {
            yield(BluetoothAddressProbe.Path(file, BluetoothEvidence.SYSFS) { readSmallFile(File(file)).toString(Charsets.US_ASCII).trim() })
        }
        yield(BluetoothAddressProbe.Path("静态地址文件 ro.bt.bdaddr_path", BluetoothEvidence.STATIC_FILE) {
            val file = property("ro.bt.bdaddr_path")?.trim()?.takeIf { it.startsWith("/") }?.let(::File)
            file?.let {
                val bytes = readSmallFile(it)
                // 只有明确的文本地址或恰好六字节的独立地址记录才可用于比对，归入 T2 静态文件永不单独定案。
                if (bytes.size == 6 && bytes.any { (it.toInt() and 0xff) !in 32..126 }) {
                    BluetoothAddress.format(bytes)
                } else bytes.toString(Charsets.US_ASCII).trim()
            }
        })
        for (file in listOf("/data/misc/bluedroid/bt_config.conf", "/data/misc/bluetooth/bt_config.conf", "/vendor/etc/bluetooth/bt_addr.conf")) {
            yield(BluetoothAddressProbe.Path(file, BluetoothEvidence.CONFIG) {
                val text = readSmallFile(File(file), allowPrefix = true).toString(Charsets.UTF_8)
                if (file.endsWith("bt_addr.conf")) BluetoothAddressParsers.embeddedAddress(text)
                else BluetoothAddressParsers.adapterConfig(text)
            })
        }
        yield(BluetoothAddressProbe.Path("ADB Settings.Secure.bluetooth_address", BluetoothEvidence.SECURE) {
            shellOutput(ShellQuery.SECURE)?.trim()?.takeUnless { it == "null" }
        })
        yield(BluetoothAddressProbe.Path("ADB dumpsys bluetooth_manager", BluetoothEvidence.ADB) {
            shellOutput(ShellQuery.DUMP)?.let(BluetoothAddressParsers::managerDump)
        })
        yield(BluetoothAddressProbe.Path("ADB DeviceAdbReadMain bt", BluetoothEvidence.ADB) {
            shellOutput(ShellQuery.HELPER)?.let(BluetoothAddressParsers::helperAddress)
        })
        yield(BluetoothAddressProbe.Path("Settings.Global.bluetooth_address", BluetoothEvidence.COMMAND) {
            Settings.Global.getString(app.contentResolver, "bluetooth_address")
        })
        yield(BluetoothAddressProbe.Path("ADB cmd bluetooth_manager get-address", BluetoothEvidence.COMMAND) {
            shellOutput(ShellQuery.CMD)?.let(BluetoothAddressParsers::commandAddress)
        })
        yield(BluetoothAddressProbe.Path("ADB hciconfig hci0", BluetoothEvidence.COMMAND) {
            shellOutput(ShellQuery.HCI)?.let(BluetoothAddressParsers::hciAddress)
        })
        yield(BluetoothAddressProbe.Path("ADB settings get global bluetooth_address", BluetoothEvidence.COMMAND) {
            shellOutput(ShellQuery.GLOBAL)?.trim()?.takeUnless { it == "null" }
        })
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

    private enum class ShellQuery {
        DUMP, SECURE, HELPER, CMD, HCI, GLOBAL;

        fun command(apk: String): String = when (this) {
            DUMP -> "dumpsys -t 2 bluetooth_manager | head -n 80"
            SECURE -> "settings get secure bluetooth_address"
            HELPER -> {
                val quoted = "'" + apk.replace("'", "'\\''") + "'"
                "CLASSPATH=$quoted app_process /system/bin ${DeviceAdbReadMain::class.java.name} ${DeviceAdbReadMain.CMD_BT}"
            }
            CMD -> "cmd bluetooth_manager get-address"
            HCI -> "hciconfig hci0"
            GLOBAL -> "settings get global bluetooth_address"
        }
    }

    private fun readAuthorizedAdb(app: Context): Map<ShellQuery, Result<String>> {
        val keys = LocalAdbRunner.loadExistingKeys(app)
            ?: return skippedShell(BluetoothProbeSkip.NO_ADB_KEY)
        val deadlineExpired = AtomicBoolean(false)
        val results = mutableMapOf<ShellQuery, Result<String>>()
        return Socket().use { socket ->
            val timer = Timer("CarO-BtAddressDeadline", true)
            try {
                timer.schedule(object : TimerTask() {
                    override fun run() {
                        deadlineExpired.set(true)
                        runCatching { socket.close() }
                    }
                }, 1_200)
                socket.connect(InetSocketAddress(LocalAdbRunner.LOCALHOST, LocalAdbRunner.PORT), 300)
                socket.soTimeout = 300
                val client = AdbClient(socket.getInputStream().buffered(), socket.getOutputStream(), keys, LocalAdbRunner.KEY_COMMENT)
                val access = client.connect(mayAsk = false)
                if (access != AdbClient.Access.READY) {
                    return when {
                        deadlineExpired.get() -> failedShell(SocketTimeoutException())
                        access == AdbClient.Access.NOT_APPROVED -> skippedShell(BluetoothProbeSkip.ADB_NOT_APPROVED)
                        else -> skippedShell(BluetoothProbeSkip.ADB_UNSUPPORTED)
                    }
                }
                for (query in ShellQuery.entries) {
                    val result = runCatching { client.shell(query.command(app.applicationInfo.sourceDir)) }
                    results[query] = if (result.isFailure && deadlineExpired.get()) {
                        Result.failure(SocketTimeoutException())
                    } else result
                    // 超时后协议流可能不再对齐，保留先前已完成的结果。
                    if (result.isFailure) break
                }
                skippedShell(BluetoothProbeSkip.ADB_INTERRUPTED) + results
            } catch (e: IOException) {
                failedShell(if (deadlineExpired.get()) SocketTimeoutException() else e) + results
            } finally {
                timer.cancel()
            }
        }
    }
    private fun skippedShell(reason: BluetoothProbeSkip) = failedShell(BluetoothProbeSkipped(reason))

    private fun failedShell(error: Exception): Map<ShellQuery, Result<String>> =
        ShellQuery.entries.associateWith { Result.failure(error) }

}

/** 只接受明确属于本机的字段，避免误把已配对手机的地址当成本机地址。 */
object BluetoothAddressParsers {
    private fun pattern(name: String, value: String) = lazy {
        try {
            Regex(value, RegexOption.IGNORE_CASE)
        } catch (e: RuntimeException) {
            Log.w("CarO-BT", "蓝牙解析规则 $name 编译失败：${e.cause ?: e}")
            null
        }
    }

    private val configAddress by pattern("configAddress", """^Address\s*=\s*(\S+)\s*$""")
    private val dumpAddress by pattern("dumpAddress", """^Address\s*:\s*(\S+)\s*$""")

    private val macToken by pattern("macToken", """(?:[0-9a-f]{2}(?:[:-][0-9a-f]{2}){5}|[0-9a-f]{12})""")
    private val hciField by pattern("hciField", """BD Address:\s*(\S+)""")

    fun embeddedAddress(text: String): String? {
        fun boundary(index: Int) = text.getOrNull(index)?.lowercaseChar()?.let { it !in "0123456789abcdef:" } ?: true
        val matches = (macToken ?: return null).findAll(text).filter {
            boundary(it.range.first - 1) && boundary(it.range.last + 1)
        }.mapNotNull { BluetoothAddressPolicy.canonical(it.value) }.distinct().toList()
        return matches.singleOrNull()
    }

    fun commandAddress(text: String): String? {
        val line = text.trim()
        return BluetoothAddressPolicy.canonical(line) ?: dumpAddress?.matchEntire(line)?.groupValues?.get(1)
    }

    fun hciAddress(text: String): String? = hciField?.find(text)?.groupValues?.get(1)

    fun helperAddress(text: String): String? {
        val prefix = "${DeviceAdbReadMain.HEADER}|BT|"
        if (text.lineSequence().any { it.startsWith("${DeviceAdbReadMain.HEADER}|DENIED|") }) throw SecurityException()
        return text.lineSequence().firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix)
    }

    fun adapterConfig(config: String): String? {
        var adapter = false
        for (line in config.lineSequence().map(String::trim)) {
            if (line.startsWith('[')) adapter = line.equals("[Adapter]", ignoreCase = true)
            if (adapter) configAddress?.matchEntire(line)?.let { return it.groupValues[1] }
        }
        return null
    }

    fun managerDump(dump: String): String? {
        val status = dump.lineSequence().map(String::trim)
            .dropWhile { !it.equals("Bluetooth Status", ignoreCase = true) && !it.equals("Bluetooth Status:", ignoreCase = true) }
            .drop(1)
            .dropWhile(String::isBlank)
            .takeWhile(String::isNotBlank)
        return status.firstNotNullOfOrNull { dumpAddress?.matchEntire(it)?.groupValues?.get(1) }
    }
}
