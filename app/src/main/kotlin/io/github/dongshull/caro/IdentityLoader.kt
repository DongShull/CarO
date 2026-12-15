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

    fun load(context: Context): Result {
        cached?.let { return it }
        if (!BuildConfig.DEBUG) return Result.Missing
        return IdentityResolution.resolveBundled(BuildConfig.DEBUG) { DebugBundledIdentity.read(context) }
            .also { cached = it }
    }

    fun select(bytes: ByteArray) {
        val result = IdentityResolution.resolve(StoredText.Present(IdentityJson.decodeUtf8(bytes)))
        require(result is Result.Loaded)
        cached = result
    }
}
