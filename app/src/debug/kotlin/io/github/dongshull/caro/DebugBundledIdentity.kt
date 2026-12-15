package io.github.dongshull.caro

import android.content.Context
import io.github.dongshull.caro.core.common.identity.IdentityAssets
import io.github.dongshull.caro.identity.IdentityJson
import io.github.dongshull.caro.identity.StoredText
import java.io.FileNotFoundException
import java.io.IOException

/** 仅 Debug 测试包临时从 debug assets 读取 HiCar 连接参数；正式版不内置也不读取。 */
internal object DebugBundledIdentity {
    fun read(context: Context): StoredText {
        if (!BuildConfig.DEBUG) return StoredText.Absent
        val app = context.applicationContext ?: context
        return try {
            app.assets.open(IdentityAssets.ASSET_FILE_NAME).use {
                StoredText.Present(IdentityJson.decodeUtf8(IdentityJson.readLimited(it)))
            }
        } catch (_: FileNotFoundException) {
            StoredText.Absent
        } catch (_: io.github.dongshull.caro.identity.IdentityTooLargeException) {
            StoredText.Unreadable("文件过大")
        } catch (_: IOException) {
            StoredText.Unreadable("读取失败")
        }
    }
}
