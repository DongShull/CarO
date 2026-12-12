package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.VideoCodec
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class VideoDecodeQueueTest {
    @Test
    fun configChurnKeepsLatestConfigAndDoesNotBuryDetach() {
        val queue = VideoDecodeQueue()
        val detach = VideoJob.DetachSurface(SurfaceDetachRequest(Any(), false))
        queue.offer(VideoJob.Config(VideoCodec.H264, byteArrayOf(0)))
        queue.offer(VideoJob.Frame(byteArrayOf(0)))
        queue.offer(detach)
        val latest = VideoJob.Config(VideoCodec.H264, byteArrayOf(1))
        repeat(128) {
            queue.offer(VideoJob.Config(VideoCodec.H265, byteArrayOf(2)))
            queue.offer(latest)
        }
        assertSame(detach, queue.poll(0))
        assertSame(VideoJob.Resync, queue.poll(0))
        assertSame(latest, queue.poll(0))
        assertNull(queue.poll(0))
    }

    @Test
    fun surfaceAndRefreshJobsCoalesceAndDetachSlotsStayBounded() {
        val queue = VideoDecodeQueue()
        val latestSurface = VideoJob.SurfaceChanged(null)
        repeat(128) {
            queue.offer(VideoJob.SurfaceChanged(null))
            queue.offer(VideoJob.RefreshPicture)
        }
        queue.offer(latestSurface)
        val detaches = List(4) { VideoJob.DetachSurface(SurfaceDetachRequest(Any(), false)) }
        detaches.forEach { assertTrue(queue.offer(it)) }
        assertFalse(queue.offer(VideoJob.DetachSurface(SurfaceDetachRequest(Any(), false))))
        val jobs = queue.drain()
        assertEquals(listOf(VideoJob.RefreshPicture, VideoJob.Resync, latestSurface) + detaches, jobs)
        assertSame(latestSurface, jobs[2])
    }
}
