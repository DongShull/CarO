package org.caro.receiver.diagnostics

import android.content.Context
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileReader

/**
 * 诊断日志的「设置快照」：把应用全部 SharedPreferences 按键脱敏后转储成一行一条的键值清单。
 *
 * 目的：实车问题（如卡顿）与设置项的相关性分析——日志里有了全量设置，就不用逐项追问测试者
 * 「你这个开关是不是开着」。泛化读取 shared_prefs 目录下的全部 XML 文件，新增设置项无需改这里。
 *
 * 脱敏：键名命中 [SENSITIVE_KEY_PATTERN]（蓝牙 MAC、手机列表、令牌类）的值整体替换为 "***"；
 * 位置键只记录有无，在写入启动日志和自动上报前统一处理。
 */
internal object SettingsSnapshotDump {

    private val SENSITIVE_KEY_PATTERN = Regex("(?i)mac|phone|token|secret|password|passwd|credential|udpid|ssid|car_hotspot_name")

    private val locationKey = Regex("(?i)(?:^|_)(?:lat|lon|lng|latitude|longitude|location|gps|coordinates?)(?:_|$)")

    /** 转储全部设置；每行一条 `[设置] 文件 键 = 值`，读不了任何文件都不抛异常。 */
    fun lines(context: Context): List<String> {
        val app = context.applicationContext ?: context
        val dir = File(app.applicationInfo.dataDir, "shared_prefs")
        val files = runCatching {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".xml") }?.sortedBy { it.name } ?: emptyList()
        }.getOrDefault(emptyList())
        if (files.isEmpty()) return listOf("[设置] 无（shared_prefs 目录为空或不可读）")
        val out = ArrayList<String>()
        for (file in files) {
            val name = file.name.removeSuffix(".xml")
            val entries = runCatching { parse(file) }.getOrDefault(emptyList())
            if (entries.isEmpty()) {
                out += "[设置] $name：（空或解析失败）"
                continue
            }
            for ((key, value) in entries) {
                out += formatEntry(name, key, value)
            }
        }
        return out
    }

    /** 解析一份 SharedPreferences XML，返回有序键值对（值统一转成字符串，set 用逗号连接）。 */
    private fun parse(file: File): List<Pair<String, String>> {
        val parser = Xml.newPullParser()
        parser.setInput(FileReader(file))
        val out = ArrayList<Pair<String, String>>()
        var currentKey: String? = null
        val setValue = StringBuilder()
        while (true) {
            val event = parser.next()
            when (event) {
                XmlPullParser.END_DOCUMENT -> return out
                XmlPullParser.START_TAG -> when (parser.name) {
                    "string", "int", "long", "boolean", "float" -> {
                        val key = parser.getAttributeValue(null, "name") ?: continue
                        val value = parser.getAttributeValue(null, "value")
                            ?: parser.nextText().ifEmpty { "" }
                        out += key to value
                    }
                    "set" -> {
                        currentKey = parser.getAttributeValue(null, "name")
                        setValue.clear()
                    }
                }
                XmlPullParser.TEXT -> if (currentKey != null) setValue.append(parser.text)
                XmlPullParser.END_TAG -> when (parser.name) {
                    "string", "int", "long", "boolean", "float" -> Unit
                    "set" -> {
                        currentKey?.let { out += it to setValue.toString().trim() }
                        currentKey = null
                    }
                }
            }
        }
    }

    internal fun formatEntry(name: String, key: String, value: String): String {
        val safeValue = when {
            locationKey.containsMatchIn(key) -> if (value.isBlank()) "无（位置已脱敏）" else "有（位置已脱敏）"
            SENSITIVE_KEY_PATTERN.containsMatchIn(key) -> "***"
            else -> value
        }
        return "[设置] $name $key = $safeValue"
    }
}
