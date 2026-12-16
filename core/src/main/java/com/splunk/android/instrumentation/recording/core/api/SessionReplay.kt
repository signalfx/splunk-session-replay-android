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

package com.splunk.android.instrumentation.recording.core.api

import com.splunk.android.instrumentation.recording.core.Initializer
import com.splunk.android.instrumentation.recording.core.api.handler.CoreApiHandler
import com.splunk.android.instrumentation.recording.core.api.handler.PreferencesApiHandler
import com.splunk.android.instrumentation.recording.core.api.handler.SensitivityApiHandler
import com.splunk.android.instrumentation.recording.core.api.handler.StateApiHandler

class SessionReplay internal constructor(
    private val coreApi: CoreApiHandler,
    preferencesApi: PreferencesApiHandler,
    stateApi: StateApiHandler,
    sensitivityApi: SensitivityApiHandler
) {

    companion object {

        /**
         * Returns instance of the SessionReplay.
         */
        @get:JvmStatic
        val instance: SessionReplay
            get() = Initializer.instance
    }

    val dataListeners: MutableCollection<DataListener> = coreApi.dataListeners

    /**
     * Preferred configuration. The entered values represent only the preferred configuration. The resulting state may be different according to your
     * account settings.
     *
     * @see state
     */
    val preferences: Preferences = Preferences(preferencesApi)

    /**
     * The current SDK state. Each value is combination of default one and [preferences].
     */
    val state: State = State(stateApi)

    /**
     * Sensitivity configuration defines which part of screen will not be visible. Used only when [State.renderingMode] is [RenderingMode.NATIVE].
     */
    val sensitivity: Sensitivity = Sensitivity(sensitivityApi)

    /**
     * Recording mask configuration defines which part of screen will not be visible. Used only when [State.renderingMode] is [RenderingMode.NATIVE].
     */
    var recordingMask: RecordingMask?
        get() = coreApi.recordingMask
        set(value) {
            coreApi.recordingMask = value
        }

    /**
     * Assigned to every data chunk created from now on and returned with its data in [Metadata.tag]. A chunk keeps the
     * tag it was created with, even when the tag changes before the chunk is closed.
     */
    var tag: String?
        get() = coreApi.tag
        set(value) {
            coreApi.tag = value
        }

    /**
     * Starts recording of a user activity.
     */
    fun start() {
        coreApi.start()
    }

    /**
     * Stops recording of a user activity.
     */
    fun stop() {
        coreApi.stop()
    }

    /**
     * Forces new data chunk to be created and the current one if there is any to be processed.
     */
    fun newDataChunk() {
        coreApi.newDataChunk()
    }

    /**
     * Stops recording and resets [preferences] into the default state.
     */
    fun reset() {
        coreApi.reset()
    }

    /**
     * Delivers the data stored by earlier app runs to [dataListeners], also when not recording. Otherwise it is
     * delivered only once a recording starts. Delivered data is deleted, so add the [dataListeners] first.
     */
    fun processStoredData() {
        coreApi.processStoredData()
    }

    /**
     * Adds a tag to the stored data without one, such as data recorded by a version without tags. [tagFor] gets the
     * start of the data, see [Metadata.startUnixMs], and returns its tag, or null to leave the data without one. Data
     * delivered while this runs can still come without a tag. It reads and writes the storage, so do not call it on
     * the main thread.
     *
     * @return false if some data could not be tagged, in which case it can be called again later.
     */
    fun tagStoredData(tagFor: (startUnixMs: Long) -> String?): Boolean = coreApi.tagStoredData(tagFor)
}
