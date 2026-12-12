package io.github.dongshull.caro.root

import android.content.Context
import android.content.SharedPreferences
import io.github.dongshull.caro.projection.api.ProjectionWifiBand
import io.github.dongshull.caro.settings.AppSettings

internal object RootOptions {
    const val WIFI_5_GHZ = "wifi_5_ghz"

    fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences("caro_root_options", Context.MODE_PRIVATE)

    fun enabled(context: Context, key: String): Boolean =
        RootAccess.available.value == true && preferences(context).getBoolean(key, false)

    fun projectionWifiBand(context: Context, settings: AppSettings = AppSettings(context)): Int =
        if (enabled(context, WIFI_5_GHZ)) ProjectionWifiBand.BAND_5_GHZ else settings.projectionWifiBand
}
