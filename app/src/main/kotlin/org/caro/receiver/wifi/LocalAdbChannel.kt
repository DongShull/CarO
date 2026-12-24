package org.caro.receiver.wifi

import android.content.Context
import org.caro.receiver.core.common.adb.AdbClient
import org.caro.receiver.vehicle.api.AdbHandshake
import org.caro.receiver.vehicle.api.VehicleAdbChannel
import org.caro.receiver.vehicle.api.VehicleAdbConnection
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.GeneralSecurityException
import java.net.InetAddress
import java.net.Socket

/**
 * 底座自持钥匙的本机网络 ADB 通道（车型契约 [VehicleAdbChannel] 的实现）。
 *
 * 钥匙就是 [LocalAdbRunner] 那一把（全应用唯一，存在应用私有目录）；车型适配只拿到已经握手的连接，
 * 看不到钥匙。请求授权、轮询、超时的通用流程写在契约的 `run` 里，这里只负责「开连接、握手、跑命令、关连接」。
 *
 * 与既有用法一致的约定：
 * - 车机本机的网络 ADB 没开（端口连不上）时 [open] 返回 `null`；
 * - 钥匙读不了抛 `GeneralSecurityException` / `IOException`，命令执行中断线抛 [IOException]，都原样交给调用方；
 * - 握手没成（没授权、只收 TLS、对端不按协议回）通过 [AdbHandshake] 告诉调用方，不抛异常。
 */
internal class LocalAdbChannel(context: Context) : VehicleAdbChannel {
    private val app = context.applicationContext

    override fun open(connectTimeoutMillis: Int): VehicleAdbConnection? {
        // 先取钥匙再连：钥匙读不了时不留下一条空连接。钥匙读不了的 IO 异常统一包成 GeneralSecurityException，
        // 让调用方能把「钥匙坏了」和「命令执行断了」分开记日志。
        val keys = try {
            LocalAdbRunner.loadKeys(app)
        } catch (e: IOException) {
            throw GeneralSecurityException("ADB 钥匙读不了：${e.javaClass.simpleName}").apply { initCause(e) }
        }
        val socket = Socket()
        return try {
            socket.connect(
                InetSocketAddress(InetAddress.getByName(LocalAdbRunner.LOCALHOST), LocalAdbRunner.PORT),
                connectTimeoutMillis,
            )
            Connection(socket, keys)
        } catch (_: IOException) {
            runCatching { socket.close() }
            null
        }
    }

    internal companion object {
        @Volatile
        private var instance: LocalAdbChannel? = null

        /** 全应用共用的底座 ADB 通道（同一把 LocalAdbRunner 钥匙）；车型适配只拿接口，不接触密钥。 */
        fun shared(context: Context): VehicleAdbChannel = instance ?: synchronized(this) {
            instance ?: LocalAdbChannel(context.applicationContext).also { instance = it }
        }
    }

    private class Connection(private val socket: Socket, keys: KeyPair) : VehicleAdbConnection {
        private val client = AdbClient(
            BufferedInputStream(socket.getInputStream()),
            socket.getOutputStream(),
            keys,
            LocalAdbRunner.KEY_COMMENT,
        )

        init {
            socket.tcpNoDelay = true
        }

        override fun connect(mayAsk: Boolean, handshakeTimeoutMillis: Int, commandTimeoutMillis: Int): AdbHandshake {
            socket.soTimeout = handshakeTimeoutMillis
            return when (client.connect(mayAsk)) {
                AdbClient.Access.READY -> {
                    socket.soTimeout = commandTimeoutMillis
                    AdbHandshake.READY
                }
                AdbClient.Access.NOT_APPROVED -> AdbHandshake.NOT_APPROVED
                AdbClient.Access.TLS_ONLY -> AdbHandshake.TLS_ONLY
                AdbClient.Access.FAILED -> AdbHandshake.FAILED
            }
        }

        override fun shell(command: String): String = client.shell(command)

        override fun stream(command: String, onOutput: (String) -> Unit) {
            // 和既有探针一致：一块输出转一次文本（探针按行解析，块内不会截开一行）。
            client.streamShell(command) { chunk -> onOutput(chunk.toString(Charsets.UTF_8)) }
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }
}
