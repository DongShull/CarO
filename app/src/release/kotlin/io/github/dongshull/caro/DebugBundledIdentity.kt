package io.github.dongshull.caro

import android.content.Context
import io.github.dongshull.caro.identity.StoredText

internal object DebugBundledIdentity {
    fun read(@Suppress("UNUSED_PARAMETER") context: Context): StoredText = StoredText.Absent
}
