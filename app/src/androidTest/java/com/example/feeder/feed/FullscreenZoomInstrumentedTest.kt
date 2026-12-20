package com.example.feeder.feed

import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.MotionEvent.PointerProperties
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.feeder.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.max

/**
 * Raw multi-touch device check for the fullscreen pinch zoom. Run via:
 *   adb shell am instrument -w -e class \
 *     com.example.feeder.feed.FullscreenZoomInstrumentedTest \
 *     com.example.feeder.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class FullscreenZoomInstrumentedTest {

    @Test
    fun pinchSnapsToFillStaysZoomedAndUnzoomResets() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val intent = Intent(context, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent) as ComponentActivity

        lateinit var feed: FeedController
        lateinit var playerView: PlayerView
        var exited = false
        instrumentation.runOnMainSync {
            feed = FeedController(context)
            playerView = LayoutInflater.from(activity)
                .inflate(R.layout.texture_player_view, null, false) as PlayerView
            feed.attachPlayerView(playerView)
            activity.setContent {
                FullscreenVideoOverlay(
                    feed = feed,
                    title = "Test video",
                    creator = "Tester",
                    onExit = { exited = true },
                )
            }
        }
        try {
            instrumentation.waitForIdleSync()
            SystemClock.sleep(300)

            val location = IntArray(2)
            val decor = activity.window.decorView
            decor.getLocationOnScreen(location)
            val cx = location[0] + decor.width / 2f
            val cy = location[1] + decor.height / 2f
            val unit = max(40f, minOf(decor.width, decor.height) * 0.12f)

            var beforePlay = false
            instrumentation.runOnMainSync { beforePlay = feed.player.playWhenReady }
            sendTap(instrumentation, cx, cy)
            instrumentation.waitForIdleSync()
            SystemClock.sleep(200)
            var afterPlay = false
            instrumentation.runOnMainSync { afterPlay = feed.player.playWhenReady }
            println("FEEDER_ZOOM tap changed play: $beforePlay -> $afterPlay")
            assertEquals(!beforePlay, afterPlay)

            sendPinch(instrumentation, cx, cy, unit, unit * 3f)
            instrumentation.waitForIdleSync()
            SystemClock.sleep(200)
            var afterFill = 0f
            instrumentation.runOnMainSync { afterFill = playerView.scaleX }
            println("FEEDER_ZOOM afterFill=$afterFill")
            assertTrue("expected zoom after pinch, was $afterFill", afterFill > 1.05f)

            sendPinch(instrumentation, cx, cy, unit, unit * 2.2f)
            instrumentation.waitForIdleSync()
            SystemClock.sleep(200)
            var zoomed = 0f
            instrumentation.runOnMainSync { zoomed = playerView.scaleX }
            println("FEEDER_ZOOM zoomed=$zoomed")
            assertTrue("expected further zoom ($afterFill -> $zoomed)", zoomed > afterFill + 0.05f)
            SystemClock.sleep(400)
            var persisted = 0f
            instrumentation.runOnMainSync { persisted = playerView.scaleX }
            assertEquals("zoom must stay after release", zoomed, persisted, 0.02f)

            sendPinch(instrumentation, cx, cy, unit * 2.2f, unit * 0.15f)
            instrumentation.waitForIdleSync()
            SystemClock.sleep(200)
            var resetScale = 0f
            var resetX = 0f
            var resetY = 0f
            instrumentation.runOnMainSync {
                resetScale = playerView.scaleX
                resetX = playerView.translationX
                resetY = playerView.translationY
            }
            println("FEEDER_ZOOM reset=$resetScale")
            assertEquals(1f, resetScale, 0.05f)
            assertEquals(0f, resetX, 0.05f)
            assertEquals(0f, resetY, 0.05f)
        } finally {
            instrumentation.runOnMainSync { feed.release() }
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun sendTap(
        instrumentation: android.app.Instrumentation,
        cx: Float,
        cy: Float,
    ) {
        val ui = instrumentation.uiAutomation
        val downTime = SystemClock.uptimeMillis()
        val props = PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val coords = MotionEvent.PointerCoords().apply {
            x = cx
            y = cy
            pressure = 1f
            size = 1f
        }
        val down = MotionEvent.obtain(
            downTime, downTime, MotionEvent.ACTION_DOWN, 1,
            arrayOf(props), arrayOf(coords), 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        ui.injectInputEvent(down, true)
        down.recycle()
        val up = MotionEvent.obtain(
            downTime, downTime + 50, MotionEvent.ACTION_UP, 1,
            arrayOf(props), arrayOf(coords), 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        ui.injectInputEvent(up, true)
        up.recycle()
    }

    private fun sendPinch(
        instrumentation: android.app.Instrumentation,
        cx: Float,
        cy: Float,
        startHalf: Float,
        endHalf: Float,
    ) {
        val ui = instrumentation.uiAutomation
        val downTime = SystemClock.uptimeMillis()
        val props0 = PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val props1 = PointerProperties().apply {
            id = 1
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val props = arrayOf(props0, props1)
        fun coords(half: Float): Array<MotionEvent.PointerCoords> = arrayOf(
            MotionEvent.PointerCoords().apply {
                x = cx - half
                y = cy
                pressure = 1f
                size = 1f
            },
            MotionEvent.PointerCoords().apply {
                x = cx + half
                y = cy
                pressure = 1f
                size = 1f
            },
        )
        fun sendEvent(action: Int, time: Long, half: Float, count: Int) {
            val event = MotionEvent.obtain(
                downTime,
                time,
                action,
                count,
                props.copyOf(count),
                coords(half).copyOf(count),
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
            ui.injectInputEvent(event, true)
            event.recycle()
        }
        val now = SystemClock.uptimeMillis()
        sendEvent(MotionEvent.ACTION_DOWN, now, startHalf, 1)
        sendEvent(
            MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            now + 10,
            startHalf,
            2,
        )
        val steps = 8
        for (i in 1..steps) {
            val half = startHalf + (endHalf - startHalf) * i / steps
            sendEvent(MotionEvent.ACTION_MOVE, now + 10 + i * 20L, half, 2)
        }
        val endTime = now + 10 + (steps + 1) * 20L
        sendEvent(
            MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            endTime,
            endHalf,
            2,
        )
        sendEvent(MotionEvent.ACTION_UP, endTime + 10, endHalf, 1)
    }
}
