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

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Property
import android.view.View
import android.view.ViewTreeObserver
import android.widget.AbsListView
import android.widget.EdgeEffect
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import com.splunk.android.instrumentation.recording.wireframe.canvas.compose.ComposeEdgeEffect
import com.splunk.rum.common.logger.Logger
import com.splunk.rum.common.utils.extensions.findField
import com.splunk.rum.common.utils.extensions.get
import com.splunk.rum.common.utils.extensions.toClass
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * Tracks the stretch overscroll (Android 12+) of scrolling containers per window.
 *
 * HWUI applies the stretch to the RenderNode of the container, so PixelCopy sees it, while sensitive masks use unstretched view positions.
 * A screenshot must not be taken from a buffer which can contain the stretch.
 *
 * Each window counts its recordings in [ViewTreeObserver.OnDrawListener] and flags a recording when any of its [EdgeEffect]s is running.
 * Recordings are confirmed by [ViewTreeObserver.registerFrameCommitCallback], because RenderThread can drop a synced frame and PixelCopy
 * would return the previous buffer. The buffer is free of the stretch once a recording after the last flagged one is committed.
 *
 * Supported containers: RecyclerView (including ViewPager2), ViewPager, NestedScrollView, ScrollView, HorizontalScrollView, ListView, GridView,
 * Compose and WebView.
 */
object StretchTracker {

    private const val TAG = "StretchTracker"
    private const val NO_RECORDING = -1L
    private const val INITIAL_CAPACITY = 4

    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.S)
    private val isSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    private val mainLooper = Looper.getMainLooper()
    private val handler by lazy { Handler(mainLooper) }
    private val windows = WeakHashMap<View, WindowState>()

    private val recyclerViewEdgeEffects by lazy(LazyThreadSafetyMode.NONE) {
        resolveEdgeEffectFields("androidx.recyclerview.widget.RecyclerView", "mLeftGlow", "mTopGlow", "mRightGlow", "mBottomGlow")
    }

    private val viewPagerEdgeEffects by lazy(LazyThreadSafetyMode.NONE) {
        resolveEdgeEffectFields("androidx.viewpager.widget.ViewPager", "mLeftEdge", "mRightEdge")
    }

    private val nestedScrollViewEdgeEffects by lazy(LazyThreadSafetyMode.NONE) {
        resolveEdgeEffectFields("androidx.core.widget.NestedScrollView", "mEdgeGlowTop", "mEdgeGlowBottom")
    }

    private val scrollViewEdgeEffects by lazy(LazyThreadSafetyMode.NONE) {
        resolveEdgeEffectProperties(ScrollView::class.java, "mEdgeGlowTop", "mEdgeGlowBottom")
    }

    private val horizontalScrollViewEdgeEffects by lazy(LazyThreadSafetyMode.NONE) {
        resolveEdgeEffectProperties(HorizontalScrollView::class.java, "mEdgeGlowLeft", "mEdgeGlowRight")
    }

    private val absListViewEdgeEffects by lazy(LazyThreadSafetyMode.NONE) {
        resolveEdgeEffectProperties(AbsListView::class.java, "mEdgeGlowTop", "mEdgeGlowBottom")
    }

    /**
     * Allows registration of new containers, enable it only when screenshots are captured. Disabling releases all tracked windows.
     */
    @Volatile
    var isEnabled = false
        @MainThread
        set(value) {
            field = value

            if (!value)
                releaseWindows()
        }

    /**
     * Invoked on the main thread when the buffer of a window is free of the stretch again.
     */
    var onStretchFinished: ((rootView: View) -> Unit)? = null

    /**
     * Captures the stretch state of a window. Thread safe. Take it just before the window is copied and check [Snapshot.isStillStretchFree]
     * after the copy.
     */
    fun takeSnapshot(rootView: View): Snapshot {
        if (!isSupported)
            return Snapshot(rootView, null, NO_RECORDING, true)

        val state = synchronized(windows) { windows[rootView] } ?: return Snapshot(rootView, null, NO_RECORDING, true)

        val committedId = state.committedId
        val lastFlaggedId = state.lastFlaggedId
        val isStretchFree = state.isObserving && lastFlaggedId < committedId

        return Snapshot(rootView, state, lastFlaggedId, isStretchFree)
    }

    @MainThread
    internal fun registerRecyclerView(view: View) = registerContainer(view) { recyclerViewEdgeEffects }

    @MainThread
    internal fun registerViewPager(view: View) = registerContainer(view) { viewPagerEdgeEffects }

    @MainThread
    internal fun registerNestedScrollView(view: View) = registerContainer(view) { nestedScrollViewEdgeEffects }

    @MainThread
    internal fun registerScrollView(view: View) = registerContainer(view) { scrollViewEdgeEffects }

    @MainThread
    internal fun registerHorizontalScrollView(view: View) = registerContainer(view) { horizontalScrollViewEdgeEffects }

    @MainThread
    internal fun registerAbsListView(view: View) = registerContainer(view) { absListViewEdgeEffects }

    @MainThread
    internal fun registerWebView(view: View) = registerContainer(view) { WebViewEdgeEffectSource.obtain(view) }

    /**
     * Obtain the registration once per traversal of the Compose hierarchy.
     *
     * @return null when the registration is not allowed
     */
    @MainThread
    internal fun obtainComposeRegistration(hostView: View): ComposeRegistration? {
        if (!isRegistrationAllowed())
            return null

        val rootView = hostView.rootView
        return ComposeRegistration(rootView, hostView, obtainWindowState(rootView))
    }

    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.S)
    private fun isRegistrationAllowed(): Boolean {
        return isSupported && isEnabled && isMainThread()
    }

    /**
     * @param edgeEffects resolved only when the registration is allowed
     */
    private inline fun registerContainer(view: View, edgeEffects: () -> EdgeEffectSource?) {
        if (!isRegistrationAllowed())
            return

        val source = edgeEffects() ?: return
        val rootView = view.rootView
        obtainWindowState(rootView).addContainer(rootView, view, source)
    }

    private fun releaseWindows() {
        if (!isSupported)
            return

        val states = synchronized(windows) { ArrayList(windows.values).also { windows.clear() } }

        for (state in states)
            state.release()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun obtainWindowState(rootView: View): WindowState {
        val state = synchronized(windows) { windows.getOrPut(rootView) { WindowState(rootView) } }
        state.attach(rootView)
        return state
    }

    private fun isStillStretchFree(snapshot: Snapshot, rootView: View?, state: WindowState?, lastFlaggedId: Long): Boolean {
        if (!snapshot.isStretchFree)
            return false

        if (!isSupported)
            return true

        if (state != null)
            return state.isObserving && state.lastFlaggedId == lastFlaggedId

        // The window had no state when the snapshot was taken, so nothing could be flagged before
        val currentState = rootView?.let { synchronized(windows) { windows[it] } } ?: return true
        return currentState.lastFlaggedId == NO_RECORDING
    }

    private fun isMainThread(): Boolean {
        return Looper.myLooper() === mainLooper
    }

    /**
     * Resolved once, because the fields are read in every frame. [com.splunk.rum.common.utils.reflector.Reflector] would allocate on every call
     * and throw in every frame for a missing field.
     */
    private fun resolveEdgeEffectFields(className: String, vararg fieldNames: String): EdgeEffectSource? {
        val clazz = className.toClass() ?: return null

        return try {
            FieldEdgeEffectSource(Array(fieldNames.size) { clazz.findField(fieldNames[it]) })
        } catch (e: NoSuchFieldException) {
            Logger.e1(TAG, "resolveEdgeEffectFields", e)
            null
        }
    }

    /**
     * The EdgeEffect fields of framework containers are hidden API (maxTargetSdk P), so reflection of the application is denied. They are public,
     * so [Property.of] reads them, because the platform calls [Class.getField] itself. A denied lookup leaves the container unsupported.
     */
    private fun resolveEdgeEffectProperties(clazz: Class<out View>, vararg fieldNames: String): EdgeEffectSource? {
        return try {
            @Suppress("UNCHECKED_CAST")
            val hostClass = clazz as Class<View>
            PropertyEdgeEffectSource(Array(fieldNames.size) { Property.of(hostClass, EdgeEffect::class.java, fieldNames[it]) })
        } catch (e: Exception) {
            Logger.e1(TAG, "resolveEdgeEffectProperties", e)
            null
        }
    }

    class Snapshot internal constructor(
        private val rootView: View?,
        private val state: WindowState?,
        private val lastFlaggedId: Long,
        /**
         * True when the window buffer could not contain the stretch when the snapshot was taken.
         */
        val isStretchFree: Boolean
    ) {

        /**
         * True when the window buffer could not contain the stretch since the snapshot was taken. Thread safe.
         */
        fun isStillStretchFree(): Boolean {
            return isStillStretchFree(this, rootView, state, lastFlaggedId)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    internal class ComposeRegistration(
        private val rootView: View,
        private val hostView: View,
        private val state: WindowState
    ) {

        fun register(layoutNode: Any, effect: ComposeEdgeEffect) {
            state.addComposeEffect(rootView, hostView, layoutNode, effect)
        }
    }

    /**
     * Follows the attachments of the root view, because every attachment has its own ViewTreeObserver (a Dialog shown again reuses its decor
     * view). The observer of a detached window is released, it stays alive with leftover listeners referencing the root view, for example
     * the one of FrameRateManager, which would leak the root view through [windows].
     */
    @RequiresApi(Build.VERSION_CODES.S)
    internal class WindowState(rootView: View) : ViewTreeObserver.OnPreDrawListener, ViewTreeObserver.OnDrawListener, View.OnAttachStateChangeListener {

        private val rootViewReference = WeakReference(rootView)

        // Small lists iterated by index in every frame, so nothing is allocated
        private val containers = ArrayList<ContainerEntry>(INITIAL_CAPACITY)
        private val composeEffects = ArrayList<ComposeEffectEntry>(INITIAL_CAPACITY)

        @Volatile
        private var observer: ViewTreeObserver? = null

        /**
         * Commit callback waiting for the next frame, its recording id is assigned in the draw of that frame.
         */
        private var registeredCommit: CommitCallback? = null

        val isObserving: Boolean
            get() = observer?.isAlive == true

        /**
         * Id of the last started recording, written on the main thread only.
         */
        @Volatile
        var recordingId = 0L
            private set

        /**
         * Id of the last recording which could contain the stretch.
         */
        @Volatile
        var lastFlaggedId = NO_RECORDING
            private set

        /**
         * Id of the last recording submitted to the swap chain.
         */
        @Volatile
        var committedId = 0L
            private set

        private val stretchFinishedRunnable = Runnable {
            val rootView = rootViewReference.get() ?: return@Runnable
            onStretchFinished?.invoke(rootView)
        }

        init {
            rootView.addOnAttachStateChangeListener(this)
        }

        override fun onViewAttachedToWindow(view: View) {
            attach(view)
        }

        override fun onViewDetachedFromWindow(view: View) {
            detach()
        }

        /**
         * A detached root view is attached later by [onViewAttachedToWindow]. Its floating observer would be merged on attachment, so the listeners
         * would be added twice.
         */
        fun attach(rootView: View) {
            if (!rootView.isAttachedToWindow)
                return

            val currentObserver = rootView.viewTreeObserver

            if (currentObserver === observer && currentObserver.isAlive)
                return

            detach()

            try {
                currentObserver.addOnPreDrawListener(this)
                currentObserver.addOnDrawListener(this)
            } catch (e: IllegalStateException) {
                // A dead observer, or addOnDrawListener during the draw dispatch after OnPreDrawListener was added
                if (currentObserver.isAlive)
                    currentObserver.removeOnPreDrawListener(this)

                Logger.e1(TAG, "attach", e)
                return
            }

            observer = currentObserver

            if (isStretchActive(rootView))
                flagLastRecording()
        }

        /**
         * Stops tracking the window for good.
         */
        fun release() {
            rootViewReference.get()?.removeOnAttachStateChangeListener(this)
            detach()
            containers.clear()
            composeEffects.clear()
        }

        private fun detach() {
            val currentObserver = observer ?: return
            val commit = registeredCommit

            observer = null
            registeredCommit = null

            if (!currentObserver.isAlive)
                return

            try {
                currentObserver.removeOnPreDrawListener(this)
                currentObserver.removeOnDrawListener(this)

                if (commit != null)
                    currentObserver.unregisterFrameCommitCallback(commit)
            } catch (e: IllegalStateException) {
                Logger.e1(TAG, "detach", e) // Released anyway, so it can not leak the root view
            }
        }

        fun addContainer(rootView: View, view: View, edgeEffects: EdgeEffectSource) {
            for (i in containers.size - 1 downTo 0) {
                val registeredView = containers[i].view.get()

                if (registeredView === view)
                    return

                if (registeredView == null)
                    containers.removeAt(i)
            }

            containers += ContainerEntry(WeakReference(view), edgeEffects)

            if (isContainerStretching(rootView, view, edgeEffects))
                flagLastRecording()
        }

        fun addComposeEffect(rootView: View, hostView: View, layoutNode: Any, effect: ComposeEdgeEffect) {
            for (i in composeEffects.size - 1 downTo 0) {
                val entry = composeEffects[i]
                val registeredEffect = entry.effect.get()

                if (registeredEffect === effect) {
                    if (entry.hostView.get() === hostView && entry.layoutNode.get() === layoutNode)
                        return

                    composeEffects.removeAt(i)
                    break
                }

                if (registeredEffect == null)
                    composeEffects.removeAt(i)
            }

            val entry = ComposeEffectEntry(WeakReference(effect), WeakReference(hostView), WeakReference(layoutNode))
            composeEffects += entry

            if (isComposeEffectStretching(rootView, effect, entry))
                flagLastRecording()
        }

        /**
         * The commit callback registered here is captured by this frame. Registered in [onDraw], it would wait for the next drawn frame, which may
         * never come for a static window.
         */
        override fun onPreDraw(): Boolean {
            if (isMainThread() && lastFlaggedId >= committedId)
                requestCommit()

            return true
        }

        override fun onDraw() {
            if (!isMainThread())
                return

            val rootView = rootViewReference.get() ?: return
            val id = recordingId + 1

            if (isStretchActive(rootView))
                lastFlaggedId = id

            recordingId = id

            // The registered callback was captured by this frame
            registeredCommit?.let {
                it.recordingId = id
                registeredCommit = null
            }
        }

        private fun flagLastRecording() {
            lastFlaggedId = recordingId
            requestCommit()
        }

        /**
         * ViewRootImpl captures commit callbacks in performDraw, after OnPreDrawListener and before OnDrawListener. Allocated only while
         * a flagged recording waits for its commit.
         */
        private fun requestCommit() {
            if (registeredCommit != null)
                return

            val currentObserver = observer?.takeIf { it.isAlive } ?: return
            val commit = CommitCallback()

            try {
                currentObserver.registerFrameCommitCallback(commit)
            } catch (e: IllegalStateException) {
                Logger.e1(TAG, "requestCommit", e)
                return
            }

            registeredCommit = commit
        }

        /**
         * Requests the skipped screenshot again once a recording after the last flagged one is committed.
         */
        private fun onCommitted(commit: CommitCallback) {
            val id = commit.recordingId

            if (id == NO_RECORDING || id <= committedId)
                return

            val wasStretched = lastFlaggedId >= committedId
            committedId = id

            if (wasStretched && lastFlaggedId < id)
                handler.post(stretchFinishedRunnable)
        }

        /**
         * Invoked on the main thread once the frame which captured it was submitted to the swap chain.
         */
        private inner class CommitCallback : Runnable {

            var recordingId = NO_RECORDING

            override fun run() {
                onCommitted(this)
            }
        }

        private fun isStretchActive(rootView: View): Boolean {
            for (i in containers.size - 1 downTo 0) {
                val entry = containers[i]
                val view = entry.view.get()

                if (view == null)
                    containers.removeAt(i)
                else if (isContainerStretching(rootView, view, entry.edgeEffects))
                    return true
            }

            for (i in composeEffects.size - 1 downTo 0) {
                val entry = composeEffects[i]
                val effect = entry.effect.get()

                if (effect == null)
                    composeEffects.removeAt(i)
                else if (isComposeEffectStretching(rootView, effect, entry))
                    return true
            }

            return false
        }

        /**
         * A hidden container does not draw, so its effect would never finish. The effects are checked first, they are cheaper than walking up
         * the hierarchy.
         */
        private fun isContainerStretching(rootView: View, view: View, edgeEffects: EdgeEffectSource): Boolean {
            return edgeEffects.hasRunningEdgeEffect(view) && isShownInWindow(rootView, view)
        }

        /**
         * Compose does not finish the effect of a container which left the composition or the visible area, so the layout node has to be drawn.
         */
        private fun isComposeEffectStretching(rootView: View, effect: ComposeEdgeEffect, entry: ComposeEffectEntry): Boolean {
            if (!effect.isRunning)
                return false

            val hostView = entry.hostView.get() ?: return false
            val layoutNode = entry.layoutNode.get() ?: return false

            return isShownInWindow(rootView, hostView) && LayoutNodeReflection.isDrawn(layoutNode)
        }

        /**
         * A software rendered window has no stretch (EdgeEffect ends it immediately) and no commit callbacks.
         */
        private fun isShownInWindow(rootView: View, view: View): Boolean {
            return view.isAttachedToWindow && view.isShown && view.rootView === rootView && rootView.isHardwareAccelerated
        }
    }

    private class ContainerEntry(
        val view: WeakReference<View>,
        val edgeEffects: EdgeEffectSource
    )

    private class ComposeEffectEntry(
        val effect: WeakReference<ComposeEdgeEffect>,
        val hostView: WeakReference<View>,
        val layoutNode: WeakReference<Any>
    )

    private object LayoutNodeReflection {

        private var isResolved = false
        private var ownerField: Field? = null
        private var isPlacedMethod: Method? = null
        private var isDeactivatedField: Field? = null

        /**
         * Attached, placed and not deactivated. Items scrolled out of a lazy layout stay attached in its reuse pool, but they are not placed
         * (and deactivated since Compose 1.6), so their effects would never finish. Unknown state counts as drawn, so no stretch is missed.
         */
        fun isDrawn(layoutNode: Any): Boolean {
            if (!isResolved) {
                isResolved = true
                resolve(layoutNode.javaClass)
            }

            return try {
                val ownerField = ownerField

                when {
                    ownerField != null && layoutNode.get<Any>(ownerField) == null -> false
                    isPlacedMethod?.invoke(layoutNode) == false -> false
                    isDeactivatedField?.let { layoutNode.get<Boolean>(it) } == true -> false
                    else -> true
                }
            } catch (_: Exception) {
                true
            }
        }

        private fun resolve(layoutNodeClass: Class<*>) {
            ownerField = try {
                layoutNodeClass.findField("owner")
            } catch (e: Exception) {
                Logger.e1(TAG, "LayoutNodeReflection.owner", e)
                null
            }

            isPlacedMethod = try {
                layoutNodeClass.getMethod("isPlaced")
            } catch (e: Exception) {
                Logger.e1(TAG, "LayoutNodeReflection.isPlaced", e)
                null
            }

            isDeactivatedField = try {
                layoutNodeClass.findField("isDeactivated")
            } catch (_: Exception) {
                null // Since Compose 1.6
            }
        }
    }
}
