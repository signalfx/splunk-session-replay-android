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

package com.splunk.android.instrumentation.recording.core

import android.app.Activity
import android.os.Looper
import com.splunk.android.instrumentation.recording.capturer.FrameCapturer
import com.splunk.android.instrumentation.recording.core.api.DataListener
import com.splunk.android.instrumentation.recording.core.api.Metadata
import com.splunk.android.instrumentation.recording.core.api.RecordingQuality
import com.splunk.android.instrumentation.recording.core.api.RenderingMode
import com.splunk.android.instrumentation.recording.core.configuration.IConfigurationHandler
import com.splunk.android.instrumentation.recording.core.configuration.Listener
import com.splunk.android.instrumentation.recording.core.configuration.RecordingState
import com.splunk.android.instrumentation.recording.core.data.ApplicationFrame
import com.splunk.android.instrumentation.recording.core.data.DataChunk
import com.splunk.android.instrumentation.recording.core.data.RenderingDataSource
import com.splunk.android.instrumentation.recording.core.exporter.DataChunkExporter
import com.splunk.android.instrumentation.recording.core.storage.SessionReplayStorage
import com.splunk.android.instrumentation.recording.core.video.ActiveDataChunkHandler
import com.splunk.android.instrumentation.recording.core.video.ClosedDataChunkHandler
import com.splunk.android.instrumentation.recording.core.video.EncoderQueue
import com.splunk.android.instrumentation.recording.core.video.ScreenCapturer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DataChunkTagTest {

    private val application = RuntimeEnvironment.getApplication()
    private lateinit var storage: SessionReplayStorage

    private val delivered = CopyOnWriteArrayList<Metadata>()
    private val listener = object : DataListener {
        override fun onData(data: ByteArray, metadata: Metadata): Boolean {
            delivered += metadata
            return true
        }
    }

    @Before
    fun setUp() {
        storage = SessionReplayStorage(application, isEncrypted = false)
        Initializer.instance.dataListeners += listener
        FrameCapturer.frameHolder.screenshotsCountLimit = 2
    }

    @After
    fun tearDown() {
        Initializer.instance.dataListeners -= listener
    }

    @Test
    fun `each chunk is delivered with the tag set when the chunk was created`() {
        val configuration = FakeConfigurationHandler()
        val exporter = DataChunkExporter(storage)
        val encoderQueue = EncoderQueue(storage)
        val capturer = ScreenCapturer(
            configurationHandler = configuration,
            storage = storage,
            activeDataChunkHandler = ActiveDataChunkHandler(storage, encoderQueue, exporter),
            closedDataChunkHandler = ClosedDataChunkHandler(storage, encoderQueue, exporter)
        )
        val lifecycle = capturer.registerLifecycleCallback()
        lifecycle.onSetup()
        lifecycle.onActivityStarted(Robolectric.buildActivity(Activity::class.java).setup().get())

        configuration.tag = "first"
        capturer.start()
        awaitUntil { configuration.tagReads.get() == 1 }
        configuration.tag = "second"
        capturer.stop()
        awaitUntil { delivered.size == 1 }

        val readsBeforeRestart = configuration.tagReads.get()
        capturer.start()
        awaitUntil { configuration.tagReads.get() > readsBeforeRestart }
        capturer.stop()
        awaitUntil { delivered.size == 2 }

        assertEquals(listOf("first", "second"), delivered.map { it.tag })
    }

    @Test
    fun `chunk stored without a tag is delivered without a tag`() {
        val chunk = DataChunk.create(
            startTimestamp = 1_000L,
            bitrate = 80_000L,
            frameRate = 2,
            renderingDataSources = listOf(RenderingDataSource.WIREFRAME),
            tag = null
        )
        chunk.interactions = JSONArray()
        chunk.userActivity = emptyList()
        chunk.applicationFrame = ApplicationFrame(100, 200)
        chunk.close(2_000L)

        val storedJson = chunk.toJSONObject().apply { remove("tag") }
        storage.writeDataChunk(chunk.id, storedJson.toString())
        storage.writeWireframe(chunk.id, byteArrayOf(1, 2, 3))

        DataChunkExporter(storage).export(chunk.id)

        assertEquals(1_000L, delivered.single().startUnixMs)
        assertNull(delivered.single().tag)
    }

    @Test
    fun `tag is not part of the metadata sent with the data`() {
        val json: JSONObject = Metadata(startUnixMs = 1_000L, endUnixMs = 2_000L, userActivity = null, tag = "tag")
            .toJSONObject()

        assertFalse(json.has("tag"))
    }

    private fun awaitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Condition not met within $timeoutMs ms" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private class FakeConfigurationHandler : IConfigurationHandler {
        val tagReads = AtomicInteger()

        override val listeners: MutableCollection<Listener> = HashSet()
        override var renderingMode: RenderingMode = RenderingMode.WIREFRAME_ONLY
        override var frameRate: Int = 2
        override var recordingQuality: RecordingQuality = RecordingQuality.LOW

        @Volatile
        override var tag: String? = null
            get() {
                tagReads.incrementAndGet()
                return field
            }

        override fun recordingState(): RecordingState = RecordingState.Allowed
    }
}
