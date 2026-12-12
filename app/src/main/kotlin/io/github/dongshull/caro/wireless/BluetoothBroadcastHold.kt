package io.github.dongshull.caro.wireless

import android.content.BroadcastReceiver
import android.os.Handler

/** 在所属 Handler 线程上接管广播结果，及时收尾并限制最长持有时间。 */
internal class BluetoothBroadcastHold(private val handler: Handler) {
    private var result: BroadcastReceiver.PendingResult? = null
    private val timeout = Runnable { finish() }

    fun hold(next: BroadcastReceiver.PendingResult?) {
        if (next == null) return
        finish()
        result = next
        if (!handler.postDelayed(timeout, LIMIT_MS)) finish()
    }

    fun finish() {
        handler.removeCallbacks(timeout)
        val held = result ?: return
        result = null
        runCatching { held.finish() }
    }

    companion object {
        const val LIMIT_MS = 7_500L
    }
}
