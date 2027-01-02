package org.caro.receiver.connection

import org.caro.receiver.core.session.DesktopMode
import org.caro.receiver.core.session.DesktopSession

object ProjectionDpi {
    const val MIN = 120
    const val MAX = 640
    const val STEP = 10
    const val STEPS = (MAX - MIN) / STEP - 1

    fun normalize(value: Int) = ((value.coerceIn(MIN, MAX) + STEP / 2) / STEP) * STEP

    fun initial(saved: Any?, mode: DesktopMode, oldScale: Any?, upgraded: Boolean, screen: () -> ScreenSpec): Int {
        if (saved is Int) return normalize(saved)
        val scale = (oldScale as? Int)?.takeIf { it in DisplayPlan.UI_SCALE_CHOICES }
            ?: if (upgraded) DisplayPlan.DEFAULT_UI_SCALE else null
        if (mode == DesktopMode.CLASSIC && scale != null) {
            val spec = screen()
            if (spec.width > 0 && spec.height > 0 && spec.densityDpi > 0 && spec.autoFps > 0) {
                return normalize(DisplayPlan.resolve(spec, ResolutionChoice.Auto, 0, scale).dpi)
            }
        }
        return DesktopSession.DEFAULT_FUSION_DPI
    }
}
