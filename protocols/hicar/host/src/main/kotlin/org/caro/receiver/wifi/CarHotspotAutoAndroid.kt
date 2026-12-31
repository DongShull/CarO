package org.caro.receiver.wifi

import android.content.Context
import androidx.core.content.edit
import org.caro.receiver.platform.log.Log

internal fun createCarHotspotAuto(context: Context): CarHotspotAuto = CarHotspotAuto(
    runner = LocalAdbRunner(context, HotspotSwitchCommand.helper, "CarHotspotAuto"),
    journal = CarHotspotAutoPreferences(context),
    worker = ExecutorWorker("caro-car-hotspot-auto"),
    log = { Log.i("CarHotspotAuto", it) },
)
