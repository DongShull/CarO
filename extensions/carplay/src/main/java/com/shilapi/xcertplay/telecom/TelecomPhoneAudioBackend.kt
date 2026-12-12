package com.shilapi.xcertplay.telecom

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import androidx.annotation.RequiresApi
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val TAG = "CarO-CarPlay-PhoneAudio"
private const val ACCOUNT_ID = "diplay-car-phone-audio"
private const val ACCOUNT_LABEL = "DiPlay call audio"
private const val ADDRESS = "carplay@diplay"
private const val EXTRA_REQUEST_ID = "com.shilapi.xcertplay.telecom.REQUEST_ID"
private const val START_TIMEOUT_MILLIS = 3_000L

/** Logcat and, through [PhoneAudioRoute.report], the diagnostic report. */
private fun info(message: String) {
    Log.i(TAG, message)
    PhoneAudioRoute.report(message)
}

/** Places the self-managed call through Telecom and waits until the system has accepted it. */
internal class TelecomPhoneAudioBackend(private val context: Context) : PhoneAudioBackend {
    override fun start(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            info("self-managed calls need Android 8 or newer")
            return false
        }
        return place()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun place(): Boolean {
        val telecom = context.getSystemService(TelecomManager::class.java) ?: return false
        val handle = PhoneAccountHandle(ComponentName(context, PhoneAudioConnectionService::class.java), ACCOUNT_ID)
        var request: PhoneAudioCall.Request? = null
        var accepted = false
        return try {
            telecom.registerPhoneAccount(
                PhoneAccount.builder(handle, ACCOUNT_LABEL)
                    .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                    .addSupportedUriScheme(PhoneAccount.SCHEME_SIP)
                    .build(),
            )
            val expected = PhoneAudioCall.expect().also { request = it }
            telecom.placeCall(
                Uri.fromParts(PhoneAccount.SCHEME_SIP, ADDRESS, null),
                Bundle().apply {
                    putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                    putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, Bundle().apply {
                        putString(EXTRA_REQUEST_ID, expected.id)
                    })
                },
            )
            val answered = expected.created.await(START_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
            accepted = answered && PhoneAudioCall.isActive(expected)
            if (!answered) {
                PhoneAudioCall.end(expected)
                PhoneAudioRoute.reportWarning("Telecom did not create the call within $START_TIMEOUT_MILLIS ms")
            }
            accepted
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (error: SecurityException) {
            PhoneAudioRoute.reportWarning("Telecom call not allowed", error)
            false
        } catch (error: RuntimeException) {
            PhoneAudioRoute.reportWarning("Telecom call failed", error)
            false
        } finally {
            if (!accepted) request?.let { PhoneAudioCall.end(it) }
        }
    }

    override fun stop() = PhoneAudioCall.end()

    override fun isActive(): Boolean = PhoneAudioCall.isActive()
}

/** The one Telecom connection DiPlay keeps open, shared between the backend and [PhoneAudioConnectionService]. */
internal object PhoneAudioCall {
    internal class Request {
        val id: String = UUID.randomUUID().toString()
        val created = CountDownLatch(1)
    }

    private val lock = Any()
    private var request: Request? = null
    private var connection: Connection? = null

    fun expect(): Request {
        val next = Request()
        val previous = synchronized(lock) {
            request?.created?.countDown()
            request = next
            connection.also { connection = null }
        }
        previous?.disconnectAndDestroy()
        return next
    }

    fun isActive(expected: Request? = null): Boolean = synchronized(lock) {
        connection != null && (expected == null || request === expected)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    fun create(requestId: String?): Connection = PhoneAudioConnection().also { candidate ->
        val accepted = synchronized(lock) {
            val expected = request
            if (expected == null || expected.id != requestId || connection != null) {
                false
            } else {
                candidate.setActive()
                connection = candidate
                expected.created.countDown()
                true
            }
        }
        if (accepted) {
            info("Telecom call active")
        } else {
            candidate.disconnectAndDestroy()
        }
    }

    fun failed(requestId: String?) {
        synchronized(lock) {
            val expected = request ?: return
            if (expected.id != requestId || connection != null) return
            request = null
            expected.created.countDown()
        }
        PhoneAudioRoute.reportWarning("Telecom did not create the call")
    }

    fun released(owner: Connection) {
        synchronized(lock) {
            if (connection !== owner) return
            connection = null
            request = null
        }
    }

    fun end(expected: Request? = null) {
        val current = synchronized(lock) {
            if (expected != null && request !== expected) return
            request?.created?.countDown()
            request = null
            connection.also { connection = null }
        } ?: return
        current.disconnectAndDestroy()
        info("Telecom call ended")
    }
}

/**
 * A self-managed call carries no UI and no audio of its own: Telecom only learns that a call is on, which is
 * what moves the car's audio into its phone state.
 */
@RequiresApi(Build.VERSION_CODES.O)
class PhoneAudioConnectionService : ConnectionService() {
    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ): Connection = PhoneAudioCall.create(request?.extras?.getString(EXTRA_REQUEST_ID))

    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ): Connection = PhoneAudioCall.create(null)

    override fun onCreateOutgoingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ) = PhoneAudioCall.failed(request?.extras?.getString(EXTRA_REQUEST_ID))

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ) = Unit
}

@RequiresApi(Build.VERSION_CODES.O)
private class PhoneAudioConnection : Connection() {
    init {
        setConnectionProperties(PROPERTY_SELF_MANAGED)
        setAudioModeIsVoip(true)
        setAddress(Uri.fromParts(PhoneAccount.SCHEME_SIP, ADDRESS, null), TelecomManager.PRESENTATION_ALLOWED)
        setCallerDisplayName(ACCOUNT_LABEL, TelecomManager.PRESENTATION_ALLOWED)
    }

    override fun onDisconnect() {
        try {
            disconnectAndDestroy()
        } finally {
            PhoneAudioCall.released(this)
        }
    }

    override fun onAbort() = onDisconnect()

    override fun onReject() = onDisconnect()
}


private fun Connection.disconnectAndDestroy() {
    try {
        setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
    } finally {
        destroy()
    }
}
