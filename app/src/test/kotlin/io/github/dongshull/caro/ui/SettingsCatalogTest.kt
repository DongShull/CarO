package io.github.dongshull.caro.ui

import io.github.dongshull.caro.R
import io.github.dongshull.caro.update.AppUpdateLogic
import io.github.dongshull.caro.update.UpdateState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 设置页六分类顺序、图标唯一性、归类完整性、搜索过滤与更新红点逻辑单测。 */
class SettingsCatalogTest {

    @Test
    fun sixCategoriesOrderGlyphsAndGradientsAreFixedAndDistinct() {
        val categories = SettingsCategory.entries
        assertEquals(
            listOf(
                SettingsCategory.COMMON,
                SettingsCategory.CONNECTION,
                SettingsCategory.CAR,
                SettingsCategory.TOOLS,
                SettingsCategory.LOGS,
                SettingsCategory.UPDATE,
            ),
            categories,
            "设置页六分类顺序必须固定为：通用/连接/车辆/维护/日志/更新",
        )
        assertEquals(
            listOf("common", "conn", "car", "tools", "logs", "update"),
            categories.map { it.key },
        )

        val glyphNames = categories.map { it.glyph().name }
        assertEquals(glyphNames.size, glyphNames.toSet().size, "六分类图标不得共用：$glyphNames")

        val gradients = categories.map { it.gradient() }
        assertEquals(gradients.size, gradients.toSet().size, "六分类渐变色必须各不相同")
        assertEquals(Palette.TileBlue, SettingsCategory.COMMON.gradient())
        assertEquals(Palette.TilePurple, SettingsCategory.CONNECTION.gradient())
        assertEquals(Palette.TileGreen, SettingsCategory.CAR.gradient())
        assertEquals(Palette.TileAmber, SettingsCategory.TOOLS.gradient())
        assertEquals(Palette.TilePink, SettingsCategory.LOGS.gradient())
        assertEquals(Palette.TileTeal, SettingsCategory.UPDATE.gradient())
    }

    @Test
    fun everyRegisteredSettingRowHasUniqueGlyphAndCategoryMapping() {
        val settingRows = SettingsItemSpec.entries.filterNot {
            it == SettingsItemSpec.LIVE_LOGS_PAGE || it == SettingsItemSpec.VERSION_UPDATE_PAGE
        }
        assertTrue(settingRows.size >= 50, "全部真实设置项应完整登记，实际 ${settingRows.size}")

        val glyphNames = settingRows.map { it.glyph().name }
        val duplicates = glyphNames.groupingBy { it }.eachCount().filterValues { it > 1 }
        assertTrue(duplicates.isEmpty(), "设置行之间不得共用图标图形，发现重复：$duplicates")

        // 确认四大设置分类均有真实设置项归入
        for (cat in listOf(
            SettingsCategory.COMMON,
            SettingsCategory.CONNECTION,
            SettingsCategory.CAR,
            SettingsCategory.TOOLS,
        )) {
            assertTrue(
                settingRows.any { it.category == cat },
                "分类 $cat 至少应包含真实设置项",
            )
        }
    }

    @Test
    fun fullInventoryKeepsItsGroupSizesAndUsesDifferentGlyphsFromNavigation() {
        val groups = SettingsItemSpec.entries.groupingBy { it.category.key to it.groupKey }.eachCount()
        assertEquals(
            mapOf(
                ("common" to "appearance") to 4,
                ("common" to "startup") to 8,
                ("common" to "audio") to 11,
                ("conn" to "wireless") to 9,
                ("conn" to "wired") to 2,
                ("conn" to "multidevice") to 5,
                ("car" to "car_auth") to 1,
                ("car" to "byd") to 5,
                ("car" to "keys") to 7,
                ("car" to "picture") to 2,
                ("tools" to "diagnostics") to 6,
                ("tools" to "repair") to 4,
                ("tools" to "extensions") to 3,
                ("tools" to "about") to 1,
                ("logs" to "logs") to 1,
                ("update" to "update") to 1,
            ),
            groups,
        )
        val glyphs = SettingsCategory.entries.map { it.glyph().name } +
            SettingsItemSpec.entries.map { it.glyph().name }
        assertEquals(glyphs.size, glyphs.toSet().size)
    }

    @Test
    fun searchMatchesTermsFromDifferentPartsOfOneSetting() {
        assertTrue(SettingsSearch.matches("授权 码率", "车机功能授权", "诊断码率"))
        assertFalse(SettingsSearch.matches("授权 蓝牙", "车机功能授权", "诊断码率"))
        assertFalse(SettingsSearch.matches("unlikely-no-match", null, ""))
    }

    @Test
    fun searchFiltersAcrossCategoriesWithAliasesAndMultiWordAnd() {
        // 空白查询返回全量
        assertEquals(SettingsItemSpec.entries.size, SettingsSearch.filterCatalog("   ").size)

        // 跨分类关键字：「高德」命中车辆-比亚迪，「蓝牙」命中通用/连接/维护多分类
        val btHits = SettingsSearch.filterCatalog("蓝牙")
        val btCategories = btHits.map { it.category }.toSet()
        assertTrue(SettingsCategory.COMMON in btCategories, "搜索「蓝牙」应命中通用类启动/声音相关项")
        assertTrue(SettingsCategory.CONNECTION in btCategories, "搜索「蓝牙」应命中连接类回连/地址项")
        assertTrue(SettingsCategory.TOOLS in btCategories, "搜索「蓝牙」应命中维护类蓝牙哨兵项")

        // 别名匹配：wifi → Wi-Fi / WLAN；回连 → 断线恢复/自动连接；主题 → 深浅色；byd → 比亚迪
        assertTrue(SettingsSearch.matches("wifi", "投屏 Wi-Fi 频段"))
        assertTrue(SettingsSearch.matches("WI-FI", "恢复车机 WLAN"))
        assertTrue(SettingsSearch.matches("回连", "无线 HiCar 断线恢复"))
        assertTrue(SettingsSearch.matches("主题", "深浅色"))
        assertTrue(SettingsSearch.matches("byd", "屏蔽比亚迪原生来电浮窗"))

        // 多关键词 AND 组合
        assertTrue(SettingsSearch.matches("比亚迪 歌名", "比亚迪仪表盘显示当前歌名"))
        assertFalse(SettingsSearch.matches("比亚迪 帧率", "比亚迪仪表盘显示当前歌名"))

        // 无匹配关键词返回空列表（用于驱动搜索空态展示）
        assertTrue(SettingsSearch.filterCatalog("不存在的火星功能XYZ").isEmpty())
    }

    @Test
    fun updateBadgeAndSubtitleReuseExistingUpdateState() {
        val sampleRelease = AppUpdateLogic.ReleaseInfo(
            version = AppUpdateLogic.SemanticVersion(0, 3, 63),
            versionName = "0.3.63",
            tagName = "v0.3.63",
            title = "CarO 0.3.63",
            notes = "• 稳定性打磨",
            htmlUrl = "https://github.com/DongShull/CarO/releases/tag/v0.3.63",
            apkName = "CarO-0.3.63.apk",
            apkUrl = "https://github.com/DongShull/CarO/releases/download/v0.3.63/CarO-0.3.63.apk",
            apkSizeBytes = 12_000_000L,
            checksumUrl = null,
            prerelease = false,
        )

        assertFalse(SettingsUpdateIndicator.hasUpdateDot(true, UpdateState.Idle))
        assertFalse(SettingsUpdateIndicator.hasUpdateDot(true, UpdateState.Checking))
        assertFalse(
            SettingsUpdateIndicator.hasUpdateDot(
                true,
                UpdateState.UpToDate("0.3.62", "0.3.62", 0L, AppUpdateLogic.DownloadRoute.DIRECT),
            ),
        )
        assertFalse(SettingsUpdateIndicator.hasUpdateDot(true, UpdateState.Failed("timeout")))

        val available = UpdateState.Available(sampleRelease, AppUpdateLogic.DownloadRoute.DIRECT)
        val downloading = UpdateState.Downloading(sampleRelease, 100L, 1000L, AppUpdateLogic.DownloadRoute.DIRECT, false)
        val ready = UpdateState.ReadyToInstall(sampleRelease, "/tmp/a.apk", AppUpdateLogic.DownloadRoute.DIRECT, true)

        assertTrue(SettingsUpdateIndicator.hasUpdateDot(true, available))
        assertTrue(SettingsUpdateIndicator.hasUpdateDot(true, downloading))
        assertTrue(SettingsUpdateIndicator.hasUpdateDot(true, ready))
        assertFalse(SettingsUpdateIndicator.hasUpdateDot(false, available))

        assertEquals(R.string.settings_cat_update_rail, SettingsUpdateIndicator.railSubtitleRes(true, UpdateState.Idle))
        assertEquals(R.string.settings_cat_update_rail_new, SettingsUpdateIndicator.railSubtitleRes(true, available))
        assertEquals(R.string.settings_cat_update_rail_ready, SettingsUpdateIndicator.railSubtitleRes(true, ready))
        assertEquals(R.string.settings_cat_update_rail, SettingsUpdateIndicator.railSubtitleRes(false, available))
    }

    @Test
    fun categoryKeyParserHandlesAliasesAndDefaultsToCommon() {
        assertEquals(SettingsCategory.COMMON, SettingsCategory.fromKey("common"))
        assertEquals(SettingsCategory.CONNECTION, SettingsCategory.fromKey("conn"))
        assertEquals(SettingsCategory.CAR, SettingsCategory.fromKey("car"))
        assertEquals(SettingsCategory.TOOLS, SettingsCategory.fromKey("tools"))
        assertEquals(SettingsCategory.LOGS, SettingsCategory.fromKey("logs"))
        assertEquals(SettingsCategory.UPDATE, SettingsCategory.fromKey("update"))
        assertEquals(SettingsCategory.COMMON, SettingsCategory.fromKey(null))
        assertEquals(SettingsCategory.COMMON, SettingsCategory.fromKey("unknown"))
    }
}
