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

package com.splunk.android.instrumentation.recording.wireframe.stretch

import android.util.Property
import android.view.View
import android.widget.EdgeEffect
import com.splunk.rum.common.logger.Logger
import com.splunk.rum.common.utils.extensions.get
import java.lang.reflect.Field

/**
 * Reads the [EdgeEffect]s of a scrolling container. It is called in every frame, so it has to be cheap and must not allocate.
 */
internal interface EdgeEffectSource {

    /**
     * True when any [EdgeEffect] of the [view] is not finished.
     */
    fun hasRunningEdgeEffect(view: View): Boolean
}

/**
 * [EdgeEffect]s held directly by fields of the scrolling container.
 */
internal class FieldEdgeEffectSource(private val fields: Array<Field>) : EdgeEffectSource {

    override fun hasRunningEdgeEffect(view: View): Boolean {
        for (field in fields) {
            val effect = try {
                view.get<EdgeEffect>(field)
            } catch (e: Exception) {
                Logger.e1(TAG, "hasRunningEdgeEffect", e)
                null
            }

            if (effect != null && !effect.isFinished)
                return true
        }

        return false
    }

    private companion object {
        const val TAG = "FieldEdgeEffectSource"
    }
}

/**
 * [EdgeEffect]s read by [Property]s, which can read hidden public fields of the platform.
 */
internal class PropertyEdgeEffectSource(private val properties: Array<Property<View, EdgeEffect>>) : EdgeEffectSource {

    override fun hasRunningEdgeEffect(view: View): Boolean {
        for (property in properties) {
            val effect = try {
                property.get(view)
            } catch (e: Exception) {
                Logger.e1(TAG, "hasRunningEdgeEffect", e)
                null
            }

            if (effect != null && !effect.isFinished)
                return true
        }

        return false
    }

    private companion object {
        const val TAG = "PropertyEdgeEffectSource"
    }
}
