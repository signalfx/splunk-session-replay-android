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
import android.view.View
import android.webkit.WebView
import android.widget.EdgeEffect
import androidx.annotation.MainThread
import com.splunk.rum.common.logger.Logger
import com.splunk.rum.common.utils.extensions.findField
import com.splunk.rum.common.utils.extensions.get
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * [EdgeEffect]s of Chromium WebView. WebView draws them in its onDraw like other scrolling containers, so the stretch is applied to its RenderNode.
 *
 * The effects are held by OverScrollGlow, which is reachable from AwContents of the WebView provider:
 * - WebView.mProvider → AwContents → OverScrollGlow → EdgeEffects (WebView 91 – 134 at least)
 * - WebView.mProvider → AwContents → AwOverScrollHelper → OverScrollGlow → EdgeEffects (WebView 149)
 *
 * The WebView APK is obfuscated except a few classes like AwContents, so the path is found by types of fields: the AwContents field
 * of the provider and the shortest path of at most [MAX_GLOW_DEPTH] fields from AwContents to a class with EdgeEffect fields. The path is
 * resolved once per provider class, but the objects on it are read in every frame, because WebView.setOverScrollMode re-creates OverScrollGlow
 * and [View.OVER_SCROLL_NEVER] removes it.
 *
 * WebView.mProvider is not restricted by the hidden API lists and classes of the WebView APK are not a part of the platform, so no hidden API
 * restriction applies.
 *
 * WebView is updated independently of the application, so the path can disappear in any version. The stretch of WebView is not detected then
 * and screenshots can contain it, so every failure is logged once with the WebView version, see [failureMessage].
 */
internal class WebViewEdgeEffectSource private constructor(
    private val providerField: Field,
    private val awContentsField: Field,
    private val glowPath: Array<Field>,
    private val edgeEffectFields: Array<Field>
) : EdgeEffectSource {

    override fun hasRunningEdgeEffect(view: View): Boolean {
        return try {
            val glow = readGlow(view) ?: return false

            for (field in edgeEffectFields) {
                val effect = glow.get<EdgeEffect>(field)

                if (effect != null && !effect.isFinished)
                    return true
            }

            false
        } catch (e: Exception) {
            Logger.e1(TAG, e) { failureMessage("hasRunningEdgeEffect", "EdgeEffects can not be read") }
            false
        }
    }

    private fun readGlow(view: View): Any? {
        val provider = view.get<Any>(providerField) ?: return null

        if (!awContentsField.declaringClass.isInstance(provider)) {
            Logger.w1(TAG) { failureMessage("readGlow", "provider ${provider.javaClass.name} is not ${awContentsField.declaringClass.name}") }
            return null
        }

        var target = provider.get<Any>(awContentsField) ?: return null

        for (field in glowPath)
            target = target.get<Any>(field) ?: return null

        return target
    }

    companion object {

        private const val TAG = "WebViewEdgeEffectSource"
        private const val AW_CONTENTS_CLASS = "org.chromium.android_webview.AwContents"
        private const val MAX_GLOW_DEPTH = 2

        private val bootClassLoader = Any::class.java.classLoader

        private val providerField: Field? by lazy(LazyThreadSafetyMode.NONE) {
            try {
                WebView::class.java.findField("mProvider")
            } catch (e: NoSuchFieldException) {
                Logger.e1(TAG, e) { failureMessage("providerField", "WebView.mProvider not found") }
                null
            }
        }

        private var resolvedProviderClass: Class<*>? = null
        private var resolvedSource: WebViewEdgeEffectSource? = null

        /**
         * @return null when the effects of the WebView can not be found
         */
        @MainThread
        fun obtain(webView: View): WebViewEdgeEffectSource? {
            val providerField = providerField ?: return null

            val provider = try {
                webView.get<Any>(providerField)
            } catch (e: Exception) {
                Logger.e1(TAG, e) { failureMessage("obtain", "WebView.mProvider can not be read") }
                return null
            }

            if (provider == null) {
                Logger.w1(TAG) { failureMessage("obtain", "WebView.mProvider is null") }
                return null
            }

            val providerClass = provider.javaClass

            if (providerClass !== resolvedProviderClass) {
                resolvedProviderClass = providerClass
                resolvedSource = resolve(providerField, providerClass)
            }

            return resolvedSource
        }

        private fun resolve(providerField: Field, providerClass: Class<*>): WebViewEdgeEffectSource? {
            return try {
                val awContentsField = findAwContentsField(providerClass)

                if (awContentsField == null) {
                    Logger.w1(TAG) { failureMessage("resolve", "AwContents not found in ${providerClass.name}") }
                    return null
                }

                val glowPath = ArrayList<Field>(MAX_GLOW_DEPTH)
                val edgeEffectFields = findGlow(awContentsField.type, glowPath)

                if (edgeEffectFields == null) {
                    Logger.w1(TAG) { failureMessage("resolve", "EdgeEffects not found in ${awContentsField.type.name}") }
                    return null
                }

                WebViewEdgeEffectSource(providerField, awContentsField, glowPath.toTypedArray(), edgeEffectFields)
            } catch (e: Exception) {
                Logger.e1(TAG, e) { failureMessage("resolve", "resolution of ${providerClass.name} failed") }
                null
            } catch (e: LinkageError) {
                Logger.e1(TAG, e) { failureMessage("resolve", "resolution of ${providerClass.name} failed") }
                null
            }
        }

        /**
         * Message of a failure. Every failure is logged by [Logger.w1] or [Logger.e1] at its own call site, so it is logged only once
         * even when it happens in every frame.
         */
        private fun failureMessage(method: String, reason: String): String {
            return "$method() - stretch overscroll of WebView ${readWebViewVersion()} is not detected, screenshots can contain it: $reason"
        }

        private fun readWebViewVersion(): String {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WebView.getCurrentWebViewPackage()?.let { "${it.packageName} ${it.versionName}" } ?: "unknown"
                else
                    "unknown"
            } catch (_: Exception) {
                "unknown"
            }
        }

        private fun findAwContentsField(providerClass: Class<*>): Field? {
            var type: Class<*>? = providerClass

            while (type != null && isWebViewClass(type)) {
                for (field in type.declaredFields)
                    if (!Modifier.isStatic(field.modifiers) && field.type.name == AW_CONTENTS_CLASS)
                        return field.apply { isAccessible = true }

                type = type.superclass
            }

            return null
        }

        /**
         * Searches for the shortest path, so a deeper class with EdgeEffect fields can not win over OverScrollGlow.
         *
         * @param path filled with the fields leading from [awContentsClass] to the class with EdgeEffect fields
         * @return EdgeEffect fields of the found class
         */
        private fun findGlow(awContentsClass: Class<*>, path: MutableList<Field>): Array<Field>? {
            for (depth in 1..MAX_GLOW_DEPTH) {
                val edgeEffectFields = findGlow(awContentsClass, depth, path, HashSet())

                if (edgeEffectFields != null)
                    return edgeEffectFields
            }

            return null
        }

        private fun findGlow(type: Class<*>, depth: Int, path: MutableList<Field>, visited: MutableSet<Class<*>>): Array<Field>? {
            if (!visited.add(type))
                return null

            for (field in getInstanceFields(type)) {
                val fieldType = field.type

                if (!isWebViewClass(fieldType))
                    continue

                path += field

                val edgeEffectFields = if (depth == 1)
                    getEdgeEffectFields(fieldType)
                else
                    findGlow(fieldType, depth - 1, path, visited)

                if (edgeEffectFields != null) {
                    field.isAccessible = true
                    return edgeEffectFields
                }

                path.removeAt(path.lastIndex)
            }

            return null
        }

        private fun getEdgeEffectFields(type: Class<*>): Array<Field>? {
            val fields = getInstanceFields(type).filter { it.type == EdgeEffect::class.java }

            if (fields.isEmpty())
                return null

            fields.forEach { it.isAccessible = true }
            return fields.toTypedArray()
        }

        /**
         * A class with an unresolvable field type throws, it is skipped, because it is not on the path anyway.
         */
        private fun getInstanceFields(type: Class<*>): List<Field> {
            return try {
                type.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
            } catch (_: LinkageError) {
                emptyList()
            }
        }

        /**
         * Classes of the WebView APK. Classes of the platform can not hold the effects of WebView and their fields can be restricted.
         */
        private fun isWebViewClass(type: Class<*>): Boolean {
            return !type.isPrimitive && !type.isArray && !type.isInterface && type.classLoader !== bootClassLoader
        }
    }
}
