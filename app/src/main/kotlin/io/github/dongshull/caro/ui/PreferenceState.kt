package io.github.dongshull.caro.ui

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

@Composable
internal fun <T> observePreference(store: SharedPreferences, read: () -> T): T {
    var revision by remember(store) { mutableIntStateOf(0) }
    DisposableEffect(store) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
        store.registerOnSharedPreferenceChangeListener(listener)
        revision++
        onDispose { store.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return remember(store, revision, read) { read() }
}
