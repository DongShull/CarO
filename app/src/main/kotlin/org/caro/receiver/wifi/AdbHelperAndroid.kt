package org.caro.receiver.wifi

import android.content.Context
import org.caro.receiver.platform.log.LocalAdbIdentity
import org.caro.receiver.platform.log.Log
import org.caro.receiver.core.common.adb.AdbClient
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 经车机本机的网络 ADB（127.0.0.1:5555，只连本机）以 shell 身份跑 [helper] 这个小程序。ADB 钥匙是本应用自己生成的
 * 2048 位 RSA，存在应用私有目录（不参与备份），几个功能共用一把；车主在车机上点过「允许」（勾一律允许）之后，后台使用不再弹框。
 *
 * 请求授权（[run] 的 ask 为真）：先连一次、把公钥发过去让车机弹框，这条连接留着；然后每 [APPROVAL_POLL_MS] 另开一条连接、
 * 只用签名试，通过了就在新连接上跑。有的车机点了允许之后原来那条连接一直不放行，要重新连才认（2026-11 实车）；
 * 后台使用本来就要钥匙已经存下（一律允许），所以只看新连接认不认就够了。
 */
internal class LocalAdbRunner(context: Context, private val helper: AdbHelper, private val tag: String) : AdbHelperRunner {
    private val app = context.applicationContext

    override fun run(command: String, ask: Boolean): AdbSwitchResult {
        val keys = try {
            loadKeys(app)
        } catch (e: GeneralSecurityException) {
            Log.w(tag, "ADB 钥匙读不了：${e.javaClass.simpleName}")
            return AdbSwitchResult.FAILED
        } catch (e: IOException) {
            Log.w(tag, "ADB 钥匙读不了：${e.javaClass.simpleName}")
            return AdbSwitchResult.FAILED
        }
        if (!ask) return once(keys, command, mayAsk = false, handshakeMillis = HANDSHAKE_TIMEOUT_MS)
        // 请求授权：这条连接只用来让车机弹框（已经认这把钥匙时直接在上面跑），留到最后再关。
        val prompt = open() ?: return AdbSwitchResult.ADB_OFF
        try {
            val first = runOn(prompt, keys, command, mayAsk = true, handshakeMillis = OFFER_WAIT_MS)
            if (first != AdbSwitchResult.NOT_APPROVED) return first
            Log.i(tag, "已请求车机授权，等车主点「允许」")
            val deadline = System.currentTimeMillis() + APPROVAL_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(APPROVAL_POLL_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return AdbSwitchResult.FAILED
                }
                val result = once(keys, command, mayAsk = false, handshakeMillis = HANDSHAKE_TIMEOUT_MS)
                if (result != AdbSwitchResult.NOT_APPROVED) return result
            }
            return AdbSwitchResult.NOT_APPROVED
        } finally {
            prompt.close()
        }
    }

    /** 开一条连接跑一次。 */
    private fun once(keys: KeyPair, command: String, mayAsk: Boolean, handshakeMillis: Int): AdbSwitchResult {
        val socket = open() ?: return AdbSwitchResult.ADB_OFF
        return socket.use { runOn(it, keys, command, mayAsk, handshakeMillis) }
    }

    private fun open(): Socket? {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(InetAddress.getByName(LOCALHOST), PORT), CONNECT_TIMEOUT_MS)
            socket
        } catch (e: IOException) {
            socket.close()
            null
        }
    }

    /** 在连好的 [socket] 上握手认证、跑小程序。不关 [socket]。 */
    private fun runOn(socket: Socket, keys: KeyPair, command: String, mayAsk: Boolean, handshakeMillis: Int): AdbSwitchResult =
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = handshakeMillis
            val client = AdbClient(BufferedInputStream(socket.getInputStream()), socket.getOutputStream(), keys, KEY_COMMENT)
            when (client.connect(mayAsk)) {
                AdbClient.Access.READY -> {
                    socket.soTimeout = COMMAND_TIMEOUT_MS
                    val commandLine = helper.line(app.applicationInfo.sourceDir, command)
                    val output = client.shell(commandLine)
                    val result = helper.parse(output)
                    // 暂停车机 WiFi 扫描 / 自动开热点的全量日志锚点：命令 -> 原始输出 -> 翻译结果。
                    Log.i(tag, "车机 ADB 小程序 ${helper.mainClass.substringAfterLast('.')} ${commandLine.substringAfterLast(' ')} -> $result，原始输出=${output.take(300)}")
                    result
                }
                AdbClient.Access.NOT_APPROVED -> AdbSwitchResult.NOT_APPROVED
                AdbClient.Access.TLS_ONLY -> AdbSwitchResult.TLS_ONLY
                AdbClient.Access.FAILED -> AdbSwitchResult.FAILED
            }
        } catch (e: IOException) {
            Log.w(tag, "车机 ADB 跑命令出错：${e.javaClass.simpleName}")
            AdbSwitchResult.FAILED
        }

    internal companion object {
        const val LOCALHOST = "127.0.0.1"
        const val PORT = 5555
        const val CONNECT_TIMEOUT_MS = 2_000
        const val HANDSHAKE_TIMEOUT_MS = 8_000

        /** 请求授权时，发出公钥后在原连接上等这么久（车机已经认这把钥匙、或者原连接上就放行时用得上）。 */
        const val OFFER_WAIT_MS = 3_000

        /** 等车主在车机上点「允许」，每隔 [APPROVAL_POLL_MS] 重新连一次看认不认。 */
        const val APPROVAL_TIMEOUT_MS = 60_000
        const val APPROVAL_POLL_MS = 2_000L

        /** 小程序 10 秒内自己退出，这里多留一些启动时间。 */
        const val COMMAND_TIMEOUT_MS = 20_000
        const val KEY_COMMENT = "CarO"

        internal fun loadKeys(app: Context): KeyPair = checkNotNull(LocalAdbIdentity.load(app))
        internal fun loadExistingKeys(app: Context): KeyPair? = LocalAdbIdentity.load(app, create = false)

    }
}

/** 单个后台线程（守护线程），空闲 60 秒后自动回收线程，不常驻占用栈内存。 */
internal class ExecutorWorker(private val name: String) : AdbWorker {
    private val executor = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, name).apply { isDaemon = true }
    }.apply {
        setKeepAliveTime(60L, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
        removeOnCancelPolicy = true
    }

    override fun execute(task: () -> Unit) {
        executor.execute(guard(task))
    }

    override fun schedule(delayMillis: Long, task: () -> Unit): () -> Unit {
        val future = executor.schedule(guard(task), delayMillis, TimeUnit.MILLISECONDS)
        return { future.cancel(false) }
    }

    private fun guard(task: () -> Unit) = Runnable {
        try {
            task()
        } catch (e: RuntimeException) {
            Log.e(name, "车机 ADB 后台任务出错", e)
        }
    }
}
