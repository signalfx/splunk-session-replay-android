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

package com.splunk.android.instrumentation.recording.core.data

import com.splunk.rum.common.id.NanoId
import com.splunk.rum.common.utils.extensions.map
import com.splunk.rum.common.utils.extensions.toJSONArray
import com.splunk.android.instrumentation.recording.core.Constants
import com.splunk.android.instrumentation.recording.core.video.VideoFrameProcessingUtil
import org.json.JSONArray
import org.json.JSONObject

internal class DataChunk private constructor(
    val id: String,

    var interactions: JSONArray? = null,
    var userActivity: List<Long>? = null,

    val renderingDataSources: List<RenderingDataSource> = emptyList(),

    // Timestamps
    val timeStart: Long = 0L,
    var timeEnd: Long = 0L,

    // Video & screen dimensions
    var videoWidth: Int = 0,
    var videoHeight: Int = 0,

    var applicationFrame: ApplicationFrame? = null,

    // Video settings
    val bitrate: Long = 0L,
    val frameRate: Int = 0,

    val scheme: String = "1.0.0",

    val tag: String? = null
) {

    fun close(closingTimestamp: Long) {
        this.timeEnd = closingTimestamp
    }

    fun setDimensions(frame: ApplicationFrame) {
        if (getVideoSize() == VideoSize.EMPTY) {
            val videoSize = VideoFrameProcessingUtil.calculateVideoSize(frame, Constants.DEFAULT_MAX_VIDEO_HEIGHT)
            // Screen
            this.applicationFrame = frame

            // Video
            videoWidth = videoSize.width
            videoHeight = videoSize.height
        }
    }

    fun getVideoSize(): VideoSize = VideoSize(videoWidth, videoHeight)

    companion object {

        fun create(
            startTimestamp: Long,
            bitrate: Long,
            frameRate: Int,
            renderingDataSources: List<RenderingDataSource>,
            tag: String?
        ): DataChunk {
            return DataChunk(
                id = NanoId.generate(),
                timeStart = startTimestamp,
                bitrate = bitrate,
                frameRate = frameRate,
                renderingDataSources = renderingDataSources,
                tag = tag
            )
        }

        fun fromJSONObject(json: JSONObject) = DataChunk(
            id = json.getString("id"),
            interactions = json.getJSONArray("interactions"),
            userActivity = json.getJSONArray("userActivity").map { array, index -> array.getLong(index) },
            renderingDataSources = json.getJSONArray("renderingDataSources")
                .map { array, index -> RenderingDataSource.fromString(array.getString(index)) },
            timeStart = json.getLong("timeStart"),
            timeEnd = json.getLong("timeEnd"),
            applicationFrame = ApplicationFrame.fromJSONObject(json.getJSONObject("applicationFrame")),
            videoWidth = json.getInt("videoWidth"),
            videoHeight = json.getInt("videoHeight"),
            bitrate = json.getLong("bitrate"),
            frameRate = json.getInt("frameRate"),
            scheme = json.getString("scheme"),
            tag = if (json.isNull("tag")) null else json.getString("tag")
        )
    }

    fun toJSONObject(): JSONObject {
        return JSONObject()
            .put("timeStart", timeStart)
            .put("timeEnd", timeEnd)
            .put("applicationFrame", applicationFrame?.toJSONObject())
            .put("id", id)
            .put("videoWidth", videoWidth)
            .put("videoHeight", videoHeight)
            .put("bitrate", bitrate)
            .put("frameRate", frameRate)
            .put("interactions", interactions)
            .put("userActivity", JSONArray(userActivity))
            .put("renderingDataSources", renderingDataSources.toJSONArray { array, item -> array.put(item.code) })
            .put("scheme", scheme)
            .put("tag", tag)
    }
}
