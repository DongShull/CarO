package io.github.dongshull.caro.identity

import io.github.dongshull.caro.IdentityLoader
import io.github.dongshull.caro.core.common.identity.IdentityAssets

// 把安装包里身份参数文件的读取结果变成加载结果。纯逻辑，不引用安卓类。

/** 身份参数文件的读取结果。 */
sealed class StoredText {
    object Absent : StoredText() {
        override fun toString() = "Absent"
    }

    class Present(val text: String) : StoredText() {
        override fun toString() = "Present(${text.length} 字符，内容不显示)"
    }

    /** 文件在，但读不出来（读出错、太大）。[reason] 不含文件内容。 */
    class Unreadable(val reason: String) : StoredText() {
        override fun toString() = "Unreadable($reason)"
    }
}

object IdentityResolution {
    /** 安装包里那份（仅 debug 注入的 `caro-identity.json`）：能用、没有、或者不能用。 */
    fun resolve(bundled: StoredText): IdentityLoader.Result = when (bundled) {
        is StoredText.Present -> parse(bundled.text)
        is StoredText.Unreadable -> IdentityLoader.Result.Invalid(bundled.reason)
        StoredText.Absent -> IdentityLoader.Result.Missing
    }

    /** 仅允许内置读取时（Debug 测试包）才调用 [read]；正式版直接返回缺失。 */
    fun resolveBundled(allowBundled: Boolean, read: () -> StoredText): IdentityLoader.Result =
        if (allowBundled) resolve(read()) else IdentityLoader.Result.Missing

    private fun parse(text: String): IdentityLoader.Result {
        val assets: IdentityAssets = try {
            IdentityJson.parseText(text)
        } catch (e: IllegalArgumentException) {
            // 只取 message：JSON 语法错误的 cause 里可能带一段原文。
            return IdentityLoader.Result.Invalid(e.message ?: "格式不对")
        }
        return IdentityLoader.Result.Loaded(assets)
    }
}

/** A valid manual selection wins for this process. A failed import never replaces a usable identity. */
internal class IdentitySession(
    private val debug: Boolean,
    private val log: (String) -> Unit,
) {
    private var cached: IdentityLoader.Result? = null

    @Synchronized
    fun load(read: () -> StoredText): IdentityLoader.Result {
        cached?.let { return it }
        val result = IdentityResolution.resolveBundled(debug, read)
        report(if (debug) "debug 内置测试身份" else "缺失（正式版仅支持外部文件）", result)
        cached = result
        return result
    }

    @Synchronized
    fun select(file: StoredText): Boolean {
        val result = IdentityResolution.resolve(file)
        report("外部文件", result)
        if (result !is IdentityLoader.Result.Loaded) return false
        cached = result
        return true
    }

    private fun report(source: String, result: IdentityLoader.Result) {
        // Never log the file, URI, parsed object, throwable or arbitrary exception message.
        val status = when (result) {
            is IdentityLoader.Result.Loaded -> "加载成功"
            IdentityLoader.Result.Missing -> "加载失败，缺文件"
            is IdentityLoader.Result.Invalid -> when (result.reason) {
                "读取失败", "文件过大" -> "加载失败，${result.reason}"
                else -> {
                    val field = result.reason.removePrefix("缺少 ")
                    if (field in fieldNames) "加载失败，缺少字段 $field" else "加载失败，解析失败"
                }
            }
        }
        log("HiCar 身份来源=$source $status")
    }

    private val fieldNames = setOf(
        "format", "host", "nearbyKeys", "authService", "modelId", "subModelId", "brand", "deviceName",
        "rootKey", "constA", "constB", "packageName", "serviceType", "envelopeVersion",
    )
}
