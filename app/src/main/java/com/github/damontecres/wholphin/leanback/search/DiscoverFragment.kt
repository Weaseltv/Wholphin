package com.github.damontecres.wholphin.leanback.search

import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.doOnPreDraw
import androidx.fragment.app.viewModels
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.widget.control.AppButton
import com.github.damontecres.wholphin.leanback.widget.control.AppTabRow
import com.github.damontecres.wholphin.leanback.widget.control.SearchEditTextBox
import com.github.damontecres.wholphin.leanback.widget.text.TimeDisplayView
import com.github.damontecres.wholphin.ui.discover.DiscoverSearchViewModel
import com.github.damontecres.wholphin.ui.discover.SeerrRequestsViewModel
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.search.CLEAR_WINDOW_MS
import com.github.damontecres.wholphin.ui.search.SearchResult
import com.github.damontecres.wholphin.ui.search.isWholeEdit
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive

/**
 * The Requests page (`DiscoverPage` with `DiscoverSearchPage` and `SeerrRequestsPage`, no-Compose UI). WeaselPlex: one
 * ACTIVITY tab (owner design 2026-11-03); under it the search bar (voice button and field), then the request queue,
 * or the search results while a search runs (a Retry button under the bar when the search failed).
 *
 * Kept from the old page: typing searches Seerr after 300 ms (2 characters at least), the keyboard's Search action and
 * voice search at once; a submitted search moves focus to the results when they arrive (or back to the field when
 * there are none); first focus is the voice button (the field when it is hidden); scrolling the results past their
 * first row hides the tab row, and the search bar then stops short of the clock; BACK on the field stops editing, then
 * moves on. Arriving with a request id (a new request or a notification) focuses that request's row once.
 */
@AndroidEntryPoint
class DiscoverFragment : DestinationFragment() {
    private val searchViewModel: DiscoverSearchViewModel by viewModels()
    private val requestsViewModel: SeerrRequestsViewModel by viewModels()
    private lateinit var voice: VoiceSearch

    // The old page state
    private var query = ""
    private var position = -1
    private var pendingFocusQuery: String? = null
    private var ignoreSubmitRelease = false
    private var focusRequest = 0L
    private var renderedResult: SearchResult = SearchResult.NoQuery
    private var showHeader = true
    private var voiceButtonVisible = true
    private var showClock = true
    private var queueVisibleReported = false
    private var pendingVisibleReport = false
    private var started = false
    private var keptFromMenu = false
    private var clearedQuery = ""
    private var clearedAt = 0L

    private lateinit var tabs: AppTabRow
    private lateinit var header: FocusRestoreRow
    private var voiceButton: AppButton? = null
    private lateinit var field: SearchFieldController
    private lateinit var retry: AppButton
    private lateinit var queueBox: FrameLayout
    private lateinit var queue: RequestsQueueView
    private lateinit var rowsList: PageRowsView
    private lateinit var results: RequestResultRows
    private var endPaddingPx = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        query = searchViewModel.currentQuery
        val prefs = preferences.appPreferences.interfacePreferences
        voiceButtonVisible = prefs.searchPreferences.showVoiceSearchButton
        showClock = prefs.showClock
        voice =
            VoiceSearch(this, searchViewModel.voiceInputManager) { spoken ->
                setQuery(spoken, fromUser = false)
                triggerImmediateSearch(spoken)
            }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val context = requireContext()
        val root =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
            }
        // TabbedPage: the tab row 16dp from the top and above the content, short of the clock when it shows
        tabs =
            AppTabRow(context).apply {
                topContentPaddingDp = 20f
                bottomContentPaddingDp = 20f
                setTabs(listOf(getString(R.string.activity)), 0)
                selectedIndex = 0
                onTabClick = { selectedIndex = 0 }
            }
        root.addView(
            tabs,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(16)
                bottomMargin = context.dp(16)
                marginEnd = if (showClock) context.dp(184) else 0
            },
        )

        endPaddingPx = endPaddingFor(showHeader)
        header =
            FocusRestoreRow(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
                setPaddingRelative(context.dp(16), 0, endPaddingPx, 0)
            }
        if (voice.isAvailable) {
            voiceButton =
                voice.createButton(context).also { button ->
                    header.addView(
                        button,
                        LinearLayout.LayoutParams(context.dp(40), context.dp(40)).apply { marginEnd = context.dp(12) },
                    )
                }
        }
        val box = SearchEditTextBox(context).apply { id = R.id.lb_search_field }
        header.addView(box, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        field = SearchFieldController(box)
        field.setText(query)
        field.onUserQuery = { text ->
            cancelPendingFocus()
            setQuery(text, fromUser = true)
        }
        field.onSubmit = { triggerImmediateSearch(query) }
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        retry =
            AppButton(context).apply {
                setLabel(R.string.retry)
                visibility = View.GONE
                setOnClickListener { triggerImmediateSearch(query) }
            }
        root.addView(
            retry,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(16)
                marginEnd = context.dp(16)
            },
        )

        val content =
            FrameLayout(context).apply {
                clipChildren = false
                clipToPadding = false
            }
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        queueBox =
            FrameLayout(context).apply {
                clipChildren = false
                clipToPadding = false
                setPaddingRelative(context.dp(16), 0, endPaddingPx, 0)
            }
        queue =
            RequestsQueueView(
                context,
                requestsViewModel,
                requireDestination<Destination.Discover>().focusRequestId,
                canTakeFocus = { isTopScreen },
            )
        queueBox.addView(queue, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        content.addView(queueBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        rowsList =
            PageRowsView(context, keepVisible = true).apply {
                id = R.id.lb_search_results
                setPadding(0, context.dp(8), 0, context.dp(16))
            }
        results =
            RequestResultRows(
                this,
                rowsList,
                onClick = { index, item ->
                    position = index
                    searchViewModel.navigationManager.navigateTo(item.destination)
                },
                onRowFocus = ::setShowHeader,
            )
        content.addView(
            rowsList,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).bleedIntoGutters(context),
        )
        return root
    }

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        voice.start(viewLifecycleOwner)
        queue.attach(viewLifecycleOwner)
        renderVoiceButton()

        // Seed the queue synchronously before Frame 1 so cached requests paint immediately
        // without waiting for the background collector or contending with setVisible(true).
        val initialResult = searchViewModel.seerrResults.value
        val showInitialQueue = initialResult == SearchResult.NoQuery && !isHidden
        queue.setQueueVisible(showInitialQueue)
        queue.setQueueState(requestsViewModel.currentQueueSnapshot())

        // Start with the current preferences, then follow changes (the voice button can be hidden in Search)
        searchViewModel.userPreferencesService.flow
            .map { it.appPreferences.interfacePreferences.searchPreferences.showVoiceSearchButton }
            .collectWhileStarted { visible ->
                voiceButtonVisible = visible
                renderVoiceButton()
            }
        searchViewModel.seerrResults.collectWhileStarted { result ->
            render(result)
            renderedResult = result
            focusSubmittedResult()
        }
        requestsViewModel.queueState.collectWhileStarted { state ->
            queue.setQueueState(state)
        }
        launchWhileStarted {
            while (isActive) {
                delay(60_000)
                requestsViewModel.tick()
            }
        }
    }

    internal override fun canReuseFromMenu(): Boolean =
        view != null && query.isEmpty() && queueBox.visibility == View.VISIBLE &&
            requireDestination<Destination.Discover>().focusRequestId == null

    internal override fun onKeptFromMenu() {
        searchViewModel.leavePage()
        cancelPendingFocus()
        voice.stop()
        pendingVisibleReport = false
        keptFromMenu = true
        queue.setQueueVisible(false)
        queue.startOver()
        if (queueVisibleReported) {
            queueVisibleReported = false
            requestsViewModel.requests.setVisible(false)
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        updateQueueVisible()
    }

    override fun onStop() {
        super.onStop()
        started = false
        updateQueueVisible()
    }

    override fun onPause() {
        searchViewModel.leavePage()
        cancelPendingFocus()
        voice.stop()
        super.onPause()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            searchViewModel.leavePage()
            cancelPendingFocus()
            voice.stop()
        } else if (keptFromMenu) {
            // Opened again from the menu: seed it as a new page, before its first frame
            keptFromMenu = false
            requestsViewModel.clearActionError()
            queue.setQueueState(requestsViewModel.currentQueueSnapshot())
        }
        updateQueueVisible()
    }

    override fun onDestroyView() {
        cancelPendingFocus()
        renderedResult = SearchResult.NoQuery
        pendingVisibleReport = false
        voice.release()
        if (queueVisibleReported) {
            queueVisibleReported = false
            requestsViewModel.requests.setVisible(false)
        }
        super.onDestroyView()
    }

    override fun onScreenFocus(restoring: Boolean) {
        if (restoring) {
            super.onScreenFocus(true)
            return
        }
        when {
            // Opened for a request (a new request or a notification): its row, once it is in the queue
            queueBox.visibility == View.VISIBLE && queue.focusPendingRequest() -> Unit

            position >= 0 && results.focusFirst() -> Unit

            voiceButtonVisible && voiceButton?.isShown == true && voiceButton?.requestFocus() == true -> Unit

            else -> field.box.editText.requestFocus()
        }
    }

    override fun onPreviewKeyEvent(event: KeyEvent): Boolean {
        // Even a synchronous result can leave focus here until Leanback lays out the new cards.
        val fresh = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        if (fresh) ignoreSubmitRelease = false
        if (!fresh && (ignoreSubmitRelease || pendingFocusQuery != null)) return false
        if (!field.handleKey(event)) return false
        cancelPendingFocus()
        return true
    }

    override fun onBackPressed(): Boolean {
        if (field.handleBack()) return true
        return results.onBackPressed()
    }

    override fun onPageStyleChanged(style: PageStyle) {
        results.restyle()
    }

    // ---- searching ----

    private fun setQuery(
        value: String,
        fromUser: Boolean,
    ) {
        if (value == query) return
        val whole = fromUser && wholeEdit(value)
        query = value
        if (!fromUser) field.setText(value)
        searchViewModel.search(value, whole = whole)
    }

    private fun wholeEdit(value: String): Boolean {
        val now = SystemClock.uptimeMillis()
        val before = if (query.isEmpty() && now - clearedAt < CLEAR_WINDOW_MS) clearedQuery else query
        if (value.isEmpty()) {
            clearedQuery = query
            clearedAt = now
        }
        val composing =
            field.box.editText.text
                ?.let { BaseInputConnection.getComposingSpanStart(it) >= 0 } ?: return false
        return isWholeEdit(before, value, composing)
    }

    private fun triggerImmediateSearch(searchQuery: String) {
        ignoreSubmitRelease = true
        field.setActive(false)
        cancelPendingFocus()
        pendingFocusQuery = searchQuery.trim().takeIf { it.isNotEmpty() }
        // Start each submitted search on the first poster
        results.startOver()
        searchViewModel.search(searchQuery, immediate = true)
        // An already displayed success causes no new StateFlow emission.
        focusSubmittedResult()
    }

    private fun cancelPendingFocus() {
        pendingFocusQuery = null
        focusRequest++
    }

    private fun focusSubmittedResult() {
        val submitted = pendingFocusQuery ?: return
        val result = renderedResult
        if (result === SearchResult.NoQuery && searchViewModel.seerrResults.value === result) {
            cancelPendingFocus()
            return
        }
        if (submitted != searchViewModel.currentQuery || result !== searchViewModel.seerrResults.value) return
        if (result !is SearchResult.SuccessSeerr && result !is SearchResult.Error) return
        pendingFocusQuery = null
        if (!isTopScreen) return
        if (result is SearchResult.SuccessSeerr && result.items.isNotEmpty()) {
            val request = focusRequest
            results.focusFirst {
                request == focusRequest && isTopScreen && result === searchViewModel.seerrResults.value
            }
        } else {
            field.box.editText.requestFocus()
        }
    }

    // ---- rendering ----

    private fun render(result: SearchResult) {
        if (view == null) return
        retry.visibility = if (result is SearchResult.Error) View.VISIBLE else View.GONE
        if (result !is SearchResult.SuccessSeerr) setShowHeader(true)
        if (result == SearchResult.NoQuery) {
            rowsList.visibility = View.GONE
            if (queueBox.paddingEnd != endPaddingPx) {
                queueBox.setPaddingRelative(queueBox.paddingStart, queueBox.paddingTop, endPaddingPx, queueBox.paddingBottom)
            }
            queueBox.visibility = View.VISIBLE
        } else {
            queueBox.visibility = View.GONE
            rowsList.visibility = View.VISIBLE
            rowsList.setRows(results.bind(result, query))
        }
        updateQueueVisible()
    }

    private fun renderVoiceButton() {
        voiceButton?.visibility = if (voiceButtonVisible) View.VISIBLE else View.GONE
    }

    private fun setShowHeader(show: Boolean) {
        if (show == showHeader) return
        showHeader = show
        tabs.visibility = if (show) View.VISIBLE else View.GONE
        applyEndPadding(endPaddingFor(show))
    }

    /**
     * With the tab row shown, the search bar and the queue run the full content width (16dp); without it the bar
     * moves up beside the clock and stops short of it.
     */
    private fun endPaddingFor(fullWidth: Boolean): Int {
        val context = requireContext()
        return if (fullWidth || !AppTheme.isNeon) context.dp(16) else TimeDisplayView.headerEndPaddingPx(context)
    }

    private fun applyEndPadding(target: Int) {
        if (endPaddingPx == target) return
        endPaddingPx = target
        header.setPaddingRelative(header.paddingStart, header.paddingTop, endPaddingPx, header.paddingBottom)
        if (queueBox.visibility != View.GONE) {
            queueBox.setPaddingRelative(queueBox.paddingStart, queueBox.paddingTop, endPaddingPx, queueBox.paddingBottom)
        }
    }

    /**
     * The queue tells the repository it is on screen (the old `DisposableEffect` of `SeerrRequestsPage`),
     * deferring `setVisible(true)` until pre-draw so Frame 1 renders with zero refresh/SSE contention.
     */
    private fun updateQueueVisible() {
        if (view == null) return
        val visible = queueBox.visibility == View.VISIBLE && !isHidden && started
        queue.setQueueVisible(visible)
        if (visible) {
            if (queueVisibleReported || pendingVisibleReport) return
            pendingVisibleReport = true
            // The minute clock may have stood still while the page was away
            requestsViewModel.tick()
            queue.doOnPreDraw {
                if (!pendingVisibleReport) return@doOnPreDraw
                pendingVisibleReport = false
                if (view != null && queueBox.visibility == View.VISIBLE && !isHidden && started && !queueVisibleReported) {
                    queueVisibleReported = true
                    requestsViewModel.requests.setVisible(true)
                }
            }
        } else {
            pendingVisibleReport = false
            if (queueVisibleReported) {
                queueVisibleReported = false
                requestsViewModel.requests.setVisible(false)
            }
        }
    }
}
