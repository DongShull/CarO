package org.caro.receiver.vehicle

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import org.caro.receiver.vehicle.api.SystemEntry

/** 把车型契约里的系统入口（纯数据）还原成安卓 Intent，供底座/设置页按优先级尝试拉起。 */
internal fun SystemEntry.toIntent(): Intent = Intent().apply {
    action?.let { setAction(it) }
    val pkg = componentPackage
    val cls = componentClass
    if (pkg != null && cls != null) setComponent(ComponentName(pkg, cls))
    dataUri?.let { setData(Uri.parse(it)) }
}

/** 供非 import 扩展函数场景按全限定名调用的包装。 */
internal fun systemEntryIntent(entry: SystemEntry): Intent = entry.toIntent()
