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

package com.splunk.android.instrumentation.recording.wireframe.canvas.compose

import android.content.Context
import android.graphics.BlendMode
import android.graphics.Canvas
import android.os.Build
import android.widget.EdgeEffect
import androidx.annotation.RequiresApi
import androidx.compose.runtime.MutableState
import com.splunk.android.instrumentation.recording.wireframe.canvas.SkeletonCanvas
import com.splunk.android.instrumentation.recording.wireframe.extension.unwrap

@RequiresApi(Build.VERSION_CODES.S)
internal class ComposeEdgeEffect(
    context: Context,
    private val effect: EdgeEffect
) : EdgeEffect(context) {

    val isRunning: Boolean
        get() = !effect.isFinished

    /**
     * Redraw signal of the overscroll effect which owns this effect, it is set since Compose v1.8.
     */
    var redrawSignal: MutableState<Unit>? = null

    override fun setSize(width: Int, height: Int) {
        effect.setSize(width, height)
    }

    override fun isFinished(): Boolean {
        if (isEffectGloballyEnabled)
            return effect.isFinished

        requestRedrawIfRunning()
        return true
    }

    override fun finish() {
        if (isEffectGloballyEnabled)
            effect.finish()
    }

    override fun onPull(deltaDistance: Float) {
        if (isEffectGloballyEnabled)
            effect.onPull(deltaDistance)
    }

    override fun onPull(deltaDistance: Float, displacement: Float) {
        if (isEffectGloballyEnabled)
            effect.onPull(deltaDistance, displacement)
    }

    override fun onPullDistance(deltaDistance: Float, displacement: Float): Float {
        return if (isEffectGloballyEnabled) effect.onPullDistance(deltaDistance, displacement) else 0f
    }

    override fun getDistance(): Float {
        if (isEffectGloballyEnabled)
            return effect.distance

        requestRedrawIfRunning()
        return 0f
    }

    override fun onRelease() {
        if (isEffectGloballyEnabled)
            effect.onRelease()
    }

    override fun onAbsorb(velocity: Int) {
        if (isEffectGloballyEnabled)
            effect.onAbsorb(velocity)
    }

    override fun setColor(color: Int) {
        effect.color = color
    }

    override fun setBlendMode(blendmode: BlendMode?) {
        effect.blendMode = blendmode
    }

    override fun getColor(): Int {
        return effect.color
    }

    override fun getBlendMode(): BlendMode? {
        return effect.blendMode
    }

    override fun draw(canvas: Canvas): Boolean {
        if (canvas.unwrap() is SkeletonCanvas)
            return !isFinished

        return effect.draw(canvas)
    }

    /* MARK Compose skips the effect during our draw, because it is disabled, and the next frame reuses the layer recorded by our draw. The overscroll
     *  effect requests its next draw only when it has drawn a running effect, so the effect would not be drawn anymore and it would never finish,
     *  which blocks screenshots in StretchTracker. The signal is written the same way as Compose writes it during its draw, so the layer recorded
     *  by our draw is invalidated again. Compose before v1.8 restores layers recorded by our draw by DirtyLayersDepot.
     */
    private fun requestRedrawIfRunning() {
        if (!effect.isFinished)
            redrawSignal?.value = Unit
    }

    override fun getMaxHeight(): Int {
        return effect.maxHeight
    }

    companion object {
        var isEffectGloballyEnabled = true
    }
}
