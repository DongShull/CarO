package org.caro.receiver.platform.log

/** 广播探针去重汇总（原先放在比亚迪探针文件里，基础日志探针与车型探针共用）。 */
class BroadcastSummary {
    private class Entry(val fields: String, val at: Long, var count: Long = 0)
    private val entries = mutableMapOf<String, Entry>()

    @Synchronized fun record(action: String, fields: String, now: Long): String? {
        val last = entries[action]
        if (last != null) {
            last.count++
            if (fields == last.fields || now - last.at < 1000) return null
        }
        entries[action] = Entry(fields, now)
        return "action=$action 累计=${last?.count ?: 1} $fields"
    }
}
