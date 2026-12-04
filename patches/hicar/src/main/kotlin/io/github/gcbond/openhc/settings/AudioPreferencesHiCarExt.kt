package io.github.gcbond.openhc.settings

import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioTransport
import io.github.gcbond.openhc.core.dmsdp.audio.MicProfile
import io.github.gcbond.openhc.core.dmsdp.audio.PcmVerdict
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneRef
import io.github.gcbond.openhc.core.session.AudioSettings
import io.github.gcbond.openhc.core.session.MicSettings

internal val AudioPreferences.codec: AudioCodec
    get() = if (codecId == AudioPreferences.VALUE_AAC) AudioCodec.AAC else AudioCodec.PCM

internal val AudioPreferences.transport: AudioTransport
    get() = if (transportId == AudioPreferences.VALUE_UDP) AudioTransport.UDP else AudioTransport.TCP

internal fun AudioPreferences.micSettings(permissionGranted: Boolean): MicSettings? =
    if (micEnabled && permissionGranted) MicSettings(if (micDeclareProfile) MicProfile.PCM_16K_MONO else null) else null

internal fun AudioPreferences.toSettings(): AudioSettings? = if (enabled) {
    AudioSettings(
        transport = transport,
        codec = codec,
        multiBus = multiBus,
        aacPhones = if (codec == AudioCodec.PCM) pcmFallbacks().aacPhones() else emptySet(),
        udpPhones = udpPhones(),
    )
} else {
    null
}

internal fun AudioPreferences.recordPcmVerdict(
    key: String,
    name: String?,
    verdict: PcmVerdict,
    nowMillis: Long,
): PcmPhoneRecord = recordPcmVerdictRaw(
    key = key,
    name = name,
    failure = verdict.failure,
    cautiousThreshold = verdict == PcmVerdict.UNPLAYABLE,
    label = verdict.label,
    nowMillis = nowMillis,
)

internal fun AudioPreferences.addUdpPhone(phone: PhoneRef) {
    addUdpPhoneEntry(
        entryMatcher = { PhoneRef.entryOf(it, phone.key) },
        listEntry = phone.listEntry,
    )
}

internal fun PcmFallbackBook.record(
    key: String,
    name: String?,
    verdict: PcmVerdict,
    nowMillis: Long,
): PcmPhoneRecord = recordRaw(
    key = key,
    name = name,
    failure = verdict.failure,
    cautiousThreshold = verdict == PcmVerdict.UNPLAYABLE,
    label = verdict.label,
    nowMillis = nowMillis,
)
