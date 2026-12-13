package io.github.dongshull.caro.audio

import android.app.Notification
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.ServiceCompat
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.AudioPreferences

internal fun Service.startAudioForeground(id: Int, notification: Notification, tag: String) {
    val connected = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
    } else 0
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        AudioPreferences(this).micEnabled && MicPermission.granted(this)
    ) {
        try {
            ServiceCompat.startForeground(this, id, notification, connected or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            return
        } catch (e: SecurityException) {
            Log.w(tag, "系统拒绝麦克风前台服务类型，按 connectedDevice 继续投屏：${e.message}")
        }
    }
    ServiceCompat.startForeground(this, id, notification, connected)
}
