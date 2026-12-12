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
 *   有的车机系统不让应用读到自己的日志，有的读一阵就断。打日志的线程只把行放进队列，不碰文件。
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
    const val MAX_QUEUED_LINES = BoundedLogQueue.DEFAULT_MAX_LINES
    private const val UNEXPECTED_LOOP_BACKOFF_MS = 5_000L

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
    private val queued = BoundedLogQueue(MAX_QUEUED_LINES)

    private val pid = Process.myPid()

    private val liveListeners = LiveListenerHub()

    /**
     * 挂载设置页「实时日志」缓冲：先把排队日志落盘并回填保留的全部历史日志，再把后续每一行实时送入 [buffer]。
     * 返回解绑函数，离开诊断页时调，日常投屏和首页期间零额外开销。
     */
    fun attachLive(buffer: LiveLogBuffer, onWake: () -> Unit): () -> Unit {
        val listener: (String) -> Unit = { line ->
            if (buffer.enqueueRaw(line)) onWake()
        }
        val detach: () -> Unit
        synchronized(fileLock) {
            ensureWriterLocked()
            writeQueued()
            flushQuietly()
            buffer.enqueueInitial(LiveLogBuffer.readHistory(logFiles()))
            detach = liveListeners.add(listener)
        }
        onWake()
        return detach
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
            queued.addAll(lines)
            queueNotEmpty.signal()
        }
    }

    /** 写文件线程：有新行就写，写完一批 flush 一次；单批/单行异常隔离，严防写盘线程意外退出。 */
    private fun drainLoop() {
        while (true) {
            try {
                queueLock.withLock {
                    while (queued.isEmpty) queueNotEmpty.await()
                }
            } catch (e: InterruptedException) {
                return
            }
            runCatching {
                synchronized(fileLock) {
                    writeQueued()
                    flushQuietly()
                }
            }
        }
    }

    /** 调用时持有 [fileLock]：把队列里的行整批取出来写掉，保证先排队的先写。 */
    private fun writeQueued() {
        val batch = queueLock.withLock {
            queued.drain { dropped ->
                markLine("日志写盘队列满（上限 ${queued.maxLines} 行），已丢弃最老 $dropped 行")
            }
        }
        for (line in batch) {
            runCatching { writeLine(line) }
        }
    }

    private fun logcatLoop() {
        appContext?.packageName?.let { packageName -> runCatching { saveCrashBuffer(packageName) } }
        val backoff = LogcatBackoff()
        var tailOnly = false
        var lastLogcatLine: String? = null
        while (true) {
            val delayMillis = try {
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
                decision.delayMillis
            } catch (e: InterruptedException) {
                return
            } catch (_: Throwable) {
                tailOnly = true
                UNEXPECTED_LOOP_BACKOFF_MS
            }
            try {
                Thread.sleep(delayMillis)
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
                        runCatching { writeLine(line) }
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

    private var nextWriterRetryAt = 0L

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
        liveListeners.dispatch(line)
        runCatching { SessionLogArchiver.onRawLine(line) }
        if (writer == null) {
            if (android.os.SystemClock.elapsedRealtime() < nextWriterRetryAt) return
            nextWriterRetryAt = android.os.SystemClock.elapsedRealtime() + 5_000L
            openWriter()
        }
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
        val current = File(d, CURRENT)
        if (!current.renameTo(File(d, PREVIOUS))) {
            // 保留当前与上一份日志。下一批重试轮转，失败期间暂停落盘。
            android.util.Log.w(TAG, "诊断日志轮转失败，已保留现有文件")
            return
        }
        written = 0L
        writer = try {
            BufferedWriter(OutputStreamWriter(FileOutputStream(File(d, CURRENT), false), Charsets.UTF_8))
        } catch (e: IOException) {
            null
        }
    }

    /** 系统崩溃缓冲里本应用的记录（普通应用只读得到自己的）存进 [CRASH]。 */
    private fun saveCrashBuffer(packageName: String) {
        val d = ensureDir() ?: return
        val out = StringBuilder()
        try {
            val process = ProcessBuilder(
                "logcat", "-d", "-t", "1200", "-b", "crash", "-v", "threadtime",
            ).redirectErrorStream(true).start()
            try {
                BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                    while (true) {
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
        val lines = out.lineSequence().toList()
        val processLine = Regex("""^Process: ([^,]+), PID: (\d+)""")
        val crashLine = Regex("""^\d{2}-\d{2}\s+\S+\s+(\d+)\s+\d+\s+[A-Z]\s+AndroidRuntime\s*:\s?(.*)$""")
        val appPids = lines.mapNotNull { line ->
            val message = crashLine.matchEntire(line)?.groupValues?.get(2) ?: return@mapNotNull null
            val match = processLine.find(message) ?: return@mapNotNull null
            val name = match.groupValues[1]
            match.groupValues[2].takeIf { name == packageName || name.startsWith("$packageName:") }
        }.toSet()
        val text = lines.filter { line -> crashLine.matchEntire(line)?.groupValues?.get(1) in appPids }
            .joinToString("\n", transform = DiagnosticsLogPipeline::redactSensitive)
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

/**
 * 有界待写日志队列（调用方持锁）：超过 [maxLines] 时丢弃最老行并累计丢弃数，
 * 下次 [drain] 取出批次时在头部附带「已丢弃 N 行」标记，防止日志洪水拖垮进程内存。
 */
internal class BoundedLogQueue(val maxLines: Int = DEFAULT_MAX_LINES) {
    init {
        require(maxLines >= 1) { "maxLines 必须至少为 1: $maxLines" }
    }

    private val entries = ArrayDeque<String>()
    private var dropped = 0L

    val isEmpty: Boolean get() = entries.isEmpty() && dropped == 0L
    val size: Int get() = entries.size
    val droppedCount: Long get() = dropped

    fun addAll(lines: List<String>) {
        for (line in lines) {
            while (entries.size >= maxLines) {
                entries.removeFirst()
                dropped++
            }
            entries.addLast(line)
        }
    }

    fun drain(dropMarker: (Long) -> String): List<String> {
        if (entries.isEmpty() && dropped == 0L) return emptyList()
        val out = ArrayList<String>(entries.size + if (dropped > 0L) 1 else 0)
        if (dropped > 0L) {
            out.add(dropMarker(dropped))
            dropped = 0L
        }
        while (entries.isNotEmpty()) {
            out.add(entries.removeFirst())
        }
        return out
    }

    companion object {
        const val DEFAULT_MAX_LINES = 8_000
    }
}

/** 隔离异常的实时日志监听分发器：单个监听抛异常不影响其余监听，更不会杀死写盘线程。 */
internal class LiveListenerHub {
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun add(listener: (String) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    fun dispatch(line: String) {
        if (listeners.isEmpty()) return
        for (listener in listeners) {
            runCatching { listener(line) }
        }
    }
}
