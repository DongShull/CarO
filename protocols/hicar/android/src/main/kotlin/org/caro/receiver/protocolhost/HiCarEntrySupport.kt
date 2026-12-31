package org.caro.receiver.protocolhost

private val CORE_CONTROL_TYPES = listOf(506, 501, 502, 2, 503, 504, 523, 505, 509, 550)
private val METADATA_TYPES = listOf(514, 515, 516, 517, 530, 531, 555, 556)
private val SESSION_AUX_TYPES = listOf(508, 511, 518, 519, 521, 522, 528, 529, 532, 533, 535, 537, 542, 545, 546)
private val INTEGRATED_TYPE_SET = (CORE_CONTROL_TYPES + METADATA_TYPES + SESSION_AUX_TYPES).toSet()

/** 判断一个 HiCar 能力条目是否由本机集成实现支持（而非需要外部手机/后端）。 */
fun isIntegratedCapabilityEntry(entry: ProtocolCapabilityRegistry.Entry): Boolean =
    entry.type in INTEGRATED_TYPE_SET || entry.state == ProtocolCapabilityRegistry.Availability.AVAILABLE
