package org.caro.receiver

import android.app.PendingIntent
import android.content.Context
import android.content.Intent

object AppIntents {
    /** 打开首页（通知、系统 VPN 设置里点本连接时用）。 */
    fun openApp(context: Context): PendingIntent {
        val intent = Intent().setClassName(context.packageName, "org.caro.receiver.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}
