package io.github.dongshull.caro.diagnostics

import android.content.Context
import android.os.Build
import android.os.Process
import io.github.dongshull.caro.platform.log.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.ArrayList
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 把本应用自己的日志一直记进私有目录（「导出诊断日志」用）。车机的日志缓冲常常只有 256 KB、全车共用，
 * 事后再读早就被冲掉了，所以要边跑边记。
 *
 * - CarO 自己的日志（走 [Log]）在打的时候就交过来，由写文件线程直接写进 [CURRENT]，不经过 `logcat`：
 *   有的车机系统不让应用读到自己的日志，有的读一阵就断。打日志的线程只把行放进队列，不碰文件；
 *   队列满了（写文件跟不上）就丢，丢了多少行会记一笔。
 * - 另起一个 `logcat` 子进程，补记系统在本进程里打的日志（蓝牙套接字、崩溃堆栈、权限拒绝等）：
 *   普通应用本来就只读得到自己的日志，安卓 7.0 起再按本进程号过滤一遍；CarO 自己的标签已经直接记了，跳过
 *   （[DiagnosticsReport.writtenDirectly]）。`logcat` 子进程意外退出时隔几秒重启，最多 [MAX_RESTARTS] 次。
 * - 文件满 [MAX_FILE_BYTES] 就换成 [PREVIOUS]（旧的删掉），最多两份。
 * - 启动时把系统崩溃缓冲里本应用的记录（上次崩溃的堆栈）存进 [CRASH]。
 *
 * 线程：两个后台线程（写文件、读 `logcat`）；[flush] 和读文件的方法可在任意线程调。
 * 锁的顺序：先 [fileLock] 再 [queueLock]；打日志的线程只拿 [queueLock]。所有排队的行（含诊断记录自己的标记行）
 * 都在持有 [fileLock] 时整批取出写掉，所以按排队的先后写进文件；`logcat` 读到的系统日志另外直接写，会比实际晚一点。
 */
internal object LogRecorder {
    private const val TAG = "CarO-Diag"
    const val DIR = "diagnostics"
    const val CURRENT = "log.txt"
    const val PREVIOUS = "log.1.txt"
    const val CRASH = "crash.txt"
    const val MAX_FILE_BYTES = 2L * 1024 * 1024
    private const val MAX_CRASH_BYTES = 256 * 1024

    /** 还没写进文件的自己的日志最多攒这么多行。 */
    private const val MAX_QUEUED_LINES = 2_000

    private val fileLock = Any()
    private val queueLock = ReentrantLock()
    private val queueNotEmpty = queueLock.newCondition()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var dir: File? = null

    // 以下由 fileLock 保护。
    private var writerInitialized = false
    private var writer: BufferedWriter? = null
    private var written = 0L

    // 以下由 queueLock 保护。
    private var queued = ArrayList<String>()
    private var dropped = 0

    private val pid = Process.myPid()

    private fun interface LiveListener {
        fun onLine(line: String)
    }

    private val liveListeners = CopyOnWriteArrayList<LiveListener>()

    /**
     * 挂载设置页「实时日志」缓冲：先把排队日志落盘并回填最近 [LiveLogBuffer.maxLines] 行，再把后续每一行实时送入 [buffer]。
     * 返回解绑函数，离开诊断页时调，日常投屏和首页期间零额外开销。
     */
    fun attachLive(buffer: LiveLogBuffer, onWake: () -> Unit): () -> Unit {
        val listener = LiveListener { line ->
            if (buffer.enqueueRaw(line)) onWake()
        }
        synchronized(fileLock) {
            ensureWriterLocked()
            writeQueued()
            flushQuietly()
            buffer.enqueueInitial(LiveLogBuffer.readTailRaw(logFiles(), buffer.maxLines))
            liveListeners.add(listener)
        }
        onWake()
        return { liveListeners.remove(listener) }
    }

    /** 开始记（应用启动时调一次；再调不做什么）。主线程只挂内存回调并起后台线程，建目录与开文件留到后台写线程执行。 */
    fun start(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(fileLock) {
            if (appContext != null) return
            appContext = app
        }
        SessionLogArchiver.start(app)
        // 捕获未处理致命异常，第一时间同步落盘再转交系统原处理器，防止闪退丢最后关键堆栈。
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                Log.e("CarO-Crash", "【致命崩溃】线程 ${thread.name} 发生未捕获异常", throwable)
                flush()
                SessionLogArchiver.syncNow()
            } catch (_: Throwable) {
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
        // 先接上自己的日志，之后打的每一行都不再依赖 logcat。
        Log.sink = Log.Sink { priority, tag, message, error -> enqueue(priority, tag, message, error) }
        mark("进程 $pid 开始记录")
        Thread({ drainLoop() }, "CarO-LogWriter").apply { isDaemon = true }.start()
        Thread({ logcatLoop() }, "CarO-LogRecorder").apply { isDaemon = true }.start()
    }

    /** 异步刷新当前运行时间段的公共落盘日志（退后台或打开文件管理前调用，不阻塞主线程）。 */
    fun syncArchiveNowAsync() {
        SessionLogArchiver.syncNowAsync()
    }

    /** 现有的日志文件，旧的在前。 */
    fun logFiles(): List<File> {
        val d = ensureDir() ?: return emptyList()
        return listOf(File(d, PREVIOUS), File(d, CURRENT)).filter { it.isFile }
    }

    /** 上次启动时读到的崩溃记录文件（没有就 null）。 */
    fun crashFile(): File? = ensureDir()?.let { File(it, CRASH) }?.takeIf { it.isFile && it.length() > 0 }

    /** 把队列里和缓冲里还没写进文件的行写进去（导出前调）。 */
    fun flush() {
        synchronized(fileLock) {
            ensureWriterLocked()
            writeQueued()
            flushQuietly()
        }
    }

    /** 在打日志的线程上调：只排队，不碰文件。 */
    private fun enqueue(priority: Int, tag: String, message: String, error: Throwable?) {
        val stack = error?.stackTraceToString()
        val lines = DiagnosticsReport.ownLines(now(), pid, Process.myTid(), priority, tag, message, stack)
        enqueueLines(lines)
    }

    private fun enqueueLines(lines: List<String>) {
        queueLock.withLock {
            if (queued.size + lines.size > MAX_QUEUED_LINES) {
                dropped += lines.size
            } else {
                queued.addAll(lines)
            }
            queueNotEmpty.signal()
        }
    }

    /** 写文件线程：有新行就写，写完一批 flush 一次。 */
    private fun drainLoop() {
        while (true) {
            try {
                queueLock.withLock {
                    while (queued.isEmpty() && dropped == 0) queueNotEmpty.await()
                }
            } catch (e: InterruptedException) {
                return
            }
            synchronized(fileLock) {
                writeQueued()
                flushQuietly()
            }
        }
    }

    /** 调用时持有 [fileLock]：把队列里的行整批取出来写掉，保证先排队的先写。 */
    private fun writeQueued() {
        val batch: List<String>
        val lost: Int
        queueLock.withLock {
            batch = queued
            lost = dropped
            queued = ArrayList()
            dropped = 0
        }
        if (lost > 0) writeLine(markLine("写文件跟不上，丢了 $lost 行日志"))
        for (line in batch) writeLine(line)
    }

    private fun logcatLoop() {
        saveCrashBuffer()
        val backoff = LogcatBackoff()
        var tailOnly = false
        var lastLogcatLine: String? = null
        while (true) {
            val startedAt = System.nanoTime()
            val result = pump(tailOnly = tailOnly, lastRecordedLine = lastLogcatLine)
            if (result.lastLine != null) lastLogcatLine = result.lastLine
            val livedMs = (System.nanoTime() - startedAt) / 1_000_000L
            val decision = backoff.onExited(
                livedMillis = livedMs,
                launchFailed = result.launchFailed,
                unexpectedEof = result.unexpectedEof,
                linesProduced = result.linesProduced,
            )
            if (decision.stopPermanently) {
                mark("读系统日志的 logcat 连续 ${decision.attempt} 次启动失败（${result.reason}），停止读取（CarO 自己的日志照记）")
                return
            }
            tailOnly = true
            val sec = decision.delayMillis / 1000L
            if (decision.isEnvNoise && !decision.escalateToAnomaly) {
                // BYD aplog 轮转导致的常规 EOF 降级为 DEBUG 级，不再刷进诊断异常列表。
                Log.d(TAG, "系统日志管道重连（${result.reason}，本次产出 ${result.linesProduced} 行），${sec} 秒后续抓")
            } else if (decision.shouldMark) {
                val suffix = if (decision.attempt > 1) "（第 ${decision.attempt} 次退避）" else ""
                if (result.unexpectedEof && decision.escalateToAnomaly) {
                    mark("读系统日志的 logcat 连续 ${backoff.consecutiveEmptyEof} 次中断且无日志产出（${result.reason}），$sec 秒后重连$suffix（CarO 自己的日志照记）")
                } else {
                    mark("读系统日志的 logcat 退出了（${result.reason}），$sec 秒后重连$suffix（CarO 自己的日志照记）")
                }
            }
            try {
                Thread.sleep(decision.delayMillis)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    private data class PumpResult(
        val reason: String,
        val launchFailed: Boolean,
        val lastLine: String?,
        val unexpectedEof: Boolean = false,
        val linesProduced: Int = 0,
    )

    /** 跑一个 `logcat` 直到它退出，返回退出原因。[tailOnly]：重启时按上次时间戳续抓新日志，抵御外部 `logcat -c` 清空缓冲。 */
    private fun pump(tailOnly: Boolean, lastRecordedLine: String?): PumpResult {
        val command = mutableListOf("logcat", "-v", "threadtime")
        if (tailOnly) {
            val nowStamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            command += LogcatBackoff.continuationArgs(lastRecordedLine, nowStamp)
        }
        val ownPid = pid.toString()
        // 安卓 7.0 起 logcat 自己按进程号过滤；更早的系统逐行看进程号（[DiagnosticsReport.fromProcess]）。
        val filterLines = Build.VERSION.SDK_INT < Build.VERSION_CODES.N
        if (!filterLines) command += "--pid=$ownPid"
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (e: IOException) {
            Log.w(TAG, "起不来 logcat，系统日志不记：${e.message}")
            return PumpResult("起不来：${e.message}", launchFailed = true, lastLine = lastRecordedLine)
        }
        var lastSeen = lastRecordedLine
        val deduplicator = LogcatBackoff.RestartDeduplicator(tailOnly, lastRecordedLine)
        var unexpectedEof = false
        var linesProduced = 0
        try {
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line == "read: unexpected EOF!") {
                        unexpectedEof = true
                        continue
                    }
                    if (filterLines && !DiagnosticsReport.fromProcess(line, ownPid)) continue
                    if (DiagnosticsReport.writtenDirectly(line)) continue
                    if (deduplicator.shouldSkip(line)) continue
                    if (!line.startsWith("--------- beginning of ")) {
                        lastSeen = line
                        linesProduced++
                    }
                    val more = try {
                        reader.ready()
                    } catch (_: IOException) {
                        false
                    }
                    synchronized(fileLock) {
                        writeLine(line)
                        if (!more) flushQuietly()
                    }
                }
            }
        } catch (e: IOException) {
            return PumpResult(
                reason = "读失败：${e.message}",
                launchFailed = false,
                lastLine = lastSeen,
                unexpectedEof = unexpectedEof,
                linesProduced = linesProduced,
            )
        } finally {
            process.destroy()
        }
        return PumpResult(
            reason = if (unexpectedEof) "系统日志管道中断（EOF）" else "输出结束",
            launchFailed = false,
            lastLine = lastSeen,
            unexpectedEof = unexpectedEof,
            linesProduced = linesProduced,
        )
    }

    /** 诊断记录自己的标记行，和自己的日志一起排队。 */
    private fun mark(text: String) = enqueueLines(listOf(markLine(text)))

    private fun markLine(text: String): String = "===== ${now()} CarO 诊断记录：$text ====="

    private val timeFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    private fun now(): String = timeFormat.get()!!.format(Date())

    /** 调用时持有 [fileLock]。 */
    private fun flushQuietly() {
        try {
            writer?.flush()
        } catch (e: IOException) {
            // 下次再试。
        }
    }

    /** 调用时持有 [fileLock]。不 flush：由调用方按批 flush（写文件线程每批一次，读 logcat 批量一次，导出前一次）。 */
    private fun writeLine(line: String) {
        ensureWriterLocked()
        if (liveListeners.isNotEmpty()) {
            for (listener in liveListeners) listener.onLine(line)
        }
        runCatching { SessionLogArchiver.onRawLine(line) }
        val w = writer ?: return
        try {
            w.write(line)
            w.write("\n")
            written += utf8ByteLength(line) + 1L
            if (written >= MAX_FILE_BYTES) rotate()
        } catch (e: IOException) {
            // 写满或者文件出问题：丢这一行，下一行再试。
        }
    }

    private fun utf8ByteLength(s: String): Int {
        var bytes = 0
        var i = 0
        val len = s.length
        while (i < len) {
            val c = s[i].code
            when {
                c < 0x80 -> bytes += 1
                c < 0x800 -> bytes += 2
                c in 0xD800..0xDBFF && i + 1 < len && s[i + 1].code in 0xDC00..0xDFFF -> {
                    bytes += 4
                    i++
                }
                else -> bytes += 3
            }
            i++
        }
        return bytes
    }

    private fun ensureDir(): File? {
        dir?.let { return it }
        val app = appContext ?: return null
        return synchronized(fileLock) {
            dir ?: File(app.filesDir, DIR).apply { mkdirs() }.also { dir = it }
        }
    }

    /** 调用时持有 [fileLock]。 */
    private fun ensureWriterLocked() {
        if (writerInitialized) return
        writerInitialized = true
        ensureDir()
        openWriter()
    }

    /** 调用时持有 [fileLock]。 */
    private fun openWriter() {
        val d = ensureDir() ?: return
        val file = File(d, CURRENT)
        written = if (file.isFile) file.length() else 0L
        if (written >= MAX_FILE_BYTES) return rotate()
        writer = try {
            BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8))
        } catch (e: IOException) {
            Log.w(TAG, "打不开诊断日志文件：${e.message}")
            null
        }
    }

    /** 调用时持有 [fileLock]。 */
    private fun rotate() {
        val d = ensureDir() ?: return
        try {
            writer?.close()
        } catch (e: IOException) {
            // 关不掉也接着换。
        }
        writer = null
        File(d, PREVIOUS).delete()
        File(d, CURRENT).renameTo(File(d, PREVIOUS))
        written = 0L
        writer = try {
            BufferedWriter(OutputStreamWriter(FileOutputStream(File(d, CURRENT), false), Charsets.UTF_8))
        } catch (e: IOException) {
            null
        }
    }

    /** 系统崩溃缓冲里本应用的记录（普通应用只读得到自己的）存进 [CRASH]，有上限。 */
    private fun saveCrashBuffer() {
        val d = ensureDir() ?: return
        val out = StringBuilder()
        try {
            val process = ProcessBuilder("logcat", "-d", "-b", "crash", "-v", "threadtime").redirectErrorStream(true).start()
            try {
                BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                    while (out.length < MAX_CRASH_BYTES) {
                        val line = reader.readLine() ?: break
                        out.append(line).append('\n')
                    }
                }
            } finally {
                process.destroy()
            }
        } catch (e: IOException) {
            return
        }
        val text = out.toString().trim()
        val file = File(d, CRASH)
        if (text.isEmpty() || text.startsWith("logcat:")) {
            file.delete()
            return
        }
        try {
            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            file.writeText("（$time 应用启动时读到的系统崩溃记录）\n$text\n", Charsets.UTF_8)
        } catch (e: IOException) {
            // 存不下就算了。
        }
    }
}
