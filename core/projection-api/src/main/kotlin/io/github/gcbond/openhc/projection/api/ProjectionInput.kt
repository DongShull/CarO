package io.github.gcbond.openhc.projection.api

/**
 * 与具体协议无关的反向控制输入（触摸、物理/方向盘按键、文本）。
 *
 * 宿主界面和按键中心只产出本类型；各协议后端自行转换为对应协议报文（例如 HiCar 的 UIBC、
 * Android Auto 的 InputChannel 或 CarPlay 的 HID 报告）。
 */
sealed class ProjectionInput {

    /**
     * 一次多点触摸快照：坐标为视频画面像素（左上角为原点），[width]/[height] 为对应视频宽高。
     */
    data class Touch(
        val action: Action,
        val points: List<Point>,
        val width: Int,
        val height: Int,
    ) : ProjectionInput() {
        enum class Action { DOWN, UP, MOVE }
    }

    /** 单个触点坐标与触点编号（0..31）。 */
    data class Point(val id: Int, val x: Int, val y: Int)

    /** 物理按键与方向盘按键事件（[keyCode] 采用标准安卓键码，[metaState] 为修饰键位图）。 */
    data class Key(
        val action: Action,
        val keyCode: Int,
        val metaState: Long = 0L,
    ) : ProjectionInput() {
        enum class Action { DOWN, UP }
    }

    /** 文本输入事件。 */
    data class Text(val text: String) : ProjectionInput()
}
