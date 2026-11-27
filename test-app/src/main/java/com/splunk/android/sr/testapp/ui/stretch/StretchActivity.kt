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

package com.splunk.android.sr.testapp.ui.stretch

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.splunk.android.instrumentation.recording.core.api.isSensitive
import com.splunk.android.sr.testapp.R
import com.splunk.android.sr.testapp.util.sessionReplay
import com.splunk.rum.common.utils.dpToPx

/**
 * Full screen scrolling container with sensitive rows. Rows are not clickable and scroll bars are disabled, so only the stretch overscroll
 * effect changes the screen while the container is pulled at its edge.
 *
 * EdgeEffect draws nothing when animators are disabled, so a warning is shown above the container in that case. Tests enable animators
 * before the Activity starts, so the container fills the whole screen in them.
 */
class StretchActivity : AppCompatActivity() {

    private val case: StretchCase
        get() = intent.getStringExtra(EXTRA_CASE)?.let { StretchCase.valueOf(it) } ?: StretchCase.RECYCLER_VIEW_START

    private lateinit var animatorsWarning: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val container = when (case) {
            StretchCase.RECYCLER_VIEW_START -> createRecyclerView(0)
            StretchCase.RECYCLER_VIEW_END -> createRecyclerView(ROW_COUNT - 1)
            StretchCase.RECYCLER_VIEW_MIDDLE -> createRecyclerView(ROW_COUNT / 2)
            StretchCase.NESTED_SCROLL_VIEW -> createNestedScrollView()
            StretchCase.VIEW_PAGER_2 -> createViewPager()
            StretchCase.COMPOSE_LAZY_COLUMN -> ComposeView(this).apply { setContent { StretchList() } }
            StretchCase.WEB_VIEW -> createWebView()
        }

        animatorsWarning = createAnimatorsWarning()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(animatorsWarning, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(container, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        setContentView(content)
    }

    /**
     * Animators can be disabled or enabled in the developer options while the Activity is in the background.
     */
    override fun onResume() {
        super.onResume()

        val areAnimatorsDisabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !ValueAnimator.areAnimatorsEnabled()
        animatorsWarning.visibility = if (areAnimatorsDisabled) View.VISIBLE else View.GONE
    }

    private fun createAnimatorsWarning(): TextView {
        return TextView(this).apply {
            setText(R.string.stretch_animators_disabled)
            setTextColor(WARNING_TEXT_COLOR)
            setBackgroundColor(WARNING_BACKGROUND_COLOR)

            val padding = dpToPx(ROW_PADDING_DP * 2)
            setPadding(padding, padding, padding, padding)
            visibility = View.GONE
        }
    }

    private fun createRecyclerView(position: Int): RecyclerView {
        return RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = RowAdapter()
            isVerticalScrollBarEnabled = false
            scrollToPosition(position)
        }
    }

    private fun createNestedScrollView(): NestedScrollView {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL

            for (index in 0 until ROW_COUNT)
                addView(createRow(index))
        }

        return NestedScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun createViewPager(): ViewPager2 {
        return ViewPager2(this).apply {
            adapter = PageAdapter()
        }
    }

    /**
     * WebView is sensitive by default, so it is masked as a whole and the stretch can not leak anything. It is not sensitive here, so only
     * the sensitive elements of the page are masked, which are found by JavaScript.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        return WebView(this).apply {
            isSensitive = false
            isVerticalScrollBarEnabled = false
            settings.javaScriptEnabled = true
            loadDataWithBaseURL(null, createPage(), "text/html", "utf-8", null)
        }
    }

    /**
     * Rows of the page have the same size and colors as the native rows, the left part of a row is sensitive.
     */
    private fun createPage(): String {
        val rows = (0 until ROW_COUNT).joinToString("") { index ->
            """<div class="row"><div class="smartlook-hide" style="background:${cssColor(index)}"></div><div style="background:${cssColor(index + 1)}"></div></div>"""
        }

        val rowHeight = ROW_HEIGHT_DP - 2 * ROW_PADDING_DP

        return """<html><head><meta name="viewport" content="width=device-width, initial-scale=1"><style>
            |body { margin: 0; }
            |.row { display: flex; height: ${rowHeight}px; padding: ${ROW_PADDING_DP}px; gap: ${ROW_PADDING_DP}px; }
            |.row > div { flex: 1; }
            |</style></head><body>$rows</body></html>""".trimMargin()
    }

    private fun createRow(index: Int): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpToPx(ROW_HEIGHT_DP))

            val padding = dpToPx(ROW_PADDING_DP)
            setPadding(padding, padding, padding, padding)

            addView(
                View(context).apply {
                    setBackgroundColor(rowColor(index))
                    isSensitive = true
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            )

            addView(View(context), LinearLayout.LayoutParams(padding, ViewGroup.LayoutParams.MATCH_PARENT))

            addView(
                View(context).apply { setBackgroundColor(rowColor(index + 1)) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            )
        }
    }

    private inner class RowAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemCount() = ROW_COUNT

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return object : RecyclerView.ViewHolder(createRow(viewType)) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {}

        override fun getItemViewType(position: Int) = position // Each row has its own colors, so no view is rebound
    }

    private inner class PageAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemCount() = PAGE_COUNT

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val page = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

                for (index in 0 until PAGE_ROW_COUNT)
                    addView(createRow(viewType * PAGE_ROW_COUNT + index))
            }

            return object : RecyclerView.ViewHolder(page) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {}

        override fun getItemViewType(position: Int) = position
    }

    companion object {
        private const val EXTRA_CASE = "case"

        private const val ROW_COUNT = 40
        private const val PAGE_COUNT = 3
        private const val PAGE_ROW_COUNT = 8
        private const val ROW_HEIGHT_DP = 72f
        private const val ROW_PADDING_DP = 8f

        private const val WARNING_TEXT_COLOR = 0xFF212121.toInt()
        private const val WARNING_BACKGROUND_COLOR = 0xFFFFE082.toInt()

        private val ROW_COLORS = intArrayOf(0xFFE53935.toInt(), 0xFF1E88E5.toInt(), 0xFF43A047.toInt(), 0xFFFDD835.toInt(), 0xFF8E24AA.toInt())

        fun createIntent(context: Context, case: StretchCase): Intent {
            return Intent(context, StretchActivity::class.java).putExtra(EXTRA_CASE, case.name)
        }

        private fun rowColor(index: Int) = ROW_COLORS[index % ROW_COLORS.size]

        private fun cssColor(index: Int) = String.format("#%06X", rowColor(index) and 0xFFFFFF)
    }
}

@Composable
private fun StretchList() {
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(count = 40) { index ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(72.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(composeRowColor(index))
                        .sessionReplay(isSensitive = true)
                )

                Spacer(modifier = Modifier.width(8.dp))

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(composeRowColor(index + 1))
                )
            }
        }
    }
}

private fun composeRowColor(index: Int): Color {
    return when (index % 5) {
        0 -> Color(0xFFE53935)
        1 -> Color(0xFF1E88E5)
        2 -> Color(0xFF43A047)
        3 -> Color(0xFFFDD835)
        else -> Color(0xFF8E24AA)
    }
}
