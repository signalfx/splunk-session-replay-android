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
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager.widget.PagerAdapter
import androidx.viewpager.widget.ViewPager
import androidx.viewpager2.widget.ViewPager2
import com.splunk.android.instrumentation.recording.core.api.isSensitive
import com.splunk.android.sr.testapp.R
import com.splunk.android.sr.testapp.util.sessionReplay
import com.splunk.rum.common.utils.dpToPx

/**
 * Full screen scrolling container with sensitive rows (columns in HorizontalScrollView). Rows are not clickable, list selectors are transparent
 * and scroll bars are disabled, so only the stretch overscroll effect changes the screen while the container is pulled at its edge.
 *
 * EdgeEffect draws nothing when animators are disabled, so a warning is shown above the container in that case. Tests enable animators
 * before the Activity starts, so the container fills the whole screen in them.
 */
class StretchActivity : AppCompatActivity() {

    private val case: StretchCase
        get() = intent.getStringExtra(EXTRA_CASE)?.let { StretchCase.valueOf(it) } ?: StretchCase.RECYCLER_VIEW_START

    private lateinit var animatorsWarning: TextView

    private var viewPager: ViewPager? = null
    private var dialog: Dialog? = null
    private val nestedScrollTarget = mutableStateOf(0)

    /**
     * Scrolling container of [StretchCase.DIALOG_RECYCLER_VIEW], null when the Dialog is shown without it.
     */
    var dialogContainer: View? = null
        private set

    /**
     * Root view of the Dialog of [StretchCase.DIALOG_RECYCLER_VIEW], it is the same after the Dialog is shown again.
     */
    val dialogRootView: View?
        get() = dialog?.window?.decorView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val container = when (case) {
            StretchCase.RECYCLER_VIEW_START -> createRecyclerView(0)
            StretchCase.RECYCLER_VIEW_END -> createRecyclerView(ROW_COUNT - 1)
            StretchCase.RECYCLER_VIEW_MIDDLE -> createRecyclerView(ROW_COUNT / 2)
            StretchCase.NESTED_SCROLL_VIEW -> createNestedScrollView()
            StretchCase.VIEW_PAGER_2 -> createViewPager2()
            StretchCase.VIEW_PAGER -> createViewPager()
            StretchCase.COMPOSE_LAZY_COLUMN -> ComposeView(this).apply { setContent { StretchLazyColumn() } }
            StretchCase.COMPOSE_SCROLL_COLUMN -> ComposeView(this).apply { setContent { StretchScrollColumn() } }
            StretchCase.WEB_VIEW -> createWebView()
            StretchCase.SCROLL_VIEW -> createScrollView()
            StretchCase.HORIZONTAL_SCROLL_VIEW -> createHorizontalScrollView()
            StretchCase.LIST_VIEW -> createListView()
            StretchCase.GRID_VIEW -> createGridView()
            StretchCase.VIEW_PAGER_RECYCLER_VIEWS -> createViewPagerWithRecyclerViews()
            StretchCase.COMPOSE_NESTED_LAZY_ROW -> ComposeView(this).apply { setContent { StretchNestedLazyRow(nestedScrollTarget) } }
            StretchCase.DIALOG_RECYCLER_VIEW -> View(this).apply { setBackgroundColor(rowColor(0)) }
        }

        animatorsWarning = createAnimatorsWarning()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(animatorsWarning, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(container, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        setContentView(content)

        if (case == StretchCase.DIALOG_RECYCLER_VIEW)
            showDialog(withContainer = true)
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    /**
     * Moves the scrolling container out of the visible area, while it stays attached and visible. Used by tests.
     */
    fun moveContainerOffScreen() {
        when (case) {
            StretchCase.VIEW_PAGER_RECYCLER_VIEWS -> requireNotNull(viewPager).setCurrentItem(1, false)
            StretchCase.COMPOSE_NESTED_LAZY_ROW -> nestedScrollTarget.value = COMPOSE_NESTED_SCROLL_TARGET
            else -> error("$case can not move its container off screen")
        }
    }

    /**
     * The decor view of the Dialog is kept, so the next [showDialog] adds the same root view to the window manager again.
     */
    fun dismissDialog() {
        dialog?.dismiss()
    }

    fun showDialog(withContainer: Boolean) {
        val dialog = dialog ?: Dialog(this, android.R.style.Theme_DeviceDefault_Light_Dialog_NoActionBar).also { dialog = it }

        val content = if (withContainer)
            createRecyclerView(0).also { dialogContainer = it }
        else
            TextView(this).apply {
                text = "Dialog without a scrolling container"
                dialogContainer = null
            }

        dialog.setContentView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpToPx(DIALOG_CONTAINER_HEIGHT_DP)))
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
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
        return NestedScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(createRows(), ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun createScrollView(): ScrollView {
        return ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(createRows(), ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun createRows(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL

            for (index in 0 until ROW_COUNT)
                addView(createRow(index))
        }
    }

    private fun createHorizontalScrollView(): HorizontalScrollView {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL

            for (index in 0 until ROW_COUNT)
                addView(createColumn(index))
        }

        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    private fun createListView(): ListView {
        return ListView(this).apply {
            adapter = CellAdapter(ROW_COUNT) { index -> createRow(index) }
            divider = null
            selector = ColorDrawable(0)
            isVerticalScrollBarEnabled = false
        }
    }

    private fun createGridView(): GridView {
        val padding = dpToPx(ROW_PADDING_DP)

        return GridView(this).apply {
            numColumns = 2
            horizontalSpacing = padding
            verticalSpacing = padding
            setPadding(padding, padding, padding, padding)
            adapter = CellAdapter(ROW_COUNT * 2) { index -> createCell(index) }
            selector = ColorDrawable(0)
            isVerticalScrollBarEnabled = false
        }
    }

    private fun createViewPager2(): ViewPager2 {
        return ViewPager2(this).apply {
            adapter = PageAdapter()
        }
    }

    private fun createViewPager(): ViewPager {
        return ViewPager(this).apply {
            adapter = object : PagerAdapter() {
                override fun getCount() = PAGE_COUNT

                override fun isViewFromObject(view: View, item: Any) = view === item

                override fun instantiateItem(container: ViewGroup, position: Int): Any {
                    return createPagerPage(position).also { container.addView(it) }
                }

                override fun destroyItem(container: ViewGroup, position: Int, item: Any) {
                    container.removeView(item as View)
                }
            }
        }
    }

    private fun createViewPagerWithRecyclerViews(): ViewPager {
        return ViewPager(this).apply {
            adapter = object : PagerAdapter() {
                override fun getCount() = PAGE_COUNT

                override fun isViewFromObject(view: View, item: Any) = view === item

                override fun instantiateItem(container: ViewGroup, position: Int): Any {
                    return createRecyclerView(0).also { container.addView(it) }
                }

                override fun destroyItem(container: ViewGroup, position: Int, item: Any) {
                    container.removeView(item as View)
                }
            }

            viewPager = this
        }
    }

    private fun createPagerPage(position: Int): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

            for (index in 0 until PAGE_ROW_COUNT)
                addView(createRow(position * PAGE_ROW_COUNT + index))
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

    private fun createColumn(index: Int): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(dpToPx(ROW_HEIGHT_DP), ViewGroup.LayoutParams.MATCH_PARENT)

            val padding = dpToPx(ROW_PADDING_DP)
            setPadding(padding, padding, padding, padding)

            addView(
                View(context).apply {
                    setBackgroundColor(rowColor(index))
                    isSensitive = true
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            )

            addView(View(context), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, padding))

            addView(
                View(context).apply { setBackgroundColor(rowColor(index + 1)) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            )
        }
    }

    /**
     * Cell of a row with two cells, the left one is sensitive.
     */
    private fun createCell(index: Int): View {
        return View(this).apply {
            setBackgroundColor(rowColor(index / 2 + index % 2))
            isSensitive = index % 2 == 0
            layoutParams = AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpToPx(ROW_HEIGHT_DP - 2 * ROW_PADDING_DP))
        }
    }

    /**
     * Every position has its own view, so no view is rebound with other colors.
     */
    private class CellAdapter(private val count: Int, private val createView: (Int) -> View) : BaseAdapter() {

        private val views = HashMap<Int, View>()

        override fun getCount() = count

        override fun getItem(position: Int) = position

        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            return views.getOrPut(position) {
                createView(position).apply {
                    if (layoutParams !is AbsListView.LayoutParams)
                        layoutParams = AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, layoutParams.height)
                }
            }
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
            return object : RecyclerView.ViewHolder(createPagerPage(viewType)) {}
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

        private const val DIALOG_CONTAINER_HEIGHT_DP = 360f

        /**
         * Height of the LazyRow of [StretchCase.COMPOSE_NESTED_LAZY_ROW], which is the first item of the LazyColumn.
         */
        const val NESTED_ROW_HEIGHT_DP = 216f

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
private fun StretchLazyColumn() {
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(count = COMPOSE_ROW_COUNT) { StretchRow(it) }
    }
}

@Composable
private fun StretchScrollColumn() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
    ) {
        repeat(COMPOSE_ROW_COUNT) { StretchRow(it) }
    }
}

/**
 * The LazyColumn scrolls to [scrollTarget] when it is set, so the LazyRow leaves the visible area.
 */
@Composable
private fun StretchNestedLazyRow(scrollTarget: State<Int>) {
    val state = rememberLazyListState()
    val target = scrollTarget.value

    LaunchedEffect(target) {
        if (target > 0)
            state.scrollToItem(target)
    }

    LazyColumn(state = state, modifier = Modifier.fillMaxSize()) {
        item {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(StretchActivity.NESTED_ROW_HEIGHT_DP.dp)
            ) {
                items(count = COMPOSE_ROW_COUNT) { StretchColumn(it) }
            }
        }

        items(count = COMPOSE_ROW_COUNT) { StretchRow(it + 1) }
    }
}

@Composable
private fun StretchColumn(index: Int) {
    Column(
        modifier = Modifier
            .width(72.dp)
            .fillMaxHeight()
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(composeRowColor(index))
                .sessionReplay(isSensitive = true)
        )

        Spacer(modifier = Modifier.height(8.dp))

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(composeRowColor(index + 1))
        )
    }
}

@Composable
private fun StretchRow(index: Int) {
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

private const val COMPOSE_ROW_COUNT = 40
private const val COMPOSE_NESTED_SCROLL_TARGET = COMPOSE_ROW_COUNT / 2

private fun composeRowColor(index: Int): Color {
    return when (index % 5) {
        0 -> Color(0xFFE53935)
        1 -> Color(0xFF1E88E5)
        2 -> Color(0xFF43A047)
        3 -> Color(0xFFFDD835)
        else -> Color(0xFF8E24AA)
    }
}
