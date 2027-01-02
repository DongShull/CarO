package org.caro.receiver.connection

import org.caro.receiver.core.session.DesktopMode
import kotlin.test.Test
import kotlin.test.assertEquals

class ProjectionDpiTest {
    private val screen = ScreenSpec(1920, 1080, 240, 60)

    @Test fun sliderCoversAll53ValuesAndClampsBeforeRounding() {
        assertEquals(51, ProjectionDpi.STEPS)
        for (dpi in 120..640 step 10) assertEquals(dpi, ProjectionDpi.normalize(dpi))
        assertEquals(120, ProjectionDpi.normalize(Int.MIN_VALUE))
        assertEquals(640, ProjectionDpi.normalize(Int.MAX_VALUE))
        assertEquals(170, ProjectionDpi.normalize(174))
        assertEquals(180, ProjectionDpi.normalize(175))
    }

    @Test fun savedDpiWinsOverOldScaleAndIsStableAfterMigration() {
        for (mode in DesktopMode.values()) {
            for ((saved, expected) in listOf(1 to 120, 187 to 190, 900 to 640, 200 to 200)) {
                assertEquals(expected, ProjectionDpi.initial(saved, mode, 65, true) { error("无需读取屏幕") })
            }
        }
    }

    @Test fun classicUpgradePreservesImplicitStandardAndAllOldScales() {
        for ((scale, expected) in listOf(null to 240, 100 to 240, 85 to 200, 75 to 180, 65 to 160, 42 to 240)) {
            assertEquals(expected, ProjectionDpi.initial(null, DesktopMode.CLASSIC, scale, true) { screen })
        }
        assertEquals(120, ProjectionDpi.initial(null, DesktopMode.CLASSIC, 65, true) { screen.copy(densityDpi = 160) })
    }

    @Test fun freshInstallFusionUpgradeAndInvalidInputsUseDefault() {
        assertEquals(170, ProjectionDpi.initial(null, DesktopMode.CLASSIC, null, false) { screen })
        assertEquals(170, ProjectionDpi.initial(null, DesktopMode.FUSION, 65, true) { screen })
        assertEquals(170, ProjectionDpi.initial("invalid", DesktopMode.CLASSIC, "invalid", false) { screen })
        assertEquals(170, ProjectionDpi.initial(null, DesktopMode.CLASSIC, 85, true) { screen.copy(width = 0) })
    }

    @Test fun classicAndFusionSnapshotSharedDpiAndDensityUntilReconnect() {
        for (mode in listOf(DesktopMode.CLASSIC, DesktopMode.FUSION)) {
            var saved = 310
            fun connect() = DisplayPlan.forHiCar(screen, 30, mode, { error("不应读取百分比") }) { saved }
            val first = connect()
            saved = 640
            assertEquals(310, first.dpi)
            assertEquals(310 / 160.0, first.density)
            assertEquals(1920 to 1080, first.width to first.height)
            assertEquals(30, first.fps)
            assertEquals(640, connect().dpi)
        }
    }

    @Test fun mirrorKeepsPercentageWithoutReadingSharedDpi() {
        val display = DisplayPlan.forHiCar(screen, 0, DesktopMode.MIRROR, { 85 }) { error("镜像不读取共享 DPI") }
        assertEquals(204, display.dpi)
        assertEquals(204 / 160.0, display.density)
    }
}
