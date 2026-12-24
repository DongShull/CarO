package org.caro.receiver.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals

class SettingsSnapshotDumpTest {
    @Test
    fun snapshotOmitsLocationPairingAndUnknownSettings() {
        val lines = SettingsSnapshotDump.safeLines(mapOf(
            "solar_last_lat_bits" to 123, "pair_key" to "sample", "unknown" to true,
            "fps" to "unexpected", "debug_low_latency" to true,
        ))
        assertEquals(listOf("[设置] caro-settings debug_low_latency = true"), lines)
    }

    @Test
    fun legacyOffsetInsidePairingKeyRewindsAndLeavesPartialLinePending() {
        val file = kotlin.io.path.createTempFile().toFile()
        try {
            file.writeText("pairKey=demo\nunfinished")
            val (end, body) = AutoLogUploader.readChunk(file, 9, file.length())
            assertEquals(13L, end)
            assertEquals(false, "demo" in body.decodeToString())
            assertEquals(false, "unfinished" in body.decodeToString())
        } finally {
            file.delete()
        }
    }

    @Test
    fun automaticBodyMasksEveryLine() {
        val mac = listOf("02", "AB", "CD", "EF", "00", "01").joinToString(":")
        val body = AutoLogUploader.safeBody("mac=$mac\nlatitude=12.3456\npairKey=sample\n{\"pairing_key\":\"demo key\",\"longitude\":-13.25}\nsolar_last_lat_bits=123456789").decodeToString()
        for (raw in listOf(mac, "12.3456", "sample", "demo key", "13.25", "123456789")) assertEquals(false, raw in body)
    }
}
