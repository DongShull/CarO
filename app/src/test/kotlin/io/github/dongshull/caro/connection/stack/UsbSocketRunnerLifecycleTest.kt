package io.github.dongshull.caro.connection.stack

import io.github.dongshull.caro.core.session.SessionAction
import io.github.dongshull.caro.core.session.SessionChannel
import io.github.dongshull.caro.core.session.SessionLogic
import io.github.dongshull.caro.core.session.SessionOutput
import io.github.dongshull.caro.platform.net.Ethernet
import io.github.dongshull.caro.platform.net.EthernetEndpoint
import io.github.dongshull.caro.platform.net.InternetChecksum
import io.github.dongshull.caro.platform.net.Ipv4
import io.github.dongshull.caro.platform.net.Ntb16
import io.github.dongshull.caro.platform.net.NtbOutLayout
import io.github.dongshull.caro.platform.net.NtbPort
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UsbSocketRunnerLifecycleTest {

    private class FakeSession : SessionLogic {
        val startCalls = AtomicInteger()
        override val nextTickAtMillis: Long? = null
        override var isEnded: Boolean = false

        override fun start(nowMillis: Long): List<SessionOutput> {
            startCalls.incrementAndGet()
            return emptyList()
        }

        override fun onListening(id: Int, port: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onConnected(id: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onClosed(id: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onIoError(id: Int, message: String, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onTick(nowMillis: Long): List<SessionOutput> = emptyList()
        override fun stop(nowMillis: Long): List<SessionOutput> {
            isEnded = true
            return emptyList()
        }
    }

    private class IdleNtbPort : NtbPort {
        override val receiveSize: Int = 4096
        override val outLayout: NtbOutLayout = NtbOutLayout.DEFAULT
        override val maxOutBlockLength: Int = 4096
        override val zlpPacketSize: Int = 512

        override fun receive(buffer: ByteArray, timeoutMs: Int): Int {
            try {
                Thread.sleep(minOf(timeoutMs.toLong(), 10L))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return 0
        }

        override fun send(buffer: ByteArray, length: Int, timeoutMs: Int): Boolean = true
    }

    private val carIp = byteArrayOf(192.toByte(), 168.toByte(), 66, 150.toByte())

    @Test
    fun startAfterCloseDoesNotThrowOrLaunchSession() {
        val session = FakeSession()
        val runner = UsbSocketRunner(
            session = session,
            events = {},
            link = IdleNtbPort(),
            carAddress = carIp,
            options = UsbSocketRunner.Options(stopGraceMillis = 500, usbReadTimeoutMillis = 20),
        )
        runner.close()
        assertTrue(runner.isTerminated)

        // 收尾先于 start 发生时，start() 必须安静返回而非抛 IllegalStateException。
        runner.start()
        assertTrue(runner.isTerminated)
        assertEquals(0, session.startCalls.get())
    }

    @Test
    fun callingStartTwiceWithoutCloseStillThrows() {
        val runner = UsbSocketRunner(
            session = FakeSession(),
            events = {},
            link = IdleNtbPort(),
            carAddress = carIp,
            options = UsbSocketRunner.Options(stopGraceMillis = 500, usbReadTimeoutMillis = 20),
        )
        try {
            runner.start()
            assertFailsWith<IllegalStateException> { runner.start() }
        } finally {
            runner.close()
        }
    }

    @Test
    fun concurrentStartAndCloseNeverThrowsOrHangs() {
        repeat(10) {
            val runner = UsbSocketRunner(
                session = FakeSession(),
                events = {},
                link = IdleNtbPort(),
                carAddress = carIp,
                options = UsbSocketRunner.Options(stopGraceMillis = 1_000, usbReadTimeoutMillis = 20),
            )
            val gate = CountDownLatch(1)
            val err = AtomicReference<Throwable?>(null)
            val done = AtomicBoolean(false)
            val tStart = Thread {
                check(gate.await(5, TimeUnit.SECONDS))
                try {
                    runner.start()
                } catch (t: Throwable) {
                    err.compareAndSet(null, t)
                }
            }
            val tClose = Thread {
                check(gate.await(5, TimeUnit.SECONDS))
                try {
                    runner.close()
                } catch (t: Throwable) {
                    err.compareAndSet(null, t)
                }
            }
            tStart.start()
            tClose.start()
            gate.countDown()
            tStart.join(3_000)
            tClose.join(3_000)
            runner.close()
            done.set(runner.awaitTermination(1_000))
            assertNull(err.get(), "并发 start/close 不应抛异常")
            assertTrue(done.get(), "并发 start/close 后应正常终止")
        }
    }

    /** 支持在测试中按需注入 NTB 块的模拟 USB 端口；每次取走一块后在下次 receive 前释放同步栅栏。 */
    private class ScriptedNtbPort : NtbPort {
        override val receiveSize: Int = 4096
        override val outLayout: NtbOutLayout = NtbOutLayout.DEFAULT
        override val maxOutBlockLength: Int = 4096
        override val zlpPacketSize: Int = 512

        private val queue = LinkedBlockingQueue<ByteArray>()
        private val parsedBlocks = AtomicInteger()
        private var lastReturnedBlock = false
        @Volatile private var targetParsed: Int = Int.MAX_VALUE
        @Volatile private var parsedLatch: CountDownLatch? = null

        fun enqueue(block: ByteArray) {
            queue.add(block)
        }

        /** 等待接收线程至少完成 [count] 块拆帧入队（在下一轮 receive 入口确认上一块已解析完）。 */
        fun awaitParsedCount(count: Int, timeoutMs: Long = 2_000): Boolean {
            val latch = CountDownLatch(1)
            targetParsed = count
            parsedLatch = latch
            if (parsedBlocks.get() >= count) return true
            return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        }

        override fun receive(buffer: ByteArray, timeoutMs: Int): Int {
            if (lastReturnedBlock) {
                lastReturnedBlock = false
                if (parsedBlocks.incrementAndGet() >= targetParsed) {
                    parsedLatch?.countDown()
                }
            }
            val block = try {
                queue.poll(minOf(timeoutMs.toLong(), 10L), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return 0
            } ?: return 0
            System.arraycopy(block, 0, buffer, 0, block.size)
            lastReturnedBlock = true
            return block.size
        }

        override fun send(buffer: ByteArray, length: Int, timeoutMs: Int): Boolean = true
    }

    private val phoneIp = byteArrayOf(192.toByte(), 168.toByte(), 66, 1)
    private val phoneMac = byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x00, 0x01)

    private fun ByteArray.putU16be(at: Int, value: Int) {
        this[at] = ((value ushr 8) and 0xFF).toByte()
        this[at + 1] = (value and 0xFF).toByte()
    }

    /** 构造一块携带单帧以太网+IPv4+UDP 数据报的合法 NTB16 块。 */
    private fun udpNtbBlock(destPort: Int, payload: ByteArray, sequence: Int): ByteArray {
        val udpLen = 8 + payload.size
        val ipLen = Ipv4.MIN_HEADER_LENGTH + udpLen
        val frameLen = Ethernet.HEADER_LENGTH + ipLen
        val layout = NtbOutLayout.DEFAULT
        val blockLen = Ntb16.blockLength(layout, frameLen, zlpPacketSize = 0)
        val block = ByteArray(blockLen)
        val ethOffset = layout.datagramOffset

        // 以太网头：目标 MAC（车机）+ 源 MAC（手机）+ EtherType IPv4
        System.arraycopy(EthernetEndpoint.DEFAULT_CAR_MAC, 0, block, ethOffset, 6)
        System.arraycopy(phoneMac, 0, block, ethOffset + 6, 6)
        block.putU16be(ethOffset + 12, Ethernet.TYPE_IPV4)

        // IPv4 头
        val ipOffset = ethOffset + Ethernet.HEADER_LENGTH
        block[ipOffset] = 0x45
        block.putU16be(ipOffset + 2, ipLen)
        block.putU16be(ipOffset + 6, 0x4000)
        block[ipOffset + 8] = 64
        block[ipOffset + 9] = Ipv4.PROTOCOL_UDP.toByte()
        System.arraycopy(phoneIp, 0, block, ipOffset + 12, 4)
        System.arraycopy(carIp, 0, block, ipOffset + 16, 4)
        block.putU16be(ipOffset + 10, InternetChecksum.compute(block, ipOffset, Ipv4.MIN_HEADER_LENGTH))

        // UDP 头 + 载荷
        val udpOffset = ipOffset + Ipv4.MIN_HEADER_LENGTH
        block.putU16be(udpOffset, 55000)
        block.putU16be(udpOffset + 2, destPort)
        block.putU16be(udpOffset + 4, udpLen)
        System.arraycopy(payload, 0, block, udpOffset + 8, payload.size)
        block.putU16be(udpOffset + 6, InternetChecksum.transport(block, ipOffset))

        Ntb16.frameInPlace(block, layout, frameLen, sequence, zlpPacketSize = 0)
        return block
    }

    @Test
    fun inboundFrameQueueDropsOldestWhenFull() {
        val port = ScriptedNtbPort()
        val logs = CopyOnWriteArrayList<String>()
        val listening = CountDownLatch(1)
        val received = CopyOnWriteArrayList<Int>()
        val allReceived = CountDownLatch(3)

        val session = object : SessionLogic {
            override val nextTickAtMillis: Long? = null
            override var isEnded: Boolean = false
            override fun start(nowMillis: Long): List<SessionOutput> =
                listOf(SessionAction.BindUdp(1, SessionChannel.CONTROL, "192.168.66.150", 9000))
            override fun onListening(id: Int, port: Int, nowMillis: Long): List<SessionOutput> {
                listening.countDown()
                return emptyList()
            }
            override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onConnected(id: Int, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> {
                received.add(data[offset].toInt() and 0xFF)
                allReceived.countDown()
                return emptyList()
            }
            override fun onClosed(id: Int, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onIoError(id: Int, message: String, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onTick(nowMillis: Long): List<SessionOutput> = emptyList()
            override fun stop(nowMillis: Long): List<SessionOutput> {
                isEnded = true
                return emptyList()
            }
        }

        val runner = UsbSocketRunner(
            session = session,
            events = {},
            link = port,
            carAddress = carIp,
            options = UsbSocketRunner.Options(
                stopGraceMillis = 1_000,
                usbReadTimeoutMillis = 20,
                maxInboundFrames = 3,
                log = { logs.add(it) },
            ),
        )
        try {
            runner.start()
            assertTrue(listening.await(2_000, TimeUnit.MILLISECONDS), "UDP 绑定应就绪")

            // 卡住协议线程，模拟解码器/锁导致的短暂停顿。
            val protocolPaused = CountDownLatch(1)
            val releaseProtocol = CountDownLatch(1)
            runner.submit {
                protocolPaused.countDown()
                releaseProtocol.await(3_000, TimeUnit.MILLISECONDS)
                emptyList()
            }
            assertTrue(protocolPaused.await(2_000, TimeUnit.MILLISECONDS), "协议线程应进入暂停态")

            // 灌入 10 帧（队列上限为 3），应丢弃最老的 0..6，仅保留 7, 8, 9。
            for (i in 0 until 10) {
                port.enqueue(udpNtbBlock(9000, byteArrayOf(i.toByte()), sequence = i))
            }
            assertTrue(port.awaitParsedCount(10), "接收线程应已全部拆帧入队")

            releaseProtocol.countDown()
            assertTrue(allReceived.await(2_000, TimeUnit.MILLISECONDS), "剩余最新 3 帧应被投递")

            assertEquals(7L, runner.droppedInboundFrameCount, "超出上限的 7 帧最老帧应被丢弃")
            assertEquals(listOf(7, 8, 9), received.toList(), "应保留最新的 3 帧而非最老帧")
            assertTrue(logs.any { it.contains("入站帧队列已满") }, "丢帧时应输出日志提示")
        } finally {
            runner.close()
        }
    }

    @Test
    fun submittedTaskRunsBeforeBackloggedInboundFrames() {
        val port = ScriptedNtbPort()
        val listening = CountDownLatch(1)
        val order = Collections.synchronizedList(ArrayList<String>())
        val allDone = CountDownLatch(6)

        val session = object : SessionLogic {
            override val nextTickAtMillis: Long? = null
            override var isEnded: Boolean = false
            override fun start(nowMillis: Long): List<SessionOutput> =
                listOf(SessionAction.BindUdp(1, SessionChannel.CONTROL, "192.168.66.150", 9001))
            override fun onListening(id: Int, port: Int, nowMillis: Long): List<SessionOutput> {
                listening.countDown()
                return emptyList()
            }
            override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onConnected(id: Int, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> {
                order.add("frame-${data[offset].toInt() and 0xFF}")
                allDone.countDown()
                return emptyList()
            }
            override fun onClosed(id: Int, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onIoError(id: Int, message: String, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onTick(nowMillis: Long): List<SessionOutput> = emptyList()
            override fun stop(nowMillis: Long): List<SessionOutput> {
                isEnded = true
                return emptyList()
            }
        }

        val runner = UsbSocketRunner(
            session = session,
            events = {},
            link = port,
            carAddress = carIp,
            options = UsbSocketRunner.Options(
                stopGraceMillis = 1_000,
                usbReadTimeoutMillis = 20,
                maxInboundFrames = 16,
            ),
        )
        try {
            runner.start()
            assertTrue(listening.await(2_000, TimeUnit.MILLISECONDS))

            val protocolPaused = CountDownLatch(1)
            val releaseProtocol = CountDownLatch(1)
            runner.submit {
                protocolPaused.countDown()
                releaseProtocol.await(3_000, TimeUnit.MILLISECONDS)
                emptyList()
            }
            assertTrue(protocolPaused.await(2_000, TimeUnit.MILLISECONDS))

            // 先积压 5 帧网络帧，再提交高优先级触摸/控制任务。
            for (i in 1..5) {
                port.enqueue(udpNtbBlock(9001, byteArrayOf(i.toByte()), sequence = i))
            }
            assertTrue(port.awaitParsedCount(5))

            runner.submit {
                order.add("touch-task")
                allDone.countDown()
                emptyList()
            }

            releaseProtocol.countDown()
            assertTrue(allDone.await(2_000, TimeUnit.MILLISECONDS), "任务与积压帧均应执行完成")
            assertEquals("touch-task", order.firstOrNull(), "高优先级 submit 任务应先于积压的网络帧执行")
        } finally {
            runner.close()
        }
    }

    @Test
    fun stopTerminatesPromptlyEvenWhenInboundFrameQueueIsFull() {
        val port = ScriptedNtbPort()
        val runner = UsbSocketRunner(
            session = FakeSession(),
            events = {},
            link = port,
            carAddress = carIp,
            options = UsbSocketRunner.Options(
                stopGraceMillis = 1_000,
                usbReadTimeoutMillis = 20,
                maxInboundFrames = 2,
            ),
        )
        try {
            runner.start()
            val protocolPaused = CountDownLatch(1)
            val releaseProtocol = CountDownLatch(1)
            runner.submit {
                protocolPaused.countDown()
                releaseProtocol.await(3_000, TimeUnit.MILLISECONDS)
                emptyList()
            }
            assertTrue(protocolPaused.await(2_000, TimeUnit.MILLISECONDS))

            // 打满入站帧队列（上限 2，灌入 6 帧）。
            for (i in 0 until 6) {
                port.enqueue(udpNtbBlock(9002, byteArrayOf(i.toByte()), sequence = i))
            }
            assertTrue(port.awaitParsedCount(6))

            // 满队状态下调用 stop() 不应丢停止信号，释放后协议线程应立即退出。
            runner.stop()
            releaseProtocol.countDown()
            assertTrue(runner.awaitTermination(2_000), "满队时 stop 仍应立刻唤醒并终止协议线程")
        } finally {
            runner.close()
        }
    }

    @Test
    fun closingUdpResourceUnbindsPortAndStopsResidualDatagramLogSpam() {
        val port = ScriptedNtbPort()
        val logs = CopyOnWriteArrayList<String>()
        val listening = CountDownLatch(1)
        val firstDatagram = CountDownLatch(1)
        val markerReceived = CountDownLatch(1)
        val datagramCount = AtomicInteger()

        val session = object : SessionLogic {
            override val nextTickAtMillis: Long? = null
            override var isEnded: Boolean = false
            override fun start(nowMillis: Long): List<SessionOutput> =
                listOf(
                    SessionAction.BindUdp(1, SessionChannel.CONTROL, "192.168.66.150", 9010),
                    SessionAction.BindUdp(2, SessionChannel.CONTROL, "192.168.66.150", 9011),
                )
            override fun onListening(id: Int, port: Int, nowMillis: Long): List<SessionOutput> {
                listening.countDown()
                return emptyList()
            }
            override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onConnected(id: Int, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> {
                if (id == 2) {
                    markerReceived.countDown()
                } else {
                    datagramCount.incrementAndGet()
                    firstDatagram.countDown()
                }
                return emptyList()
            }
            override fun onClosed(id: Int, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onIoError(id: Int, message: String, nowMillis: Long): List<SessionOutput> = emptyList()
            override fun onTick(nowMillis: Long): List<SessionOutput> = emptyList()
            override fun stop(nowMillis: Long): List<SessionOutput> {
                isEnded = true
                return emptyList()
            }
        }

        val runner = UsbSocketRunner(
            session = session,
            events = {},
            link = port,
            carAddress = carIp,
            options = UsbSocketRunner.Options(
                stopGraceMillis = 1_000,
                usbReadTimeoutMillis = 20,
                log = { logs.add(it) },
            ),
        )
        try {
            runner.start()
            assertTrue(listening.await(2_000, TimeUnit.MILLISECONDS))

            // 关闭前发送一包应正常投递。
            port.enqueue(udpNtbBlock(9010, byteArrayOf(42), sequence = 1))
            assertTrue(firstDatagram.await(2_000, TimeUnit.MILLISECONDS))
            assertEquals(1, datagramCount.get())

            // 关闭该 UDP 资源，协议栈应同步解绑端口 9010。
            val closedLatch = CountDownLatch(1)
            runner.submit {
                closedLatch.countDown()
                listOf(SessionAction.Close(1))
            }
            assertTrue(closedLatch.await(2_000, TimeUnit.MILLISECONDS))
            // 再插一个栅栏任务确保 Close(1) 已执行完。
            val closeDone = CountDownLatch(1)
            runner.submit {
                closeDone.countDown()
                emptyList()
            }
            assertTrue(closeDone.await(2_000, TimeUnit.MILLISECONDS))

            // 模拟挂断后手机继续向旧 UDP 端口发 100 个残留包。
            for (i in 0 until 100) {
                port.enqueue(udpNtbBlock(9010, byteArrayOf(i.toByte()), sequence = i + 2))
            }
            // 向仍绑定的端口追加一个入站标记，等协议线程处理完前面的残留帧。
            port.enqueue(udpNtbBlock(9011, byteArrayOf(0), sequence = 102))
            assertTrue(markerReceived.await(2, TimeUnit.SECONDS))
            assertEquals(1, datagramCount.get(), "UDP 解绑后残留包不应再投递给会话")
            assertEquals(
                0,
                logs.count { it.contains("找不到对应绑定") },
                "UDP 解绑后残留包应在协议栈直接丢弃，不应逐包打日志",
            )
        } finally {
            runner.close()
        }
    }

    @Test
    fun unboundUdpDatagramLoggingIsRateLimited() {
        val logs = CopyOnWriteArrayList<String>()
        val runner = UsbSocketRunner(
            session = FakeSession(),
            events = {},
            link = IdleNtbPort(),
            carAddress = carIp,
            options = UsbSocketRunner.Options(log = { logs.add(it) }),
        )
        repeat(1_200) {
            runner.onUnboundDatagram(9999)
        }
        // 第 1、500、1000 包各记一条，共 3 条，防止刷爆协议线程。
        assertEquals(3, logs.size)
        assertTrue(logs[0].contains("累计 1 包"))
        assertTrue(logs[1].contains("累计 500 包"))
        assertTrue(logs[2].contains("累计 1000 包"))
    }

    @Test
    fun partialStartFailureCleansStartedThreadsAndMarksTerminated() {
        // 模拟第 2 条（协议线程）启动失败：第 1 条接收线程应被中断停止，且 terminated 立即就绪。
        val secondFailRunner = UsbSocketRunner(
            session = FakeSession(),
            events = {},
            link = IdleNtbPort(),
            carAddress = carIp,
            options = UsbSocketRunner.Options(stopGraceMillis = 500, usbReadTimeoutMillis = 20),
        )
        var calls = 0
        secondFailRunner.threadStarter = { t ->
            calls++
            if (calls == 2) throw RuntimeException("模拟协议线程启动失败")
            t.start()
        }
        assertFailsWith<RuntimeException> { secondFailRunner.start() }
        assertTrue(secondFailRunner.isTerminated, "协议线程未启动时应立即释放 terminated 避免上层永久卡死")
        secondFailRunner.close()

        // 模拟第 3 条（发送线程）启动失败：已启动的接收与协议线程应迅速退出。
        val thirdFailRunner = UsbSocketRunner(
            session = FakeSession(),
            events = {},
            link = IdleNtbPort(),
            carAddress = carIp,
            options = UsbSocketRunner.Options(stopGraceMillis = 1_000, usbReadTimeoutMillis = 20),
        )
        var calls3 = 0
        thirdFailRunner.threadStarter = { t ->
            calls3++
            if (calls3 == 3) throw RuntimeException("模拟发送线程启动失败")
            t.start()
        }
        assertFailsWith<RuntimeException> { thirdFailRunner.start() }
        assertTrue(thirdFailRunner.awaitTermination(2_000), "发送线程启动失败后已起协议线程应尽快终止")
        thirdFailRunner.close()
    }
}
