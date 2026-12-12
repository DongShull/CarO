package io.github.dongshull.caro.projection.api

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ProjectionCoordinatorTest {

    private class FakeBackend(
        override val protocol: ProjectionProtocol,
        private val beforeStart: () -> Unit = {},
        private val beforeStop: () -> Unit = {},
    ) : ProjectionBackend {
        private val listeners = LinkedHashSet<(ProjectionBackendState) -> Unit>()
        var startCount = 0
        var stopCount = 0
        var yieldCount = 0
        val receivedInputs = mutableListOf<ProjectionInput>()
        override var enabled: Boolean = true
            private set

        override fun setEnabled(enabled: Boolean) {
            this.enabled = enabled
            if (!enabled && state.isActive) stop()
        }

        override var state: ProjectionBackendState = ProjectionBackendState(protocolId = protocol.id)
            private set

        fun emitPhase(phase: ProjectionPhase) {
            state = state.copy(phase = phase, attempt = if (phase.isActive) state.attempt + 1 else state.attempt)
            for (listener in listeners.toList()) listener(state)
        }

        override fun addStateListener(listener: (ProjectionBackendState) -> Unit) {
            listeners += listener
        }

        override fun removeStateListener(listener: (ProjectionBackendState) -> Unit) {
            listeners -= listener
        }

        override fun start() {
            beforeStart()
            startCount++
            emitPhase(ProjectionPhase.WAITING)
        }

        override fun stop() {
            beforeStop()
            stopCount++
            emitPhase(ProjectionPhase.IDLE)
        }

        override fun yieldToOtherProtocol() {
            yieldCount++
            stop()
        }

        override fun sendInput(input: ProjectionInput) {
            receivedInputs += input
        }
    }

    private fun hiCarProtocol() = ProjectionProtocol(
        id = "hicar",
        displayName = "华为 HiCar",
        summary = "核心协议",
        transports = setOf(ProjectionTransport.WIRED, ProjectionTransport.WIRELESS),
        builtIn = true,
    )

    private fun extProtocol(id: String, name: String) = ProjectionProtocol(
        id = id,
        displayName = name,
        summary = "扩展协议",
        transports = setOf(ProjectionTransport.WIRELESS),
        builtIn = false,
    )

    @Test
    fun reservesActivationUntilStartReturns() {
        val coordinator = ProjectionCoordinator()
        val starting = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val hiCar = FakeBackend(
            hiCarProtocol(),
            beforeStart = {
                starting.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            },
        )
        val carPlay = FakeBackend(extProtocol("carplay", "苹果 CarPlay"))
        coordinator.register(hiCar)
        coordinator.register(carPlay)

        val activation = thread { coordinator.activate("hicar") }
        try {
            assertTrue(starting.await(5, TimeUnit.SECONDS))
            assertEquals(ProjectionCoordinator.ActivateResult.Busy(hiCar.protocol), coordinator.activate("carplay", true))
            assertFalse(coordinator.unregister("hicar"))
            assertFalse(coordinator.stopAll())
            val lateExt = FakeBackend(extProtocol("late-ext", "延迟注册扩展"))
            assertFailsWith<IllegalStateException> { coordinator.register(lateExt) }
            assertNull(coordinator.backend("late-ext"))
        } finally {
            resume.countDown()
            activation.join(5000)
        }

        assertEquals(0, carPlay.startCount)
        hiCar.emitPhase(ProjectionPhase.PROJECTING)
        assertEquals(ProjectionCoordinator.ActivateResult.Started, coordinator.activate("hicar"))
        assertEquals(1, hiCar.startCount)
        assertTrue(coordinator.stopAll())
        assertEquals(1, hiCar.stopCount)
    }

    @Test
    fun registersCoreAndExtensionsAndSeparatesExtensionList() {
        val coordinator = ProjectionCoordinator()
        val hiCar = FakeBackend(hiCarProtocol())
        val aa = FakeBackend(extProtocol("android-auto", "Android Auto"))

        coordinator.register(hiCar)
        assertFalse(coordinator.hasExtensions)
        assertEquals(listOf("hicar"), coordinator.protocols().map { it.id })
        assertTrue(coordinator.extensionProtocols().isEmpty())

        coordinator.register(aa)
        assertTrue(coordinator.hasExtensions)
        assertEquals(listOf("hicar", "android-auto"), coordinator.protocols().map { it.id })
        assertEquals(listOf("android-auto"), coordinator.extensionProtocols().map { it.id })
        assertSame(aa, coordinator.backend("android-auto"))
    }

    @Test
    fun rejectsDuplicateProtocolId() {
        val coordinator = ProjectionCoordinator()
        coordinator.register(FakeBackend(hiCarProtocol()))
        assertFailsWith<IllegalArgumentException> {
            coordinator.register(FakeBackend(hiCarProtocol()))
        }
    }

    @Test
    fun activatingExtensionStopsWaitingCoreBackend() {
        val coordinator = ProjectionCoordinator()
        val hiCar = FakeBackend(hiCarProtocol())
        val aa = FakeBackend(extProtocol("android-auto", "Android Auto"))
        coordinator.register(hiCar)
        coordinator.register(aa)

        assertEquals(ProjectionCoordinator.ActivateResult.Started, coordinator.activate("hicar"))
        assertEquals(ProjectionPhase.WAITING, hiCar.state.phase)
        assertEquals("hicar", coordinator.activeProtocolId())

        assertEquals(ProjectionCoordinator.ActivateResult.Started, coordinator.activate("android-auto"))
        assertEquals(1, hiCar.stopCount)
        assertEquals(ProjectionPhase.IDLE, hiCar.state.phase)
        assertEquals(ProjectionPhase.WAITING, aa.state.phase)
        assertEquals("android-auto", coordinator.activeProtocolId())
    }

    @Test
    fun refusesToInterruptProjectingBackendUnlessForced() {
        val coordinator = ProjectionCoordinator()
        val hiCar = FakeBackend(hiCarProtocol())
        val aa = FakeBackend(extProtocol("android-auto", "Android Auto"))
        coordinator.register(hiCar)
        coordinator.register(aa)

        hiCar.emitPhase(ProjectionPhase.PROJECTING)
        assertSame(hiCar, coordinator.projectingBackend())

        val busy = coordinator.activate("android-auto", forceSwitch = false)
        assertTrue(busy is ProjectionCoordinator.ActivateResult.Busy)
        assertEquals("hicar", busy.activeProtocol.id)
        assertEquals(0, hiCar.stopCount)
        assertEquals(0, aa.startCount)

        val forced = coordinator.activate("android-auto", forceSwitch = true)
        assertEquals(ProjectionCoordinator.ActivateResult.Started, forced)
        assertEquals(1, hiCar.stopCount)
        assertEquals(1, aa.startCount)
    }

    @Test
    fun refusesToInterruptConnectingBackendInEitherDirection() {
        val coordinator = ProjectionCoordinator()
        val hiCar = FakeBackend(hiCarProtocol())
        val carPlay = FakeBackend(extProtocol("carplay", "苹果 CarPlay"))
        coordinator.register(hiCar)
        coordinator.register(carPlay)

        carPlay.emitPhase(ProjectionPhase.CONNECTING)
        val blockedHiCar = coordinator.activate("hicar", forceSwitch = false)
        assertTrue(blockedHiCar is ProjectionCoordinator.ActivateResult.Busy)
        assertEquals("carplay", blockedHiCar.activeProtocol.id)
        assertEquals(0, carPlay.stopCount)
        assertEquals(0, hiCar.startCount)

        carPlay.stop()
        hiCar.emitPhase(ProjectionPhase.CONNECTING)
        val blockedCarPlay = coordinator.activate("carplay", forceSwitch = false)
        assertTrue(blockedCarPlay is ProjectionCoordinator.ActivateResult.Busy)
        assertEquals("hicar", blockedCarPlay.activeProtocol.id)
        assertEquals(0, hiCar.stopCount)
    }

    @Test
    fun unregisterCleanlyStopsAndDetachesExtension() {
        val coordinator = ProjectionCoordinator()
        val hiCar = FakeBackend(hiCarProtocol())
        val ext = FakeBackend(extProtocol("demo-ext", "示例扩展"))
        coordinator.register(hiCar)
        coordinator.register(ext)

        var notifications = 0
        coordinator.addListener { notifications++ }

        coordinator.activate("demo-ext")
        assertTrue(coordinator.unregister("demo-ext"))
        assertEquals(1, ext.stopCount)
        assertFalse(coordinator.hasExtensions)
        assertNull(coordinator.backend("demo-ext"))
        assertEquals(ProjectionCoordinator.ActivateResult.NotFound("demo-ext"), coordinator.activate("demo-ext"))

        val before = notifications
        ext.emitPhase(ProjectionPhase.CONNECTING)
        assertEquals(before, notifications)
    }

    @Test
    fun disabledExtensionCannotBeActivated() {
        val coordinator = ProjectionCoordinator()
        val ext = FakeBackend(extProtocol("carplay", "苹果 CarPlay"))
        coordinator.register(ext)

        ext.setEnabled(false)
        val result = coordinator.activate("carplay")
        assertTrue(result is ProjectionCoordinator.ActivateResult.Disabled)
        assertEquals("carplay", result.protocol.id)
        assertEquals(0, ext.startCount)
    }

    @Test
    fun stopAllStopsEveryActiveBackend() {
        val coordinator = ProjectionCoordinator()
        val hiCar = FakeBackend(hiCarProtocol())
        val ext = FakeBackend(extProtocol("demo-ext", "示例扩展"))
        coordinator.register(hiCar)
        coordinator.register(ext)

        assertTrue(coordinator.stopAll())
        hiCar.emitPhase(ProjectionPhase.WAITING)
        ext.emitPhase(ProjectionPhase.CONNECTING)
        assertTrue(coordinator.stopAll())

        assertEquals(ProjectionPhase.IDLE, hiCar.state.phase)
        assertEquals(ProjectionPhase.IDLE, ext.state.phase)
        assertNull(coordinator.activeProtocolId())
    }

    @Test
    fun rejectsRegisteringSecondActiveBackendAndRegisterDuringStopAll() {
        val coordinator = ProjectionCoordinator()
        val stopping = CountDownLatch(1)
        val resumeStop = CountDownLatch(1)
        val hiCar = FakeBackend(
            hiCarProtocol(),
            beforeStop = {
                stopping.countDown()
                check(resumeStop.await(5, TimeUnit.SECONDS))
            },
        )
        coordinator.register(hiCar)
        hiCar.emitPhase(ProjectionPhase.PROJECTING)

        // 已有活动协议时，禁止再注册处于活动态的扩展协议；空闲扩展仍允许注册。
        val activeExt = FakeBackend(extProtocol("active-ext", "已活动扩展")).apply {
            emitPhase(ProjectionPhase.WAITING)
        }
        assertFailsWith<IllegalStateException> { coordinator.register(activeExt) }
        assertNull(coordinator.backend("active-ext"))

        val idleExt = FakeBackend(extProtocol("idle-ext", "空闲扩展"))
        coordinator.register(idleExt)
        assertSame(idleExt, coordinator.backend("idle-ext"))

        // stopAll 进行中同样禁止并发 register 绕过快照。
        val stopThread = thread { coordinator.stopAll() }
        try {
            assertTrue(stopping.await(5, TimeUnit.SECONDS))
            assertFalse(coordinator.stopAll())
            assertFailsWith<IllegalStateException> {
                coordinator.register(FakeBackend(extProtocol("during-stop", "停止中注册")))
            }
            assertNull(coordinator.backend("during-stop"))
        } finally {
            resumeStop.countDown()
            stopThread.join(5_000)
        }

        // stopAll 完成后允许注册。
        val afterStop = FakeBackend(extProtocol("after-stop", "停止后注册"))
        coordinator.register(afterStop)
        assertSame(afterStop, coordinator.backend("after-stop"))
    }

    @Test
    fun activatingAlreadyActiveTargetStillStopsOrReportsOtherActiveBackends() {
        val coordinator = ProjectionCoordinator()
        val hiCar = FakeBackend(hiCarProtocol())
        val carPlay = FakeBackend(extProtocol("carplay", "苹果 CarPlay"))
        coordinator.register(hiCar)
        coordinator.register(carPlay)

        // 模拟外部事件导致双 active：target 已 active，另一后端处于 WAITING。
        hiCar.emitPhase(ProjectionPhase.WAITING)
        carPlay.emitPhase(ProjectionPhase.WAITING)
        assertEquals(ProjectionCoordinator.ActivateResult.Started, coordinator.activate("hicar", forceSwitch = false))
        assertEquals(0, hiCar.startCount, "目标已活动时不重复调用 start()")
        assertEquals(1, carPlay.yieldCount, "另一等待中的协议必须让出")
        assertEquals(ProjectionPhase.IDLE, carPlay.state.phase)

        // 另一后端处于 PROJECTING 时，非强制激活必须报 Busy，不能短路返回 Started。
        carPlay.emitPhase(ProjectionPhase.PROJECTING)
        val busy = coordinator.activate("hicar", forceSwitch = false)
        assertEquals(ProjectionCoordinator.ActivateResult.Busy(carPlay.protocol), busy)
        assertEquals(1, carPlay.stopCount)

        // 强制激活则停掉对方，且同样不重复 start() 已活动的目标。
        assertEquals(ProjectionCoordinator.ActivateResult.Started, coordinator.activate("hicar", forceSwitch = true))
        assertEquals(0, hiCar.startCount)
        assertEquals(2, carPlay.stopCount)
        assertEquals(ProjectionPhase.IDLE, carPlay.state.phase)
    }
}
