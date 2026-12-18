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

import android.os.Looper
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoredDataTest {

    private val application = RuntimeEnvironment.getApplication()
    private lateinit var storage: SessionReplayStorage
    private lateinit var encoderQueue: EncoderQueue
    private lateinit var exporter: DataChunkExporter
    private var previousSetupTimestamp: Long? = null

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
        encoderQueue = EncoderQueue(storage)
        exporter = DataChunkExporter(storage)
        previousSetupTimestamp = Initializer.setupTimestamp
        Initializer.instance.dataListeners += listener
    }

    @After
    fun tearDown() {
        Initializer.instance.dataListeners -= listener
        Initializer.setupTimestamp = previousSetupTimestamp
    }

    @Test
    fun `stored data is delivered without a recording`() {
        val dataChunk = storeDataChunk(tag = "stored")

        Initializer.setupTimestamp = System.currentTimeMillis() + 1_000
        val capturer = ScreenCapturer(
            configurationHandler = FakeConfigurationHandler(),
            storage = storage,
            activeDataChunkHandler = ActiveDataChunkHandler(storage, encoderQueue, exporter),
            closedDataChunkHandler = ClosedDataChunkHandler(storage, encoderQueue, exporter)
        )

        capturer.processStoredData()
        awaitUntil { delivered.size == 1 && storage.getDataChunks().isEmpty() }

        assertEquals(dataChunk.timeStart, delivered.single().startUnixMs)
        assertEquals("stored", delivered.single().tag)
    }

    @Test
    fun `tagDataChunks adds a tag to the stored data chunks without one`() {
        val handler = ClosedDataChunkHandler(storage, encoderQueue, exporter)
        val untagged = storeDataChunk(tag = null, startTimestamp = 1_000L)
        val tagged = storeDataChunk(tag = "tagged", startTimestamp = 3_000L)
        val requestedStarts = mutableListOf<Long>()

        val isComplete = handler.tagDataChunks { startTimestamp ->
            requestedStarts += startTimestamp
            "migrated"
        }

        assertTrue(isComplete)
        assertEquals("only data without a tag is tagged", listOf(1_000L), requestedStarts)
        assertEquals("migrated", storedTag(untagged.id))
        assertEquals("tagged", storedTag(tagged.id))
        assertFalse("no temporary file is left", storedFileNames(untagged.id).any { it.endsWith(".tmp") })
    }

    @Test
    fun `a data chunk without a known tag stays without one`() {
        val handler = ClosedDataChunkHandler(storage, encoderQueue, exporter)
        val untagged = storeDataChunk(tag = null)

        val isComplete = handler.tagDataChunks { null }

        assertTrue(isComplete)
        assertNull(storedTag(untagged.id))
    }

    @Test
    fun `a data chunk that cannot be read is not tagged`() {
        val handler = ClosedDataChunkHandler(storage, encoderQueue, exporter)
        storage.writeWireframe("unreadable", byteArrayOf(1, 2, 3))

        val isComplete = handler.tagDataChunks { "migrated" }

        assertTrue(isComplete)
        assertNull(storage.readDataChunk("unreadable"))
    }

    @Test
    fun `tagDataChunks is incomplete when the tag cannot be told`() {
        val handler = ClosedDataChunkHandler(storage, encoderQueue, exporter)
        val untagged = storeDataChunk(tag = null)

        val isComplete = handler.tagDataChunks { throw IllegalStateException("simulated failure") }

        assertFalse(isComplete)
        assertNull(storedTag(untagged.id))
    }

    @Test
    fun `tagged stored data is delivered with its tag`() {
        storeDataChunk(tag = null)
        ClosedDataChunkHandler(storage, encoderQueue, exporter).tagDataChunks { "migrated" }
        Initializer.setupTimestamp = System.currentTimeMillis() + 1_000
        val capturer = ScreenCapturer(
            configurationHandler = FakeConfigurationHandler(),
            storage = storage,
            activeDataChunkHandler = ActiveDataChunkHandler(storage, encoderQueue, exporter),
            closedDataChunkHandler = ClosedDataChunkHandler(storage, encoderQueue, exporter)
        )

        capturer.processStoredData()
        awaitUntil { delivered.size == 1 }

        assertEquals("migrated", delivered.single().tag)
    }

    @Test
    fun `replaceDataChunk keeps the modification time of the data chunk`() {
        val dataChunk = storeDataChunk(tag = null)
        val dataChunkDir = storage.getDataChunks().single { it.fileName == dataChunk.id }

        assertTrue(storage.replaceDataChunk(dataChunk.id, "{}"))

        assertEquals("{}", storage.readDataChunk(dataChunk.id))
        assertEquals(dataChunkDir.modified, storage.getDataChunks().single { it.fileName == dataChunk.id }.modified)
    }

    @Test
    fun `replaceDataChunk does not store a data chunk that is not stored`() {
        assertFalse(storage.replaceDataChunk("missing", "{}"))

        assertNull(storage.readDataChunk("missing"))
        assertTrue(storage.getDataChunks().isEmpty())
    }

    @Test
    fun `replaceDataChunk does not store again a data chunk deleted at the same time`() {
        val executor = Executors.newFixedThreadPool(2)

        try {
            repeat(2000) { attempt ->
                val dataChunk = storeDataChunk(tag = null)
                val start = CountDownLatch(1)
                val replace = executor.submit<Boolean> {
                    start.await()
                    storage.replaceDataChunk(dataChunk.id, "{}")
                }
                val delete = executor.submit<Boolean> {
                    start.await()
                    storage.deleteDataChunk(dataChunk.id)
                }

                start.countDown()
                replace.get(5, TimeUnit.SECONDS)
                delete.get(5, TimeUnit.SECONDS)

                assertTrue(
                    "the deleted data chunk is not stored again, attempt $attempt",
                    storage.getDataChunks().none { it.fileName == dataChunk.id }
                )
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `getDataChunks does not see the temporary modification time of a data chunk being replaced`() {
        val dataChunk = storeDataChunk(tag = null)
        val modified = System.currentTimeMillis() - 60_000
        assertTrue(dataChunkDir(dataChunk.id).setLastModified(modified))
        val executor = Executors.newSingleThreadExecutor()

        try {
            val replace = executor.submit {
                repeat(1000) { check(storage.replaceDataChunk(dataChunk.id, "{}")) }
            }
            var reads = 0
            val otherTimes = mutableListOf<Long>()
            while (!replace.isDone) {
                reads++
                val seen = storage.getDataChunks().single().modified
                if (seen != modified) otherTimes += seen
            }
            replace.get(5, TimeUnit.SECONDS)

            assertTrue(
                "${otherTimes.size} of $reads reads saw ${otherTimes.distinct().take(3)} instead of $modified",
                otherTimes.isEmpty()
            )
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `stored data tagged while processStoredData runs is delivered`() {
        val executor = Executors.newSingleThreadExecutor()

        try {
            repeat(20) { attempt ->
                delivered.clear()
                val setupTimestamp = System.currentTimeMillis()
                val dataChunks = List(20) { storeDataChunk(tag = null) }
                dataChunks.forEach { assertTrue(dataChunkDir(it.id).setLastModified(setupTimestamp - 60_000)) }
                val handler = ClosedDataChunkHandler(storage, encoderQueue, exporter)
                val taggingStarted = CountDownLatch(1)

                val tagging = executor.submit<Boolean> {
                    handler.tagDataChunks {
                        taggingStarted.countDown()
                        "migrated"
                    }
                }
                assertTrue(taggingStarted.await(5, TimeUnit.SECONDS))
                handler.processClosedDataChunks(setupTimestamp)
                tagging.get(5, TimeUnit.SECONDS)
                runCatching { awaitUntil(timeoutMs = 2_000) { delivered.size == dataChunks.size } }

                assertEquals(
                    "delivered data chunks, attempt $attempt, left stored: ${storage.getDataChunks()}",
                    dataChunks.size,
                    delivered.size
                )
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun dataChunkDir(dataChunkId: String): File =
        File(storage.rootDirPath).walkTopDown().single { it.isDirectory && it.name == dataChunkId }

    private fun storedTag(dataChunkId: String): String? =
        DataChunk.fromJSONObject(JSONObject(requireNotNull(storage.readDataChunk(dataChunkId)))).tag

    private fun storedFileNames(dataChunkId: String): List<String> =
        File(storage.rootDirPath).walkTopDown().filter { it.isFile && it.parentFile?.name == dataChunkId }
            .map { it.name }.sorted().toList()

    private fun storeDataChunk(tag: String?, startTimestamp: Long = 1_000L): DataChunk {
        val dataChunk = DataChunk.create(
            startTimestamp = startTimestamp,
            bitrate = 80_000L,
            frameRate = 2,
            renderingDataSources = listOf(RenderingDataSource.WIREFRAME),
            tag = tag
        )
        dataChunk.interactions = JSONArray()
        dataChunk.userActivity = emptyList()
        dataChunk.applicationFrame = ApplicationFrame(100, 200)
        dataChunk.close(startTimestamp + 1_000L)
        storage.writeDataChunk(dataChunk.id, dataChunk.toJSONObject().toString())
        storage.writeWireframe(dataChunk.id, byteArrayOf(1, 2, 3))
        return dataChunk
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
        override val listeners: MutableCollection<Listener> = HashSet()
        override var renderingMode: RenderingMode = RenderingMode.WIREFRAME_ONLY
        override var frameRate: Int = 2
        override var recordingQuality: RecordingQuality = RecordingQuality.LOW
        override var tag: String? = null

        override fun recordingState(): RecordingState = RecordingState.Allowed
    }
}
