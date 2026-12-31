package org.caro.receiver.platform.log

import org.caro.receiver.platform.log.Log

import android.content.Context
import java.text.DateFormat
import java.util.Date

/** Only fixed labels and non-sensitive outcomes belong here. */
object BydResults {
    fun prefs(context: Context) = context.getSharedPreferences("byd_results", Context.MODE_PRIVATE)

    fun record(context: Context, feature: String, result: String) {
        Log.i("CarO-BydResult", "$feature $result")
        val stamp = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date())
        prefs(context).edit().putString(feature, "$stamp  $result").apply()
    }
}
