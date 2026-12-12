package io.github.dongshull.caro.startup

import android.content.Context
import android.content.Intent
import java.util.UUID

/** 把导出主界面的连接入口绑定到本应用发起的一次启动。 */
internal object ConnectionLaunchToken {
    private const val EXTRA_TOKEN = "caro_connection_launch_token"

    @Synchronized
    fun attach(context: Context, intent: Intent, source: String, reusePending: Boolean = false): Intent {
        val prefs = context.getSharedPreferences("caro-connection-launch", Context.MODE_PRIVATE)
        val token = (if (reusePending) prefs.getString(source, null) else null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(source, it).apply()
        }
        return intent.putExtra(EXTRA_TOKEN, token)
    }

    @Synchronized
    fun consume(context: Context, intent: Intent, source: String): Boolean {
        val token = intent.getStringExtra(EXTRA_TOKEN)
        intent.removeExtra(EXTRA_TOKEN)
        if (token == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return false
        val prefs = context.getSharedPreferences("caro-connection-launch", Context.MODE_PRIVATE)
        if (prefs.getString(source, null) != token) return false
        return prefs.edit().remove(source).commit()
    }
}
