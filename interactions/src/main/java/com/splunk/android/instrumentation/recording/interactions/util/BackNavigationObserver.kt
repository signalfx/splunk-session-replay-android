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

package com.splunk.android.instrumentation.recording.interactions.util

import android.annotation.SuppressLint
import android.view.View
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.RequiresApi
import com.splunk.rum.common.logger.Logger
import java.util.WeakHashMap

internal const val BACK_NAVIGATION_OBSERVER_MIN_API = 36

@RequiresApi(BACK_NAVIGATION_OBSERVER_MIN_API)
internal class BackNavigationObserver(private val onBackInvoked: () -> Unit) {

    private val registrations = WeakHashMap<View, Registration>()

    fun observe(rootView: View) {
        if (registrations.containsKey(rootView))
            return

        val registration = Registration()
        registrations[rootView] = registration
        rootView.addOnAttachStateChangeListener(registration)

        if (rootView.isAttachedToWindow)
            registration.register(rootView)
    }

    fun stopObserving(rootView: View) {
        val registration = registrations.remove(rootView) ?: return
        rootView.removeOnAttachStateChangeListener(registration)
        registration.unregister()
    }

    private inner class Registration : View.OnAttachStateChangeListener {

        private val callback = OnBackInvokedCallback { onBackInvoked() }
        private var dispatcher: OnBackInvokedDispatcher? = null

        @SuppressLint("WrongConstant")
        fun register(rootView: View) {
            if (dispatcher != null)
                return

            val dispatcher = rootView.findOnBackInvokedDispatcher() ?: return

            try {
                dispatcher.registerOnBackInvokedCallback(PRIORITY_SYSTEM_NAVIGATION_OBSERVER, callback)
                this.dispatcher = dispatcher
            } catch (e: IllegalArgumentException) {
                Logger.w(TAG, "register()", e)
            }
        }

        fun unregister() {
            val dispatcher = dispatcher ?: return
            this.dispatcher = null

            dispatcher.unregisterOnBackInvokedCallback(callback)
        }

        override fun onViewAttachedToWindow(view: View) {
            register(view)
        }

        override fun onViewDetachedFromWindow(view: View) {
            unregister()
        }
    }

    private companion object {
        const val TAG = "BackNavigationObserver"
        const val PRIORITY_SYSTEM_NAVIGATION_OBSERVER = -2
    }
}
