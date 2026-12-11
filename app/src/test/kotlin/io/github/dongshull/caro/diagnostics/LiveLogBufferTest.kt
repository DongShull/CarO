package io.github.dongshull.caro.diagnostics

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveLogBufferTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun bufferRedactsClassifiesAndPreservesStableIds() {
        val buf = LiveLogBuffer()
        buf.enqueueInitial(
            listOf(
                "01-02 03:04:05.001  1000  1001 I CarO: connect 11:22:33:44:55:66",
                "01-02 03:04:05.002  1000  1001 W CarO: retry",
            ),
        )
        val first = buf.drainAndSnapshot()
        assertEquals(2, first.size)
        assertEquals("01-02 03:04:05.001  1000  1001 I CarO: connect 11:**:**:**:55:66", first[0].text)
        assertFalse(first[0].isWarn)
        assertTrue(first[1].isWarn)
        val retryId = first[1].id

        assertTrue(buf.enqueueRaw("01-02 03:04:05.003  1000  1001 D CarO: step 3"))
        assertFalse(buf.enqueueRaw("01-02 03:04:05.004  1000  1001 E CarO: boom aa:bb:cc:dd:ee:ff"))
        assertEquals(2, buf.pendingCount())
        // pendingCount() 重置唤醒位，下一条到达会再次触发唤醒。
        assertTrue(buf.enqueueRaw("===== 01-02 03:04:05.005 CarO 诊断记录：进程 1000 开始记录 ====="))

        val second = buf.drainAndSnapshot()
        assertEquals(5, second.size)
        assertEquals(retryId, second[1].id)
        assertEquals("01-02 03:04:05.003  1000  1001 D CarO: step 3", second[2].text)
        assertEquals("01-02 03:04:05.004  1000  1001 E CarO: boom aa:**:**:**:ee:ff", second[3].text)
        assertTrue(second[3].isWarn)
        assertEquals(DiagnosticsReport.LineKind.MARKER, second[4].kind)
        assertTrue(second[2].id > retryId)

        buf.clear()
        assertEquals(0, buf.pendingCount())
        assertTrue(buf.drainAndSnapshot().isEmpty())
    }

    @Test
    fun retainedFilesAndLiveBurstAreShownInFull() {
        val prev = temp.newFile("log.1.txt")
        val curr = temp.newFile("log.txt")
        val older = (1..900).map { "旧文件第 $it 行中文测试" }
        val newer = (1..900).map { "新文件第 $it 行中文测试" }
        val live = (1..2_100).map { "实时日志第 $it 行" }
        prev.writeText(older.joinToString("\n", postfix = "\n"))
        curr.writeText(newer.joinToString("\n", postfix = "\n"))

        val buffer = LiveLogBuffer()
        buffer.enqueueInitial(LiveLogBuffer.readHistory(listOf(prev, curr)))
        assertEquals(older + newer, buffer.drainAndSnapshot().map { it.text })

        live.forEach(buffer::enqueueRaw)
        assertEquals(older + newer + live, buffer.drainAndSnapshot().map { it.text })
    }

    @Test
    fun pendingRawAndEntriesAreBoundedUnderFlood() {
        val buf = LiveLogBuffer(maxEntries = 5, maxPendingRaw = 4)
        // 模拟暂停期间持续涌入 10 行：pendingRaw 最多保留 4 行，最老 6 行被丢弃。
        for (i in 1..10) buf.enqueueRaw("line-$i")
        assertEquals(4, buf.pendingCount())

        val first = buf.drainAndSnapshot()
        // 丢弃标记 + 最新 4 行 = 5 行，正好在 maxEntries=5 内。
        assertEquals(5, first.size)
        assertEquals(DiagnosticsReport.LineKind.MARKER, first[0].kind)
        assertTrue(first[0].text.contains("已丢弃最老 6 行"))
        assertEquals(listOf("line-7", "line-8", "line-9", "line-10"), first.drop(1).map { it.text })

        // 再涌入 3 行并消费：entries 上限 5，自动裁剪掉最老 3 行，仅保留最新 5 行。
        buf.enqueueRaw("line-11")
        buf.enqueueRaw("line-12")
        buf.enqueueRaw("line-13")
        val second = buf.drainAndSnapshot()
        assertEquals(listOf("line-9", "line-10", "line-11", "line-12", "line-13"), second.map { it.text })
    }

    @Test
    fun readHistoryKeepsOnlyNewestLinesWithinCap() {
        val prev = temp.newFile("hist.1.txt")
        val curr = temp.newFile("hist.txt")
        prev.writeText((1..6).joinToString("\n", postfix = "\n") { "old-$it" })
        curr.writeText((1..6).joinToString("\n", postfix = "\n") { "new-$it" })

        val history = LiveLogBuffer.readHistory(listOf(prev, curr), maxLines = 5)
        assertEquals(listOf("new-2", "new-3", "new-4", "new-5", "new-6"), history)
    }

    @Test
    fun badCustomTranslatorDoesNotAbortDrain() {
        val buf = LiveLogBuffer(
            customTranslator = { _, _, msg ->
                if (msg.contains("BOOM")) throw IllegalStateException("bad translator")
                null
            },
        )
        buf.enqueueRaw("01-02 03:04:05.001  1000  1001 I CarO: ok-1")
        buf.enqueueRaw("01-02 03:04:05.002  1000  1001 I CarO: BOOM")
        buf.enqueueRaw("01-02 03:04:05.003  1000  1001 I CarO: ok-2")

        val snap = buf.drainAndSnapshot()
        assertEquals(2, snap.size)
        assertTrue(snap[0].text.contains("ok-1"))
        assertTrue(snap[1].text.contains("ok-2"))
    }

    @Test
    fun boundedLogQueueDropsOldestAndPrependsDropMarker() {
        val queue = BoundedLogQueue(maxLines = 3)
        queue.addAll(listOf("a", "b", "c", "d", "e"))
        assertEquals(3, queue.size)
        assertEquals(2L, queue.droppedCount)

        val drained = queue.drain { dropped -> "DROPPED:$dropped" }
        assertEquals(listOf("DROPPED:2", "c", "d", "e"), drained)
        assertTrue(queue.isEmpty)

        // 下一批未满时不应再插入丢弃标记。
        queue.addAll(listOf("f"))
        assertEquals(listOf("f"), queue.drain { dropped -> "DROPPED:$dropped" })
    }

    @Test
    fun liveListenerHubIsolatesThrowingListeners() {
        val hub = LiveListenerHub()
        val received = ArrayList<String>()
        val detachBad = hub.add { throw RuntimeException("broken ui listener") }
        hub.add { received.add(it) }

        hub.dispatch("hello-1")
        hub.dispatch("hello-2")
        assertEquals(listOf("hello-1", "hello-2"), received)

        detachBad()
        hub.dispatch("hello-3")
        assertEquals(listOf("hello-1", "hello-2", "hello-3"), received)
    }
}
