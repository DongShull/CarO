package io.github.dongshull.caro.startup

import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import kotlin.concurrent.thread

/** 仅为品牌标记读一次 Root 状态，后台执行固定的身份查询。 */
internal object RootLogoStatus {
    private val result = MutableStateFlow<Boolean?>(null)
    val detected = result.asStateFlow()
    private val rootUid = Regex("""(?:^|\s)uid=0(?:\(|\s|$)""")

    fun check(onFinished: () -> Unit) {
        thread(name = "CarO-RootLogo", isDaemon = true) {
            val paths = System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
                .filter { it.isNotEmpty() } + listOf("/system/bin", "/system/xbin", "/sbin", "/debug_ramdisk")
            result.value = Process.myUid() == 0 || paths.distinct().any {
                val su = File(it, "su")
                su.isFile && su.canExecute() && reportsRoot(su)
            }
            onFinished()
        }
    }

    private fun reportsRoot(su: File): Boolean {
        val process = runCatching {
            ProcessBuilder(su.path, "-c", "id").redirectErrorStream(true).start()
        }.getOrNull() ?: return false
        return try {
            process.outputStream.close()
            val deadline = SystemClock.elapsedRealtime() + 1_200L
            while (SystemClock.elapsedRealtime() < deadline) {
                val code = runCatching { process.exitValue() }.getOrNull()
                if (code != null) {
                    // 只读已在管道中的输出，避免超时或由子进程继承管道时阻塞。
                    val output = process.inputStream.use { input ->
                        val bytes = ByteArray(input.available().coerceAtMost(4096))
                        val size = if (bytes.isEmpty()) 0 else input.read(bytes).coerceAtLeast(0)
                        String(bytes, 0, size, Charsets.UTF_8)
                    }
                    return code == 0 && rootUid.containsMatchIn(output)
                }
                Thread.sleep(20)
            }
            false
        } catch (_: Exception) {
            false
        } finally {
            process.destroy()
        }
    }
}
