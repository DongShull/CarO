package io.github.dongshull.caro

import android.content.Context
import androidx.compose.runtime.Immutable
import io.github.dongshull.caro.core.common.identity.IdentityAssets
import io.github.dongshull.caro.identity.IdentityJson
import io.github.dongshull.caro.identity.IdentityResolution
import io.github.dongshull.caro.identity.StoredText

object IdentityLoader {

    @Immutable
    sealed interface Result {
        class Loaded(val assets: IdentityAssets) : Result
        object Missing : Result

        /** [reason] 不含密钥内容。 */
        class Invalid(val reason: String) : Result
    }

    @Volatile
    private var cached: Result? = null

    fun load(@Suppress("UNUSED_PARAMETER") context: Context): Result = cached ?: Result.Missing

    fun select(bytes: ByteArray) {
        val result = IdentityResolution.resolve(StoredText.Present(IdentityJson.decodeUtf8(bytes)))
        require(result is Result.Loaded)
        cached = result
    }
}
