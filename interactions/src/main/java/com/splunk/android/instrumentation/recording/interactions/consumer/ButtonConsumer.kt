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

package com.splunk.android.instrumentation.recording.interactions.consumer

import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import com.splunk.android.instrumentation.recording.interactions.EventConsumer
import com.splunk.android.instrumentation.recording.interactions.OnInteractionListener
import com.splunk.android.instrumentation.recording.interactions.model.Interaction
import com.splunk.android.instrumentation.recording.interactions.model.Interaction.PhoneButton.Name
import com.splunk.android.instrumentation.recording.interactions.util.BACK_NAVIGATION_OBSERVER_MIN_API
import com.splunk.android.instrumentation.recording.interactions.util.BackNavigationObserver
import com.splunk.android.instrumentation.recording.interactions.util.InteractionIdProvider
import java.lang.ref.WeakReference

internal class ButtonConsumer(listener: OnInteractionListener) : EventConsumer(listener) {

    private val backNavigationObserver = if (Build.VERSION.SDK_INT >= BACK_NAVIGATION_OBSERVER_MIN_API) BackNavigationObserver(::onBackNavigation) else null

    private var lastBackSource: BackSource? = null
    private var lastBackUptime = 0L
    private var lastBackRootView: WeakReference<View>? = null

    override fun onRootViewAdded(rootView: View) {
        if (Build.VERSION.SDK_INT >= BACK_NAVIGATION_OBSERVER_MIN_API)
            backNavigationObserver?.observe(rootView)
    }

    override fun onRootViewRemoved(rootView: View) {
        if (Build.VERSION.SDK_INT >= BACK_NAVIGATION_OBSERVER_MIN_API)
            backNavigationObserver?.stopObserving(rootView)
    }

    override fun onKeyEvent(rootView: View, event: KeyEvent) {
        if (event.action != KeyEvent.ACTION_UP)
            return

        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK ->
                onBack(rootView, BackSource.KEY_EVENT)
            KeyEvent.KEYCODE_VOLUME_DOWN ->
                onPhoneButton(Name.VOLUME_DOWN)
            KeyEvent.KEYCODE_VOLUME_UP ->
                onPhoneButton(Name.VOLUME_UP)
        }
    }

    private fun onBackNavigation(rootView: View) {
        onBack(rootView, BackSource.BACK_NAVIGATION_OBSERVER)
    }

    private fun onBack(rootView: View, source: BackSource) {
        val uptime = SystemClock.uptimeMillis()
        val lastBackSource = lastBackSource

        if (lastBackSource != null && lastBackSource != source && lastBackRootView?.get() === rootView && uptime - lastBackUptime < BACK_DEDUPLICATION_WINDOW_MS) {
            this.lastBackSource = null
            lastBackRootView = null
            return
        }

        this.lastBackSource = source
        lastBackUptime = uptime
        lastBackRootView = WeakReference(rootView)

        onPhoneButton(Name.BACK)
    }

    private fun onPhoneButton(name: Name) {
        val id = InteractionIdProvider.next()
        val timestamp = System.currentTimeMillis()

        listener.onInteraction(Interaction.PhoneButton(id, timestamp, name))
    }

    private enum class BackSource {
        KEY_EVENT,
        BACK_NAVIGATION_OBSERVER
    }

    private companion object {
        const val BACK_DEDUPLICATION_WINDOW_MS = 500L
    }
}
