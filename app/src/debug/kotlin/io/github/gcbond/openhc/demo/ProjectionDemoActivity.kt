package io.github.gcbond.openhc.demo

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import io.github.gcbond.openhc.host.R
import io.github.gcbond.openhc.platform.media.DisplayRefreshRate
import io.github.gcbond.openhc.platform.media.FrameRatePolicy
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.media.VideoStats
import io.github.gcbond.openhc.projection.ProjectionView
import io.github.gcbond.openhc.projection.api.ProjectionInput
import io.github.gcbond.openhc.settings.VideoPreferences
import java.util.Locale

/** 仅调试构建：纯 Android View 合成码流投屏演示（零 Compose 依赖）。 */
class ProjectionDemoActivity : ComponentActivity() {

    private lateinit var decoder: VideoDecoder
    private lateinit var feeder: SyntheticFeeder
    private lateinit var projectionView: ProjectionView
    private lateinit var overlayText: TextView

    private var statsText = ""
    private var touchText: String? = null
    private var resyncText: String? = null
    private var feedFps = 0
    private var feedPaused = false
    private var framePacing = true
    private var feedJitterMs = 0
    private var refreshLabel = ""
    private var declaredFps = 60

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val refreshRate = DisplayRefreshRate.ofDefaultDisplay(this)
        declaredFps = FrameRatePolicy.declaredFps(refreshRate)
        refreshLabel = refreshRate?.let { String.format(Locale.ROOT, "%.2f", it) } ?: getString(R.string.demo_refresh_unknown)
        val fpsChoices = listOf(declaredFps, 30, 60).distinct()

        decoder = VideoDecoder(
            listener = object : VideoDecoder.Listener {
                override fun onVideoSizeChanged(width: Int, height: Int) = runOnUiThread {
                    projectionView.setVideoSize(width, height)
                }

                override fun onStats(stats: VideoStats) = runOnUiThread {
                    statsText = stats.toString()
                    updateOverlay()
                }

                override fun onKeyFrameNeeded(reason: VideoDecoder.ResyncReason) = runOnUiThread {
                    resyncText = reason.name
                    updateOverlay()
                }
            },
            options = VideoPreferences(this).decoderOptions(),
        )
        framePacing = decoder.framePacing
        feeder = SyntheticFeeder(decoder, declaredFps)
        feedFps = feeder.fps
        feeder.start()

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        projectionView = ProjectionView(this).apply {
            attachDecoder(decoder)
            onInput = ::onInput
        }
        root.addView(projectionView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        overlayText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xAA000000.toInt())
            textSize = 12f
            setPadding(16, 12, 16, 12)
        }
        root.addView(
            overlayText,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                setMargins(24, 24, 24, 24)
            },
        )

        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun addBtn(label: String, action: (Button) -> Unit) {
            val b = Button(this).apply {
                text = label
                setOnClickListener { action(this) }
            }
            controls.addView(b)
        }
        addBtn(getString(R.string.demo_toggle_orientation)) { feeder.toggleOrientation() }
        addBtn(getString(R.string.demo_cycle_fps)) {
            val next = fpsChoices[(fpsChoices.indexOf(feeder.fps) + 1) % fpsChoices.size]
            feeder.fps = next
            feedFps = next
            updateOverlay()
        }
        addBtn(getString(R.string.demo_key_frame)) { feeder.requestKeyFrame() }
        addBtn(getString(R.string.demo_pause_feed)) { btn ->
            feedPaused = !feedPaused
            feeder.paused = feedPaused
            btn.text = getString(if (feedPaused) R.string.demo_resume_feed else R.string.demo_pause_feed)
        }
        addBtn(getString(if (framePacing) R.string.demo_pacing_on else R.string.demo_pacing_off)) { btn ->
            framePacing = !framePacing
            decoder.framePacing = framePacing
            btn.text = getString(if (framePacing) R.string.demo_pacing_on else R.string.demo_pacing_off)
        }
        addBtn(getString(R.string.demo_jitter, feedJitterMs)) { btn ->
            val next = JITTER_CHOICES[(JITTER_CHOICES.indexOf(feedJitterMs) + 1) % JITTER_CHOICES.size]
            feeder.jitterMs = next
            feedJitterMs = next
            btn.text = getString(R.string.demo_jitter, feedJitterMs)
        }

        root.addView(
            controls,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(24, 24, 24, 24)
            },
        )
        setContentView(root)
        updateOverlay()
    }

    private fun updateOverlay() {
        val sb = StringBuilder()
        if (statsText.isNotEmpty()) sb.append(statsText).append('\n')
        sb.append(getString(R.string.demo_refresh, refreshLabel, declaredFps, feedFps)).append('\n')
        sb.append(touchText?.let { getString(R.string.demo_touch, it) } ?: getString(R.string.demo_touch_none))
        resyncText?.let { sb.append('\n').append(getString(R.string.demo_resync, it)) }
        overlayText.text = sb.toString()
    }

    override fun onDestroy() {
        feeder.stop()
        decoder.close()
        super.onDestroy()
    }

    private fun onInput(input: ProjectionInput) {
        feeder.onInput(input)
        if (input is ProjectionInput.Touch) {
            touchText = input.action.name + " " + input.points.joinToString(" ") { "${it.id}@(${it.x},${it.y})" } +
                " / ${input.width}x${input.height}"
            updateOverlay()
        }
    }

    private companion object {
        val JITTER_CHOICES = listOf(0, 4, 8)
    }
}
