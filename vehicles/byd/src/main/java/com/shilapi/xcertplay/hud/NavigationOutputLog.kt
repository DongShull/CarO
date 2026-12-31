package com.shilapi.xcertplay.hud

import org.caro.receiver.platform.log.Log

internal object NavigationOutputLog {
    private const val MAX_LINES_PER_KEY = 12
    private val lock = Any()
    private val current = LinkedHashMap<String, String>()
    private val written = HashMap<String, Int>()
    private var owner: Any? = null
    private var sink: ((String) -> Unit)? = null

    fun attach(owner: Any, sink: (String) -> Unit) {
        val state = synchronized(lock) {
            this.owner = owner
            this.sink = sink
            written.clear()
            current.values.toList()
        }
        state.forEach { line -> runCatching { sink("导航输出（当前）：$line") } }
    }

    fun detach(owner: Any) = synchronized(lock) {
        if (this.owner !== owner) return@synchronized
        this.owner = null
        sink = null
    }

    fun note(tag: String, key: String, message: String) {
        val delivery = synchronized(lock) {
            if (current[key] == message) return
            current[key] = message
            val target = sink ?: return@synchronized null
            val count = (written[key] ?: 0) + 1
            written[key] = count
            if (count <= MAX_LINES_PER_KEY) target to "导航输出：$message" else null
        }
        runCatching { Log.i(tag, message) }
        delivery?.let { (target, line) -> runCatching { target(line) } }
    }
}
