package io.github.dongshull.caro.platform.log

import android.os.SystemClock

/** One short-lived ticket, only for an explicit UsbManager request from this process. */
object UsbRequestWindow {
    @Volatile private var until = 0L
    fun begin() { until = SystemClock.elapsedRealtime() + 12000 }
    fun end() { until = 0 }
    fun active() = SystemClock.elapsedRealtime() < until
}
