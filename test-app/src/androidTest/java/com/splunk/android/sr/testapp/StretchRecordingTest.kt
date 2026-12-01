/*
Copyright 2026 Splunk Inc.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
*/

package com.splunk.android.sr.testapp

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.StrictMode
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.splunk.android.instrumentation.recording.capturer.FrameCapturer
import com.splunk.android.instrumentation.recording.core.api.RenderingMode
import com.splunk.android.instrumentation.recording.core.api.SessionReplay
import com.splunk.android.instrumentation.recording.screenshot.model.Screenshot
import com.splunk.android.instrumentation.recording.screenshot.stats.ScreenshotStats
import com.splunk.android.sr.testapp.ui.stretch.StretchActivity
import com.splunk.android.sr.testapp.ui.stretch.StretchCase
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Pulls a scrolling container at its edge and checks that no screenshot contains the stretch overscroll effect (Android 12+).
 *
 * The stretch is drawn into the window buffer, while sensitive masks are computed from unstretched positions of views, so a stretched screenshot
 * could reveal sensitive content. The content of a container pulled at its edge does not scroll, so every screenshot recorded while the container
 * is stretched or returning back has to match the unstretched screen before the pull or after the stretch finished.
 *
 * A screenshot matches when every pixel has a similar color in the reference shifted by at most [SHIFT_TOLERANCE_PX] along the stretch axis,
 * or a color between two neighboring pixels there. The device renders a few color levels differently after the stretch and a sub-pixel shift
 * blends edges of rows, while the stretch shifts the content by tens of pixels. A screenshot is stretched only when it matches neither
 * of the unstretched screens, because the screen after the stretch is not guaranteed to be identical to the one before.
 *
 * Pass `-e saveImages true` to store the screenshots of a failed test in the external files directory of the application.
 */
@RunWith(AndroidJUnit4::class)
class StretchRecordingTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val comparator = Executors.newSingleThreadExecutor()

    @Volatile
    private var latest: Bitmap? = null

    @Volatile
    private var latestAt = 0L

    /**
     * Time of the last screenshot which differs from the previous one.
     */
    @Volatile
    private var changedAt = 0L

    /**
     * Screenshots are compared in the background while it is set, so they do not have to be kept in memory.
     */
    @Volatile
    private var comparison: Comparison? = null

    private val listener = object : FrameCapturer.Listener {
        override fun onNewScreenshot(screenshot: Screenshot, stats: ScreenshotStats) {
            val bitmap = screenshot.bitmap.copy(Bitmap.Config.ARGB_8888, false)
            val now = SystemClock.uptimeMillis()

            if (latest?.sameAs(bitmap) != true)
                changedAt = now

            latest = bitmap
            latestAt = now

            comparison?.let { comparison -> comparator.execute { comparison.compare(bitmap) } }
        }
    }

    private var threadPolicy: StrictMode.ThreadPolicy? = null
    private var vmPolicy: StrictMode.VmPolicy? = null
    private var originalRenderingMode: RenderingMode? = null
    private var isRenderingModeChanged = false
    private var originalAnimatorDurationScale: String? = null

    @Before
    fun setUp() {
        Assume.assumeTrue("The stretch overscroll effect exists since Android 12", Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)

        // EdgeEffect does not draw the stretch when animators are disabled, which test runners usually do. A skipped test would look like
        // a passed one, so the test fails when animators can not be enabled.
        originalAnimatorDurationScale = shell("settings get global $ANIMATOR_DURATION_SCALE").trim()
        shell("settings put global $ANIMATOR_DURATION_SCALE 1")
        assertTrue("Animators can not be enabled, so the stretch is not drawn.", awaitAnimatorsEnabled())

        // Strict mode violations of the test application show toasts, which would change the recording
        vmPolicy = StrictMode.getVmPolicy()
        StrictMode.setVmPolicy(StrictMode.VmPolicy.LAX)

        instrumentation.runOnMainSync {
            threadPolicy = StrictMode.getThreadPolicy()
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX)

            originalRenderingMode = SessionReplay.instance.preferences.renderingMode
            SessionReplay.instance.preferences.renderingMode = RenderingMode.NATIVE
            isRenderingModeChanged = true

            FrameCapturer.listeners += listener
        }
    }

    @After
    fun tearDown() {
        instrumentation.runOnMainSync {
            FrameCapturer.listeners -= listener
            threadPolicy?.let(StrictMode::setThreadPolicy)

            if (isRenderingModeChanged)
                SessionReplay.instance.preferences.renderingMode = originalRenderingMode
        }

        vmPolicy?.let(StrictMode::setVmPolicy)
        comparator.shutdownNow()

        originalAnimatorDurationScale?.let { scale ->
            if (scale.isEmpty() || scale == "null")
                shell("settings delete global $ANIMATOR_DURATION_SCALE")
            else
                shell("settings put global $ANIMATOR_DURATION_SCALE $scale")
        }
    }

    @Test
    fun recyclerViewStart() = verifyStretchIsNotRecorded(StretchCase.RECYCLER_VIEW_START, Direction.DOWN)

    @Test
    fun recyclerViewEnd() = verifyStretchIsNotRecorded(StretchCase.RECYCLER_VIEW_END, Direction.UP)

    @Test
    fun nestedScrollView() = verifyStretchIsNotRecorded(StretchCase.NESTED_SCROLL_VIEW, Direction.DOWN)

    @Test
    fun viewPager2() = verifyStretchIsNotRecorded(StretchCase.VIEW_PAGER_2, Direction.RIGHT)

    @Test
    fun viewPager() = verifyStretchIsNotRecorded(StretchCase.VIEW_PAGER, Direction.RIGHT)

    @Test
    fun composeLazyColumn() = verifyStretchIsNotRecorded(StretchCase.COMPOSE_LAZY_COLUMN, Direction.DOWN)

    @Test
    fun composeScrollColumn() = verifyStretchIsNotRecorded(StretchCase.COMPOSE_SCROLL_COLUMN, Direction.DOWN)

    @Test
    fun webView() = verifyStretchIsNotRecorded(StretchCase.WEB_VIEW, Direction.DOWN)

    @Test
    fun scrollView() = verifyStretchIsNotRecorded(StretchCase.SCROLL_VIEW, Direction.DOWN)

    @Test
    fun horizontalScrollView() = verifyStretchIsNotRecorded(StretchCase.HORIZONTAL_SCROLL_VIEW, Direction.RIGHT)

    @Test
    fun listView() = verifyStretchIsNotRecorded(StretchCase.LIST_VIEW, Direction.DOWN)

    @Test
    fun gridView() = verifyStretchIsNotRecorded(StretchCase.GRID_VIEW, Direction.DOWN)

    /**
     * Screenshots must not be skipped while the content is scrolled without reaching an edge.
     */
    @Test
    fun scrollingWithoutStretchIsRecorded() {
        val case = StretchCase.RECYCLER_VIEW_MIDDLE

        withScenario(case) { scenario ->
            val before = awaitStableRecording(0L) ?: throw AssertionError("[$case] Nothing was recorded.")
            val container = readContainer(scenario)
            val pull = Pull(container, Direction.UP, SCROLL_DISTANCE_RATIO)
            val comparison = Comparison(before, pull.axis, container)

            this.comparison = comparison
            pull.press()
            holdAndRequestFrames()
            pull.release()
            finishComparison()

            assertTrue("[$case] No screenshot of the scrolled content was recorded.", comparison.shiftedCount.get() > 0)
        }
    }

    private fun verifyStretchIsNotRecorded(case: StretchCase, direction: Direction) {
        withScenario(case) { scenario ->
            val before = awaitStableRecording(0L) ?: throw AssertionError("[$case] Nothing was recorded.")
            val container = readContainer(scenario)
            val previews = SessionReplayTestRunner.readPreviewBounds(instrumentation)
            val deviceBefore = takeDeviceScreenshot()
            val pull = Pull(container, direction, PULL_DISTANCE_RATIO)
            val comparison = Comparison(before, pull.axis, container)

            this.comparison = comparison
            pull.press()
            val pressedAt = SystemClock.uptimeMillis()

            // Compose can release the stretch before the touch ends, so the screen is checked right after the pull
            val deviceStretched = takeDeviceScreenshot()
            val holdStartedAt = System.currentTimeMillis()
            holdAndRequestFrames()

            val lastWireframeTime = readLastWireframeTime()

            /* Screenshots are recorded again once the stretch finishes, so a screenshot recorded during the hold means that the stretch finished
             * before the touch ended. Compose sometimes releases the stretch right after the last move. The screenshot requested by the SDK can not
             * be told apart from the ones requested by the test then and the touch release does not have to change the screen at all.
             */
            val isFinishedBeforeRelease = latestAt > pressedAt

            if (isFinishedBeforeRelease)
                Log.i(TAG, "[$case] The stretch finished before the touch ended, the screenshot requested by the SDK is not verified.")

            pull.release()
            val releasedAt = SystemClock.uptimeMillis()

            // Frames are not requested after the release, the screenshot has to be requested by the SDK when the stretch finishes
            val isRecordedAfterRelease = isFinishedBeforeRelease || awaitScreenshot(releasedAt)
            val after = awaitStableRecording(releasedAt)
            finishComparison()

            val isStretchVisible = isShifted(deviceStretched, deviceBefore, pull.axis, container, previews) // Previews change on the device
            val stretched = if (after != null) comparison.countShiftedFrom(after) else comparison.shiftedCount.get()

            if (!isStretchVisible)
                saveImages(case, mapOf("device_before" to deviceBefore, "device_stretched" to deviceStretched))

            // Old WebView, like WebView 91 of the Android 12 emulator image, does not pull its effects at all
            if (case == StretchCase.WEB_VIEW)
                Assume.assumeTrue("[$case] WebView ${WebView.getCurrentWebViewPackage()?.versionName} does not draw the stretch.", isStretchVisible)

            assertTrue("[$case] The stretch is not visible on the device, so the test verifies nothing.", isStretchVisible)

            if (stretched > 0)
                comparison.shifted.firstOrNull()?.let { saveImages(case, listOfNotNull("before" to before, "stretched" to it, after?.let { "after" to it }).toMap()) }

            assertEquals("[$case] Screenshots with the stretch were recorded.", 0, stretched)
            assertTrue("[$case] Wireframe was not captured while the container was stretched.", lastWireframeTime > holdStartedAt)
            assertTrue("[$case] No screenshot was recorded after the stretch finished without requesting a frame.", isRecordedAfterRelease)
            assertNotNull("[$case] The screen was not stable after the stretch finished.", after)
        }
    }

    /**
     * The changed setting is delivered to the application asynchronously.
     */
    private fun awaitAnimatorsEnabled(): Boolean {
        val deadline = SystemClock.uptimeMillis() + MAX_WAIT_MS

        while (SystemClock.uptimeMillis() < deadline) {
            if (ValueAnimator.areAnimatorsEnabled())
                return true

            SystemClock.sleep(POLL_MS)
        }

        return false
    }

    /**
     * Returns the output of the command. Reading the output until the end waits for the command to finish.
     */
    private fun shell(command: String): String {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
    }

    private inline fun withScenario(case: StretchCase, block: (ActivityScenario<StretchActivity>) -> Unit) {
        val scenario = ActivityScenario.launch<StretchActivity>(StretchActivity.createIntent(instrumentation.targetContext, case))

        try {
            block(scenario)
        } finally {
            scenario.close()
        }
    }

    /**
     * Stops collecting screenshots and waits until all collected screenshots are compared.
     */
    private fun finishComparison() {
        comparison = null
        comparator.submit {}.get()
    }

    /**
     * Frames are requested while the container is held, so the SDK tries to record screenshots of the stretched container.
     */
    private fun holdAndRequestFrames() {
        val end = SystemClock.uptimeMillis() + HOLD_MS

        while (SystemClock.uptimeMillis() < end) {
            instrumentation.runOnMainSync { FrameCapturer.requestNewFrame() }
            SystemClock.sleep(POLL_MS)
        }
    }

    /**
     * Frames are requested only until the first screenshot after [after] arrives, because every requested frame produces a new screenshot.
     */
    private fun awaitStableRecording(after: Long): Bitmap? {
        val start = SystemClock.uptimeMillis()

        while (SystemClock.uptimeMillis() - start < MAX_WAIT_MS) {
            if (latestAt <= after)
                instrumentation.runOnMainSync { FrameCapturer.requestNewFrame() }

            SystemClock.sleep(POLL_MS)

            val now = SystemClock.uptimeMillis()
            if (now - start > MIN_WAIT_MS && latestAt > after && now - changedAt > QUIET_MS)
                break
        }

        return latest.takeIf { latestAt > after }
    }

    private fun awaitScreenshot(after: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + MAX_WAIT_MS

        while (SystemClock.uptimeMillis() < deadline) {
            if (latestAt > after)
                return true

            SystemClock.sleep(POLL_MS)
        }

        return false
    }

    private fun readContainer(scenario: ActivityScenario<StretchActivity>): Rect {
        val rect = Rect()

        scenario.onActivity { activity ->
            val content = activity.findViewById<View>(android.R.id.content)
            val location = IntArray(2)

            content.getLocationOnScreen(location)
            rect.set(location[0], location[1], location[0] + content.width, location[1] + content.height)
        }

        return rect
    }

    private fun readLastWireframeTime(): Long {
        var time = 0L
        instrumentation.runOnMainSync { time = FrameCapturer.frameHolder.getLastWireframeFrame()?.scenes?.firstOrNull()?.time ?: 0L }
        return time
    }

    private fun takeDeviceScreenshot(): Bitmap {
        val screenshot = instrumentation.uiAutomation.takeScreenshot() ?: throw AssertionError("Screenshot of the device failed.")
        return if (screenshot.config == Bitmap.Config.HARDWARE) screenshot.copy(Bitmap.Config.ARGB_8888, false) else screenshot
    }

    private fun saveImages(case: StretchCase, images: Map<String, Bitmap>) {
        if (InstrumentationRegistry.getArguments().getString(ARGUMENT_SAVE_IMAGES) != "true")
            return

        val dir = File(instrumentation.targetContext.getExternalFilesDir(null), "stretch")
        dir.mkdirs()

        val prefix = "${Build.VERSION.SDK_INT}_${case.name}"

        for ((name, bitmap) in images)
            File(dir, "${prefix}_$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private enum class Axis {
        HORIZONTAL, VERTICAL
    }

    private enum class Direction(val axis: Axis) {
        UP(Axis.VERTICAL), DOWN(Axis.VERTICAL), RIGHT(Axis.HORIZONTAL)
    }

    /**
     * Compares screenshots with the reference in the background thread. Only a few shifted screenshots are kept, because every one takes megabytes.
     */
    private class Comparison(
        private val reference: Bitmap,
        private val axis: Axis,
        private val region: Rect
    ) {

        val shiftedCount = AtomicInteger()
        val shifted = CopyOnWriteArrayList<Bitmap>()

        fun compare(bitmap: Bitmap) {
            if (isShifted(bitmap, reference, axis, region) && shiftedCount.getAndIncrement() < MAX_KEPT_SHIFTED)
                shifted += bitmap
        }

        /**
         * Shifted screenshots which are shifted from [other] too. Screenshots which were not kept are counted as shifted.
         */
        fun countShiftedFrom(other: Bitmap): Int {
            return shifted.count { isShifted(it, other, axis, region) } + (shiftedCount.get() - shifted.size)
        }
    }

    /**
     * Touch gesture which starts inside of the container and moves by the given part of the container size in the given direction.
     */
    private inner class Pull(container: Rect, direction: Direction, distanceRatio: Float) {

        val axis = direction.axis

        private val from: PointF
        private val to: PointF
        private var downTime = 0L

        init {
            val centerX = container.exactCenterX()
            val centerY = container.exactCenterY()
            val distanceX = container.width() * distanceRatio
            val distanceY = container.height() * distanceRatio

            when (direction) {
                Direction.DOWN -> {
                    from = PointF(centerX, container.top + container.height() * START_RATIO)
                    to = PointF(centerX, from.y + distanceY)
                }
                Direction.UP -> {
                    from = PointF(centerX, container.bottom - container.height() * START_RATIO)
                    to = PointF(centerX, from.y - distanceY)
                }
                Direction.RIGHT -> {
                    from = PointF(container.left + container.width() * START_RATIO, centerY)
                    to = PointF(from.x + distanceX, centerY)
                }
            }
        }

        fun press() {
            downTime = SystemClock.uptimeMillis()
            inject(MotionEvent.ACTION_DOWN, from.x, from.y)

            for (step in 1..MOVE_STEPS) {
                SystemClock.sleep(MOVE_STEP_MS)

                val fraction = step / MOVE_STEPS.toFloat()
                inject(MotionEvent.ACTION_MOVE, from.x + (to.x - from.x) * fraction, from.y + (to.y - from.y) * fraction)
            }
        }

        fun release() {
            inject(MotionEvent.ACTION_UP, to.x, to.y)
        }

        private fun inject(action: Int, x: Float, y: Float) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN

            try {
                if (!instrumentation.uiAutomation.injectInputEvent(event, true))
                    throw AssertionError("Injection of $event failed.")
            } finally {
                event.recycle()
            }
        }
    }

    private companion object {
        const val TAG = "StretchRecordingTest"
        const val ARGUMENT_SAVE_IMAGES = "saveImages"
        const val ANIMATOR_DURATION_SCALE = "animator_duration_scale"

        const val MIN_WAIT_MS = 3_000L
        const val MAX_WAIT_MS = 12_000L
        const val QUIET_MS = 1_200L
        const val POLL_MS = 250L
        const val HOLD_MS = 2_000L

        const val MOVE_STEPS = 40
        const val MOVE_STEP_MS = 25L

        const val START_RATIO = 0.25f
        const val PULL_DISTANCE_RATIO = 0.5f
        const val SCROLL_DISTANCE_RATIO = 0.3f

        const val MAX_KEPT_SHIFTED = 4
        const val COLOR_TOLERANCE = 8
        const val SHIFT_TOLERANCE_PX = 2
        const val MAX_UNEXPLAINED_RATIO = 0.001

        /**
         * True when some pixels of the region in [candidate] can not be explained by [reference] shifted by at most [SHIFT_TOLERANCE_PX] along the axis.
         * Pixels inside of [excluded] rectangles are skipped.
         */
        fun isShifted(candidate: Bitmap, reference: Bitmap, axis: Axis, region: Rect, excluded: List<Rect> = emptyList()): Boolean {
            val width = candidate.width
            val height = candidate.height

            if (width != reference.width || height != reference.height)
                return true

            val candidatePixels = IntArray(width * height)
            val referencePixels = IntArray(width * height)
            candidate.getPixels(candidatePixels, 0, width, 0, 0, width, height)
            reference.getPixels(referencePixels, 0, width, 0, 0, width, height)

            val left = region.left.coerceIn(0, width)
            val top = region.top.coerceIn(0, height)
            val right = region.right.coerceIn(left, width)
            val bottom = region.bottom.coerceIn(top, height)
            val maxUnexplained = (right - left) * (bottom - top) * MAX_UNEXPLAINED_RATIO
            var unexplained = 0

            for (y in top until bottom)
                for (x in left until right)
                    if (excluded.none { it.contains(x, y) } && !isExplained(candidatePixels[y * width + x], referencePixels, width, height, x, y, axis) && ++unexplained > maxUnexplained)
                        return true

            return false
        }

        /**
         * The color is explained by a similar reference pixel or by a blend of two neighboring reference pixels, which is caused by a sub-pixel shift.
         */
        private fun isExplained(color: Int, referencePixels: IntArray, width: Int, height: Int, x: Int, y: Int, axis: Axis): Boolean {
            var previous: Int? = null

            for (shift in -SHIFT_TOLERANCE_PX..SHIFT_TOLERANCE_PX) {
                val referenceX = if (axis == Axis.HORIZONTAL) x + shift else x
                val referenceY = if (axis == Axis.VERTICAL) y + shift else y

                if (referenceX !in 0 until width || referenceY !in 0 until height) {
                    previous = null
                    continue
                }

                val reference = referencePixels[referenceY * width + referenceX]

                if (isBetween(color, reference, reference) || previous != null && isBetween(color, previous, reference))
                    return true

                previous = reference
            }

            return false
        }

        private fun isBetween(color: Int, a: Int, b: Int): Boolean {
            return isChannelBetween(Color.red(color), Color.red(a), Color.red(b)) &&
                isChannelBetween(Color.green(color), Color.green(a), Color.green(b)) &&
                isChannelBetween(Color.blue(color), Color.blue(a), Color.blue(b))
        }

        private fun isChannelBetween(value: Int, a: Int, b: Int): Boolean {
            return value >= min(a, b) - COLOR_TOLERANCE && value <= max(a, b) + COLOR_TOLERANCE
        }
    }
}
