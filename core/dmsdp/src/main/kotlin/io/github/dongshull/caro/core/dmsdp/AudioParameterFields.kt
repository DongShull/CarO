package io.github.dongshull.caro.core.dmsdp

/** ParaAudio 和 AudioParameter 共用的字段语法，字段取值由各方向的协议决定。 */
internal inline fun parseAudioParameterFields(text: String, invalidField: (String) -> Nothing): Map<String, String> {
    val values = HashMap<String, String>()
    for (part in text.split(';', ',')) {
        val trimmed = part.trim()
        if (trimmed.isEmpty()) continue
        val eq = trimmed.indexOf('=')
        if (eq <= 0) invalidField(trimmed)
        values[trimmed.substring(0, eq).trim().lowercase()] = trimmed.substring(eq + 1).trim()
    }
    return values
}
