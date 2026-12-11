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
}
