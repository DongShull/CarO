package io.github.dongshull.caro.root

internal object RootBluetooth {
    private val linkMetric = Regex(
        """\brssi\b|connection[_ ]?(?:interval|latency|priority|parameters?)|supervision[_ ]?timeout|link[_ ]?quality""",
        RegexOption.IGNORE_CASE,
    )

    fun linkStats(): String? = RootAccess.run("dumpsys -t 1 bluetooth_manager")
        ?.lineSequence()
        ?.filter { linkMetric.containsMatchIn(it) }
        ?.take(40)
        ?.joinToString("\n")
        ?.ifBlank { null }
}
