package org.caro.receiver.byd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BydBrandPresetsTest {
    @Test
    fun serviceLoaderDiscoversBydVehicleProviderAndUiPlugin() {
        val provider = java.util.ServiceLoader.load(org.caro.receiver.vehicle.api.VehicleProvider::class.java)
            .firstOrNull { it.id == "byd" }
        assertTrue(provider is BydVehicleProviderEntry, "ServiceLoader 必须发现 BYD 车型 Provider 入口")
        val plugin = java.util.ServiceLoader.load(org.caro.receiver.platform.vehicleui.VehicleUiPlugin::class.java)
            .firstOrNull { it.vehicleId == "byd" }
        assertTrue(plugin is BydVehicleUiPlugin, "ServiceLoader 必须发现 BYD 车型 UI 插件")
        val ui = plugin as BydVehicleUiPlugin
        assertEquals("byd_cluster_song", ui.clusterSongToggleKey)
        assertEquals("CarO-BydRepair", ui.adbRepairLogTag)
        assertTrue("CarO-BydProbe" in ui.logProfileTagPrefixes)
        val nav = ui.wheelPresets.single { it.id == "byd_nav" }
        assertEquals(nav, org.caro.receiver.platform.media.WheelKeyPreset.match(nav.config, ui.wheelPresets))
    }

    @Test
    fun bydPluginProvidesFiveUniquePresetIconsWithinLimit() {
        val presets = BydVehicleUiPlugin().brandPresets
        assertEquals(
            listOf("byd_dynasty", "byd_ocean", "byd_fangchengbao", "byd_denza", "byd_yangwang"),
            presets.map { it.id },
        )
        assertEquals(listOf("王朝", "海洋", "方程豹", "腾势", "仰望"), presets.map { it.label })
        assertEquals(presets.size, presets.map { it.id }.distinct().size)
        assertTrue(presets.all { it.rawRes != 0 })
        val rawDir = java.io.File("src/main/res/raw")
        for (name in listOf(
            "caro_brand_icon_byd_dynasty.png",
            "caro_brand_icon_byd_ocean.png",
            "caro_brand_icon_byd_fangchengbao.png",
            "caro_brand_icon_byd_denza.png",
            "caro_brand_icon_byd_yangwang.png",
        )) {
            val file = java.io.File(rawDir, name)
            assertTrue(file.isFile, "缺少车型内置 502 图标文件：$name")
            val bytes = file.readBytes()
            assertTrue(bytes.size <= 1_380)
        }
    }
}
