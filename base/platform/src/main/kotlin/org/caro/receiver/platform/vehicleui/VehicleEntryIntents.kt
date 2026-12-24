package org.caro.receiver.platform.vehicleui

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import org.caro.receiver.vehicle.api.SystemEntry

/** 把车型契约里的系统入口（纯数据）还原成安卓 Intent。 */
object VehicleEntryIntents {
    fun toIntent(entry: SystemEntry): Intent = Intent().apply {
        action?.let { setAction(it) }
        val pkg = entry.componentPackage
        val cls = entry.componentClass
        if (pkg != null && cls != null) setComponent(ComponentName(pkg, cls))
        entry.dataUri?.let { setData(Uri.parse(it)) }
    }
}
