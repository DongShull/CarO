package com.shilapi.xcertplay.hud

import android.content.Context
import android.os.SystemClock
import org.caro.receiver.platform.log.Log
import org.caro.receiver.vehicle.api.AdbHandshake
import org.caro.receiver.vehicle.api.VehicleAdbChannel
import org.caro.receiver.vehicle.api.VehicleAdbConnection

/** 本机网络 ADB shell 的车型侧轻封装：钥匙与连接都由底座 [VehicleAdbChannel] 提供。 */
internal class BydAdbShell(private val tag: String, private val channel: VehicleAdbChannel) {
    enum class Access { READY, NOT_APPROVED, UNREACHABLE, UNSUPPORTED }

    private var connection: VehicleAdbConnection? = null
    private var retryAtMillis = 0L
    private var unavailableLogged = false

    @Volatile
    var lastAccess: Access? = null
        private set

    @Synchronized
    fun resetBackoff() {
        retryAtMillis = 0L
    }

    @Synchronized
    fun run(context: Context, command: String, readTimeoutMillis: Int? = null): String? {
        val now = SystemClock.elapsedRealtime()
        if (now < retryAtMillis) return null
        val opened = connection ?: try {
            channel.open()
        } catch (_: Throwable) {
            null
        }?.also { connection = it }
        if (opened == null) {
            lastAccess = Access.UNREACHABLE
            return fail(now)
        }
        val handshake = try {
            opened.connect(
                mayAsk = false,
                handshakeTimeoutMillis = HANDSHAKE_TIMEOUT_MS,
                commandTimeoutMillis = readTimeoutMillis ?: COMMAND_TIMEOUT_MS,
            )
        } catch (_: Throwable) {
            AdbHandshake.FAILED
        }
        lastAccess = when (handshake) {
            AdbHandshake.READY -> Access.READY
            AdbHandshake.NOT_APPROVED -> Access.NOT_APPROVED
            AdbHandshake.TLS_ONLY -> Access.UNSUPPORTED
            AdbHandshake.FAILED -> Access.UNREACHABLE
        }
        if (handshake != AdbHandshake.READY) {
            closeConnection()
            return fail(now)
        }
        unavailableLogged = false
        return try {
            opened.shell(command)
        } catch (_: Throwable) {
            closeConnection()
            lastAccess = Access.UNREACHABLE
            null
        }
    }

    @Synchronized
    fun close() {
        closeConnection()
    }

    private fun closeConnection() {
        runCatching { connection?.close() }
        connection = null
    }

    private fun fail(now: Long): String? {
        retryAtMillis = now + RETRY_MILLIS
        if (!unavailableLogged) {
            unavailableLogged = true
            Log.w(tag, "本机网络 ADB 暂不可用：$lastAccess")
        }
        return null
    }

    private companion object {
        const val RETRY_MILLIS = 30_000L
        const val HANDSHAKE_TIMEOUT_MS = 5_000
        const val COMMAND_TIMEOUT_MS = 5_000
    }
}
