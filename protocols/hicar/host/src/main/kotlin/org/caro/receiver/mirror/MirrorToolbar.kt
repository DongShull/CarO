// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

import android.content.Context
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.core.dmsdp.MirrorState
import kotlin.math.roundToInt

/** 窄窗将拖动区放在两组按键中间，宽窗保留四键靠左和右侧拖动区。 */
internal class MirrorToolbar(
    context: Context,
    toggle: () -> Unit,
    expand: () -> Unit,
    minimize: () -> Unit,
    stop: () -> Unit,
) : LinearLayout(context) {
    private val icon = MirrorButton(context, R.string.mirror_enter)
    private val sizeKey = MirrorButton(context, R.string.mirror_expand)
    private val dots = MirrorButton(context, R.string.mirror_move).apply {
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    val dragArea = FrameLayout(context).apply {
        contentDescription = context.getString(R.string.mirror_move)
        addView(dots, FrameLayout.LayoutParams(dp(24), LayoutParams.MATCH_PARENT, Gravity.CENTER))
    }

    init {
        gravity = Gravity.CENTER
        layoutDirection = LAYOUT_DIRECTION_LTR
        bind(icon, toggle)
        icon.setAvailable(false)
        bind(MirrorButton(context, R.string.mirror_minimize), minimize)
        bind(sizeKey, expand)
        bind(MirrorButton(context, R.string.mirror_stop), stop)
        addView(dragArea, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
    }

    private fun bind(button: MirrorButton, action: () -> Unit) {
        button.setOnClickListener { action() }
        addView(button, LayoutParams(dp(40), LayoutParams.MATCH_PARENT))
    }

    fun resize(width: Int, expanded: Boolean) {
        sizeKey.symbol = if (expanded) R.string.mirror_compact else R.string.mirror_expand
        val sizes = MirrorToolbarLayout.fit(width, dp(40), dp(8))
        val keyWidth = sizes.keyWidth
        setPadding(sizes.inset, 0, sizes.inset, 0)
        if (indexOfChild(dragArea) != sizes.dragIndex) {
            // 移动整个拖动区，让触摸和无障碍焦点顺序跟随图标。
            removeView(dragArea)
            addView(dragArea, sizes.dragIndex)
        }
        dots.translationX = sizes.dotsOffset.toFloat()
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child !== dragArea && child.layoutParams.width != keyWidth) {
                child.layoutParams = child.layoutParams.apply { this.width = keyWidth }
            }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    fun update(state: MirrorState, blocked: Boolean, waiting: Boolean) {
        val switch = MirrorSwitchState(state, blocked, waiting)
        icon.symbol = switch.symbol
        icon.setAvailable(switch.enabled)
    }
}

/** 手机明确允许当前方向的切换后才响应点击。 */
internal class MirrorSwitchState(state: MirrorState?, blocked: Boolean, waiting: Boolean) {
    val symbol = when {
        waiting -> R.string.mirror_wait
        state?.independent == true -> R.string.mirror_exit
        else -> R.string.mirror_enter
    }
    val enabled = state != null && state.canSwitch && !state.secure && !blocked && !waiting
}
