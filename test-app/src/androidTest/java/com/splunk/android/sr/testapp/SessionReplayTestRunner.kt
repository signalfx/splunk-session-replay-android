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

import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.runner.AndroidJUnitRunner
import com.splunk.android.sr.testapp.ui.stretch.StretchActivity
import com.splunk.rum.common.utils.RootViewObserver
import com.splunk.rum.common.utils.dpToPx
import kotlin.math.roundToInt

/**
 * Shows the screenshot preview of the debugger in the top left corner and the wireframe preview in the top right corner during all tests.
 * Both have the minimal size of the slider in the debugger settings.
 *
 * The debugger reads its preferences when its ContentProvider is created, so they are written before the application is created.
 * The previous preferences are restored when the tests finish.
 *
 * On devices with 16 KB memory pages, the page size compatibility dialog of the system is hidden before the tests, see [hidePageSizeCompatibilityDialog].
 */
class SessionReplayTestRunner : AndroidJUnitRunner() {

    private var preferences: SharedPreferences? = null
    private val originalValues = HashMap<String, Any?>()

    override fun newApplication(cl: ClassLoader?, className: String?, context: Context?): Application {
        if (context != null)
            showDebuggerPreviews(context)

        return super.newApplication(cl, className, context)
    }

    override fun onStart() {
        hidePageSizeCompatibilityDialog()
        super.onStart()
    }

    override fun finish(resultCode: Int, results: Bundle?) {
        restoreDebuggerPreferences()
        super.finish(resultCode, results)
    }

    private fun showDebuggerPreviews(context: Context) {
        val preferences = context.getSharedPreferences(context.packageName + "_preferences", Context.MODE_PRIVATE) // Default preferences used by the debugger
        this.preferences = preferences

        for (key in PREVIEW_PREFERENCES.keys)
            originalValues[key] = preferences.all[key]

        preferences.edit().apply { PREVIEW_PREFERENCES.forEach { (key, value) -> put(key, value) } }.commit()
    }

    private fun restoreDebuggerPreferences() {
        val preferences = preferences ?: return
        preferences.edit().apply { originalValues.forEach { (key, value) -> put(key, value) } }.commit()
    }

    private fun SharedPreferences.Editor.put(key: String, value: Any?) {
        when (value) {
            null -> remove(key)
            is Boolean -> putBoolean(key, value)
            is Float -> putFloat(key, value)
            is String -> putString(key, value)
            else -> error("Unsupported preference $key=$value")
        }
    }

    /**
     * On devices with 16 KB memory pages, the system shows a compatibility dialog over every started activity of an app whose native libraries
     * are not aligned to 16 KB, which is the case of CameraX in the test app. The dialog dims the screen and takes the input, so it would break
     * every test. Its "Don't Show Again" button hides it until the app is uninstalled, which Gradle does after every run, so the button is
     * pressed once before the tests. Any activity of the test app shows the dialog.
     */
    private fun hidePageSizeCompatibilityDialog() {
        if (Os.sysconf(OsConstants._SC_PAGESIZE) != PAGE_SIZE_16_KB)
            return

        ActivityScenario.launch(StretchActivity::class.java).use {
            val button = awaitDontShowAgainButton()

            if (button == null) {
                Log.i(TAG, "The page size compatibility dialog was not shown")
                return
            }

            button.performAction(AccessibilityNodeInfo.ACTION_CLICK)

            if (awaitUntil { findDontShowAgainButton() == null })
                Log.i(TAG, "The page size compatibility dialog was hidden")
            else
                Log.w(TAG, "The page size compatibility dialog was not hidden")
        }
    }

    private fun awaitDontShowAgainButton(): AccessibilityNodeInfo? {
        var button: AccessibilityNodeInfo? = null
        awaitUntil { findDontShowAgainButton().also { button = it } != null }
        return button
    }

    private fun findDontShowAgainButton(): AccessibilityNodeInfo? {
        val root = uiAutomation.rootInActiveWindow ?: return null

        if (root.packageName != SYSTEM_PACKAGE)
            return null

        return root.findAccessibilityNodeInfosByText(DONT_SHOW_AGAIN).firstOrNull { it.isClickable }
    }

    private inline fun awaitUntil(condition: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + DIALOG_TIMEOUT_MS

        while (!condition()) {
            if (SystemClock.uptimeMillis() >= deadline)
                return false

            SystemClock.sleep(POLL_INTERVAL_MS)
        }

        return true
    }

    companion object {

        private const val TAG = "SessionReplayTestRunner"

        private const val PAGE_SIZE_16_KB = 16384L
        private const val SYSTEM_PACKAGE = "android"
        private const val DONT_SHOW_AGAIN = "Don't Show Again"
        private const val DIALOG_TIMEOUT_MS = 3000L
        private const val POLL_INTERVAL_MS = 100L

        /**
         * Minimum of the preview scale slider in the debugger settings.
         */
        private const val PREVIEW_SCALE_MIN = 0.3f

        private const val PREVIEW_SHADOW_DP = 12f

        private val PREVIEW_PREFERENCES = mapOf(
            "sld_isScreenshotPreviewEnabled" to true,
            "sld_screenshotPreviewLocation" to "TOP_LEFT",
            "sld_screenshotPreviewScale" to PREVIEW_SCALE_MIN,
            "sld_isWireframePreviewSkeletonsEnabled" to true,
            "sld_wireframePreviewLocation" to "TOP_RIGHT",
            "sld_wireframePreviewScale" to PREVIEW_SCALE_MIN
        )

        private val PREVIEW_IDS = intArrayOf(
            com.splunk.android.debugger.R.id.screenshot_preview,
            com.splunk.android.debugger.R.id.screenshot_view_bounds_preview,
            com.splunk.android.debugger.R.id.wireframe_preview
        )

        /**
         * Screen bounds of the debugger previews including their shadows. The previews are visible on the device, but they are not recorded,
         * so tests comparing the device with the recording have to skip them.
         */
        fun readPreviewBounds(instrumentation: Instrumentation): List<Rect> {
            val bounds = ArrayList<Rect>()

            instrumentation.runOnMainSync {
                val location = IntArray(2)
                val shadow = dpToPx(PREVIEW_SHADOW_DP)

                for (rootView in RootViewObserver.views)
                    for (id in PREVIEW_IDS) {
                        val view = rootView.findViewById<View>(id) ?: continue

                        if (!view.isShown || view.width == 0 || view.height == 0)
                            continue

                        view.getLocationOnScreen(location) // Includes the scale of the view
                        bounds += Rect(
                            location[0] - shadow,
                            location[1] - shadow,
                            location[0] + (view.width * view.scaleX).roundToInt() + shadow,
                            location[1] + (view.height * view.scaleY).roundToInt() + shadow
                        )
                    }
            }

            return bounds
        }
    }
}
