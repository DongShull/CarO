package org.caro.receiver.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals

class SettingsSnapshotDumpTest {
    @Test
    fun snapshotNeverExposesSolarCoordinateBitsOrHotspotName() {
        for (key in listOf("solar_last_lat_bits", "solar_last_lon_bits")) {
            assertEquals("[设置] demo $key = 有（位置已脱敏）", SettingsSnapshotDump.formatEntry("demo", key, "-123456"))
            assertEquals("[设置] demo $key = 无（位置已脱敏）", SettingsSnapshotDump.formatEntry("demo", key, ""))
        }
        assertEquals("[设置] demo car_hotspot_name = ***", SettingsSnapshotDump.formatEntry("demo", "car_hotspot_name", "demo"))
        assertEquals("[设置] demo debug_low_latency = true", SettingsSnapshotDump.formatEntry("demo", "debug_low_latency", "true"))
    }
}
