// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.core.dmsdp

import org.caro.receiver.core.common.MalformedMessageException
import org.caro.receiver.core.common.codec.JsonCodec
import org.caro.receiver.core.dmsdp.DmsdpSession.Outputs
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 独立应用的排版空间，手机桌面仍使用手机自己的尺寸。 */
enum class IndependentLayout { LARGE, STANDARD, COMPACT }

/** 独立投屏展开时可供视频使用的区域，扣除系统栏和窗口边框。 */
data class IndependentArea(val width: Int, val height: Int) {
    init {
        require(width in PIXELS && height in PIXELS) { "独立投屏区域宽高必须在 1..65535 内" }
    }

    override fun hashCode(): Int = java.util.Objects.hash(width, height)
}

/** 投屏像素边界和手机在认证阶段提供的原始分辨率。 */
class MirrorConfig(
    val width: Int,
    val height: Int,
    val phoneWidth: Int,
    val phoneHeight: Int,
    independentLayout: IndependentLayout = IndependentLayout.STANDARD,
    val independentArea: IndependentArea? = null,
) {
    init {
        require(width in PIXELS && height in PIXELS && phoneWidth in PIXELS && phoneHeight in PIXELS) {
            "镜像宽高必须在 1..65535 内"
        }
    }

    val initialState: MirrorState = fit(phoneWidth, phoneHeight)

    // 手机可能只改变编码裁剪框，不重排独立应用。两层协商和进入独立屏使用同一画布，车机本地等比缩放。
    val canvasWidth: Int
    val canvasHeight: Int

    init {
        val w = independentArea?.width ?: width
        val h = independentArea?.height ?: height
        val percent = when (independentLayout) {
            IndependentLayout.LARGE -> 100
            IndependentLayout.STANDARD -> 125
            IndependentLayout.COMPACT -> 160
        }
        // 两边共用 min(布局倍率, 3840 / 长边, 2160 / 短边)，最后才向下取偶数，避免分轴裁剪改变比例。
        val longSide = maxOf(w, h)
        val shortSide = minOf(w, h)
        fun scaled(side: Int) = minOf(
            side * percent / 100,
            side * 3840 / longSide,
            side * 2160 / shortSide,
        ).coerceAtLeast(2) and -2
        canvasWidth = scaled(w)
        canvasHeight = scaled(h)
    }

    internal fun fit(sourceWidth: Int, sourceHeight: Int): MirrorState {
        // 缩放后的一边向下对齐至偶数。先转 Long，避免宽高相乘溢出。
        fun scaled(limit: Int, side: Int, other: Int): Int =
            ((limit.toLong() * side / other).toInt() and -2).coerceAtLeast(1)
        val byWidth = width.toLong() * sourceHeight <= height.toLong() * sourceWidth
        return MirrorState(
            independent = false, canSwitch = false, secure = false,
            width = if (byWidth) width else scaled(height, sourceWidth, sourceHeight),
            height = if (byWidth) scaled(width, sourceHeight, sourceWidth) else height,
        )
    }
}

private val PIXELS = 1..65535

/** [independent] 表示按独立应用尺寸投屏，是否支持切换由手机决定。 */
data class MirrorState(
    val independent: Boolean,
    val canSwitch: Boolean,
    val secure: Boolean,
    val width: Int,
    val height: Int,
) {
    // Kotlin 自动生成的原始类型 hashCode 方法需要 Android 7。
    override fun hashCode(): Int = java.util.Objects.hash(independent, canSwitch, secure, width, height)
}

enum class MirrorCommand { ENTER, EXIT, RESTORE_SIZE, CANCEL_EXIT, FIRST_FRAME }

/** 同一条投屏会话里，手机转屏（1）只换比例，切换应用独立显示（2、3）才改变模式。 */
internal class MirrorSession(
    private val config: MirrorConfig,
    private val send: (Int, ByteArray, Outputs) -> Unit,
) {
    private var ready = false
    private var firstFrame = false
    private var enterAllowed = false
    private var exitAllowed = true
    private var state = config.initialState
    private var small = state
    // 部分手机结束独立窗口后会停帧，既不回 3 也不主动恢复原尺寸。
    private enum class Restore { IDLE, REQUESTED, SIZE_SENT }
    private var restore = Restore.IDLE

    fun command(command: MirrorCommand, out: Outputs) {
        if (command != MirrorCommand.FIRST_FRAME && (!ready || state.secure)) return
        when (command) {
            MirrorCommand.ENTER -> if (!state.independent && state.canSwitch) enter(out)
            // 横屏播放时手机可能不回 3；不提前缩窗，也不阻止之后重试。
            MirrorCommand.EXIT -> if (state.independent && state.canSwitch) {
                restore = Restore.REQUESTED
                reply(3, out)
            }
            MirrorCommand.RESTORE_SIZE -> if (restore == Restore.REQUESTED && state.independent && state.canSwitch) {
                restore = Restore.SIZE_SENT
                reply(3, out, withSize = true, size = small)
            }
            // 等待超时取消本地还原，避免迟到的 7 改变当前窗口。
            MirrorCommand.CANCEL_EXIT -> restore = Restore.IDLE
            MirrorCommand.FIRST_FRAME -> {
                if (!firstFrame && ready) reply(10, out)
                firstFrame = true
            }
        }
    }

    fun receive(data: ByteArray, out: Outputs) {
        val message = try {
            JsonCodec.parseObject(strictUtf8(data, what = "镜像窗口"), "镜像窗口")
        } catch (_: MalformedMessageException) {
            null
        }
        val code = message?.number("stateCode")
        when (code) {
            null -> update(out, state.copy(secure = true))
            1, 3 -> {
                val dimensions = message.details() ?: return
                val width = dimensions.number("width")?.takeIf { it in PIXELS } ?: return
                val height = dimensions.number("height")?.takeIf { it in PIXELS } ?: return
                if (code == 3 || !state.independent) {
                    if (code == 3) {
                        exitAllowed = true
                        restore = Restore.IDLE
                    }
                    update(out, config.fit(width, height).copy(secure = state.secure))
                }
                reply(code, out, withSize = true)
            }
            2 -> enter(out)
            4, 5 -> {
                enterAllowed = code == 5
                update(out)
            }
            6 -> {
                val first = !ready
                ready = true
                update(out, force = first)
                reply(6, out, withSize = true)
                if (first && firstFrame) reply(10, out)
            }
            // 7 只表示窗口通知。只有明确请求过还原并补过原尺寸才据此恢复。
            7 -> if (restore == Restore.SIZE_SENT) {
                restore = Restore.IDLE
                update(out, small.copy(secure = state.secure))
            }
            8, 9 -> {
                exitAllowed = code == 9
                update(out)
            }
            11 -> {
                // 只有明确的布尔 false 才能撤掉遮挡；缺字段、损坏或类型错误时保持遮挡。
                val show = message.details()?.get("show")
                update(out, state.copy(secure = show != JsonPrimitive(false)))
            }
        }
    }

    private fun enter(out: Outputs) {
        restore = Restore.IDLE
        // 独立屏始终使用完整协商画布，手机重复请求时不覆盖原镜像尺寸。
        if (!state.independent) {
            small = state
            update(out, state.copy(independent = true, width = config.canvasWidth, height = config.canvasHeight))
        }
        reply(2, out, withSize = true)
    }

    private fun update(out: Outputs, next: MirrorState = state, force: Boolean = false) {
        val allowed = if (next.independent) exitAllowed else enterAllowed
        val current = next.copy(canSwitch = ready && !next.secure && allowed)
        if (current.secure || !current.canSwitch) {
            restore = Restore.IDLE
        }
        if (force || state != current) {
            state = current
            out.event(DmsdpEvent.MirrorChanged(state))
        }
    }

    private fun reply(code: Int, out: Outputs, withSize: Boolean = false, size: MirrorState = state) {
        // stateData 在外层对象中是字符串。请求还原和通知首帧时发送空串。
        val details = if (!withSize) "" else buildJsonObject {
            put("width", size.width)
            put("height", size.height)
            if (code == 6) {
                put("resolutionWidth", config.phoneWidth)
                put("resolutionHeight", config.phoneHeight)
            }
        }.toString()
        val message = buildJsonObject {
            put("stateCode", code)
            put("stateData", details)
        }
        send(WINDOW, JsonCodec.encodeToUtf8(message), out)
    }

    private fun JsonObject.number(key: String): Int? =
        (get(key) as? JsonPrimitive)?.content?.takeIf(::isAsciiDecimal)?.toIntOrNull()

    private fun JsonObject.details(): JsonObject? = when (val data = get("stateData")) {
        is JsonObject -> data
        is JsonPrimitive -> try {
            JsonCodec.parseObject(data.content, "镜像窗口状态")
        } catch (_: MalformedMessageException) {
            null
        }
        else -> null
    }

    companion object {
        const val WINDOW = 546
    }
}
