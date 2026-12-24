package org.caro.receiver.input

import org.caro.receiver.platform.media.VendorKeyTable
import org.caro.receiver.vehicle.api.VendorWheelKeys

/**
 * 把车型契约里的私有键码表（[VendorWheelKeys]，中性键枚举）转成平台转发器用的标准安卓键码表。
 * 纯数据转换，不引用安卓类，便于单测验证「键码表进车型、转发留底座」。
 */
internal fun toPlatformVendorKeyTable(keys: VendorWheelKeys): VendorKeyTable = VendorKeyTable(
    normalized = keys.normalized.mapValues { it.value.androidKeyCode },
    pairedVoiceKeys = keys.pairedVoiceKeys,
    pairedVoiceDedupeMillis = keys.pairedVoiceDedupeMillis,
    shortPressVoiceKeys = keys.shortPressVoiceKeys,
    passThroughKeys = keys.passThroughKeys,
    labels = keys.labels,
    pairedVoiceDedupeNote = keys.pairedVoiceDedupeNote,
    passThroughNote = keys.passThroughNote,
)
