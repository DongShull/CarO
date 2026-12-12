package io.github.dongshull.caro.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 桥梁主视觉几何坐标与 14 状态规格契约单测。 */
class BridgeHeroSpecTest {

    @Test
    fun stagePositionsMatchPrototypeV15() {
        assertEquals(4, BridgeGeometry.STATIONS.size)
        // ① 蓝牙握手·认证：手机与桥交界处
        assertEquals(58f, BridgeGeometry.STATIONS[0].x)
        // ② 组建网络：严格落在左塔竖线 x=213 上
        assertEquals(BridgeGeometry.LEFT_TOWER_X, BridgeGeometry.STATIONS[1].x)
        // ③ 投屏协商：原型坐标 x≈426/640
        assertEquals(426f, BridgeGeometry.STATIONS[2].x)
        // ④ 开始投屏：桥与车机屏之间
        assertEquals(600f, BridgeGeometry.STATIONS[3].x)
    }

    @Test
    fun bidirectionalLanesFormOpposingClosedLoop() {
        val upStart = BridgeGeometry.laneUpPoint(0f)
        val upMid = BridgeGeometry.laneUpPoint(0.5f)
        val upEnd = BridgeGeometry.laneUpPoint(1f)
        // 上行车道向右拱起
        assertTrue(upStart.x < upMid.x && upMid.x < upEnd.x)
        assertTrue(upMid.y < upStart.y && upMid.y < upEnd.y)

        val downStart = BridgeGeometry.laneDownPoint(0f)
        val downMid = BridgeGeometry.laneDownPoint(0.5f)
        val downEnd = BridgeGeometry.laneDownPoint(1f)
        // 下行车道向左、位于上行车道下方
        assertTrue(downStart.x > downMid.x && downMid.x > downEnd.x)
        assertTrue(downMid.y > upMid.y)
    }

    @Test
    fun connectingFourStagesAdvanceNodesAndTowerLamps() {
        val s0 = BridgeHeroSpec.forScene(BridgeScene.CONNECTING, activeStage = 0)
        assertTrue(s0.showStages)
        assertEquals(
            listOf(
                BridgeStageStatus.ACTIVE,
                BridgeStageStatus.PENDING,
                BridgeStageStatus.PENDING,
                BridgeStageStatus.PENDING,
            ),
            s0.stageStatuses,
        )
        assertEquals(TowerLampMode.ACTIVE_ACCENT, s0.leftLamp)
        assertEquals(TowerLampMode.OFF, s0.rightLamp)

        val s1 = BridgeHeroSpec.forScene(BridgeScene.CONNECTING, activeStage = 1)
        assertEquals(BridgeStageStatus.DONE, s1.stageStatuses[0])
        assertEquals(BridgeStageStatus.ACTIVE, s1.stageStatuses[1])
        assertEquals(TowerLampMode.DONE_POSITIVE, s1.leftLamp)
        assertEquals(TowerLampMode.ACTIVE_ACCENT, s1.rightLamp)

        val s2 = BridgeHeroSpec.forScene(BridgeScene.CONNECTING, activeStage = 2)
        assertEquals(BridgeStageStatus.DONE, s2.stageStatuses[1])
        assertEquals(BridgeStageStatus.ACTIVE, s2.stageStatuses[2])
        assertEquals(TowerLampMode.DONE_POSITIVE, s2.leftLamp)
        assertEquals(TowerLampMode.DONE_POSITIVE, s2.rightLamp)

        val s3 = BridgeHeroSpec.forScene(BridgeScene.CONNECTING, activeStage = 3)
        assertEquals(BridgeStageStatus.DONE, s3.stageStatuses[2])
        assertEquals(BridgeStageStatus.ACTIVE, s3.stageStatuses[3])
    }

    @Test
    fun coreAndReservedFourteenScenesProduceValidSpecs() {
        // 空闲：无光流、无动画空转
        val idle = BridgeHeroSpec.forScene(BridgeScene.IDLE)
        assertFalse(idle.flowActive)
        assertFalse(idle.needsAnimation)
        assertFalse(idle.showStages)

        // 等待扫码：左塔点亮、光流静止
        val scan = BridgeHeroSpec.forScene(BridgeScene.WAITING_FOR_SCAN)
        assertFalse(scan.flowActive)
        assertEquals(TowerLampMode.ACTIVE_ACCENT, scan.leftLamp)

        // 投屏中（无线/有线）：双向光流全开、四站全绿、双塔常绿
        for (scene in listOf(BridgeScene.PROJECTING, BridgeScene.WIRED_PROJECTING)) {
            val proj = BridgeHeroSpec.forScene(scene)
            assertTrue(proj.flowActive)
            assertEquals(1.0f, proj.flowSpeed)
            assertTrue(proj.stageStatuses.all { it == BridgeStageStatus.DONE })
            assertEquals(TowerLampMode.DONE_POSITIVE, proj.leftLamp)
            assertEquals(TowerLampMode.DONE_POSITIVE, proj.rightLamp)
        }

        // 恢复中：光流加速
        val recovering = BridgeHeroSpec.forScene(BridgeScene.RECOVERING)
        assertTrue(recovering.flowActive)
        assertTrue(recovering.flowSpeed > 1.5f)

        // 断开中：环境光晕收弱
        val stopping = BridgeHeroSpec.forScene(BridgeScene.STOPPING)
        assertFalse(stopping.flowActive)
        assertTrue(stopping.ambientAlpha < 0.5f)

        // 预留有线态与警告态
        assertTrue(BridgeHeroSpec.forScene(BridgeScene.WAIT_PLUG).phoneDimmed)
        assertTrue(BridgeHeroSpec.forScene(BridgeScene.USB_PERMISSION).carPulseWarn)
        assertTrue(BridgeHeroSpec.forScene(BridgeScene.CONFIRM_ON_PHONE).phonePulseWarn)
        val warn = BridgeHeroSpec.forScene(BridgeScene.WARN_USB_DEBUG)
        assertEquals(TowerLampMode.WARN_AMBER_BLINK, warn.leftLamp)
        assertEquals(TowerLampMode.WARN_AMBER_BLINK, warn.rightLamp)

        // 全 14 枚举均能安全构造 4 站列表
        assertEquals(14, BridgeScene.entries.size)
        for (scene in BridgeScene.entries) {
            assertEquals(4, BridgeHeroSpec.forScene(scene).stageStatuses.size)
        }
    }
}
