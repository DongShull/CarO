package io.github.dongshull.caro.byd

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.dongshull.caro.BuildConfig
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.wifi.AdbSwitchResult
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import kotlin.concurrent.thread

/** One instance per encrypted session. Only the shell reader runs off the main thread. */
internal class DrivingReporter {
    companion object {
        val active = MutableStateFlow<DrivingReporter?>(null)
        private const val TAG = "CarO-506"
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var stopped = false
    private var send: ((Boolean) -> Unit)? = null
    private var reading: ParkingReading? = null
    private var manual: Boolean? = null
    private var last: Boolean? = null
    private var retries = 0
    var status by mutableStateOf("自动 · 等待档位")
        private set

    fun start(app: Context, sender: (Boolean) -> Unit) {
        if (stopped || send != null) return
        send = sender
        if (BuildConfig.DEBUG) active.value = this
        Log.i(TAG, "连接就绪，等待 BYD isParking")
        thread(name = "CarO-Gear", isDaemon = true) {
            while (!stopped) {
                val result = runCatching { readGear(app) }
                if (stopped) break
                if (result.getOrNull() != AdbSwitchResult.READY) {
                    Log.w(TAG, "档位不可用，跳过上报 ${result.getOrNull() ?: result.exceptionOrNull()?.javaClass?.simpleName}")
                    Thread.sleep(10_000)
                }
            }
        }
    }

    private fun readGear(app: Context) = BydBootRepairController.runWithAdb(app, ask = false) { client ->
        val line = StringBuilder()
        var received = false
        val apk = app.applicationInfo.sourceDir
        client.streamShell("CLASSPATH='$apk' app_process /system/bin ${BydGearProbeMain::class.java.name}") { chunk ->
            if (stopped) throw InterruptedException()
            for (c in chunk.toString(Charsets.UTF_8)) {
                if (c != '\n') {
                    if (line.length < 512) line.append(c)
                    continue
                }
                val frame = line.toString().trim()
                line.clear()
                if (frame.startsWith("GEAR_ERROR")) Log.w(TAG, frame)
                val sample = ParkingReading.parse(frame) ?: continue
                received = true
                main.post {
                    if (!stopped) {
                        reading = sample
                        main.removeCallbacks(expire)
                        main.postDelayed(expire, 2_000)
                        update()
                    }
                }
            }
        }
        BydBootRepairController.RepairReport(if (received) AdbSwitchResult.READY else AdbSwitchResult.FAILED)
    }.access

    private val expire = Runnable { update() }
    private val retry = Runnable {
        if (effective() != last) update() else { retries++; transmit() }
    }

    private fun effective() = manual ?: reading?.current(SystemClock.elapsedRealtime())

    fun select(value: Boolean?) {
        if (!BuildConfig.DEBUG || stopped) return
        manual = value
        Log.i(TAG, "手动选择 ${value ?: "自动"}")
        update(force = true)
    }

    private fun update(force: Boolean = false) {
        val value = effective()
        if (!force && last == value) return
        main.removeCallbacks(retry)
        last = value
        retries = 0
        val source = if (manual == null) "自动" else "手动"
        status = "$source · " + when (value) { true -> "P"; false -> "行车"; null -> "档位未知" }
        if (value == null) Log.w(TAG, "$status，停止上报") else transmit()
    }

    private fun transmit() {
        val parking = last ?: return
        Log.i(TAG, "$status drivingMode=${if (parking) 1 else 0} 重发=$retries")
        send?.invoke(parking)
        if (retries < 3) main.postDelayed(retry, 1_000)
    }

    fun ack(data: ByteArray) {
        val json = runCatching { JSONObject(data.toString(Charsets.UTF_8)) }.getOrNull()
        val code = json?.optString("errorCode")?.toIntOrNull()
        val echo = json?.optString("drivingMode")?.toIntOrNull()
        Log.i(TAG, "$status ack errorCode=$code 重发=$retries")
        if (code == 100000 && (echo == null || echo == if (last == true) 1 else 0)) main.removeCallbacks(retry)
    }

    fun stop() {
        stopped = true
        main.removeCallbacksAndMessages(null)
        send = null
        active.compareAndSet(this, null)
    }
}
