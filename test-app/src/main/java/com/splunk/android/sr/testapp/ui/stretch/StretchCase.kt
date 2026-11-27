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

/**
 * Scrolling containers with the stretch overscroll effect used by StretchRecordingTest. They can be opened from the menu too.
 */
enum class StretchCase(val title: String) {

    /**
     * RecyclerView scrolled to the first item.
     */
    RECYCLER_VIEW_START("RecyclerView at the start"),

    /**
     * RecyclerView scrolled to the last item.
     */
    RECYCLER_VIEW_END("RecyclerView at the end"),

    /**
     * RecyclerView scrolled to the middle, so it can be scrolled without reaching an edge.
     */
    RECYCLER_VIEW_MIDDLE("RecyclerView in the middle"),

    NESTED_SCROLL_VIEW("NestedScrollView"),

    /**
     * ViewPager2 on the first page.
     */
    VIEW_PAGER_2("ViewPager2"),

    COMPOSE_LAZY_COLUMN("Compose LazyColumn"),

    /**
     * WebView with a page of the same rows, scrolled to the top.
     */
    WEB_VIEW("WebView")
}
