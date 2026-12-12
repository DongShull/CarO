package io.github.dongshull.caro.ext.carplay

import android.graphics.SurfaceTexture
import android.view.Surface
import com.shilapi.xcertplay.media.AndroidMediaSink
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CarPlayStartupSurfaceTest {
    @Test
    fun removesSurfaceDestroyedBeforeTheSinkWasPublished() {
        val texture = SurfaceTexture(0)
        val surface = Surface(texture)
        val sink = AndroidMediaSink(surface = surface)
        try {
            assertTrue(sink.hasVideoOutput(MAIN_SCREEN_TYPE))

            val detach = reconcileStartupSurface(sink, surface, attachedSurface = null)
            assertTrue(assertNotNull(detach).await())
            assertFalse(sink.hasVideoOutput(MAIN_SCREEN_TYPE))
        } finally {
            sink.close()
            surface.release()
            texture.release()
        }
    }
}
