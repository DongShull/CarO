package io.github.dongshull.caro.wifi

import android.content.Context
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.core.common.adb.AdbAuth
import io.github.dongshull.caro.core.common.adb.AdbClient
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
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
                    helper.parse(client.shell(helper.line(app.applicationInfo.sourceDir, command)))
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
        const val CONNECT_TIMEOUT_MS = io.github.dongshull.caro.common.CaroTimings.Timeouts.ADB_CONNECT_MS
        const val HANDSHAKE_TIMEOUT_MS = io.github.dongshull.caro.common.CaroTimings.Timeouts.ADB_HANDSHAKE_MS

        /** 请求授权时，发出公钥后在原连接上等这么久（车机已经认这把钥匙、或者原连接上就放行时用得上）。 */
        const val OFFER_WAIT_MS = io.github.dongshull.caro.common.CaroTimings.Timeouts.ADB_OFFER_WAIT_MS

        /** 等车主在车机上点「允许」，每隔 [APPROVAL_POLL_MS] 重新连一次看认不认。 */
        const val APPROVAL_TIMEOUT_MS = io.github.dongshull.caro.common.CaroTimings.Timeouts.ADB_APPROVAL_MS
        const val APPROVAL_POLL_MS = io.github.dongshull.caro.common.CaroTimings.Retries.ADB_APPROVAL_POLL_MS

        /** 小程序 10 秒内自己退出，这里多留一些启动时间。 */
        const val COMMAND_TIMEOUT_MS = io.github.dongshull.caro.common.CaroTimings.Timeouts.ADB_COMMAND_MS
        const val KEY_DIR = "adb"
        const val KEY_COMMENT = "CarO"
        val keyLock = Any()

        /** 读本应用的 ADB 钥匙，没有就生成一把（原子落盘，与 CarPlay 扩展共享同一路径，避免并发半写）。 */
        internal fun loadKeys(app: Context): KeyPair = synchronized(keyLock) {
            val dir = File(app.noBackupFilesDir, KEY_DIR)
            val private = File(dir, "key")
            val public = File(dir, "key.pub")
            val factory = KeyFactory.getInstance("RSA")
            if (private.isFile && public.isFile) {
                try {
                    return KeyPair(
                        factory.generatePublic(X509EncodedKeySpec(public.readBytes())),
                        factory.generatePrivate(PKCS8EncodedKeySpec(private.readBytes())),
                    )
                } catch (e: GeneralSecurityException) {
                    Log.w("CarO-Adb", "本地 ADB 钥匙损坏，准备重新生成：${e.javaClass.simpleName}")
                } catch (e: IOException) {
                    Log.w("CarO-Adb", "本地 ADB 钥匙读取异常，准备重新生成：${e.javaClass.simpleName}")
                }
            }
            return generateAndPersistLocked(dir, private, public, reason = "首次生成")
        }

        /** 重新生成一对 2048 位 RSA ADB 钥匙并原子替换本地文件（供钥匙重配/换包名失效恢复使用）。 */
        internal fun regenerateKeys(app: Context, reason: String = "钥匙重配"): KeyPair = synchronized(keyLock) {
            val dir = File(app.noBackupFilesDir, KEY_DIR)
            val private = File(dir, "key")
            val public = File(dir, "key.pub")
            generateAndPersistLocked(dir, private, public, reason = reason)
        }

        /** 计算当前公钥短指纹（SHA-256 前 12 位十六进制），用于日志与重装校验。 */
        internal fun keyFingerprint(pair: KeyPair): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(pair.public.encoded)
            return digest.take(6).joinToString("") { "%02x".format(it) }
        }

        private fun generateAndPersistLocked(dir: File, private: File, public: File, reason: String): KeyPair {
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("建不了钥匙目录")
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(AdbAuth.KEY_BITS) }.generateKeyPair()
            val privTmp = File(dir, "key.tmp.${System.nanoTime()}")
            val pubTmp = File(dir, "key.pub.tmp.${System.nanoTime()}")
            try {
                privTmp.writeBytes(pair.private.encoded)
                pubTmp.writeBytes(pair.public.encoded)
                if (!privTmp.renameTo(private)) {
                    private.writeBytes(pair.private.encoded)
                    privTmp.delete()
                }
                if (!pubTmp.renameTo(public)) {
                    public.writeBytes(pair.public.encoded)
                    pubTmp.delete()
                }
            } finally {
                if (privTmp.exists()) privTmp.delete()
                if (pubTmp.exists()) pubTmp.delete()
            }
            Log.i("CarO-Adb", "已生成本应用 ADB 钥匙（$reason，指纹=${keyFingerprint(pair)}）")
            return pair
        }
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
