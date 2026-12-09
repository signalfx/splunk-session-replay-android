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
import com.splunk.rum.common.utils.extensions.toClass
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.WeakHashMap

internal const val BACK_NAVIGATION_OBSERVER_MIN_API = 36

@RequiresApi(BACK_NAVIGATION_OBSERVER_MIN_API)
internal class BackNavigationObserver(private val onBackInvoked: (rootView: View) -> Unit) {

    private val registrations = WeakHashMap<View, Registration>()

    fun observe(rootView: View) {
        if (registrations.containsKey(rootView))
            return

        val registration = Registration(rootView)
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

    private inner class Registration(rootView: View) : View.OnAttachStateChangeListener {

        private val rootViewReference = WeakReference(rootView)

        private val callback = createCallback {
            rootViewReference.get()?.let(onBackInvoked)
        }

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

    private class ObserverInvocationHandler(private val onInvoked: () -> Unit) : InvocationHandler {

        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            return when (method.name) {
                "onBackInvoked" -> {
                    onInvoked()
                    null
                }
                "equals" -> proxy === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "BackNavigationObserver.Callback@" + Integer.toHexString(System.identityHashCode(proxy))
                else -> null
            }
        }
    }

    private companion object {
        const val TAG = "BackNavigationObserver"
        const val PRIORITY_SYSTEM_NAVIGATION_OBSERVER = -2

        const val OBSERVER_CALLBACK_CLASS = "android.window.ObserverOnBackAnimationCallback"

        val observerCallbackClass = OBSERVER_CALLBACK_CLASS.toClass().also {
            if (it == null)
                Logger.w(TAG, "$OBSERVER_CALLBACK_CLASS is not available, back navigations handled by the application are not observed")
        }

        fun createCallback(onInvoked: () -> Unit): OnBackInvokedCallback {
            return createObserverCallback(onInvoked) ?: OnBackInvokedCallback(onInvoked)
        }

        private fun createObserverCallback(onInvoked: () -> Unit): OnBackInvokedCallback? {
            val observerCallbackClass = observerCallbackClass ?: return null

            return try {
                Proxy.newProxyInstance(observerCallbackClass.classLoader, arrayOf(observerCallbackClass), ObserverInvocationHandler(onInvoked)) as OnBackInvokedCallback
            } catch (e: RuntimeException) {
                Logger.w(TAG, "createObserverCallback()", e)
                null
            }
        }
    }
}
