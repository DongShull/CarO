package io.github.gcbond.openhc.platform.media

import io.github.gcbond.openhc.projection.api.ProjectionInput

/**
 * 把视图上的触摸换算成发给手机的 [ProjectionInput.Touch]。纯逻辑，不引用安卓类；安卓上用
 * [onMotionEvent][io.github.gcbond.openhc.platform.media.onMotionEvent] 接 MotionEvent。只能在一个线程里用。
 *
 * **坐标**：按 [VideoViewport]（等比缩放、居中、黑边）换算成视频像素。按下点在画面外、离画面边缘超过
 * [edgeSlopPx] 的手指整根忽略（直到它抬起）；按下点在画面里或边缘容差内的手指，之后滑到画面外就钳到边缘像素，
 * 这样拖到边上、从边缘滑入的手势都不会断。
 *
 * **多指**：手机把每个触摸包当成「当前全部触点的快照」，和它记着的按下触点比较：新出现的编号当作这根手指按下，
 * 不见了的编号当作这根手指抬起，其余是移动（只有一根手指、还没出现过多点时按包里的动作原样处理）。所以：
 * - 第一根有效手指按下：马上发 DOWN（只带它）。
 * - 之后手指增减：马上发 MOVE，带剩下的全部有效手指。**不先抬起**——一组手势中途发 UP 会被手机当成真的抬起，
 *   紧接着再按下就成了一次点击（地图上是双击放大）。
 * - 最后一根有效手指抬起：发 UP，只带它自己。手机只在 UP 带 1 个点时才结束这组手势；带多个点的 UP 会被当成移动，
 *   手指在手机上就一直按着。
 * - 中止（CANCEL、[cancel]、画面几何变化）：按上次发出的快照，取编号最小的那个点在原位置发 1 点的 UP，
 *   手机会把这组里其余的点一并抬起。协议里没有「取消」动作。
 *
 * 安卓的指针编号（0～31）直接用作协议的触点编号；一组最多 10 个触点，多出来的手指忽略。
 * 发出的序列满足 [ProjectionInput.Touch] 的约束：DOWN 只在手机那边没有按着的触点时发，UP 只带 1 个当前按着的点，
 * 坐标都在画面内。发送端把某次输入丢了（例如回控连接还没就绪时静默丢弃）会和这里的状态对不上，之后再发会被拒；
 * 这时调用 [reset]（只清状态、不发事件），下一次按下重新开始。
 */
class TouchMapper(
    private val edgeSlopPx: Float = 0f,
) {
    enum class Action { DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP, CANCEL }

    private class Finger(val id: Int) {
        var down = false
        var x = 0f
        var y = 0f

        /** 是否转给手机。按下时决定，之后不变（中止手势时全部改为忽略）。 */
        var accepted = false
    }

    private var viewport: VideoViewport? = null
    private val slots = Array(MAX_POINTER_ID + 1) { Finger(it) }
    private var acceptedCount = 0

    /** MotionEvent 复用的工作数组（仅单线程调用）。 */
    internal var scratchIds = IntArray(MAX_POINTS)
    internal var scratchXs = FloatArray(MAX_POINTS)
    internal var scratchYs = FloatArray(MAX_POINTS)

    /** 手机那边按着的触点：上次发出的 DOWN 或 MOVE 快照（按编号升序）；null 表示没有按着的触点。 */
    private var lastSent: List<ProjectionInput.Point>? = null

    /**
     * 画面几何变了（视图尺寸或视频尺寸，null 表示还不知道）。正在进行的手势按上次的位置结束，
     * 还按着的手指都忽略到抬起为止。
     */
    fun setViewport(viewport: VideoViewport?): List<ProjectionInput.Touch> {
        if (viewport == this.viewport) return emptyList()
        var out: ArrayList<ProjectionInput.Touch>? = null
        if (lastSent != null) {
            out = ArrayList(1)
            endGesture(out)
        } else {
            endGesture(null)
        }
        this.viewport = viewport
        return out ?: emptyList()
    }

    /**
     * 处理一次指针事件。[ids]、[xs]、[ys] 的前 [count] 项是事件里全部指针的编号和视图坐标；
     * [changedId] 是这次按下或抬起的指针（MOVE、CANCEL 时不用）。返回要依次发给手机的触摸事件。
     */
    fun onEvent(
        action: Action,
        changedId: Int,
        count: Int,
        ids: IntArray,
        xs: FloatArray,
        ys: FloatArray,
    ): List<ProjectionInput.Touch> {
        require(count in 0..minOf(ids.size, xs.size, ys.size)) { "指针个数非法" }
        var out: ArrayList<ProjectionInput.Touch>? = null
        fun sink(): ArrayList<ProjectionInput.Touch> = out ?: ArrayList<ProjectionInput.Touch>(1).also { out = it }
        when (action) {
            Action.DOWN -> {
                // 新手势的第一根手指：之前的状态如果没收尾（漏了 UP），先收尾。
                if (lastSent != null) endGesture(sink()) else endGesture(null)
                clearFingers()
                pointerDown(changedId, count, ids, xs, ys, ::sink)
            }
            Action.POINTER_DOWN -> {
                updatePositions(count, ids, xs, ys)
                pointerDown(changedId, count, ids, xs, ys, ::sink)
            }
            Action.MOVE -> {
                updatePositions(count, ids, xs, ys)
                if (lastSent != null) sendSnapshot(::sink)
            }
            Action.POINTER_UP -> {
                updatePositions(count, ids, xs, ys)
                pointerUp(changedId, ::sink)
            }
            Action.UP -> {
                updatePositions(count, ids, xs, ys)
                pointerUp(changedId, ::sink)
                // 最后一根手指抬起：不管还记着什么都清掉。
                if (lastSent != null) endGesture(sink()) else endGesture(null)
                clearFingers()
            }
            Action.CANCEL -> {
                if (lastSent != null) endGesture(sink()) else endGesture(null)
                clearFingers()
            }
        }
        return out ?: emptyList()
    }

    /** 中止当前手势（失去焦点、离开窗口）：手机上按着的一组按上次的位置抬起，还按着的手指忽略到抬起为止。 */
    fun cancel(): List<ProjectionInput.Touch> {
        if (lastSent == null) {
            endGesture(null)
            return emptyList()
        }
        val out = ArrayList<ProjectionInput.Touch>(1)
        endGesture(out)
        return out
    }

    /**
     * 只清状态、不发任何事件：发送端的触摸状态已经和这里对不上（之前的某次输入被丢了），补发的抬起也会被拒，
     * 所以直接清掉。还按着的手指忽略到抬起为止。
     */
    fun reset() {
        endGesture(null)
    }

    private inline fun pointerDown(
        id: Int,
        count: Int,
        ids: IntArray,
        xs: FloatArray,
        ys: FloatArray,
        out: () -> MutableList<ProjectionInput.Touch>,
    ) {
        val index = indexOf(id, count, ids)
        if (index < 0 || id !in 0..MAX_POINTER_ID) return
        val finger = slots[id]
        if (finger.accepted) {
            finger.accepted = false
            acceptedCount--
        }
        finger.down = true
        finger.x = xs[index]
        finger.y = ys[index]
        val vp = viewport ?: return
        if (vp.distanceOutside(finger.x, finger.y) > edgeSlopPx) return
        if (acceptedCount >= MAX_POINTS) return
        finger.accepted = true
        acceptedCount++
        // 手机那边没有按着的触点就按下，否则把新手指放进快照里移动。
        sendSnapshot(out)
    }

    private inline fun pointerUp(id: Int, out: () -> MutableList<ProjectionInput.Touch>) {
        if (id !in 0..MAX_POINTER_ID) return
        val finger = slots[id]
        if (!finger.down) return
        finger.down = false
        val wasAccepted = finger.accepted
        if (wasAccepted) {
            finger.accepted = false
            acceptedCount--
        }
        if (!wasAccepted || lastSent == null) return
        if (acceptedCount > 0) {
            // 还有别的手指：快照里少了这根，手机按差集抬起它，其余的继续按着。
            sendSnapshot(out)
        } else {
            // 最后一根：只带它自己抬起，用这次事件里的位置。
            val vp = checkNotNull(viewport)
            out() += touch(ProjectionInput.Touch.Action.UP, listOf(ProjectionInput.Point(finger.id, vp.videoX(finger.x), vp.videoY(finger.y))))
            lastSent = null
        }
    }

    /** 收尾：手机那边按着的一组按上次发出的位置结束（[out] 为 null 时不发）；所有手指改为忽略。 */
    private fun endGesture(out: MutableList<ProjectionInput.Touch>?) {
        val held = lastSent
        if (held != null && out != null) out += touch(ProjectionInput.Touch.Action.UP, listOf(held[0]))
        lastSent = null
        if (acceptedCount > 0) {
            for (finger in slots) finger.accepted = false
            acceptedCount = 0
        }
    }

    private fun clearFingers() {
        for (finger in slots) {
            finger.down = false
            finger.accepted = false
        }
        acceptedCount = 0
    }

    /** 按当前有效手指发快照：手机那边没按着就发 DOWN，按着时集合或位置变了才发 MOVE。 */
    private inline fun sendSnapshot(out: () -> MutableList<ProjectionInput.Touch>) {
        if (acceptedCount <= 0) return
        val vp = viewport ?: return
        val previous = lastSent
        if (previous != null && previous.size == acceptedCount) {
            var idx = 0
            var unchanged = true
            for (finger in slots) {
                if (!finger.accepted) continue
                val p = previous[idx++]
                if (p.id != finger.id || p.x != vp.videoX(finger.x) || p.y != vp.videoY(finger.y)) {
                    unchanged = false
                    break
                }
            }
            if (unchanged) return
        }
        val points = ArrayList<ProjectionInput.Point>(acceptedCount)
        for (finger in slots) {
            if (!finger.accepted) continue
            points.add(ProjectionInput.Point(finger.id, vp.videoX(finger.x), vp.videoY(finger.y)))
        }
        if (points.isEmpty()) return
        if (previous == null) {
            out() += touch(ProjectionInput.Touch.Action.DOWN, points)
        } else {
            out() += touch(ProjectionInput.Touch.Action.MOVE, points)
        }
        lastSent = points
    }

    private fun touch(action: ProjectionInput.Touch.Action, points: List<ProjectionInput.Point>): ProjectionInput.Touch {
        val vp = checkNotNull(viewport)
        return ProjectionInput.Touch(action, points, vp.videoWidth, vp.videoHeight)
    }

    private fun updatePositions(count: Int, ids: IntArray, xs: FloatArray, ys: FloatArray) {
        for (i in 0 until count) {
            val id = ids[i]
            if (id !in 0..MAX_POINTER_ID) continue
            val finger = slots[id]
            if (!finger.down) continue
            finger.x = xs[i]
            finger.y = ys[i]
        }
    }

    private fun indexOf(id: Int, count: Int, ids: IntArray): Int {
        for (i in 0 until count) if (ids[i] == id) return i
        return -1
    }

    companion object {
        /** 协议一个触摸事件最多带的触点数。 */
        const val MAX_POINTS = 10

        /** 协议触点编号的上限。 */
        const val MAX_POINTER_ID = 31
    }
}
