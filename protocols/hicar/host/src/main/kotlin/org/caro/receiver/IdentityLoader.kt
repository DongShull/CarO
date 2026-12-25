package org.caro.receiver

import android.content.Context
import org.caro.receiver.protocol.hicar.host.BuildConfig
import androidx.compose.runtime.Immutable
import org.caro.receiver.core.common.identity.IdentityAssets
import org.caro.receiver.identity.IdentityJson
import org.caro.receiver.identity.IdentitySession
import org.caro.receiver.identity.IdentityTooLargeException
import org.caro.receiver.platform.log.Log
import org.caro.receiver.identity.StoredText
import java.io.FileNotFoundException
import java.io.IOException

object IdentityLoader {

    @Immutable
    sealed interface Result {
        class Loaded(val assets: IdentityAssets) : Result
        object Missing : Result

        /** [reason] 不含密钥内容。 */
        class Invalid(val reason: String) : Result
    }

    private val session = IdentitySession(BuildConfig.DEBUG) { Log.i("CarO-Identity", it) }

    fun load(context: Context): Result = session.load { readBundled(context) }

    private fun readBundled(context: Context): StoredText {
        val app = context.applicationContext ?: context
        return try {
            app.assets.open(IdentityAssets.ASSET_FILE_NAME).use {
                StoredText.Present(IdentityJson.decodeUtf8(IdentityJson.readLimited(it)))
            }
        } catch (_: FileNotFoundException) {
            StoredText.Absent
        } catch (_: IdentityTooLargeException) {
            StoredText.Unreadable("文件过大")
        } catch (_: IOException) {
            StoredText.Unreadable("读取失败")
        }
    }

    fun select(read: () -> ByteArray) {
        val file = try {
            StoredText.Present(IdentityJson.decodeUtf8(read()))
        } catch (_: FileNotFoundException) {
            StoredText.Absent
        } catch (_: IdentityTooLargeException) {
            StoredText.Unreadable("文件过大")
        } catch (_: Exception) {
            StoredText.Unreadable("读取失败")
        }
        require(session.select(file)) { "外部身份文件不可用" }
    }
}
