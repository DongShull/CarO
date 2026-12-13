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
            val candidates = (pathCandidates + androidCandidates)
                .distinctBy { runCatching { it.absolutePath }.getOrDefault(it.path) }
                .filter { runCatching { it.isFile && it.canExecute() }.getOrDefault(false) }
            // 逐个候选尝试：第一个 su 可能是桩程序或被拒绝，不能因此误判整机没有 Root。
            var found: String? = null
            for (file in candidates) {
                val result = execute(file.path, "id", 3_000L)
                if (result != null && hasRootUid(result)) {
                    found = file.path
                    break
                }
            }
            executable = found
            mutableAvailable.value = found != null
            if (found != null) onDetected()
            else io.github.dongshull.caro.platform.log.Log.w("CarO-Root", "Root 探测未取得权限，可在设置中重试")
        }
    }

    /** 用户主动在设置页重新检测（例如刚在 Magisk 里授权）。 */
    fun retry(onDetected: () -> Unit) {
        started.set(false)
        mutableAvailable.value = null
        start(onDetected)
    }

    private val uidZero = Regex("""(?:^|\s)uid=0(?:\(|\s|$)""")

    private const val MAX_OUTPUT_BYTES = 64 * 1024

    /** `su -c id` 输出里是否出现 uid=0；严格匹配避免 uid=1000 误判。 */
    internal fun hasRootUid(output: String): Boolean = uidZero.containsMatchIn(output)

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
                        // 超限后继续读并丢弃，保证子进程能排空管道退出；不能再 write 负数长度。
                        if (output.size() < MAX_OUTPUT_BYTES) {
                            output.write(buffer, 0, minOf(size, MAX_OUTPUT_BYTES - output.size()))
                        }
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
