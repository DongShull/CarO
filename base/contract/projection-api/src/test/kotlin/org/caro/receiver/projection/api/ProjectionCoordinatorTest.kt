package org.caro.receiver.projection.api

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
    ) : ProjectionBackend {
        private val listeners = LinkedHashSet<(ProjectionBackendState) -> Unit>()
        var startCount = 0
        var stopCount = 0
        var onStart: () -> Unit = {}
        var onYield: () -> Unit = {}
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
            startCount++
            onStart()
            emitPhase(ProjectionPhase.WAITING)
        }

        override fun stop() {
            stopCount++
            emitPhase(ProjectionPhase.IDLE)
        }

        override fun yieldToOtherProtocol() {
            onYield()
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
    fun concurrentActivationsAreSerializedAndSecondYieldsTheStartingBackend() {
        // 回归：两个协议并发 activate 时不能都在对方状态还是 IDLE 时启动；后到者必须等先到者的 start() 返回，
        // 并把仍在 starting 占位中的先到者让位后再启动。
        val coordinator = ProjectionCoordinator()
        val events = Collections.synchronizedList(ArrayList<String>())
        val hiCarEnteredStart = CountDownLatch(1)
        val releaseHiCarStart = CountDownLatch(1)
        val hiCar = FakeBackend(hiCarProtocol()).apply {
            onStart = {
                events += "hicar:start"
                hiCarEnteredStart.countDown()
                assertTrue(releaseHiCarStart.await(5, TimeUnit.SECONDS))
            }
            onYield = { events += "hicar:yield" }
        }
        val aa = FakeBackend(extProtocol("android-auto", "Android Auto")).apply {
            onStart = { events += "android-auto:start" }
        }
        coordinator.register(hiCar)
        coordinator.register(aa)
        val r1 = AtomicReference<ProjectionCoordinator.ActivateResult>()
        val r2 = AtomicReference<ProjectionCoordinator.ActivateResult>()
        val t1 = Thread { r1.set(coordinator.activate("hicar")) }.apply { start() }
        assertTrue(hiCarEnteredStart.await(5, TimeUnit.SECONDS))
        val t2 = Thread { r2.set(coordinator.activate("android-auto")) }.apply { start() }
        try {
            Thread.sleep(150)
            assertFalse(
                "android-auto:start" in events,
                "先到者 start() 未返回前，后到者不得并发启动：$events",
            )
        } finally {
            releaseHiCarStart.countDown()
            t1.join(5_000)
            t2.join(5_000)
        }
        assertEquals(ProjectionCoordinator.ActivateResult.Started, r1.get())
        assertEquals(ProjectionCoordinator.ActivateResult.Started, r2.get())
        assertEquals(listOf("hicar:start", "hicar:yield", "android-auto:start"), events.toList())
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

        hiCar.emitPhase(ProjectionPhase.WAITING)
        ext.emitPhase(ProjectionPhase.CONNECTING)
        coordinator.stopAll()

        assertEquals(ProjectionPhase.IDLE, hiCar.state.phase)
        assertEquals(ProjectionPhase.IDLE, ext.state.phase)
        assertNull(coordinator.activeProtocolId())
    }
}
