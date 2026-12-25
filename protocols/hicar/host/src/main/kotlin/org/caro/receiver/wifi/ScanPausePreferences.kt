package org.caro.receiver.wifi

import android.content.Context
import androidx.core.content.edit

/** 「连接时暂停车机 WiFi 扫描」的开关和待恢复记号（单独一个 SharedPreferences 文件）。 */
class ScanPausePreferences(context: Context) : PendingJournal {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 设置开关，默认开。 */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    /** 同步写盘：暂停前必须先落盘，进程随时可能没了。 */
    override var pending: Boolean
        get() = prefs.getBoolean(KEY_PENDING, false)
        set(value) = prefs.edit(commit = true) { putBoolean(KEY_PENDING, value) }

    private companion object {
        const val FILE = "caro-scan-pause"
        const val KEY_ENABLED = "enabled"
        const val KEY_PENDING = "pending"
    }
}

