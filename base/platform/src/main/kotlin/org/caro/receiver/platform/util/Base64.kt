package org.caro.receiver.platform.util

/** 标准 Base64（RFC 4648 带补齐），不依赖 API 26 才有的 java.util.Base64。 */
object Base64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE = IntArray(128) { -1 }.also { table ->
        for (i in ALPHABET.indices) table[ALPHABET[i].code] = i
    }

    fun encode(data: ByteArray): String {
        val out = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i + 3 <= data.size) {
            val n = (data[i].u() shl 16) or (data[i + 1].u() shl 8) or data[i + 2].u()
            out.append(ALPHABET[n ushr 18]).append(ALPHABET[(n ushr 12) and 63])
                .append(ALPHABET[(n ushr 6) and 63]).append(ALPHABET[n and 63])
            i += 3
        }
        when (data.size - i) {
            1 -> {
                val n = data[i].u() shl 16
                out.append(ALPHABET[n ushr 18]).append(ALPHABET[(n ushr 12) and 63]).append("==")
            }
            2 -> {
                val n = (data[i].u() shl 16) or (data[i + 1].u() shl 8)
                out.append(ALPHABET[n ushr 18]).append(ALPHABET[(n ushr 12) and 63])
                    .append(ALPHABET[(n ushr 6) and 63]).append('=')
            }
        }
        return out.toString()
    }

    private fun Byte.u() = toInt() and 0xFF
}
