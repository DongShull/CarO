package io.github.dongshull.caro.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/** 底部磁贴分档排列与入口图标唯一性单测。 */
class HomeDockLayoutTest {

    @Test
    fun dockTileLayoutMatchesFourTargetScreenTiers() {
        // 思域等矮宽小屏（1024×600）与手机横屏（844×390）采用 2×2 四宫格
        assertEquals(
            DockTileLayout.GRID_2X2,
            resolveDockTileLayout(UiScale.from(1024f, 600f), availableWidthDp = 976f),
        )
        assertEquals(
            DockTileLayout.GRID_2X2,
            resolveDockTileLayout(UiScale.from(844f, 390f), availableWidthDp = 812f),
        )
        // 标准 1280×720 与大平板 1920×1200 采用 1×4 单行
        assertEquals(
            DockTileLayout.ROW_4,
            resolveDockTileLayout(UiScale.from(1280f, 720f), availableWidthDp = 1224f),
        )
        assertEquals(
            DockTileLayout.ROW_4,
            resolveDockTileLayout(UiScale.from(1920f, 1200f), availableWidthDp = 1824f),
        )
        // 容器宽度收窄至 <900dp 时自动回落 2×2 防挤字
        assertEquals(
            DockTileLayout.GRID_2X2,
            resolveDockTileLayout(UiScale.from(1280f, 720f), availableWidthDp = 820f),
        )
    }

    @Test
    fun homeDockAndSettingsCategoryGlyphsAreAllDistinct() {
        val homeEntryGlyphNames = listOf(
            Glyphs.Phone.name,       // 顶栏多手机
            Glyphs.Gear.name,        // 顶栏设置
            Glyphs.FullScreen.name,  // 磁贴1：全屏显示
            Glyphs.Speaker.name,     // 磁贴2：车机声音
            Glyphs.UiScale.name,     // 磁贴3：界面缩放
            Glyphs.Power.name,       // 磁贴4：开机自启
            Glyphs.CarChip.name,     // 车机信息卡头
            Glyphs.Sliders.name,     // 车机信息卡更多设置
            Glyphs.Monitor.name,     // 投屏中回到画面
        )
        assertEquals(homeEntryGlyphNames.size, homeEntryGlyphNames.toSet().size, "首页入口图标不得重复")

        val settingsCategoryGlyphNames = listOf(
            Glyphs.Gear.name,        // 通用
            Glyphs.Wifi.name,        // 连接
            Glyphs.Wheel.name,       // 车辆
            Glyphs.Wrench.name,      // 维护
            Glyphs.Document.name,    // 日志
            Glyphs.UpdateArrow.name, // 更新
        )
        assertEquals(settingsCategoryGlyphNames.size, settingsCategoryGlyphNames.toSet().size, "设置六分类图标不得重复")
    }
}
