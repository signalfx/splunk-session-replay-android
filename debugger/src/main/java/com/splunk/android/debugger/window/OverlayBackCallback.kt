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

package com.splunk.android.debugger.window

import android.os.Build
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.RequiresApi

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class OverlayBackCallback(private val onBackInvoked: () -> Unit) {

    private val callback = OnBackInvokedCallback { onBackInvoked() }
    private var dispatcher: OnBackInvokedDispatcher? = null

    fun register(dispatcher: OnBackInvokedDispatcher) {
        if (this.dispatcher === dispatcher)
            return

        unregister()

        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
        this.dispatcher = dispatcher
    }

    fun unregister() {
        val dispatcher = dispatcher ?: return
        this.dispatcher = null

        dispatcher.unregisterOnBackInvokedCallback(callback)
    }
}
