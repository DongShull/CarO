package io.github.dongshull.caro.root

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal object RootAccess {
    private val started = AtomicBoolean()
    private val mutableAvailable = MutableStateFlow<Boolean?>(null)
    val available = mutableAvailable.asStateFlow()

    @Volatile
    private var executable: String? = null

    fun start(onDetected: () -> Unit) {
        if (!started.compareAndSet(false, true)) return
        thread(name = "CarO-root-check", isDaemon = true) {
            val pathCandidates = System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
                .filter { it.isNotEmpty() }
                .map { File(it, "su") }
            val androidCandidates = listOf("/sbin/su", "/system/bin/su", "/system/xbin/su", "/debug_ramdisk/su")
                .map(::File)
            val binary = (pathCandidates + androidCandidates)
                .firstOrNull { runCatching { it.isFile && it.canExecute() }.getOrDefault(false) }?.path ?: "su"
            val result = execute(binary, "id", 3_000L)
            executable = binary.takeIf { result != null && uidZero.containsMatchIn(result) }
            mutableAvailable.value = executable != null
            if (executable != null) onDetected()
        }
    }

    private val uidZero = Regex("""(?:^|\s)uid=0(?:\(|\s|$)""")

    /** 仅供后台线程执行应用内定义的固定命令。 */
    fun run(command: String): String? = executable?.let { execute(it, command, 2_000L) }

    private fun execute(binary: String, command: String, timeoutMillis: Long): String? {
        val process = runCatching {
            ProcessBuilder(binary, "-c", command).redirectErrorStream(true).start()
        }.getOrNull() ?: return null
        val output = ByteArrayOutputStream()
        val reader = thread(name = "CarO-root-output", isDaemon = true) {
            runCatching {
                process.inputStream.use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val size = input.read(buffer)
                        if (size < 0) break
                        output.write(buffer, 0, minOf(size, 64 * 1024 - output.size()))
                    }
                }
            }
        }
        return try {
            process.outputStream.close()
            val deadline = SystemClock.elapsedRealtime() + timeoutMillis
            while (SystemClock.elapsedRealtime() < deadline) {
                val status = runCatching { process.exitValue() }.getOrNull()
                if (status != null) {
                    if (status != 0) return null
                    reader.join((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1))
                    return if (reader.isAlive) null else output.toString("UTF-8")
                }
                Thread.sleep(25)
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            process.destroy()
        }
    }
}
