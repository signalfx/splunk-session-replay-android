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

import org.json.JSONArray
import org.json.JSONObject

data class Metadata(
    val startUnixMs: Long,
    val endUnixMs: Long,
    val userActivity: List<Long>?,

    /**
     * [SessionReplay.tag] at the time the data started to be recorded, or null if no tag was set. Data recorded by a
     * version without tags has no tag until [SessionReplay.tagStoredData] adds one. It is not part of [toJSONObject].
     */
    val tag: String? = null
) {

    fun toJSONObject(): JSONObject {
        return JSONObject()
            .put("startUnixMs", startUnixMs)
            .put("endUnixMs", endUnixMs)
            .put("userActivity", JSONArray(userActivity))
            .put("source", "mobile")
    }
}
