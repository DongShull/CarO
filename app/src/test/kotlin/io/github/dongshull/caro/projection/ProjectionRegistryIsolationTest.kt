package io.github.dongshull.caro.projection

import io.github.dongshull.caro.projection.api.ProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionBackendState
import io.github.dongshull.caro.projection.api.ProjectionCoordinator
import io.github.dongshull.caro.projection.api.ProjectionExtensionProvider
import io.github.dongshull.caro.projection.api.ProjectionInput
import io.github.dongshull.caro.projection.api.ProjectionModeOption
import io.github.dongshull.caro.projection.api.ProjectionPhase
import io.github.dongshull.caro.projection.api.ProjectionProtocol
import io.github.dongshull.caro.projection.api.ProjectionTransport
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProjectionRegistryIsolationTest {

    private fun protocol(id: String, builtIn: Boolean = false) = ProjectionProtocol(
        id = id,
        displayName = id.uppercase(),
        summary = "test-$id",
        transports = setOf(ProjectionTransport.WIRED),
        builtIn = builtIn,
    )

    private open class FakeBackend(
        override val protocol: ProjectionProtocol,
        initialState: ProjectionBackendState = ProjectionBackendState(protocol.id),
    ) : ProjectionBackend {
        @Volatile
        private var currentState: ProjectionBackendState = initialState
        private val listeners = Collections.synchronizedList(ArrayList<(ProjectionBackendState) -> Unit>())

        override val state: ProjectionBackendState get() = currentState

        fun updateState(next: ProjectionBackendState) {
            currentState = next
            val snap = synchronized(listeners) { listeners.toList() }
            for (listener in snap) listener(next)
        }

        override fun addStateListener(listener: (ProjectionBackendState) -> Unit) {
            listeners.add(listener)
        }

        override fun removeStateListener(listener: (ProjectionBackendState) -> Unit) {
            listeners.remove(listener)
        }

        override fun start() {}
        override fun stop() {}
        override fun sendInput(input: ProjectionInput) {}
    }

    @Test
    fun faultyExtensionsAreIsolatedDuringRefreshSnapshots() {
        val coordinator = ProjectionCoordinator()
        val goodProto = protocol("good")
        val badStateProto = protocol("bad-state")
        val badEnabledProto = protocol("bad-enabled")
        val badCredsProto = protocol("bad-creds")
        val badModesProto = protocol("bad-modes")

        val good = FakeBackend(
            goodProto,
            ProjectionBackendState(goodProto.id, phase = ProjectionPhase.PROJECTING),
        )
        var stateFails = false
        val badState = object : FakeBackend(badStateProto) {
            override val state: ProjectionBackendState
                get() {
                    check(!stateFails) { "state boom" }
                    return super.state
                }
        }
        val badEnabled = object : FakeBackend(badEnabledProto) {
            override val enabled: Boolean
                get() = throw IllegalStateException("enabled boom")
        }
        val badCreds = object : FakeBackend(badCredsProto) {
            override val credentialsReady: Boolean
                get() = throw RuntimeException("creds boom")
        }
        val badModes = object : FakeBackend(badModesProto) {
            override fun availableModes(): List<ProjectionModeOption> =
                throw IllegalArgumentException("modes boom")
        }

        coordinator.register(good)
        coordinator.register(badState)
        coordinator.register(badEnabled)
        coordinator.register(badCreds)
        coordinator.register(badModes)
        stateFails = true

        val refresher = ExtensionSnapshotRefresher()
        val failedIds = ArrayList<String>()
        val activeChanges = ArrayList<Boolean>()

        refresher.refresh(
            coordinator = coordinator,
            onActiveChanged = { activeChanges.add(it) },
            onExtensionError = { proto, _ -> failedIds.add(proto.id) },
        )

        // 四个故障扩展全部被隔离跳过，健康扩展正常生成快照并驱动状态流与活跃通知。
        assertEquals(listOf("good"), refresher.extensions.value.map { it.protocol.id })
        assertEquals(setOf("bad-state", "bad-enabled", "bad-creds", "bad-modes"), failedIds.toSet())
        assertEquals(listOf(true), activeChanges)
    }

    @Test
    fun providerProtocolExceptionIsIsolatedDuringDiscovery() {
        val goodProto = protocol("good-ext")
        val spoofProto = protocol("hicar", builtIn = false)
        val goodProvider = object : ProjectionExtensionProvider {
            override val protocol: ProjectionProtocol = goodProto
            override fun createBackend(hostContext: Any): ProjectionBackend = FakeBackend(goodProto)
        }
        val throwingProtocolProvider = object : ProjectionExtensionProvider {
            override val protocol: ProjectionProtocol
                get() = throw IllegalStateException("broken provider.protocol")
            override fun createBackend(hostContext: Any): ProjectionBackend =
                error("should never be called")
        }
        val throwingBackendProvider = object : ProjectionExtensionProvider {
            override val protocol: ProjectionProtocol = protocol("bad-backend")
            override fun createBackend(hostContext: Any): ProjectionBackend =
                throw RuntimeException("broken createBackend")
        }
        val spoofProvider = object : ProjectionExtensionProvider {
            override val protocol: ProjectionProtocol = spoofProto
            override fun createBackend(hostContext: Any): ProjectionBackend = FakeBackend(spoofProto)
        }

        val registered = ArrayList<String>()
        val ignored = ArrayList<String>()
        val errors = ArrayList<String?>()

        loadExtensionProviders(
            iterator = listOf(throwingProtocolProvider, spoofProvider, throwingBackendProvider, goodProvider).iterator(),
            builtInProtocolId = "hicar",
            registerProvider = { provider, proto ->
                provider.createBackend(Unit)
                registered.add(proto.id)
            },
            onBuiltInIgnored = { proto -> ignored.add(proto.id) },
            onLoadError = { protocolId, _ -> errors.add(protocolId) },
        )

        assertEquals(listOf("good-ext"), registered, "provider.protocol 抛异常不应阻断后续正常扩展加载")
        assertEquals(listOf("hicar"), ignored)
        assertEquals(listOf(null, "bad-backend"), errors)
    }

    @Test
    fun concurrentRefreshSnapshotsSerializesActiveTransitionsAndNeverPublishesStaleFinalState() {
        val coordinator = ProjectionCoordinator()
        val extProto = protocol("carplay")
        val ext = FakeBackend(extProto, ProjectionBackendState(extProto.id, phase = ProjectionPhase.IDLE))
        coordinator.register(ext)

        val refresher = ExtensionSnapshotRefresher()
        val transitions = Collections.synchronizedList(ArrayList<Boolean>())
        val failure = AtomicReference<Throwable?>(null)

        val threadsCount = 6
        val iterationsPerThread = 80
        val startGate = CountDownLatch(1)
        val workers = (0 until threadsCount).map { idx ->
            Thread {
                check(startGate.await(5, TimeUnit.SECONDS))
                try {
                    repeat(iterationsPerThread) { step ->
                        val active = ((idx + step) and 1) == 0
                        ext.updateState(
                            ProjectionBackendState(
                                extProto.id,
                                phase = if (active) ProjectionPhase.PROJECTING else ProjectionPhase.IDLE,
                            ),
                        )
                        refresher.refresh(
                            coordinator = coordinator,
                            onActiveChanged = { transitions.add(it) },
                        )
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }
        workers.forEach { it.start() }
        startGate.countDown()
        workers.forEach { it.join(5_000) }
        assertEquals(null, failure.get())

        // 并发结束后再做一次最终状态刷新（模拟最终停止），确认不会出现重复相邻布尔值且终态完全一致。
        ext.updateState(ProjectionBackendState(extProto.id, phase = ProjectionPhase.IDLE))
        refresher.refresh(coordinator = coordinator, onActiveChanged = { transitions.add(it) })

        for (i in 1 until transitions.size) {
            assertTrue(
                transitions[i] != transitions[i - 1],
                "lastExtensionActive 必须严格交替触发，不能出现连续重复 start/stop：$transitions",
            )
        }
        val finalSnapshotActive = refresher.extensions.value.any { it.state.isActive }
        assertFalse(finalSnapshotActive)
        if (transitions.isNotEmpty()) {
            assertEquals(finalSnapshotActive, transitions.last(), "最终前台服务状态必须与最终快照一致")
        }
    }
}
