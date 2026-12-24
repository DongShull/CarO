package org.caro.receiver.platform.media

/**
 * 厂商私有方向盘键码表（纯数据）。通用底座只按这张表翻译，不内置任何车型键码；
 * 具体车型的数据由车型契约（[org.caro.receiver.vehicle.api.VendorWheelKeys]）提供，经底座转成这里的中性形式。
 *
 * 平台模块不认车型，所有字段默认都是空表 / 通用文案；车型专属文案（例如日志里的键名与去重说明）也由车型提供。
 */
data class VendorKeyTable(
    /** 厂商私有键码 → 标准安卓键码（中性值）。不在表里的键码原样交给标准处理。 */
    val normalized: Map<Int, Int> = emptyMap(),
    /** 一次按键会先后下发的配对语音键码。 */
    val pairedVoiceKeys: Set<Int> = emptySet(),
    /** 配对语音键去重窗口（毫秒）；0 = 不去重。 */
    val pairedVoiceDedupeMillis: Long = 0L,
    /** 「语音键仅长按」时要放行给原车的短按语音键码。 */
    val shortPressVoiceKeys: Set<Int> = emptySet(),
    /** 命中就直接放行原车、不消费、不发键的键码（例如全景影像键）。 */
    val passThroughKeys: Set<Int> = emptySet(),
    /** 日志用键名（键码 → 名称）。 */
    val labels: Map<Int, String> = emptyMap(),
    /** 配对语音键去重命中时日志里的说明。 */
    val pairedVoiceDedupeNote: String = "配对语音键去重，不重复转发",
    /** 命中直通键时日志里的说明。 */
    val passThroughNote: String = "判定=放行、未消费、未发媒体键",
)
