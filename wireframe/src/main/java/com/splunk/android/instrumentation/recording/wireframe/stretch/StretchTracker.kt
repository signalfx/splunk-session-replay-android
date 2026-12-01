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
 * Tracks the stretch overscroll effect (Android 12+) of scrolling containers per window.
 *
 * The stretch is applied by HWUI to the RenderNode of a scrolling container, so it is a part of the window buffer read by PixelCopy,
 * while the sensitive masks are computed from unstretched positions of views. A screenshot must not be created from a buffer which can
 * contain the stretch.
 *
 * Every window with a known scrolling container counts its recordings in [ViewTreeObserver.OnDrawListener], which is dispatched just before
 * the view hierarchy is recorded and synced to RenderThread. A recording is flagged when any [EdgeEffect] of the window is running, because
 * [EdgeEffect.draw] applies the stretch only to a running effect and effects are pulled or absorbed before the recording starts.
 *
 * PixelCopy is processed by RenderThread after all already synced frames are drawn, so the copied buffer is never older than the last synced
 * recording. The buffer is free of the stretch when neither the last synced recording nor any following recording is flagged. A synced frame
 * without a new buffer is not a problem, because any change of the stretch marks the RenderNode as dirty and a new buffer is always produced.
 *
 * Supported containers: RecyclerView (including ViewPager2), ViewPager, NestedScrollView, ScrollView, HorizontalScrollView, AbsListView
 * (ListView, GridView), Compose scrolling containers and Chromium WebView.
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
     * Allows registration of new scrolling containers. It should be enabled only when screenshots are captured.
     */
    @Volatile
    var isEnabled = false

    /**
     * Invoked on the main thread with the root view of a window whose stretch effect has just finished.
     */
    var onStretchFinished: ((rootView: View) -> Unit)? = null

    /**
     * Captures the stretch state of a window. Thread safe.
     *
     * Take the snapshot just before the window is copied and check [Snapshot.isStillStretchFree] after the copy has finished.
     */
    fun takeSnapshot(rootView: View): Snapshot {
        if (!isSupported)
            return Snapshot(rootView, null, NO_RECORDING, true)

        val state = synchronized(windows) { windows[rootView] } ?: return Snapshot(rootView, null, NO_RECORDING, true)

        val syncedId = state.syncedId
        val lastFlaggedId = state.lastFlaggedId
        val isStretchFree = state.isObserving && lastFlaggedId < syncedId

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
     * Fields are resolved once, because they are read in every frame. [com.splunk.rum.common.utils.reflector.Reflector] is not used, because its
     * reflect block allocates a lambda on every call and a missing field would throw an exception in every frame.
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
     * Framework containers hide their EdgeEffect fields with maxTargetSdk P, so reflection of the application is denied. The fields are public,
     * so [Property.of] finds them by [Class.getField], which is called by the platform and so it is allowed. A denied lookup throws
     * [android.util.NoSuchPropertyException] and the container stays unsupported.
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
         * True when the window buffer can not contain any stretch at the moment of the snapshot.
         */
        val isStretchFree: Boolean
    ) {

        /**
         * True when the window buffer could not contain any stretch since the snapshot was taken. Thread safe.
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
     * The root view can be added to the window manager again, for example the decor view of a dismissed Dialog when it is shown again.
     * Every attachment has its own ViewTreeObserver, so the state follows the attachments of the root view, otherwise it would stay frozen
     * at the last recording of the previous attachment.
     */
    @RequiresApi(Build.VERSION_CODES.S)
    internal class WindowState(rootView: View) : ViewTreeObserver.OnDrawListener, View.OnAttachStateChangeListener {

        private val rootViewReference = WeakReference(rootView)

        // Lists are iterated by index in every frame, so no iterator is allocated. They are small, so the linear search is cheap.
        private val containers = ArrayList<ContainerEntry>(INITIAL_CAPACITY)
        private val composeEffects = ArrayList<ComposeEffectEntry>(INITIAL_CAPACITY)

        @Volatile
        private var observer: ViewTreeObserver? = null
        private var isSyncPosted = false

        val isObserving: Boolean
            get() = observer?.isAlive == true

        /**
         * Id of the last recording which has started. Written on the main thread only.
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
         * Id of the last recording which is surely synced to RenderThread.
         */
        @Volatile
        var syncedId = 0L
            private set

        private val syncRunnable = Runnable {
            isSyncPosted = false
            syncedId = recordingId
        }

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

        override fun onViewDetachedFromWindow(view: View) {}

        fun attach(rootView: View) {
            val currentObserver = rootView.viewTreeObserver

            if (currentObserver === observer && currentObserver.isAlive)
                return

            try {
                currentObserver.addOnDrawListener(this)
            } catch (e: IllegalStateException) {
                Logger.e1(TAG, "attach", e)
                return
            }

            observer = currentObserver

            if (isStretchActive(rootView))
                flagLastRecording()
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

        override fun onDraw() {
            if (!isMainThread())
                return

            val rootView = rootViewReference.get() ?: return
            val previousId = recordingId
            val id = previousId + 1
            val wasPreviousFlagged = lastFlaggedId == previousId

            if (isStretchActive(rootView))
                lastFlaggedId = id

            recordingId = id

            if (lastFlaggedId >= syncedId)
                requestSync()

            if (wasPreviousFlagged && lastFlaggedId != id)
                handler.post(stretchFinishedRunnable)
        }

        private fun flagLastRecording() {
            lastFlaggedId = recordingId
            requestSync()
        }

        private fun requestSync() {
            if (isSyncPosted)
                return

            isSyncPosted = true
            handler.post(syncRunnable)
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
         * Effects are updated only during draw, so the effect of a hidden container would never finish and block screenshots forever.
         * Effects are checked first, because they are usually finished and walking up the view hierarchy is more expensive.
         */
        private fun isContainerStretching(rootView: View, view: View, edgeEffects: EdgeEffectSource): Boolean {
            return edgeEffects.hasRunningEdgeEffect(view) && isShownInWindow(rootView, view)
        }

        /**
         * Compose does not finish effects when the scrolling container leaves the composition or the visible area, so the layout node has
         * to be drawn.
         */
        private fun isComposeEffectStretching(rootView: View, effect: ComposeEdgeEffect, entry: ComposeEffectEntry): Boolean {
            if (!effect.isRunning)
                return false

            val hostView = entry.hostView.get() ?: return false
            val layoutNode = entry.layoutNode.get() ?: return false

            return isShownInWindow(rootView, hostView) && LayoutNodeReflection.isDrawn(layoutNode)
        }

        private fun isShownInWindow(rootView: View, view: View): Boolean {
            return view.isAttachedToWindow && view.isShown && view.rootView === rootView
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
         * A layout node is drawn when it is attached, placed and not deactivated. A lazy layout keeps the items scrolled out of the visible
         * area attached in its reuse pool, but they are not placed (and deactivated since Compose 1.6), so their effects are not drawn
         * and they would never finish.
         *
         * Unknown state is reported as drawn, so the stretch is not missed.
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
