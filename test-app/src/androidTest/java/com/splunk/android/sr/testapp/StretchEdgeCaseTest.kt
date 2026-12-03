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
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.StrictMode
import android.os.SystemClock
import android.util.Log as AndroidLog
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.splunk.android.instrumentation.recording.capturer.FrameCapturer
import com.splunk.android.instrumentation.recording.core.api.RenderingMode
import com.splunk.android.instrumentation.recording.core.api.SessionReplay
import com.splunk.android.instrumentation.recording.screenshot.ScreenshotConstructor
import com.splunk.android.instrumentation.recording.screenshot.model.Screenshot
import com.splunk.android.instrumentation.recording.screenshot.stats.ScreenshotStats
import com.splunk.android.instrumentation.recording.wireframe.extension.findWindow
import com.splunk.android.instrumentation.recording.wireframe.model.Wireframe
import com.splunk.android.instrumentation.recording.wireframe.stretch.StretchTracker
import com.splunk.android.sr.testapp.ui.stretch.StretchActivity
import com.splunk.android.sr.testapp.ui.stretch.StretchCase
import com.splunk.rum.common.logger.Log
import com.splunk.rum.common.logger.Logger
import com.splunk.rum.common.utils.dpToPx
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Edge cases of skipping screenshots while the stretch overscroll is on screen (Android 12+):
 * 1. A stretched container moved out of the visible area, while it stays attached, must not block screenshots.
 * 2. A Dialog dismissed during the stretch and shown again with the same decor view must not stay stretched.
 * 3. A screenshot created after a skipped one must be reported as changed, otherwise FrameCapturer drops it.
 * 4. A removed window must not be kept by [StretchTracker].
 * 5. A disabled [StretchTracker] must not do any work in the frames of windows registered before.
 * 6. A stretched window must be skipped even when another window is updated in the same frame.
 *
 * Pass `-e saveImages true` to store the images of [stretchedDialogOverActivityIsNotRecorded] in the external files directory of the application.
 */
@RunWith(AndroidJUnit4::class)
class StretchEdgeCaseTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Volatile
    private var latestAt = 0L

    @Volatile
    private var latestBitmap: Bitmap? = null

    /**
     * Root view whose stretch state is checked for every recorded screenshot.
     */
    @Volatile
    private var watchedRoot: View? = null

    /**
     * Screenshots recorded while [watchedRoot] was not stretch free.
     */
    private val recordedWhileStretched = CopyOnWriteArrayList<Bitmap>()

    private val skips = CopyOnWriteArrayList<String>()

    private val listener = object : FrameCapturer.Listener {
        override fun onNewScreenshot(screenshot: Screenshot, stats: ScreenshotStats) {
            val bitmap = screenshot.bitmap.copy(Bitmap.Config.ARGB_8888, false)

            watchedRoot?.let { root ->
                if (!StretchTracker.takeSnapshot(root).isStretchFree)
                    recordedWhileStretched += bitmap
            }

            latestBitmap = bitmap
            latestAt = SystemClock.uptimeMillis()
        }
    }

    private val logConsumer = object : Logger.Consumer {
        override fun onNewLog(log: Log) {
            if (log.tag == SCREENSHOT_CONSTRUCTOR_TAG && SKIPPED in log.message)
                skips += log.message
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

        originalAnimatorDurationScale = shell("settings get global $ANIMATOR_DURATION_SCALE").trim()
        shell("settings put global $ANIMATOR_DURATION_SCALE 1")
        assertTrue("Animators can not be enabled, so the stretch is not drawn.", awaitUntil { ValueAnimator.areAnimatorsEnabled() })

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

        Logger.consumers += logConsumer
    }

    @After
    fun tearDown() {
        Logger.consumers -= logConsumer

        instrumentation.runOnMainSync {
            FrameCapturer.listeners -= listener
            threadPolicy?.let(StrictMode::setThreadPolicy)

            if (isRenderingModeChanged)
                SessionReplay.instance.preferences.renderingMode = originalRenderingMode
        }

        vmPolicy?.let(StrictMode::setVmPolicy)

        originalAnimatorDurationScale?.let { scale ->
            if (scale.isEmpty() || scale == "null")
                shell("settings delete global $ANIMATOR_DURATION_SCALE")
            else
                shell("settings put global $ANIMATOR_DURATION_SCALE $scale")
        }
    }

    /**
     * Point 1, View: the neighbor page of ViewPager stays attached and VISIBLE when it is moved off screen in the middle of the pull.
     */
    @Test
    fun viewPagerPageMovedOffScreenDuringPull() {
        verifyMovedOffScreenDuringPull(StretchCase.VIEW_PAGER_RECYCLER_VIEWS, Direction.DOWN) { it }
    }

    /**
     * Point 1, Compose: the item with the LazyRow is scrolled away in the middle of the pull, while it is kept by the LazyColumn.
     */
    @Test
    fun composeNestedLazyRowScrolledAwayDuringPull() {
        verifyMovedOffScreenDuringPull(StretchCase.COMPOSE_NESTED_LAZY_ROW, Direction.RIGHT, ::nestedRowArea)
    }

    /**
     * Control of point 2: the Dialog is dismissed without any stretch.
     */
    @Test
    fun dialogShownAgainWithoutStretch() {
        verifyDialogShownAgain(isStretchedOnDismiss = false)
    }

    /**
     * Point 2: the Dialog is shown again without any scrolling container, so the first frame of the new attachment has to free it.
     */
    @Test
    fun dialogDismissedDuringStretchShownAgain() {
        verifyDialogShownAgain(isStretchedOnDismiss = true)
    }

    /**
     * Point 3: [ScreenshotConstructor] is driven directly, so a frame without any updated view follows the skipped one.
     */
    @Test
    fun screenshotAfterSkipIsReportedAsChanged() {
        val case = StretchCase.RECYCLER_VIEW_START

        withScenario(case) { scenario ->
            assertTrue("[$case] Nothing was recorded.", awaitScreenshot(0L, isRequestingFrames = true))

            var rootView: View? = null
            scenario.onActivity { rootView = it.window.decorView }

            var frame: Wireframe.Frame? = null
            instrumentation.runOnMainSync { frame = FrameCapturer.frameHolder.getLastWireframeFrame() }

            val view = requireNotNull(rootView)
            val wireframe = requireNotNull(frame) { "[$case] No wireframe was recorded." }
            val window = requireNotNull(wireframe.findWindow(view)) { "[$case] The window of the activity is not in the wireframe." }
            val driver = ConstructorDriver(view, window, wireframe)

            try {
                val baseline = driver.closeFrame(isViewUpdated = true)

                val pull = Pull(readContent(scenario), Direction.DOWN)
                pull.press()
                holdAndRequestFrames(HOLD_MS)
                val skipped = driver.closeFrame(isViewUpdated = true)
                pull.release()

                val releasedAt = SystemClock.uptimeMillis()
                assertTrue("[$case] No screenshot was recorded by the SDK after the stretch finished.", awaitScreenshot(releasedAt, isRequestingFrames = false))

                val retry = driver.closeFrame(isViewUpdated = false)
                val next = driver.closeFrame(isViewUpdated = false)

                val results = "baseline=$baseline, skipped=$skipped, retry=$retry, next=$next"
                assertTrue("[$case] The baseline screenshot was not created: $results", baseline.isCreated && baseline.isChanged)
                assertFalse("[$case] The screenshot of the stretched container was not skipped: $results", skipped.isCreated)
                assertTrue(
                    "[$case] The screenshot created after the skipped one is reported as unchanged, so FrameCapturer drops it and no further " +
                        "screenshot is retried: $results",
                    !retry.isCreated || retry.isChanged
                )
            } finally {
                driver.clear()
            }
        }
    }

    /**
     * Point 6: the Dialog and the Activity below it are both updated, but only the Dialog is stretched, so every screenshot has to be skipped.
     */
    @Test
    fun stretchedDialogOverActivityIsNotRecorded() {
        val case = StretchCase.DIALOG_RECYCLER_VIEW

        withScenario(case) { scenario ->
            assertTrue("[$case] Nothing was recorded.", awaitScreenshot(0L, isRequestingFrames = true))

            val before = requireNotNull(latestBitmap)
            val area = readDialogContainer(scenario)
            scenario.onActivity { watchedRoot = it.dialogRootView }

            val pull = Pull(area, Direction.DOWN)
            skips.clear()
            pull.press()
            holdAndRequestFrames(HOLD_MS)

            val device = takeDeviceScreenshot()
            val state = dumpStretchTracker()
            pull.release()
            watchedRoot = null

            val leaked = recordedWhileStretched.toList()
            val deviceSimilarity = device?.let { similarity(it, before, area) }
            val leakedSimilarity = leaked.lastOrNull()?.let { similarity(it, before, area) }
            saveImages(case, listOfNotNull("before" to before, device?.let { "device_stretched" to it }, leaked.lastOrNull()?.let { "recorded_stretched" to it }).toMap())

            assertTrue(
                "[$case] ${leaked.size} screenshots were recorded while the Dialog was stretched (${skips.size} skipped). The Dialog area of the " +
                    "last one is $leakedSimilarity% similar to the unstretched one, the device shows $deviceSimilarity%. $state",
                leaked.isEmpty()
            )
        }
    }

    /**
     * Point 4: the observer of a removed window stays alive with leftover listeners referencing the root view, for example the one of
     * FrameRateManager. Control: the same window without any scrolling container is not registered and it is collected.
     */
    @Test
    fun removedWindowIsNotKeptByTracker() {
        withScenario(StretchCase.RECYCLER_VIEW_START) { scenario ->
            assertTrue("Nothing was recorded.", awaitScreenshot(0L, isRequestingFrames = true))

            val activity = readActivity(scenario)

            val control = addAndRemoveWindow(activity, withContainer = false)
            val isControlCollected = awaitCollected(control.root)

            val registered = addAndRemoveWindow(activity, withContainer = true)
            val isRegisteredCollected = awaitCollected(registered.root)

            // Shows the cause in the failure message
            val isCollectedAfterObserverCleared = if (isRegisteredCollected) null else clearObserverOfWindowState(registered.root) && awaitCollected(registered.root)

            val details = "without container: registered=${control.isRegistered}, collected=$isControlCollected; with RecyclerView: " +
                "registered=${registered.isRegistered}, collected=$isRegisteredCollected, collected after WindowState.observer was cleared=" +
                "$isCollectedAfterObserverCleared"
            mark(StretchCase.RECYCLER_VIEW_START, details)

            assertTrue("Inconclusive, the registration differs from the expected one. $details", !control.isRegistered && registered.isRegistered)
            assertTrue("Inconclusive, the window which is not registered in StretchTracker is not collected either. $details", isControlCollected)
            assertTrue("The root view of the removed window is kept. $details", isRegisteredCollected)
        }
    }

    /**
     * Point 5: disabled screenshots release the registered windows. Control: the window is registered again when they are enabled again.
     */
    @Test
    fun disabledTrackerReleasesWindows() {
        val case = StretchCase.RECYCLER_VIEW_START

        withScenario(case) { scenario ->
            assertTrue("[$case] Nothing was recorded.", awaitScreenshot(0L, isRequestingFrames = true))

            val activity = readActivity(scenario)
            val rootView = requireNotNull(readOnMainThread { activity.window.decorView })
            val isRegistered = awaitRegistration(rootView)

            // The state is held, so it can be checked after it is released
            val state = readOnMainThread { readTrackerWindows().let { windows -> synchronized(windows) { windows[rootView] } } }

            instrumentation.runOnMainSync { SessionReplay.instance.preferences.renderingMode = RenderingMode.WIREFRAME_ONLY }
            val isDisabled = awaitUntil { !StretchTracker.isEnabled }

            val isReleased = readOnMainThread { !isRegisteredInTracker(rootView) } == true
            val before = state?.let { readField(it, "recordingId") }
            val end = SystemClock.uptimeMillis() + HOLD_MS * 2

            while (SystemClock.uptimeMillis() < end) {
                instrumentation.runOnMainSync { rootView.invalidate() }
                SystemClock.sleep(INVALIDATE_INTERVAL_MS)
            }

            val after = state?.let { readField(it, "recordingId") }

            instrumentation.runOnMainSync { SessionReplay.instance.preferences.renderingMode = RenderingMode.NATIVE }
            val isRegisteredAgain = awaitRegistration(rootView)

            val details = "registered=$isRegistered, disabled=$isDisabled, released=$isReleased, recordings of the released state before=$before, " +
                "after=$after, registered again=$isRegisteredAgain"
            mark(case, details)

            assertTrue("[$case] Inconclusive: $details", isRegistered && isDisabled && state != null && before != null)
            assertTrue("[$case] The window is still tracked after the tracker was disabled. $details", isReleased)
            assertTrue("[$case] The OnDrawListener of the released window still runs. $details", after == before)
            assertTrue("[$case] The window is not tracked again after the tracker was enabled again. $details", isRegisteredAgain)
        }
    }

    /**
     * The container is moved off screen in the middle of the pull, because Compose can release the stretch before the touch ends. The test is
     * valid only when the stretch is detected during the pull.
     */
    private fun verifyMovedOffScreenDuringPull(case: StretchCase, direction: Direction, pulledArea: (Rect) -> Rect) {
        withScenario(case) { scenario ->
            assertTrue("[$case] Nothing was recorded.", awaitScreenshot(0L, isRequestingFrames = true))

            val activity = readActivity(scenario)
            val pull = Pull(pulledArea(readContent(scenario)), direction)
            skips.clear()

            // ActivityScenario.onActivity waits for the idle main thread, which never happens while Compose is dragged
            pull.press { instrumentation.runOnMainSync { activity.moveContainerOffScreen() } }

            val skipsDuringPull = skips.size
            pull.release()

            val releasedAt = SystemClock.uptimeMillis()
            skips.clear()
            val isRecorded = awaitScreenshot(releasedAt, isRequestingFrames = true)
            val state = dumpStretchTracker()
            mark(case, "recorded=$isRecorded after ${SystemClock.uptimeMillis() - releasedAt}ms, skips during pull=$skipsDuringPull, after=${skips.size}, $state")

            assertTrue("[$case] Inconclusive, the stretch was not detected during the pull.", skipsDuringPull > 0)
            assertTrue(
                "[$case] No screenshot was recorded within ${MAX_WAIT_MS}ms after the release, ${skips.size} screenshots were skipped, $state",
                isRecorded
            )
        }
    }

    private fun verifyDialogShownAgain(isStretchedOnDismiss: Boolean) {
        val case = StretchCase.DIALOG_RECYCLER_VIEW

        withScenario(case) { scenario ->
            assertTrue("[$case] Nothing was recorded.", awaitScreenshot(0L, isRequestingFrames = true))

            val activity = readActivity(scenario)
            val root = requireNotNull(readOnMainThread { activity.dialogRootView }) { "[$case] No Dialog is shown." }
            val pull = if (isStretchedOnDismiss) Pull(readDialogContainer(scenario), Direction.DOWN) else null

            skips.clear()
            pull?.press()
            val skipsBeforeDismiss = skips.size

            instrumentation.runOnMainSync { activity.dismissDialog() }
            pull?.release(isFailureAllowed = true) // The touched window does not exist anymore
            holdAndRequestFrames(SHORT_HOLD_MS)

            val stateDismissed = dumpStretchTracker()
            instrumentation.runOnMainSync { activity.showDialog(withContainer = false) }

            val isStretchFree = awaitUntil {
                instrumentation.runOnMainSync { FrameCapturer.requestNewFrame() }
                readOnMainThread { root.isAttachedToWindow && StretchTracker.takeSnapshot(root).isStretchFree } == true
            }

            val stateShown = dumpStretchTracker()
            mark(case, "stretch free=$isStretchFree, dismissed: $stateDismissed, shown: $stateShown")

            if (isStretchedOnDismiss)
                assertTrue("[$case] Inconclusive, the stretch was not detected before the dismiss.", skipsBeforeDismiss > 0)

            assertTrue(
                "[$case] The Dialog shown again is not stretch free within ${MAX_WAIT_MS}ms, so its screenshots are blocked. " +
                    "Dismissed: $stateDismissed, shown: $stateShown",
                isStretchFree
            )
        }
    }

    private class AddedWindow(val root: WeakReference<View>, val isRegistered: Boolean)

    /**
     * Adds a window over the activity and removes it once it is registered in [StretchTracker]. Only the weak reference to its root view is kept.
     */
    private fun addAndRemoveWindow(activity: Activity, withContainer: Boolean): AddedWindow {
        val holder = arrayOfNulls<View>(1)

        instrumentation.runOnMainSync {
            val root = FrameLayout(activity)
            val content = if (withContainer) createRecyclerView(activity) else TextView(activity).apply { text = "No scrolling container" }
            root.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

            val params = WindowManager.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dpToPx(ADDED_WINDOW_HEIGHT_DP),
                WindowManager.LayoutParams.TYPE_APPLICATION,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, // No reference from the input method
                PixelFormat.OPAQUE
            )
            params.gravity = Gravity.BOTTOM

            activity.windowManager.addView(root, params)
            holder[0] = root
        }

        val reference = WeakReference(requireNotNull(holder[0]))

        // The window without a container is never registered, so it is not awaited for long
        val isRegistered = awaitRegistration(reference, if (withContainer) MAX_WAIT_MS else SHORT_HOLD_MS * 4)

        instrumentation.runOnMainSync {
            activity.windowManager.removeViewImmediate(holder[0])
            holder[0] = null
        }

        holdAndRequestFrames(HOLD_MS)
        return AddedWindow(reference, isRegistered)
    }

    private fun createRecyclerView(context: Context): RecyclerView {
        return RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun getItemCount() = ADDED_WINDOW_ROW_COUNT

                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                    return object : RecyclerView.ViewHolder(TextView(parent.context).apply { minHeight = dpToPx(ADDED_WINDOW_ROW_HEIGHT_DP) }) {}
                }

                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                    (holder.itemView as TextView).text = "Row $position"
                }
            }
        }
    }

    private fun awaitRegistration(rootView: View): Boolean {
        return awaitRegistration(WeakReference(rootView), MAX_WAIT_MS)
    }

    private fun awaitRegistration(reference: WeakReference<View>, timeout: Long): Boolean {
        return awaitUntil(timeout) {
            instrumentation.runOnMainSync { FrameCapturer.requestNewFrame() }
            readOnMainThread { isRegisteredInTracker(reference.get()) } == true
        }
    }

    private fun awaitCollected(reference: WeakReference<View>): Boolean {
        val deadline = SystemClock.uptimeMillis() + GC_WAIT_MS

        while (SystemClock.uptimeMillis() < deadline) {
            instrumentation.runOnMainSync {} // Pending messages of the main thread can reference the window
            Runtime.getRuntime().gc()
            System.runFinalization()
            Runtime.getRuntime().gc()

            if (reference.get() == null)
                return true

            SystemClock.sleep(POLL_MS)
        }

        return false
    }

    private fun clearObserverOfWindowState(reference: WeakReference<View>): Boolean {
        return readOnMainThread {
            val view = reference.get() ?: return@readOnMainThread false
            val windows = readTrackerWindows()
            val state = synchronized(windows) { windows[view] } ?: return@readOnMainThread false

            state.javaClass.getDeclaredField("observer").apply { isAccessible = true }.set(state, null)
            true
        } == true
    }

    @Suppress("UNCHECKED_CAST")
    private fun readTrackerWindows(): MutableMap<View, Any> {
        val field = StretchTracker::class.java.getDeclaredField("windows").apply { isAccessible = true }
        return field.get(StretchTracker) as MutableMap<View, Any>
    }

    private fun isRegisteredInTracker(rootView: View?): Boolean {
        rootView ?: return false
        val windows = readTrackerWindows()
        return synchronized(windows) { windows.containsKey(rootView) }
    }

    private fun readField(target: Any, name: String): Any? {
        return readOnMainThread { target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target) }
    }

    private fun nestedRowArea(content: Rect): Rect {
        return Rect(content.left, content.top, content.right, content.top + dpToPx(StretchActivity.NESTED_ROW_HEIGHT_DP))
    }

    private inline fun withScenario(case: StretchCase, block: (ActivityScenario<StretchActivity>) -> Unit) {
        val scenario = ActivityScenario.launch<StretchActivity>(StretchActivity.createIntent(instrumentation.targetContext, case))

        try {
            block(scenario)
        } finally {
            scenario.close()
        }
    }

    private fun readActivity(scenario: ActivityScenario<StretchActivity>): StretchActivity {
        var activity: StretchActivity? = null
        scenario.onActivity { activity = it }
        return requireNotNull(activity)
    }

    private fun <T> readOnMainThread(block: () -> T): T? {
        var result: T? = null
        instrumentation.runOnMainSync { result = block() }
        return result
    }

    private fun readContent(scenario: ActivityScenario<StretchActivity>): Rect {
        var rect: Rect? = null
        scenario.onActivity { rect = readScreenRect(it.findViewById(android.R.id.content)) }
        return requireNotNull(rect)
    }

    private fun readDialogContainer(scenario: ActivityScenario<StretchActivity>): Rect {
        var rect: Rect? = null
        scenario.onActivity { activity -> rect = activity.dialogContainer?.let(::readScreenRect) }
        return requireNotNull(rect) { "The Dialog has no scrolling container." }
    }

    private fun readScreenRect(view: View): Rect {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }

    private fun takeDeviceScreenshot(): Bitmap? {
        val screenshot = instrumentation.uiAutomation.takeScreenshot() ?: return null
        return if (screenshot.config == Bitmap.Config.HARDWARE) screenshot.copy(Bitmap.Config.ARGB_8888, false) else screenshot
    }

    private fun holdAndRequestFrames(duration: Long) {
        val end = SystemClock.uptimeMillis() + duration

        while (SystemClock.uptimeMillis() < end) {
            instrumentation.runOnMainSync { FrameCapturer.requestNewFrame() }
            SystemClock.sleep(POLL_MS)
        }
    }

    /**
     * @param isRequestingFrames frames are requested like any change of the screen would do, otherwise the screenshot has to be requested
     * by the SDK itself
     */
    private fun awaitScreenshot(after: Long, isRequestingFrames: Boolean): Boolean {
        return awaitUntil {
            if (isRequestingFrames)
                instrumentation.runOnMainSync { FrameCapturer.requestNewFrame() }

            latestAt > after
        }
    }

    private inline fun awaitUntil(timeout: Long = MAX_WAIT_MS, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeout

        while (SystemClock.uptimeMillis() < deadline) {
            if (condition())
                return true

            SystemClock.sleep(POLL_MS)
        }

        return false
    }

    /**
     * Percentage of similar pixels of the area in both bitmaps.
     */
    private fun similarity(a: Bitmap, b: Bitmap, area: Rect): Int {
        if (a.width != b.width || a.height != b.height)
            return -1

        var similar = 0
        var total = 0

        for (y in area.top.coerceAtLeast(0) until area.bottom.coerceAtMost(a.height) step SAMPLE_STEP)
            for (x in area.left.coerceAtLeast(0) until area.right.coerceAtMost(a.width) step SAMPLE_STEP) {
                total++

                val first = a.getPixel(x, y)
                val second = b.getPixel(x, y)

                if (abs(Color.red(first) - Color.red(second)) <= COLOR_TOLERANCE && abs(Color.green(first) - Color.green(second)) <= COLOR_TOLERANCE &&
                    abs(Color.blue(first) - Color.blue(second)) <= COLOR_TOLERANCE)
                    similar++
            }

        return if (total == 0) -1 else similar * 100 / total
    }

    private fun saveImages(case: StretchCase, images: Map<String, Bitmap>) {
        if (InstrumentationRegistry.getArguments().getString(ARGUMENT_SAVE_IMAGES) != "true")
            return

        val dir = File(instrumentation.targetContext.getExternalFilesDir(null), "stretch-edge")
        dir.mkdirs()

        for ((name, bitmap) in images)
            File(dir, "${case.name}_$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun mark(case: StretchCase, message: String) {
        AndroidLog.i(TAG, "[$case] $message")
    }

    /**
     * Window states of [StretchTracker] read by reflection, only for diagnostics.
     */
    private fun dumpStretchTracker(): String {
        return readOnMainThread {
            try {
                val windowsField = StretchTracker::class.java.getDeclaredField("windows").apply { isAccessible = true }
                val windows = windowsField.get(StretchTracker) as Map<*, *>

                synchronized(windows) {
                    windows.entries
                        .filter { (view, _) -> (view as View).isAttachedToWindow }
                        .joinToString(prefix = "windows=[", postfix = "]") { (view, state) ->
                            "${view!!.javaClass.simpleName}@${Integer.toHexString(System.identityHashCode(view))}: ${describeWindowState(state!!)}"
                        }
                }
            } catch (e: Exception) {
                "windows unavailable: $e"
            }
        } ?: ""
    }

    private fun describeWindowState(state: Any): String {
        fun read(name: String): Any? = state.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(state)

        val observer = read("observer") as ViewTreeObserver?
        val rootView = (read("rootViewReference") as WeakReference<*>).get() as View?

        return "recording=${read("recordingId")}, flagged=${read("lastFlaggedId")}, committed=${read("committedId")}, " +
            "observerAlive=${observer?.isAlive}, observerCurrent=${rootView?.viewTreeObserver === observer}, " +
            "containers=${(read("containers") as List<*>).size}, composeEffects=${(read("composeEffects") as List<*>).size}"
    }

    private fun shell(command: String): String {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
    }

    private enum class Direction {
        DOWN, RIGHT
    }

    private data class Result(val isCreated: Boolean, val isChanged: Boolean)

    /**
     * Own [ScreenshotConstructor] which gets the same wireframe as the pre, mid and post frame, so its frames can be closed one by one.
     */
    private inner class ConstructorDriver(
        private val rootView: View,
        private val window: Wireframe.Frame.Scene.Window,
        private val frame: Wireframe.Frame
    ) {

        private val results = LinkedBlockingQueue<Result>()

        private val constructor = ScreenshotConstructor(object : ScreenshotConstructor.Listener {
            override fun onNewScreenshot(screenshot: Screenshot?, stats: ScreenshotStats, isChanged: Boolean) {
                results += Result(screenshot != null, isChanged)
            }

            override fun onRequestPreFrame() = frame

            override fun onRequestMidFrame() = frame

            override fun onRequestPostFrame() = frame
        })

        fun closeFrame(isViewUpdated: Boolean): Result {
            val isSubmitted = awaitUntil {
                var isSubmitted = false

                instrumentation.runOnMainSync {
                    if (isViewUpdated)
                        constructor.updateView(rootView, window)

                    isSubmitted = constructor.closeFrame(frame)
                }

                isSubmitted
            }

            assertTrue("The frame was not submitted to the ScreenshotConstructor.", isSubmitted)
            return results.poll(MAX_WAIT_MS, TimeUnit.MILLISECONDS) ?: throw AssertionError("The ScreenshotConstructor did not respond.")
        }

        fun clear() {
            constructor.clear()
        }
    }

    /**
     * Touch gesture which starts at a quarter of the area and moves by a half of the area in the given direction.
     */
    private inner class Pull(area: Rect, direction: Direction) {

        private val from: PointF
        private val to: PointF
        private var downTime = 0L

        init {
            when (direction) {
                Direction.DOWN -> {
                    from = PointF(area.exactCenterX(), area.top + area.height() * START_RATIO)
                    to = PointF(from.x, from.y + area.height() * DISTANCE_RATIO)
                }
                Direction.RIGHT -> {
                    from = PointF(area.left + area.width() * START_RATIO, area.exactCenterY())
                    to = PointF(from.x + area.width() * DISTANCE_RATIO, from.y)
                }
            }
        }

        /**
         * @param onHalfway invoked when the half of the move is done, while the container is pulled
         */
        fun press(onHalfway: (() -> Unit)? = null) {
            downTime = SystemClock.uptimeMillis()
            inject(MotionEvent.ACTION_DOWN, from.x, from.y, isFailureAllowed = false)

            for (step in 1..MOVE_STEPS) {
                SystemClock.sleep(MOVE_STEP_MS)

                if (step == MOVE_STEPS / 2)
                    onHalfway?.invoke()

                val fraction = step / MOVE_STEPS.toFloat()
                inject(MotionEvent.ACTION_MOVE, from.x + (to.x - from.x) * fraction, from.y + (to.y - from.y) * fraction, isFailureAllowed = false)
            }
        }

        fun release(isFailureAllowed: Boolean = false) {
            inject(MotionEvent.ACTION_UP, to.x, to.y, isFailureAllowed)
        }

        private fun inject(action: Int, x: Float, y: Float, isFailureAllowed: Boolean) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN

            try {
                if (!instrumentation.uiAutomation.injectInputEvent(event, true) && !isFailureAllowed)
                    throw AssertionError("Injection of $event failed.")
            } finally {
                event.recycle()
            }
        }
    }

    private companion object {
        const val TAG = "StretchEdgeCaseTest"
        const val ARGUMENT_SAVE_IMAGES = "saveImages"
        const val ANIMATOR_DURATION_SCALE = "animator_duration_scale"
        const val SCREENSHOT_CONSTRUCTOR_TAG = "ScreenshotConstructor"
        const val SKIPPED = "screenshot skipped"

        const val MAX_WAIT_MS = 8_000L
        const val POLL_MS = 250L
        const val HOLD_MS = 1_000L
        const val SHORT_HOLD_MS = 500L
        const val GC_WAIT_MS = 5_000L
        const val INVALIDATE_INTERVAL_MS = 50L

        const val ADDED_WINDOW_HEIGHT_DP = 240f
        const val ADDED_WINDOW_ROW_HEIGHT_DP = 48f
        const val ADDED_WINDOW_ROW_COUNT = 30

        const val MOVE_STEPS = 40
        const val MOVE_STEP_MS = 25L

        const val START_RATIO = 0.25f
        const val DISTANCE_RATIO = 0.5f

        const val SAMPLE_STEP = 4
        const val COLOR_TOLERANCE = 16
    }
}
