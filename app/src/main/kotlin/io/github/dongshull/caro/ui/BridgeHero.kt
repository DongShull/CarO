package io.github.dongshull.caro.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.device.LocalDeviceProfile
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

// ------------------------------------------------------------------ 桥梁主视觉状态契约（预留全 14 状态接口）

/**
 * 桥梁主视觉语义场景：完整预留原型 v15 全部 14 个首页状态。
 * 组件只负责按传入规格渲染，不包含任何连接/状态机逻辑。
 */
internal enum class BridgeScene {
    /** 空闲：等待上桥。 */
    IDLE,

    /** 正在准备：左右塔灯交替闪烁。 */
    PREPARING,

    /** 等待扫码：左塔灯亮，桥中央升起扫码白卡。 */
    WAITING_FOR_SCAN,

    /** 连接中：四站逐站推进、光包沿桥面行进、塔灯依次点亮。 */
    CONNECTING,

    /** 无线投屏中：双向闭环光流、四站全绿、双塔灯常绿。 */
    PROJECTING,

    /** 断开中：光流熄灭、环境光晕减弱。 */
    STOPPING,

    /** 恢复中：双向光流加速、塔灯闪烁。 */
    RECOVERING,

    /** 有线：等待插线（左岸手机变灰）。 */
    WAIT_PLUG,

    /** 有线：等待 USB 授权（右岸车机侧琥珀呼吸框）。 */
    USB_PERMISSION,

    /** 有线：等待手机确认（左岸手机侧琥珀呼吸框）。 */
    CONFIRM_ON_PHONE,

    /** 有线：配对中（桥中央六位连接码面板）。 */
    PAIRING,

    /** 有线投屏中：双向闭环光流、四站全绿。 */
    WIRED_PROJECTING,

    /** 警告：需要关闭 USB 调试（双塔灯琥珀闪）。 */
    WARN_USB_DEBUG,

    /** 警告：需要拔线重插（双塔灯琥珀闪）。 */
    WARN_REPLUG,
}

/** 桥塔顶灯模式（左右塔可独立控制）。 */
internal enum class TowerLampMode {
    OFF,
    ACTIVE_ACCENT,
    DONE_POSITIVE,
    BLINK_ACCENT,
    WARN_AMBER_BLINK,
}

/** 桥面四站单站状态。 */
internal enum class BridgeStageStatus {
    /** 未到达：中性灰。 */
    PENDING,

    /** 进行中：品牌蓝发光。 */
    ACTIVE,

    /** 已完成：绿色。 */
    DONE,
}

/**
 * 桥梁主视觉纯渲染规格：由调用方按状态机生成并传入 [BridgeHero]。
 */
@Immutable
internal data class BridgeHeroSpec(
    val scene: BridgeScene = BridgeScene.IDLE,
    /** 是否启用双向车道光流（上行蓝光包向右、下行绿光包向左）。 */
    val flowActive: Boolean = false,
    /** 光流速度倍率：1.0 为标准速度（0.8s/节拍），1.8 为恢复加速，0 为静止。 */
    val flowSpeed: Float = 0f,
    /** 是否在桥面横线上展示四个阶段站。 */
    val showStages: Boolean = false,
    /** 四站状态（固定 4 项：①蓝牙握手·认证 ②组建网络 ③投屏协商 ④开始投屏）。 */
    val stageStatuses: List<BridgeStageStatus> = List(BridgeGeometry.STAGE_COUNT) { BridgeStageStatus.PENDING },
    /** 当前进行中的站索引（0..3），-1 表示无推进光包。 */
    val activeStageIndex: Int = -1,
    /** 左塔顶灯模式。 */
    val leftLamp: TowerLampMode = TowerLampMode.OFF,
    /** 右塔顶灯模式。 */
    val rightLamp: TowerLampMode = TowerLampMode.OFF,
    /** 左岸手机变灰（等待插线态）。 */
    val phoneDimmed: Boolean = false,
    /** 左岸手机琥珀呼吸圈（手机确认态）。 */
    val phonePulseWarn: Boolean = false,
    /** 右岸车机琥珀呼吸圈（USB 授权态）。 */
    val carPulseWarn: Boolean = false,
    /** 环境光晕强度（0..1，断开中降至 0.35）。 */
    val ambientAlpha: Float = 1f,
    /** 车道方向文案透明度（空闲 0.35，活跃 1.0）。 */
    val laneLabelAlpha: Float = 0.35f,
) {
    /** 当前视觉态是否需要驱动循环动画（空闲态返回 false，避免后台空转动画耗电）。 */
    val needsAnimation: Boolean
        get() = flowActive ||
            activeStageIndex in 0 until BridgeGeometry.STAGE_COUNT ||
            leftLamp == TowerLampMode.BLINK_ACCENT ||
            leftLamp == TowerLampMode.WARN_AMBER_BLINK ||
            rightLamp == TowerLampMode.BLINK_ACCENT ||
            rightLamp == TowerLampMode.WARN_AMBER_BLINK ||
            phonePulseWarn ||
            carPulseWarn

    companion object {
        /** 按原型 v15 状态表构建各场景的标准桥梁渲染规格。 */
        fun forScene(scene: BridgeScene, activeStage: Int = 0): BridgeHeroSpec = when (scene) {
            BridgeScene.IDLE -> BridgeHeroSpec(
                scene = scene,
                flowActive = false,
                flowSpeed = 0f,
                showStages = false,
                leftLamp = TowerLampMode.OFF,
                rightLamp = TowerLampMode.OFF,
                laneLabelAlpha = 0.35f,
            )

            BridgeScene.PREPARING -> BridgeHeroSpec(
                scene = scene,
                flowActive = false,
                flowSpeed = 0f,
                showStages = false,
                leftLamp = TowerLampMode.BLINK_ACCENT,
                rightLamp = TowerLampMode.BLINK_ACCENT,
                laneLabelAlpha = 0.48f,
            )

            BridgeScene.WAITING_FOR_SCAN -> BridgeHeroSpec(
                scene = scene,
                flowActive = false,
                flowSpeed = 0f,
                showStages = false,
                leftLamp = TowerLampMode.ACTIVE_ACCENT,
                rightLamp = TowerLampMode.OFF,
                laneLabelAlpha = 0.42f,
            )

            BridgeScene.CONNECTING -> {
                val clamped = activeStage.coerceIn(0, BridgeGeometry.STAGE_COUNT - 1)
                BridgeHeroSpec(
                    scene = scene,
                    flowActive = true,
                    flowSpeed = 0.85f,
                    showStages = true,
                    stageStatuses = List(BridgeGeometry.STAGE_COUNT) { idx ->
                        when {
                            idx < clamped -> BridgeStageStatus.DONE
                            idx == clamped -> BridgeStageStatus.ACTIVE
                            else -> BridgeStageStatus.PENDING
                        }
                    },
                    activeStageIndex = clamped,
                    leftLamp = if (clamped == 0) TowerLampMode.ACTIVE_ACCENT else TowerLampMode.DONE_POSITIVE,
                    rightLamp = when {
                        clamped == 0 -> TowerLampMode.OFF
                        clamped == 1 -> TowerLampMode.ACTIVE_ACCENT
                        else -> TowerLampMode.DONE_POSITIVE
                    },
                    laneLabelAlpha = 0.92f,
                )
            }

            BridgeScene.PROJECTING, BridgeScene.WIRED_PROJECTING -> BridgeHeroSpec(
                scene = scene,
                flowActive = true,
                flowSpeed = 1.0f,
                showStages = true,
                stageStatuses = List(BridgeGeometry.STAGE_COUNT) { BridgeStageStatus.DONE },
                activeStageIndex = -1,
                leftLamp = TowerLampMode.DONE_POSITIVE,
                rightLamp = TowerLampMode.DONE_POSITIVE,
                laneLabelAlpha = 1.0f,
            )

            BridgeScene.STOPPING -> BridgeHeroSpec(
                scene = scene,
                flowActive = false,
                flowSpeed = 0f,
                showStages = false,
                leftLamp = TowerLampMode.OFF,
                rightLamp = TowerLampMode.OFF,
                ambientAlpha = 0.35f,
                laneLabelAlpha = 0.35f,
            )

            BridgeScene.RECOVERING -> BridgeHeroSpec(
                scene = scene,
                flowActive = true,
                flowSpeed = 1.8f,
                showStages = false,
                leftLamp = TowerLampMode.WARN_AMBER_BLINK,
                rightLamp = TowerLampMode.WARN_AMBER_BLINK,
                laneLabelAlpha = 0.90f,
            )

            BridgeScene.WAIT_PLUG -> BridgeHeroSpec(
                scene = scene,
                flowActive = false,
                flowSpeed = 0f,
                showStages = false,
                phoneDimmed = true,
                laneLabelAlpha = 0.35f,
            )

            BridgeScene.USB_PERMISSION -> BridgeHeroSpec(
                scene = scene,
                flowActive = false,
                flowSpeed = 0f,
                showStages = false,
                carPulseWarn = true,
                laneLabelAlpha = 0.38f,
            )

            BridgeScene.CONFIRM_ON_PHONE -> BridgeHeroSpec(
                scene = scene,
                flowActive = false,
                flowSpeed = 0f,
                showStages = false,
                phonePulseWarn = true,
                laneLabelAlpha = 0.38f,
            )

            BridgeScene.PAIRING -> BridgeHeroSpec(
                scene = scene,
                flowActive = false,
                flowSpeed = 0f,
                showStages = false,
                leftLamp = TowerLampMode.ACTIVE_ACCENT,
                rightLamp = TowerLampMode.OFF,
                laneLabelAlpha = 0.42f,
            )

            BridgeScene.WARN_USB_DEBUG, BridgeScene.WARN_REPLUG -> BridgeHeroSpec(
                scene = scene,
                flowActive = false,
                flowSpeed = 0f,
                showStages = false,
                leftLamp = TowerLampMode.WARN_AMBER_BLINK,
                rightLamp = TowerLampMode.WARN_AMBER_BLINK,
                laneLabelAlpha = 0.35f,
            )
        }
    }
}

// ------------------------------------------------------------------ 原型 v15 悬索桥纯几何坐标（可被 JVM 单测校验）

internal data class BridgePoint(val x: Float, val y: Float)

internal data class BridgeStageAnchor(
    val index: Int,
    val x: Float,
    val y: Float,
    val labelY: Float,
    val badgeText: String,
)

/**
 * 严格对齐原型 `ui-prototype-v15.html` 的悬索桥坐标系（viewBox 640×300）。
 * 四站落位：①蓝牙握手·认证 x=58（手机与桥交界处）；②组建网络 x=213（左塔竖线上）；
 * ③投屏协商 x=426（右塔处 x≈426/640）；④开始投屏 x=600（桥与车机屏之间）。
 */
internal object BridgeGeometry {
    const val VIEW_WIDTH = 640f
    const val VIEW_HEIGHT = 300f
    const val STAGE_COUNT = 4

    const val LEFT_TOWER_X = 213f
    const val RIGHT_TOWER_X = 427f
    const val TOWER_TOP_Y = 52f
    const val TOWER_BOTTOM_Y = 196f
    const val LAMP_Y = 48f
    const val LAMP_RADIUS = 6f

    /** 9 根垂直吊索（x, topY, bottomY）。 */
    val HANGERS = listOf(
        Triple(70f, 164f, 184f),
        Triple(120f, 138f, 182f),
        Triple(166f, 98f, 181f),
        Triple(266f, 104f, 179f),
        Triple(320f, 122f, 178f),
        Triple(374f, 104f, 179f),
        Triple(474f, 98f, 181f),
        Triple(520f, 138f, 182f),
        Triple(570f, 164f, 184f),
    )

    /** 四个阶段站在桥面横线上的固定落位（对照原型 v15 lines 548-567）。 */
    val STATIONS = listOf(
        BridgeStageAnchor(index = 0, x = 58f, y = 187f, labelY = 158f, badgeText = "1"),
        BridgeStageAnchor(index = 1, x = 213f, y = 179f, labelY = 150f, badgeText = "2"),
        BridgeStageAnchor(index = 2, x = 426f, y = 180f, labelY = 152f, badgeText = "3"),
        BridgeStageAnchor(index = 3, x = 600f, y = 189f, labelY = 160f, badgeText = "✓"),
    )

    /** 桥面二次贝塞尔曲线 `M 2 190 Q 320 172 638 190` 在参数 t∈[0,1] 处的精确点。 */
    fun deckPoint(t: Float): BridgePoint {
        val u = t.coerceIn(0f, 1f)
        return BridgePoint(
            x = 2f + 636f * u,
            y = 190f - 36f * u * (1f - u),
        )
    }

    /** 上行车道（画面 · 音频 →，手机→车机）`M 6 182 Q 320 164 634 182` 在 t∈[0,1] 处的精确点。 */
    fun laneUpPoint(t: Float): BridgePoint {
        val u = t.coerceIn(0f, 1f)
        return BridgePoint(
            x = 6f + 628f * u,
            y = 182f - 36f * u * (1f - u),
        )
    }

    /** 下行车道（← 触控 · 车辆信息，车机→手机）`M 634 200 Q 320 182 6 200` 在 t∈[0,1] 处的精确点。 */
    fun laneDownPoint(t: Float): BridgePoint {
        val u = t.coerceIn(0f, 1f)
        return BridgePoint(
            x = 634f - 628f * u,
            y = 200f - 36f * u * (1f - u),
        )
    }

    /** 指定阶段站在桥面参数 t∈[0,1] 上的归一化进度（供推进光包使用）。 */
    fun stageProgress(stageIndex: Int): Float {
        val anchor = STATIONS.getOrElse(stageIndex.coerceIn(0, STAGE_COUNT - 1)) { STATIONS.first() }
        return ((anchor.x - 2f) / 636f).coerceIn(0f, 1f)
    }
}

// ------------------------------------------------------------------ 桥梁主视觉 Compose 组件

/**
 * CarO「桥梁」主视觉组件：
 * - 左岸极简手机线条 + 右岸极简车机屏 + 中央悬索桥（双塔/主缆/吊索/桥面/水面倒影/环境光晕）；
 * - 双向闭环光流：上行蓝光包向右「画面 · 音频 →」，下行绿光包向左「← 触控 · 车辆信息」；
 * - 桥面四站节点 + 独立左右塔灯；支持通过 [centerOverlay] 在桥中央浮现扫码白卡或配对码面板。
 */
@Composable
internal fun BridgeHero(
    spec: BridgeHeroSpec,
    modifier: Modifier = Modifier,
    animationsEnabled: Boolean = LocalDeviceProfile.current.enableUiAnimations,
    statusAccessibilityLabel: String? = null,
    centerOverlay: (@Composable BoxScope.() -> Unit)? = null,
) {
    val scale = LocalUiScale.current
    val effectsEnabled = LocalDeviceProfile.current.enableUiEffects
    val runAnimation = animationsEnabled && spec.needsAnimation

    // 仅在需要动画时创建无线循环时钟；空闲/静态态零帧开销。
    val flowPhase: Float
    val pulsePhase: Float
    val packetPhase: Float
    if (runAnimation) {
        val transition = rememberInfiniteTransition(label = "bridge_hero")
        val flowDurationMs = if (spec.flowSpeed > 0f) {
            (2400f / spec.flowSpeed).roundToInt().coerceIn(700, 4800)
        } else {
            2400
        }
        val f by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = flowDurationMs, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "bridge_flow",
        )
        val p by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "bridge_pulse",
        )
        val pkt by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1350, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "bridge_packet",
        )
        flowPhase = f
        pulsePhase = p
        packetPhase = pkt
    } else {
        flowPhase = 0.25f
        pulsePhase = 0.5f
        packetPhase = 0.65f
    }

    val cdText = statusAccessibilityLabel?.let { stringResource(R.string.bridge_cd_stage, it) }
    val defaultHeight = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 166.dp
        ScreenTier.COMPACT_CAR -> 212.dp
        ScreenTier.STANDARD -> 252.dp
        ScreenTier.LARGE_TABLET -> scale.dp(296f, minDp = 260f, maxDp = 360f)
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .then(if (cdText != null) Modifier.semantics { contentDescription = cdText } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        val boundedHeight = if (constraints.hasBoundedHeight && maxHeight > 0.dp) maxHeight else defaultHeight
        val stageW = maxWidth
        val stageH = boundedHeight.coerceAtLeast(120.dp)

        // 按容器宽高等比推导左右岸设备尺寸，保证中央桥跨度始终 ≥ 56%，任何屏幕不裁切。
        val captionGap = if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) 4.dp else 6.dp
        val captionReserve = if (scale.tier == ScreenTier.ULTRA_WIDE_SHORT) 18.dp else 22.dp
        val availDeviceH = (stageH - captionReserve - captionGap).coerceAtLeast(56.dp)

        val phoneHeightRatio = when (scale.tier) {
            ScreenTier.ULTRA_WIDE_SHORT -> 0.78f
            ScreenTier.LARGE_TABLET -> 0.78f
            else -> 0.74f
        }
        val phoneMaxW = stageW * 0.14f
        val phoneHByH = availDeviceH * phoneHeightRatio
        val phoneWByH = phoneHByH * (120f / 244f)
        val phoneW = minOf(phoneWByH, phoneMaxW).coerceAtLeast(36.dp)
        val phoneH = phoneW * (244f / 120f)

        val carMaxW = stageW * 0.24f
        val carMaxH = availDeviceH * 0.76f
        val carWByH = carMaxH * (300f / 196f)
        val carW = minOf(carWByH, carMaxW).coerceAtLeast(68.dp)
        val carH = carW * (196f / 300f)

        val shoreCaptionStyle = UiType.aux(scale).copy(
            fontSize = scale.sp(1.05f, minSp = 10f, maxSp = 15f),
            fontWeight = FontWeight.Bold,
        )

        Box(
            Modifier
                .fillMaxWidth()
                .height(stageH),
            contentAlignment = Alignment.Center,
        ) {
            if (effectsEnabled && spec.ambientAlpha > 0f) {
                val glow1 = Palette.BridgeGlow.copy(alpha = Palette.BridgeGlow.alpha * spec.ambientAlpha * 0.85f)
                Canvas(Modifier.matchParentSize()) {
                    // 椭圆形等比衰减光晕：半径严格收敛在组件宽高以内，避免边界出现矩形切痕。
                    val rx = (size.width * 0.44f).coerceAtLeast(1f)
                    val ry = (size.height * 0.46f).coerceAtLeast(1f)
                    val cx = size.width * 0.50f
                    val cy = size.height * 0.50f
                    withTransform({
                        translate(cx, cy)
                        scale(1f, ry / rx, pivot = Offset.Zero)
                    }) {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(glow1, glow1.copy(alpha = glow1.alpha * 0.35f), Color.Transparent),
                                center = Offset.Zero,
                                radius = rx,
                            ),
                            radius = rx,
                            center = Offset.Zero,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                // 左岸：极简手机
                PhoneShore(
                    width = phoneW,
                    height = phoneH,
                    dimmed = spec.phoneDimmed,
                    pulseWarn = spec.phonePulseWarn,
                    pulsePhase = pulsePhase,
                    captionGap = captionGap,
                    captionStyle = shoreCaptionStyle,
                )

                // 中央：悬索桥（双塔、塔灯、主缆、吊索、桥面、双向闭环光流、四站、水面倒影）
                SuspensionBridgeCanvas(
                    spec = spec,
                    flowPhase = flowPhase,
                    pulsePhase = pulsePhase,
                    packetPhase = packetPhase,
                    animationsEnabled = animationsEnabled,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )

                // 右岸：极简车机屏
                CarScreenShore(
                    width = carW,
                    height = carH,
                    pulseWarn = spec.carPulseWarn,
                    pulsePhase = pulsePhase,
                    captionGap = captionGap,
                    captionStyle = shoreCaptionStyle,
                )
            }

            if (centerOverlay != null) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .padding(horizontal = Dimens.SpaceSm),
                    contentAlignment = Alignment.Center,
                    content = centerOverlay,
                )
            }
        }
    }
}

// ------------------------------------------------------------------ 左岸手机（极简线条 + 小方块，对照原型 v15 120×244）

@Composable
private fun PhoneShore(
    width: Dp,
    height: Dp,
    dimmed: Boolean,
    pulseWarn: Boolean,
    pulsePhase: Float,
    captionGap: Dp,
    captionStyle: TextStyle,
) {
    val bodyFill = Palette.BridgeDeviceFill
    val cardFill = Palette.BridgeDeviceCard
    val strokeColor = Palette.BridgeDeviceStroke
    val lineColor = Palette.BridgeDeviceLine
    val routeColor = if (dimmed) lerp(Palette.BridgeLaneUp, strokeColor, 0.72f) else Palette.BridgeLaneUp
    val dotColor = if (dimmed) lerp(Palette.BridgeLaneDown, strokeColor, 0.72f) else Palette.BridgeLaneDown
    val warnColor = Palette.BridgeWarnLamp
    val routePath = remember { Path() }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(captionGap),
    ) {
        Canvas(
            modifier = Modifier
                .size(width, height)
                .alpha(if (dimmed) 0.45f else 1f),
        ) {
            val sx = size.width / 120f
            val sy = size.height / 244f
            val s = minOf(sx, sy)
            val ox = (size.width - 120f * s) * 0.5f
            val oy = (size.height - 244f * s) * 0.5f

            if (pulseWarn) {
                val breath = (0.5f - 0.5f * cos(pulsePhase * 2.0 * PI)).toFloat()
                val ringAlpha = 0.42f + 0.58f * breath
                val pad = 5.dp.toPx()
                val cr = CornerRadius(28f * s + pad, 28f * s + pad)
                val ringTopLeft = Offset(-pad, -pad)
                val ringSize = Size(size.width + pad * 2f, size.height + pad * 2f)
                // 外层柔和琥珀光晕，确保呼吸圈在深浅双模式下都醒目
                drawRoundRect(
                    color = warnColor.copy(alpha = 0.24f * ringAlpha),
                    topLeft = ringTopLeft,
                    size = ringSize,
                    cornerRadius = cr,
                    style = Stroke(width = 6.5.dp.toPx()),
                )
                drawRoundRect(
                    color = warnColor.copy(alpha = ringAlpha),
                    topLeft = ringTopLeft,
                    size = ringSize,
                    cornerRadius = cr,
                    style = Stroke(width = 2.4.dp.toPx()),
                )
            }

            withTransform({
                translate(ox, oy)
                scale(s, s, pivot = Offset.Zero)
            }) {
                // 外框
                drawRoundRect(
                    color = bodyFill,
                    topLeft = Offset(6f, 4f),
                    size = Size(108f, 236f),
                    cornerRadius = CornerRadius(26f, 26f),
                )
                drawRoundRect(
                    color = strokeColor,
                    topLeft = Offset(6f, 4f),
                    size = Size(108f, 236f),
                    cornerRadius = CornerRadius(26f, 26f),
                    style = Stroke(width = 2.6f),
                )
                // 顶部听筒胶囊
                drawRoundRect(
                    color = strokeColor,
                    topLeft = Offset(42f, 16f),
                    size = Size(36f, 9f),
                    cornerRadius = CornerRadius(4.5f, 4.5f),
                )
                // 3×3 极简小方块
                val xs = floatArrayOf(22f, 50f, 78f)
                val ys = floatArrayOf(44f, 74f, 104f)
                for (ry in ys) {
                    for (rx in xs) {
                        drawRoundRect(
                            color = cardFill,
                            topLeft = Offset(rx, ry),
                            size = Size(20f, 20f),
                            cornerRadius = CornerRadius(6f, 6f),
                        )
                        drawRoundRect(
                            color = lineColor,
                            topLeft = Offset(rx, ry),
                            size = Size(20f, 20f),
                            cornerRadius = CornerRadius(6f, 6f),
                            style = Stroke(width = 1.6f),
                        )
                    }
                }
                // 中部极简曲线卡片
                drawRoundRect(
                    color = cardFill,
                    topLeft = Offset(22f, 142f),
                    size = Size(76f, 44f),
                    cornerRadius = CornerRadius(10f, 10f),
                )
                drawRoundRect(
                    color = lineColor,
                    topLeft = Offset(22f, 142f),
                    size = Size(76f, 44f),
                    cornerRadius = CornerRadius(10f, 10f),
                    style = Stroke(width = 1.6f),
                )
                routePath.rewind()
                routePath.moveTo(32f, 176f)
                routePath.cubicTo(46f, 162f, 56f, 168f, 66f, 156f)
                routePath.cubicTo(74f, 147f, 82f, 145f, 90f, 140f)
                drawPath(
                    path = routePath,
                    color = routeColor,
                    style = Stroke(width = 4.4f, cap = StrokeCap.Round),
                )
                drawCircle(color = dotColor, radius = 4f, center = Offset(32f, 176f))

                // 底部小方块与手势条
                drawRoundRect(
                    color = cardFill,
                    topLeft = Offset(22f, 200f),
                    size = Size(76f, 22f),
                    cornerRadius = CornerRadius(8f, 8f),
                )
                drawRoundRect(
                    color = lineColor,
                    topLeft = Offset(22f, 200f),
                    size = Size(76f, 22f),
                    cornerRadius = CornerRadius(8f, 8f),
                    style = Stroke(width = 1.6f),
                )
                drawRoundRect(
                    color = strokeColor,
                    topLeft = Offset(42f, 228f),
                    size = Size(36f, 4.5f),
                    cornerRadius = CornerRadius(2.25f, 2.25f),
                )
            }
        }
        Text(
            text = stringResource(R.string.bridge_shore_phone),
            style = captionStyle,
            color = Palette.Muted,
            maxLines = 1,
        )
    }
}

// ------------------------------------------------------------------ 右岸车机屏（极简线条 + 小方块，对照原型 v15 300×196）

@Composable
private fun CarScreenShore(
    width: Dp,
    height: Dp,
    pulseWarn: Boolean,
    pulsePhase: Float,
    captionGap: Dp,
    captionStyle: TextStyle,
) {
    val bodyFill = Palette.BridgeDeviceFill
    val cardFill = Palette.BridgeDeviceCard
    val strokeColor = Palette.BridgeDeviceStroke
    val lineColor = Palette.BridgeDeviceLine
    val routeColor = Palette.BridgeLaneUp
    val dotColor = Palette.BridgeLaneDown
    val warnColor = Palette.BridgeWarnLamp
    val routePath = remember { Path() }
    val arrowPath = remember { Path() }
    val mountPath = remember { Path() }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(captionGap),
    ) {
        Canvas(modifier = Modifier.size(width, height)) {
            val sx = size.width / 300f
            val sy = size.height / 196f
            val s = minOf(sx, sy)
            val ox = (size.width - 300f * s) * 0.5f
            val oy = (size.height - 196f * s) * 0.5f

            if (pulseWarn) {
                val breath = (0.5f - 0.5f * cos(pulsePhase * 2.0 * PI)).toFloat()
                val ringAlpha = 0.42f + 0.58f * breath
                val pad = 5.dp.toPx()
                val cr = CornerRadius(22f * s + pad, 22f * s + pad)
                val ringTopLeft = Offset(-pad, -pad)
                val ringSize = Size(size.width + pad * 2f, size.height + pad * 2f)
                drawRoundRect(
                    color = warnColor.copy(alpha = 0.24f * ringAlpha),
                    topLeft = ringTopLeft,
                    size = ringSize,
                    cornerRadius = cr,
                    style = Stroke(width = 6.5.dp.toPx()),
                )
                drawRoundRect(
                    color = warnColor.copy(alpha = ringAlpha),
                    topLeft = ringTopLeft,
                    size = ringSize,
                    cornerRadius = cr,
                    style = Stroke(width = 2.4.dp.toPx()),
                )
            }

            withTransform({
                translate(ox, oy)
                scale(s, s, pivot = Offset.Zero)
            }) {
                // 车机外框
                drawRoundRect(
                    color = bodyFill,
                    topLeft = Offset(6f, 6f),
                    size = Size(288f, 164f),
                    cornerRadius = CornerRadius(20f, 20f),
                )
                drawRoundRect(
                    color = strokeColor,
                    topLeft = Offset(6f, 6f),
                    size = Size(288f, 164f),
                    cornerRadius = CornerRadius(20f, 20f),
                    style = Stroke(width = 2.6f),
                )
                // 左主卡片 + 极简曲线与箭头
                drawRoundRect(
                    color = cardFill,
                    topLeft = Offset(24f, 24f),
                    size = Size(158f, 128f),
                    cornerRadius = CornerRadius(12f, 12f),
                )
                drawRoundRect(
                    color = lineColor,
                    topLeft = Offset(24f, 24f),
                    size = Size(158f, 128f),
                    cornerRadius = CornerRadius(12f, 12f),
                    style = Stroke(width = 1.6f),
                )
                routePath.rewind()
                routePath.moveTo(40f, 136f)
                routePath.cubicTo(74f, 112f, 92f, 118f, 118f, 92f)
                routePath.cubicTo(138f, 72f, 152f, 62f, 168f, 48f)
                drawPath(
                    path = routePath,
                    color = routeColor,
                    style = Stroke(width = 4.4f, cap = StrokeCap.Round),
                )
                drawCircle(color = dotColor, radius = 5f, center = Offset(40f, 136f))
                arrowPath.rewind()
                arrowPath.moveTo(158f, 45f)
                arrowPath.lineTo(169f, 47f)
                arrowPath.lineTo(167f, 58f)
                drawPath(
                    path = arrowPath,
                    color = routeColor,
                    style = Stroke(width = 4.2f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )

                // 右上信息小卡
                drawRoundRect(
                    color = cardFill,
                    topLeft = Offset(196f, 24f),
                    size = Size(80f, 60f),
                    cornerRadius = CornerRadius(12f, 12f),
                )
                drawRoundRect(
                    color = lineColor,
                    topLeft = Offset(196f, 24f),
                    size = Size(80f, 60f),
                    cornerRadius = CornerRadius(12f, 12f),
                    style = Stroke(width = 1.6f),
                )
                drawRoundRect(
                    color = strokeColor,
                    topLeft = Offset(210f, 40f),
                    size = Size(34f, 10f),
                    cornerRadius = CornerRadius(5f, 5f),
                )
                drawRoundRect(
                    color = strokeColor.copy(alpha = 0.45f),
                    topLeft = Offset(210f, 58f),
                    size = Size(52f, 8f),
                    cornerRadius = CornerRadius(4f, 4f),
                )

                // 右下卡片 + 小方块 + 两条短条
                drawRoundRect(
                    color = cardFill,
                    topLeft = Offset(196f, 96f),
                    size = Size(80f, 56f),
                    cornerRadius = CornerRadius(12f, 12f),
                )
                drawRoundRect(
                    color = lineColor,
                    topLeft = Offset(196f, 96f),
                    size = Size(80f, 56f),
                    cornerRadius = CornerRadius(12f, 12f),
                    style = Stroke(width = 1.6f),
                )
                drawRoundRect(
                    color = cardFill,
                    topLeft = Offset(208f, 108f),
                    size = Size(32f, 32f),
                    cornerRadius = CornerRadius(9f, 9f),
                )
                drawRoundRect(
                    color = lineColor,
                    topLeft = Offset(208f, 108f),
                    size = Size(32f, 32f),
                    cornerRadius = CornerRadius(9f, 9f),
                    style = Stroke(width = 1.6f),
                )
                drawRoundRect(
                    color = strokeColor,
                    topLeft = Offset(250f, 112f),
                    size = Size(18f, 8f),
                    cornerRadius = CornerRadius(4f, 4f),
                )
                drawRoundRect(
                    color = strokeColor.copy(alpha = 0.45f),
                    topLeft = Offset(250f, 126f),
                    size = Size(14f, 7f),
                    cornerRadius = CornerRadius(3.5f, 3.5f),
                )

                // 梯形底座支架
                mountPath.rewind()
                mountPath.moveTo(128f, 182f)
                mountPath.lineTo(172f, 182f)
                mountPath.lineTo(186f, 194f)
                mountPath.lineTo(114f, 194f)
                mountPath.close()
                drawPath(path = mountPath, color = cardFill)
                drawPath(path = mountPath, color = lineColor, style = Stroke(width = 1.6f))
            }
        }
        Text(
            text = stringResource(R.string.bridge_shore_car),
            style = captionStyle,
            color = Palette.Muted,
            maxLines = 1,
        )
    }
}

// ------------------------------------------------------------------ 中央悬索桥画布（对照原型 v15 640×300）

@Composable
private fun SuspensionBridgeCanvas(
    spec: BridgeHeroSpec,
    flowPhase: Float,
    pulsePhase: Float,
    packetPhase: Float,
    animationsEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val scale = LocalUiScale.current
    val textMeasurer = rememberTextMeasurer()

    // 所有文案来自 strings_ui.xml，绝不硬编码中文。
    val laneUpText = stringResource(R.string.bridge_lane_up)
    val laneDownText = stringResource(R.string.bridge_lane_down)
    val stageLabels = listOf(
        stringResource(R.string.bridge_stage_1),
        stringResource(R.string.bridge_stage_2),
        stringResource(R.string.bridge_stage_3),
        stringResource(R.string.bridge_stage_4),
    )

    // 读取快照色板（随深浅色主题切换自动重绘）。
    val deckColor = Palette.BridgeDeck
    val towerColor = Palette.BridgeTower
    val laneUpColor = Palette.BridgeLaneUp
    val laneDownColor = Palette.BridgeLaneDown
    val brandStart = Palette.BrandStart
    val brandPrimary = Palette.BrandPrimary
    val warnColor = Palette.BridgeWarnLamp
    val faintColor = Palette.Faint
    val mutedColor = Palette.Muted
    val textColor = Palette.Text
    val onAccentColor = Palette.OnAccent
    val nodeIdleColor = Palette.BridgeNodeIdle
    val nodeIdleBorder = Palette.BridgeDeviceLine
    val labelBackdrop = Palette.Card.copy(alpha = 0.78f)

    val cablePath = remember { Path() }
    val deckPath = remember { Path() }
    val laneUpPath = remember { Path() }
    val laneDownPath = remember { Path() }
    val reflectDeckPath = remember { Path() }

    val laneFontSize = scale.sp(1.02f, minSp = 10f, maxSp = 14f)
    val stageLabelFontSize = scale.sp(1.05f, minSp = 10f, maxSp = 14.5f)
    val stageBadgeFontSize = scale.sp(0.95f, minSp = 9.5f, maxSp = 13.5f)

    // 预测量文案，避免动画每帧重新排版文字。
    val laneUpLayout = remember(laneUpText, laneFontSize) {
        textMeasurer.measure(
            text = laneUpText,
            style = TextStyle(fontSize = laneFontSize, fontWeight = FontWeight.Bold),
            maxLines = 1,
            softWrap = false,
        )
    }
    val laneDownLayout = remember(laneDownText, laneFontSize) {
        textMeasurer.measure(
            text = laneDownText,
            style = TextStyle(fontSize = laneFontSize, fontWeight = FontWeight.Bold),
            maxLines = 1,
            softWrap = false,
        )
    }
    val stageLabelLayouts = remember(stageLabels, stageLabelFontSize) {
        stageLabels.map { label ->
            textMeasurer.measure(
                text = label,
                style = TextStyle(fontSize = stageLabelFontSize, fontWeight = FontWeight.Bold),
                maxLines = 1,
                softWrap = false,
            )
        }
    }
    val stageBadgeLayouts = remember(stageBadgeFontSize) {
        BridgeGeometry.STATIONS.map { anchor ->
            textMeasurer.measure(
                text = anchor.badgeText,
                style = TextStyle(fontSize = stageBadgeFontSize, fontWeight = FontWeight.ExtraBold),
                maxLines = 1,
                softWrap = false,
            )
        }
    }
    val doneCheckLayout = remember(stageBadgeFontSize) {
        textMeasurer.measure(
            text = "✓",
            style = TextStyle(fontSize = stageBadgeFontSize, fontWeight = FontWeight.ExtraBold),
            maxLines = 1,
            softWrap = false,
        )
    }

    Canvas(modifier) {
        if (size.width <= 1f || size.height <= 1f) return@Canvas
        val sx = size.width / BridgeGeometry.VIEW_WIDTH
        val sy = size.height / BridgeGeometry.VIEW_HEIGHT
        val uniform = minOf(sx, sy)
        // 宽跨车机屏允许桥梁横向适度舒展（≤1.48×）衔接两岸设备，同时塔灯/光包/站圆在屏幕坐标下保持正圆不变形。
        val scaleY = uniform
        val scaleX = if (sx > uniform) minOf(sx * 0.94f, uniform * 1.48f) else uniform
        val ox = (size.width - BridgeGeometry.VIEW_WIDTH * scaleX) * 0.5f
        val oy = (size.height - BridgeGeometry.VIEW_HEIGHT * scaleY) * 0.5f

        fun toScreen(x: Float, y: Float): Offset = Offset(ox + x * scaleX, oy + y * scaleY)

        // 1. 悬索桥结构（双塔、主缆、吊索、桥面、水面倒影）
        withTransform({
            translate(ox, oy)
            scale(scaleX, scaleY, pivot = Offset.Zero)
        }) {
            val strokeRatio = scaleY / scaleX
            // 双塔
            drawLine(
                color = towerColor,
                start = Offset(BridgeGeometry.LEFT_TOWER_X, BridgeGeometry.TOWER_TOP_Y),
                end = Offset(BridgeGeometry.LEFT_TOWER_X, BridgeGeometry.TOWER_BOTTOM_Y),
                strokeWidth = 6f * strokeRatio,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = towerColor,
                start = Offset(BridgeGeometry.RIGHT_TOWER_X, BridgeGeometry.TOWER_TOP_Y),
                end = Offset(BridgeGeometry.RIGHT_TOWER_X, BridgeGeometry.TOWER_BOTTOM_Y),
                strokeWidth = 6f * strokeRatio,
                cap = StrokeCap.Round,
            )

            // 主缆：M4 178 Q108 178 213 52 Q320 168 427 52 Q532 178 636 178
            cablePath.rewind()
            cablePath.moveTo(4f, 178f)
            cablePath.quadraticTo(108f, 178f, BridgeGeometry.LEFT_TOWER_X, BridgeGeometry.TOWER_TOP_Y)
            cablePath.quadraticTo(320f, 168f, BridgeGeometry.RIGHT_TOWER_X, BridgeGeometry.TOWER_TOP_Y)
            cablePath.quadraticTo(532f, 178f, 636f, 178f)
            drawPath(
                path = cablePath,
                color = deckColor.copy(alpha = 0.75f),
                style = Stroke(width = 2.2f, cap = StrokeCap.Round),
            )

            // 9 根垂直吊索
            for ((hx, topY, botY) in BridgeGeometry.HANGERS) {
                drawLine(
                    color = deckColor.copy(alpha = 0.45f),
                    start = Offset(hx, topY),
                    end = Offset(hx, botY),
                    strokeWidth = 1.4f * strokeRatio,
                )
            }

            // 桥面光晕与桥面主线（断开中随 ambientAlpha 收弱）
            deckPath.rewind()
            deckPath.moveTo(2f, 190f)
            deckPath.quadraticTo(320f, 172f, 638f, 190f)
            drawPath(
                path = deckPath,
                color = laneUpColor.copy(alpha = 0.14f * spec.ambientAlpha),
                style = Stroke(width = 11f, cap = StrokeCap.Round),
            )
            drawPath(
                path = deckPath,
                color = deckColor.copy(alpha = 0.90f),
                style = Stroke(width = 5f, cap = StrokeCap.Round),
            )

            // 双向车道基础导轨
            laneUpPath.rewind()
            laneUpPath.moveTo(6f, 182f)
            laneUpPath.quadraticTo(320f, 164f, 634f, 182f)
            laneDownPath.rewind()
            laneDownPath.moveTo(634f, 200f)
            laneDownPath.quadraticTo(320f, 182f, 6f, 200f)

            val idleGuideAlpha = if (spec.flowActive) 0.24f else 0.16f
            val dashedGuide = PathEffect.dashPathEffect(floatArrayOf(2f, 14f), 0f)
            drawPath(
                path = laneUpPath,
                color = laneUpColor.copy(alpha = idleGuideAlpha),
                style = Stroke(width = 2.4f, cap = StrokeCap.Round, pathEffect = if (spec.flowActive) null else dashedGuide),
            )
            drawPath(
                path = laneDownPath,
                color = laneDownColor.copy(alpha = idleGuideAlpha),
                style = Stroke(width = 2.4f, cap = StrokeCap.Round, pathEffect = if (spec.flowActive) null else dashedGuide),
            )

            // 水面倒影（opacity 0.14，对照原型 lines 569-573）
            reflectDeckPath.rewind()
            reflectDeckPath.moveTo(2f, 252f)
            reflectDeckPath.quadraticTo(320f, 268f, 638f, 252f)
            drawPath(
                path = reflectDeckPath,
                color = deckColor.copy(alpha = 0.14f),
                style = Stroke(width = 4f, cap = StrokeCap.Round),
            )
            drawLine(
                color = towerColor.copy(alpha = 0.14f),
                start = Offset(BridgeGeometry.LEFT_TOWER_X, 246f),
                end = Offset(BridgeGeometry.LEFT_TOWER_X, 282f),
                strokeWidth = 5f * strokeRatio,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = towerColor.copy(alpha = 0.14f),
                start = Offset(BridgeGeometry.RIGHT_TOWER_X, 246f),
                end = Offset(BridgeGeometry.RIGHT_TOWER_X, 282f),
                strokeWidth = 5f * strokeRatio,
                cap = StrokeCap.Round,
            )
        }

        // 1.5 屏幕坐标下绘制正圆光包流、连接推进光包与双塔顶灯（不因横向舒展变成椭圆）
        if (spec.flowActive) {
            drawBidirectionalLightPacketsScreen(
                flowPhase = flowPhase,
                upColor = laneUpColor,
                downColor = laneDownColor,
                unitScale = uniform,
                toScreen = ::toScreen,
            )
        }
        if (spec.activeStageIndex in 0 until BridgeGeometry.STAGE_COUNT) {
            val targetT = BridgeGeometry.stageProgress(spec.activeStageIndex)
            val travelT = if (animationsEnabled) {
                (packetPhase * (targetT.coerceAtLeast(0.18f))).coerceIn(0.02f, 0.98f)
            } else {
                targetT
            }
            val pt = BridgeGeometry.deckPoint(travelT)
            val screenPt = toScreen(pt.x, pt.y)
            val edgeFade = sin(packetPhase * PI).toFloat().coerceIn(0.25f, 1f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(brandStart.copy(alpha = 0.45f * edgeFade), Color.Transparent),
                    center = screenPt,
                    radius = 22f * uniform,
                ),
                radius = 22f * uniform,
                center = screenPt,
            )
            drawCircle(
                color = brandStart.copy(alpha = 0.95f * edgeFade),
                radius = 7.5f * uniform,
                center = screenPt,
            )
        }
        val rightLampPhase = if (spec.rightLamp == TowerLampMode.BLINK_ACCENT) (pulsePhase + 0.5f) % 1f else pulsePhase
        drawTowerLamp(
            center = toScreen(BridgeGeometry.LEFT_TOWER_X, BridgeGeometry.LAMP_Y),
            mode = spec.leftLamp,
            pulsePhase = pulsePhase,
            unitScale = uniform,
            faintColor = faintColor,
            accentColor = brandStart,
            positiveColor = laneDownColor,
            warnColor = warnColor,
            highlightCore = onAccentColor,
        )
        drawTowerLamp(
            center = toScreen(BridgeGeometry.RIGHT_TOWER_X, BridgeGeometry.LAMP_Y),
            mode = spec.rightLamp,
            pulsePhase = rightLampPhase,
            unitScale = uniform,
            faintColor = faintColor,
            accentColor = brandStart,
            positiveColor = laneDownColor,
            warnColor = warnColor,
            highlightCore = onAccentColor,
        )

        // 2. 双向车道文案（显示四站时上移至 y=82 悬空于主缆弧线上方，彻底避开主缆交叉）
        val upAnchor = toScreen(320f, if (spec.showStages) 82f else 138f)
        val upX = (upAnchor.x - laneUpLayout.size.width * 0.5f).coerceIn(2f, (size.width - laneUpLayout.size.width - 2f).coerceAtLeast(2f))
        val upY = (upAnchor.y - laneUpLayout.size.height * 0.5f).coerceAtLeast(2f)
        drawText(
            textLayoutResult = laneUpLayout,
            color = laneUpColor.copy(alpha = spec.laneLabelAlpha),
            topLeft = Offset(upX, upY),
        )
        val downAnchor = toScreen(320f, 232f)
        drawText(
            textLayoutResult = laneDownLayout,
            color = laneDownColor.copy(alpha = spec.laneLabelAlpha),
            topLeft = Offset(
                x = (downAnchor.x - laneDownLayout.size.width * 0.5f).coerceIn(2f, (size.width - laneDownLayout.size.width - 2f).coerceAtLeast(2f)),
                y = (downAnchor.y - laneDownLayout.size.height * 0.5f).coerceAtMost((size.height - laneDownLayout.size.height - 2f).coerceAtLeast(0f)),
            ),
        )

        // 3. 桥面四个阶段站（节点圆 + 序号/完成勾 + 站名，未到灰、进行中蓝发光、完成绿）
        if (spec.showStages) {
            val nodeRadius = (13f * uniform).coerceIn(9.5.dp.toPx(), 16.dp.toPx())
            val activeBreath = (0.5f - 0.5f * cos(pulsePhase * 2.0 * PI)).toFloat()

            BridgeGeometry.STATIONS.forEachIndexed { idx, anchor ->
                val status = spec.stageStatuses.getOrElse(idx) { BridgeStageStatus.PENDING }
                val center = toScreen(anchor.x, anchor.y)

                when (status) {
                    BridgeStageStatus.PENDING -> {
                        drawCircle(color = nodeIdleColor, radius = nodeRadius, center = center)
                        drawCircle(
                            color = nodeIdleBorder,
                            radius = nodeRadius,
                            center = center,
                            style = Stroke(width = 1.4.dp.toPx()),
                        )
                    }

                    BridgeStageStatus.ACTIVE -> {
                        val haloR = nodeRadius * (1.85f + 0.35f * activeBreath)
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(brandStart.copy(alpha = 0.52f), Color.Transparent),
                                center = center,
                                radius = haloR,
                            ),
                            radius = haloR,
                            center = center,
                        )
                        drawCircle(
                            brush = Brush.linearGradient(
                                colors = listOf(brandStart, brandPrimary),
                                start = Offset(center.x - nodeRadius, center.y - nodeRadius),
                                end = Offset(center.x + nodeRadius, center.y + nodeRadius),
                            ),
                            radius = nodeRadius * 1.06f,
                            center = center,
                        )
                    }

                    BridgeStageStatus.DONE -> {
                        val haloR = nodeRadius * 1.55f
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(laneDownColor.copy(alpha = 0.34f), Color.Transparent),
                                center = center,
                                radius = haloR,
                            ),
                            radius = haloR,
                            center = center,
                        )
                        drawCircle(color = laneDownColor, radius = nodeRadius, center = center)
                    }
                }

                // 节点内序号或完成勾
                val badgeLayout = if (status == BridgeStageStatus.DONE) doneCheckLayout else stageBadgeLayouts[idx]
                val badgeColor = if (status == BridgeStageStatus.PENDING) faintColor else onAccentColor
                drawText(
                    textLayoutResult = badgeLayout,
                    color = badgeColor,
                    topLeft = Offset(
                        x = center.x - badgeLayout.size.width * 0.5f,
                        y = center.y - badgeLayout.size.height * 0.5f,
                    ),
                )

                // 节点上方阶段标签（边缘自动安全防裁切，柔底确保横跨塔柱时清晰可读）
                val labelLayout = stageLabelLayouts[idx]
                val labelPos = toScreen(anchor.x, anchor.labelY)
                val labelColor = when (status) {
                    BridgeStageStatus.ACTIVE -> textColor
                    BridgeStageStatus.DONE -> mutedColor
                    BridgeStageStatus.PENDING -> faintColor
                }
                val padH = 4.dp.toPx()
                val padV = 1.5.dp.toPx()
                val labelX = (labelPos.x - labelLayout.size.width * 0.5f)
                    .coerceIn(padH + 1f, (size.width - labelLayout.size.width - padH - 1f).coerceAtLeast(padH + 1f))
                val labelY = (center.y - nodeRadius - labelLayout.size.height - 5.dp.toPx()).coerceAtLeast(padV + 1f)
                drawRoundRect(
                    color = labelBackdrop,
                    topLeft = Offset(labelX - padH, labelY - padV),
                    size = Size(labelLayout.size.width + padH * 2f, labelLayout.size.height + padV * 2f),
                    cornerRadius = CornerRadius(Dimens.RadiusXs.toPx(), Dimens.RadiusXs.toPx()),
                )
                drawText(
                    textLayoutResult = labelLayout,
                    color = labelColor,
                    topLeft = Offset(labelX, labelY),
                )
            }
        }
    }
}

/** 在屏幕坐标下绘制沿上下双向车道曲线运动的闭环正圆光包流（上行蓝右行，下行绿左行）。 */
private fun DrawScope.drawBidirectionalLightPacketsScreen(
    flowPhase: Float,
    upColor: Color,
    downColor: Color,
    unitScale: Float,
    toScreen: (Float, Float) -> Offset,
) {
    val packetCount = 12
    val haloRadius = (9f * unitScale).coerceAtLeast(4f)
    val coreRadius = (2.8f * unitScale).coerceAtLeast(1.8f)
    for (i in 0 until packetCount) {
        // 上行：左 → 右（画面 · 音频 →）
        val tUp = (i.toFloat() / packetCount + flowPhase) % 1f
        val fadeUp = (minOf(tUp, 1f - tUp) / 0.08f).coerceIn(0f, 1f)
        val pUp = BridgeGeometry.laneUpPoint(tUp)
        val sUp = toScreen(pUp.x, pUp.y)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(upColor.copy(alpha = 0.42f * fadeUp), Color.Transparent),
                center = sUp,
                radius = haloRadius,
            ),
            radius = haloRadius,
            center = sUp,
        )
        drawCircle(
            color = upColor.copy(alpha = 0.96f * fadeUp),
            radius = coreRadius,
            center = sUp,
        )

        // 下行：右 → 左（← 触控 · 车辆信息）
        val tDown = (i.toFloat() / packetCount + flowPhase) % 1f
        val fadeDown = (minOf(tDown, 1f - tDown) / 0.08f).coerceIn(0f, 1f)
        val pDown = BridgeGeometry.laneDownPoint(tDown)
        val sDown = toScreen(pDown.x, pDown.y)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(downColor.copy(alpha = 0.40f * fadeDown), Color.Transparent),
                center = sDown,
                radius = haloRadius,
            ),
            radius = haloRadius,
            center = sDown,
        )
        drawCircle(
            color = downColor.copy(alpha = 0.96f * fadeDown),
            radius = coreRadius,
            center = sDown,
        )
    }
}

/** 绘制单个塔顶灯（在屏幕坐标下保持正圆，支持熄灭、品牌蓝常亮、绿常亮、品牌蓝交替闪、琥珀警告闪烁）。 */
private fun DrawScope.drawTowerLamp(
    center: Offset,
    mode: TowerLampMode,
    pulsePhase: Float,
    unitScale: Float,
    faintColor: Color,
    accentColor: Color,
    positiveColor: Color,
    warnColor: Color,
    highlightCore: Color,
) {
    val blink = (0.5f - 0.5f * cos(pulsePhase * 2.0 * PI)).toFloat()
    val (coreColor, glowColor, glowAlpha) = when (mode) {
        TowerLampMode.OFF -> Triple(faintColor, Color.Transparent, 0f)
        TowerLampMode.ACTIVE_ACCENT -> Triple(accentColor, accentColor, 0.62f)
        TowerLampMode.DONE_POSITIVE -> Triple(positiveColor, positiveColor, 0.56f)
        TowerLampMode.BLINK_ACCENT -> {
            Triple(lerp(faintColor, accentColor, blink), accentColor, 0.72f * blink)
        }
        TowerLampMode.WARN_AMBER_BLINK -> {
            val intensity = 0.50f + 0.50f * blink
            Triple(warnColor.copy(alpha = intensity), warnColor, 0.76f * intensity)
        }
    }
    if (glowAlpha > 0.01f) {
        val glowR = (22f * unitScale).coerceAtLeast(10f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(glowColor.copy(alpha = glowAlpha), glowColor.copy(alpha = glowAlpha * 0.3f), Color.Transparent),
                center = center,
                radius = glowR,
            ),
            radius = glowR,
            center = center,
        )
    }
    val lampRadius = ((if (mode == TowerLampMode.OFF) BridgeGeometry.LAMP_RADIUS else BridgeGeometry.LAMP_RADIUS + 0.6f) * unitScale)
        .coerceAtLeast(3.5f)
    drawCircle(color = coreColor, radius = lampRadius, center = center)
    if (glowAlpha > 0.25f) {
        drawCircle(
            color = highlightCore.copy(alpha = (glowAlpha * 0.75f).coerceIn(0f, 0.65f)),
            radius = (2.2f * unitScale).coerceAtLeast(1.4f),
            center = center,
        )
    }
}
