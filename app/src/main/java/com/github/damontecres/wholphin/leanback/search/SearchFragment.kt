package com.github.damontecres.wholphin.leanback.search

import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.os.MessageQueue
import android.os.SystemClock
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.doOnPreDraw
import androidx.fragment.app.viewModels
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.CardDimens
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.applyTextRole
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.widget.card.BannerCardView
import com.github.damontecres.wholphin.leanback.widget.card.CardCallbacks
import com.github.damontecres.wholphin.leanback.widget.card.CardGridCallbacks
import com.github.damontecres.wholphin.leanback.widget.card.CardGridConfig
import com.github.damontecres.wholphin.leanback.widget.card.CardGridView
import com.github.damontecres.wholphin.leanback.widget.card.CardImages
import com.github.damontecres.wholphin.leanback.widget.card.CardPresenter
import com.github.damontecres.wholphin.leanback.widget.card.CardRowAdapter
import com.github.damontecres.wholphin.leanback.widget.card.CardRowStyle
import com.github.damontecres.wholphin.leanback.widget.card.CardRowView
import com.github.damontecres.wholphin.leanback.widget.card.CardViewPool
import com.github.damontecres.wholphin.leanback.widget.card.GridCardView
import com.github.damontecres.wholphin.leanback.widget.card.PersonCardView
import com.github.damontecres.wholphin.leanback.widget.card.PlaceholderRowView
import com.github.damontecres.wholphin.leanback.widget.card.RowTitleView
import com.github.damontecres.wholphin.leanback.widget.card.SeasonCardView
import com.github.damontecres.wholphin.leanback.widget.card.cardPresenter
import com.github.damontecres.wholphin.leanback.widget.control.AppButton
import com.github.damontecres.wholphin.leanback.widget.control.AppTabRow
import com.github.damontecres.wholphin.leanback.widget.control.SearchEditTextBox
import com.github.damontecres.wholphin.leanback.widget.dialog.ContextMenuHelper
import com.github.damontecres.wholphin.leanback.widget.observeGlobalFocusWhileAttached
import com.github.damontecres.wholphin.leanback.widget.text.TimeDisplayView
import com.github.damontecres.wholphin.preferences.AppThemeColors
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.NavTiming
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.detail.CardGridItem
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.search.CLEAR_WINDOW_MS
import com.github.damontecres.wholphin.ui.search.PrimarySearchTypes
import com.github.damontecres.wholphin.ui.search.SearchResult
import com.github.damontecres.wholphin.ui.search.SearchState
import com.github.damontecres.wholphin.ui.search.SearchViewModel
import com.github.damontecres.wholphin.ui.search.failed
import com.github.damontecres.wholphin.ui.search.isWholeEdit
import com.github.damontecres.wholphin.ui.search.searchDelayMs
import com.github.damontecres.wholphin.ui.search.searchSelection
import com.github.damontecres.wholphin.ui.titleStringRes
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import timber.log.Timber

// Focus rows of the old page (SearchPage.kt): the search bar, the tabs, Requests / combined results, then the types
private const val SEARCH_ROW = 0
private const val TAB_ROW = SEARCH_ROW + 1
private const val SEERR_ROW = TAB_ROW + 1
private const val COMBINED_ROW = SEERR_ROW
private const val RESULTS_START = SEERR_ROW + 1

/**
 * The Search page (`SearchPage`, no-Compose UI): the search bar (voice button, field, View options), on WeaselTV the
 * primary type switches, the Library / Requests tabs (combined results with Seerr), and the results: a row per type
 * for the library or a combined library grid, plus separate request rows for movies and series.
 *
 * Typing waits for a short pause (shorter for a paste or a whole-text replacement), the keyboard's Search action
 * and voice search run at once. BACK on the field stops editing, then moves on.
 * long press on a library card opens the context menu; scrolling the combined grid past its first row hides the type
 * switches and tabs.
 */
@AndroidEntryPoint
class SearchFragment : DestinationFragment() {
    private val viewModel: SearchViewModel by viewModels()
    private lateinit var voice: VoiceSearch
    private val contextMenu by lazy { ContextMenuHelper(this, viewModel) { preferences } }

    // The old page state
    private var query = ""
    private var searchClicked = false
    private var immediateSearchQuery: String? = null
    private var selectedTab = 0
    private var showHeader = true
    private var combinedMode = false
    private var voiceButtonVisible = true
    private var debounceJob: Job? = null
    private var epoch: Long? = null
    private var renderedEdit = -1L
    private var timedEdit = -1L
    private var timedEmpty = -1L
    private var timedFeedbackTrace: Long? = null
    private var inputNanos = 0L
    private var clearedQuery = ""
    private var clearedAt = 0L
    private var pendingFocus = 0L
    private var tabsKey: Pair<Boolean, Boolean>? = null
    private var shownTabTitles: List<String>? = null

    // Views
    private lateinit var root: LinearLayout
    private lateinit var header: FocusRestoreRow
    private var voiceButton: AppButton? = null
    private lateinit var field: SearchFieldController
    private lateinit var viewOptionsButton: AppButton
    private var typeToggles: SearchTypeToggleRow? = null
    private lateinit var tabs: AppTabRow
    private lateinit var failedBar: LinearLayout
    private lateinit var content: FrameLayout
    private lateinit var rowsList: PageRowsView
    private lateinit var libraryResults: CombinedResultsView<BaseItem>
    private lateinit var requestRows: RequestResultRows
    private val typeRows = HashMap<BaseItemKind, ResultRow<BaseItem>>()
    private val posterRowPool = CardViewPool()
    private val warmPosterCards = ArrayDeque<SeasonCardView>()
    private val warmGridCards = ArrayDeque<GridCardView>()
    private var cardWarmupHandler: MessageQueue.IdleHandler? = null
    private var lastRenderedState: SearchState? = null
    private var lastRenderedSeerrActive = false
    private var lastRenderedQuery: String? = null
    private var lastRenderedTab = -1
    private var lastRenderedShowHeader = true
    private var lastRenderedCombined = false
    private var lastRenderedVoiceVisible = true
    private var lastRenderedPageStyle: PageStyle? = null
    private var lastRenderedTheme: AppThemeColors? = null
    private var lastTogglePossible: List<BaseItemKind>? = null
    private var lastToggleExcluded: List<BaseItemKind>? = null
    private var noResultsRow: PlaceholderRowView? = null

    private var viewOptionsDialog: SearchViewOptionsDialog? = null
    private var typeDialog: SearchTypeOptionsDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        query = requireDestination<Destination.Search>().query
        epoch = viewModel.state.value.epoch
        val prefs = preferences.appPreferences.interfacePreferences.searchPreferences
        combinedMode = prefs.combinedSearchResults
        voiceButtonVisible = prefs.showVoiceSearchButton
        voice =
            VoiceSearch(this, viewModel.voiceInputManager) { spoken ->
                val changed = spoken != query
                setQuery(spoken, fromUser = false)
                triggerImmediateSearch(spoken)
                // The old `searchClicked` was remembered per query: a new spoken query started it over as false
                if (changed) searchClicked = false
            }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val context = requireContext()
        val neon = AppTheme.isNeon
        root =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
            }

        // Search bar: 16dp in, 16dp from the top, ending short of the clock on WeaselTV
        header =
            FocusRestoreRow(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
                setPaddingRelative(
                    context.dp(16),
                    context.dp(16),
                    if (neon) TimeDisplayView.headerEndPaddingPx(context) else context.dp(16),
                    0,
                )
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
        header.defaultFocus = box.editText
        field.setText(query)
        field.onUserQuery = { setQuery(it, fromUser = true) }
        field.onSubmit = { triggerImmediateSearch(query) }
        viewOptionsButton =
            expandableFaButton(context, R.string.view_options, R.string.fa_sliders).apply {
                id = R.id.lb_search_view_options
                setOnClickListener { showViewOptions() }
            }
        header.addView(
            viewOptionsButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(12)
            },
        )
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        if (neon) {
            typeToggles =
                SearchTypeToggleRow(context, viewModel::onClickExcludeSearchableType).also {
                    root.addView(it, spacedParams(context))
                }
        }
        tabs =
            AppTabRow(context).apply {
                visibility = View.GONE
                onTabClick = { index -> onTabClick(index) }
            }
        root.addView(
            tabs,
            spacedParams(context).apply {
                marginStart = context.dp(16)
                marginEnd = context.dp(16)
            },
        )

        failedBar =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
                visibility = View.GONE
                addView(
                    AppButton(context).apply {
                        id = R.id.lb_search_retry
                        setLabel(R.string.retry)
                        setOnClickListener {
                            // The button goes away while searching
                            field.box.editText.requestFocus()
                            viewModel.retryFailed()
                        }
                    },
                )
                addView(
                    TextView(context).apply {
                        applyTextRole(TextRole.BODY_MEDIUM)
                        setTextColor(AppTheme.palette.onSurface)
                        setText(R.string.search_partial_error)
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = context.dp(12) },
                )
            }
        root.addView(
            failedBar,
            spacedParams(context).apply {
                marginStart = context.dp(16)
                marginEnd = context.dp(16)
            },
        )

        content =
            FrameLayout(context).apply {
                clipChildren = false
                clipToPadding = false
            }
        root.addView(
            content,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = context.dp(12) },
        )
        rowsList =
            PageRowsView(context, keepVisible = false).apply {
                id = R.id.lb_search_results
                setPadding(0, context.dp(8), 0, context.dp(44))
            }
        content.addView(
            rowsList,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).bleedIntoGutters(context),
        )
        libraryResults =
            CombinedResultsView(
                context,
                pageStyle = { pageStyle },
                preserveSelection = PerfFeatures.search,
                presenter =
                    cardPresenter<BaseItem, GridCardView>(
                        { ctx -> warmGridCards.removeFirstOrNull() ?: GridCardView(ctx) },
                    ) { card, item, _, w ->
                        card.bind(item, pageStyle, w)
                    },
                callbacks =
                    CardGridCallbacks(
                        onClick = { index, item ->
                            if (viewModel.isCurrent(renderedEdit)) {
                                setPosition(RowColumn(COMBINED_ROW, index))
                                onClickItem(item)
                            }
                        },
                        onLongClick = { index, item -> onLongClickItem(COMBINED_ROW, index, item) },
                        onClickPlay = { index, item ->
                            if (viewModel.isCurrent(renderedEdit)) {
                                setPosition(RowColumn(COMBINED_ROW, index))
                                viewModel.navigationManager.navigateTo(Destination.Playback(item))
                            }
                        },
                        onPosition = { columns, index -> onGridPosition(columns, index) },
                    ),
            )
        requestRows =
            RequestResultRows(
                this,
                rowsList,
                onClick = { index, item ->
                    if (viewModel.isCurrent(renderedEdit)) {
                        setPosition(RowColumn(SEERR_ROW, index))
                        viewModel.navigationManager.navigateTo(item.destination)
                    }
                },
            )
        content.addView(
            libraryResults.view,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        return root
    }

    private fun spacedParams(context: Context) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(12)
        }

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        voice.start(viewLifecycleOwner)
        view.observeGlobalFocusWhileAttached { _, newFocus ->
            if (PerfFeatures.search) {
                if (newFocus !== field.box.editText) cancelPendingFocus()
                if (newFocus != null && isDescendant(newFocus, header)) setPosition(RowColumn(SEARCH_ROW, 0))
            }
            if (newFocus != null && isDescendant(newFocus, tabs)) setPosition(RowColumn(TAB_ROW, 0))
        }

        // Start with the current preferences, then follow changes from View options
        viewModel.userPreferencesService.flow
            .map { it.appPreferences.interfacePreferences.searchPreferences }
            .collectWhileStarted { prefs ->
                val combinedChanged = prefs.combinedSearchResults != combinedMode
                combinedMode = prefs.combinedSearchResults
                voiceButtonVisible = prefs.showVoiceSearchButton
                viewOptionsDialog?.update(combinedMode, voiceButtonVisible)
                if (combinedChanged) {
                    cancelCardWarmup()
                    if (PerfFeatures.search) {
                        debounceJob?.cancel()
                        cancelPendingFocus()
                        showHeader = true
                        selectedTab = 0
                        viewModel.search(query, combinedMode)
                    } else {
                        restartDebounce()
                    }
                }
                render()
            }

        fun onSearchState(
            snapshot: SearchState,
            active: Boolean,
        ) {
            val state = if (PerfFeatures.search) viewModel.state.value else snapshot
            if (PerfFeatures.search && state.epoch != epoch) {
                epoch = state.epoch
                debounceJob?.cancel()
                cancelPendingFocus()
                cancelCardWarmup()
                query = ""
                field.setText("")
                showHeader = true
            }
            typeDialog?.update(state.excludedSearchableTypes, state.discoverEnabled)
            render(state, active)
            autoFocusResults(state, active)
        }
        viewModel.state.collectWhileStarted { snapshot ->
            onSearchState(snapshot, viewModel.seerrActive.value)
        }
        viewModel.seerrActive.drop(1).collectWhileStarted { active ->
            onSearchState(viewModel.state.value, active)
        }
        if (query.isNotBlank()) {
            inputNanos = NavTiming.nanoTime()
            PerfTrace.stage("search_input")
        }
        restartDebounce()
    }

    override fun onDestroyView() {
        cancelCardWarmup()
        warmPosterCards.clear()
        warmGridCards.clear()
        posterRowPool.clear()
        lastRenderedState = null
        lastTogglePossible = null
        lastToggleExcluded = null
        cancelPendingFocus()
        debounceJob?.cancel()
        typeRows.clear()
        noResultsRow = null
        shownTabTitles = null
        voice.release()
        viewOptionsDialog?.dismiss()
        typeDialog?.dismiss()
        viewOptionsDialog = null
        typeDialog = null
        super.onDestroyView()
    }

    override fun onPause() {
        cancelCardWarmup()
        cancelPendingFocus()
        voice.stop()
        super.onPause()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            cancelCardWarmup()
            cancelPendingFocus()
            voice.stop()
        }
    }

    override fun onScreenFocus(restoring: Boolean) {
        if (restoring) {
            super.onScreenFocus(true)
            return
        }
        // The old page focused its saved row on open: the search bar (its field) at first
        if (!focusRow(viewModel.position.value.row)) field.box.editText.requestFocus()
    }

    override fun onPreviewKeyEvent(event: KeyEvent): Boolean = field.handleKey(event)

    override fun onBackPressed(): Boolean {
        cancelPendingFocus()
        if (field.handleBack()) return true
        if (libraryResults.view.visibility == View.VISIBLE && libraryResults.grid.hasFocus()) return libraryResults.grid.onBackPressed()
        return requestRows.onBackPressed()
    }

    override fun onPageStyleChanged(style: PageStyle) {
        cancelCardWarmup()
        warmPosterCards.clear()
        warmGridCards.clear()
        lastRenderedState = null
        lastTogglePossible = null
        lastToggleExcluded = null
        typeRows.values.forEach { it.restyle() }
        requestRows.restyle()
        libraryResults.grid.refresh()
    }

    // ---- query and searching ----

    private fun setQuery(
        value: String,
        fromUser: Boolean,
    ) {
        if (value == query) return
        inputNanos = NavTiming.nanoTime()
        if (PerfFeatures.benchmark) PerfTrace.stage("search_input") else PerfTrace.begin("search_input")
        cancelPendingFocus()
        val whole = fromUser && wholeEdit(value)
        query = value
        if (!fromUser) field.setText(value)
        // `searchClicked` was remembered per query
        searchClicked = false
        restartDebounce(whole)
        render()
    }

    /**
     * [isWholeEdit] for a change the user made. A field emptied moments ago is compared with the text it held,
     * so an input method or remote that clears the field before writing each key still counts as typing.
     */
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

    /** The old `LaunchedEffect(query, combinedMode)`: search shortly after the last change, unless already searched */
    private fun restartDebounce(whole: Boolean = false) {
        debounceJob?.cancel()
        if (view == null) return
        if (!PerfFeatures.search && immediateSearchQuery == query) {
            immediateSearchQuery = null
            return
        }
        val q = query
        viewModel.editing(q)
        if (q.isBlank()) return
        val combined = combinedMode
        val owner = epoch
        debounceJob =
            launchWhileStarted {
                if (PerfFeatures.search) {
                    viewModel.typed(q, combined, whole) {
                        q == query && combined == combinedMode && owner == viewModel.state.value.epoch
                    }
                } else {
                    delay(searchDelayMs(q))
                    viewModel.search(q, combined)
                }
            }
    }

    private fun triggerImmediateSearch(searchQuery: String) {
        if (PerfFeatures.search) {
            debounceJob?.cancel()
            cancelPendingFocus()
        } else {
            immediateSearchQuery = searchQuery
        }
        searchClicked = true
        viewModel.search(searchQuery, combinedMode)
        if (PerfFeatures.search) autoFocusResults(viewModel.state.value, viewModel.seerrActive.value)
    }

    private fun setPosition(position: RowColumn) {
        Timber.v("pos=%s", position)
        viewModel.position.value = position
    }

    private fun onClickItem(item: BaseItem) {
        if (!viewModel.isCurrent(renderedEdit)) return
        Timber.v("Clicked %s, type=%s", item.id, item.type)
        viewModel.navigationManager.navigateTo(item.destination())
    }

    private fun onLongClickItem(
        rowIndex: Int,
        index: Int,
        item: BaseItem,
    ) {
        if (!viewModel.isCurrent(renderedEdit)) return
        setPosition(RowColumn(rowIndex, index))
        contextMenu.showContextMenu(index, item, view?.findFocus())
    }

    private fun onGridPosition(
        columns: Int,
        index: Int,
    ) {
        val show = index < columns
        if (show != showHeader) {
            showHeader = show
            render()
        }
    }

    private fun onTabClick(index: Int) {
        selectedTab = index
        setPosition(RowColumn(if (index == 0) COMBINED_ROW else SEERR_ROW, 0))
        render()
    }

    // ---- rendering ----

    private fun render() {
        render(viewModel.state.value, viewModel.seerrActive.value)
    }

    private fun render(
        state: SearchState,
        seerrActive: Boolean,
    ) {
        if (view == null) return
        val currentPageStyle = pageStyle
        val currentTheme = AppTheme.theme
        if (PerfFeatures.search &&
            lastRenderedState === state &&
            lastRenderedSeerrActive == seerrActive &&
            lastRenderedQuery == query &&
            lastRenderedTab == selectedTab &&
            lastRenderedShowHeader == showHeader &&
            lastRenderedCombined == combinedMode &&
            lastRenderedVoiceVisible == voiceButtonVisible &&
            lastRenderedPageStyle == currentPageStyle &&
            lastRenderedTheme == currentTheme
        ) {
            return
        }
        val styleChanged = lastRenderedPageStyle != currentPageStyle || lastRenderedTheme != currentTheme
        if (PerfFeatures.search && renderedEdit != state.edit) {
            libraryResults.startOver()
            requestRows.startOver()
            showHeader = true
        }
        renderedEdit = state.edit
        // The selected tab started over when Seerr or Requests search was switched on or off, and with no query
        val key = seerrActive to state.discoverEnabled
        if (key != tabsKey) {
            tabsKey = key
            selectedTab = 0
        }
        if (!seerrActive || query.isBlank()) selectedTab = 0

        lastRenderedState = state
        lastRenderedSeerrActive = seerrActive
        lastRenderedQuery = query
        lastRenderedTab = selectedTab
        lastRenderedShowHeader = showHeader
        lastRenderedCombined = combinedMode
        lastRenderedVoiceVisible = voiceButtonVisible
        lastRenderedPageStyle = currentPageStyle
        lastRenderedTheme = currentTheme

        voiceButton?.visibility = if (voiceButtonVisible) View.VISIBLE else View.GONE
        typeToggles?.let { row ->
            row.visibility = if (showHeader) View.VISIBLE else View.GONE
            if (styleChanged ||
                lastTogglePossible != state.possibleSearchableTypes ||
                lastToggleExcluded != state.excludedSearchableTypes
            ) {
                lastTogglePossible = state.possibleSearchableTypes
                lastToggleExcluded = state.excludedSearchableTypes
                row.bind(state.possibleSearchableTypes, state.excludedSearchableTypes)
            }
        }
        val discoverShown = seerrActive && state.discoverEnabled
        val tabTitles =
            buildList {
                add(getString(R.string.library))
                if (discoverShown) add(getString(R.string.discover))
            }
        if (shownTabTitles != tabTitles) {
            shownTabTitles = tabTitles
            tabs.setTabs(tabTitles, selectedTab)
        } else if (tabs.selectedIndex != selectedTab) {
            tabs.selectedIndex = selectedTab
        }
        val showTabs = discoverShown && query.isNotBlank() && showHeader && combinedMode
        tabs.visibility = if (showTabs) View.VISIBLE else View.GONE

        val isLibraryTab = selectedTab == 0
        val libraryFailed = if (combinedMode) state.combinedResults.failed else state.results.values.any { it.failed }
        failedBar.visibility = if (isLibraryTab && showHeader && query.isNotBlank() && libraryFailed) View.VISIBLE else View.GONE
        val showLibraryGrid = isLibraryTab && combinedMode
        rowsList.visibility = if (showLibraryGrid) View.GONE else View.VISIBLE
        libraryResults.view.visibility = if (showLibraryGrid) View.VISIBLE else View.GONE
        when {
            showLibraryGrid -> libraryResults.bind(state.combinedResults, query)
            combinedMode -> rowsList.setRows(requestRows.bind(state.seerrResults, query))
            else -> renderRows(state, discoverShown)
        }
        if (isLibraryTab && query.isNotBlank()) {
            val searching =
                if (combinedMode) {
                    state.combinedResults === SearchResult.Searching
                } else {
                    state.results.values.any { it === SearchResult.Searching }
                }
            if (searching) scheduleCardWarmup(combinedMode) else cancelCardWarmup()
            traceLibraryResult(state)
        } else {
            cancelCardWarmup()
        }
    }

    private fun renderRows(
        state: SearchState,
        discoverShown: Boolean,
    ) {
        val context = requireContext()
        val shown = mutableListOf<View>()
        state.includedSearchableTypes.forEachIndexed { index, type ->
            val row =
                typeRows.getOrPut(type) {
                    val sharedPool =
                        if (PerfFeatures.search && type != BaseItemKind.EPISODE && type != BaseItemKind.PERSON) {
                            posterRowPool
                        } else {
                            null
                        }
                    ResultRow(context, RESULTS_START + index, typeRowPresenter(type), sharedPool).apply {
                        callbacks =
                            CardCallbacks(
                                onClick = { i, item ->
                                    setPosition(RowColumn(rowIndex, i))
                                    onClickItem(item)
                                },
                                onLongClick = { i, item -> onLongClickItem(rowIndex, i, item) },
                            )
                    }
                }
            row.rowIndex = RESULTS_START + index
            val result = state.results[type] ?: SearchResult.Searching
            if (row.bind(getString(type.titleStringRes), result)) shown += row.view
        }
        if (discoverShown) shown += requestRows.bind(state.seerrResults, query, standalone = false)
        // Every row came back empty: say so instead of leaving the page blank
        val allEmpty =
            shown.isEmpty() &&
                query.isNotBlank() &&
                (state.includedSearchableTypes.isNotEmpty() || (PerfFeatures.search && state.possibleSearchableTypes.isNotEmpty())) &&
                state.includedSearchableTypes.all { state.results[it] is SearchResult.Success }
        if (allEmpty) {
            val row = noResultsRow ?: PlaceholderRowView(context).also { noResultsRow = it }
            row.bind(
                getString(R.string.results),
                context.noResultsText(query, pageStyle.sectionAccent),
                pageStyle.sectionAccent,
                focusableRow = false,
                insetStartPx = context.gutterStartPx() + context.dp(16),
                insetEndPx = context.gutterEndPx() + context.dp(16),
            )
            shown += row
        }
        val focused = if (PerfFeatures.search && rowsList.hasFocus()) rowsList.rows.firstOrNull { it.hasFocus() } else null
        rowsList.setRows(shown)
        if (focused != null) {
            val index = shown.indexOf(focused)
            if (index >= 0 && rowsList.selectedPosition != index) rowsList.selectedPosition = index
        }
    }

    /** `SearchPageCard`: episodes as titled banner cards, people as person cards, the rest as 2:3 posters */
    private fun typeRowPresenter(type: BaseItemKind): CardPresenter<BaseItem> =
        when (type) {
            BaseItemKind.EPISODE -> {
                cardPresenter<BaseItem, BannerCardView>(::BannerCardView, ::cardKey) { card, item, _, _ ->
                    card.bind(
                        item,
                        pageStyle,
                        cardHeightDp = CardDimens.HEIGHT_EPISODE_DP.toFloat(),
                        useSeriesForPrimary = item?.useSeriesForPrimary ?: true,
                        withTitle = true,
                        title = item?.cardTitle,
                        subtitle = item?.cardSubtitle,
                    )
                    // `Modifier.padding(horizontal = 8.dp)` around each episode card
                    (card.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                        val side = card.context.dp(8)
                        if (lp.marginStart != side) {
                            lp.marginStart = side
                            lp.marginEnd = side
                            card.layoutParams = lp
                        }
                    }
                }
            }

            BaseItemKind.PERSON -> {
                cardPresenter<BaseItem, PersonCardView>(::PersonCardView, ::cardKey) { card, item, _, _ ->
                    val url = item?.let { CardImages.imageUrlService(card.context).getItemImageUrl(it, ImageType.PRIMARY) }
                    card.bind(item?.name ?: "", null, url, item?.favorite ?: false, pageStyle)
                }
            }

            else -> {
                cardPresenter<BaseItem, SeasonCardView>(
                    { ctx -> warmPosterCards.removeFirstOrNull() ?: SeasonCardView(ctx) },
                    ::cardKey,
                ) { card, item, _, _ ->
                    card.bind(item, pageStyle, imageHeightDp = CardDimens.HEIGHT_2X3_DP.toFloat(), showImageOverlay = true)
                }
            }
        }

    private fun cardKey(
        item: BaseItem?,
        position: Int,
    ): Any = if (PerfFeatures.search) item?.id ?: position else position

    /** A bound list may still be off screen or waiting for layout. Time the first visible real card. */
    private fun traceLibraryResult(state: SearchState) {
        val trace = state.trace
        if (trace == null || query.isBlank()) return
        val results = if (combinedMode) listOf(state.combinedResults) else state.results.values
        if (timedFeedbackTrace != trace && results.any { it === SearchResult.Searching }) {
            timedFeedbackTrace = trace
            PerfTrace.stage("search_feedback", trace)
        }
        if (timedEdit == state.edit) return
        if (results.none { it is SearchResult.Success && it.items.isNotEmpty() }) {
            if (timedEmpty != state.edit && results.isNotEmpty() && results.all { it is SearchResult.Success && !it.awaitingIndex }) {
                timedEmpty = state.edit
                PerfTrace.stage("search_empty", trace)
            }
            return
        }
        PerfTrace.stage("search_bound", trace)
        root.doOnPreDraw { page ->
            if (view !== page || !isTopScreen || selectedTab != 0 || timedEdit == state.edit ||
                state.edit != renderedEdit || !viewModel.isCurrent(state.edit)
            ) {
                return@doOnPreDraw
            }
            val visible =
                if (combinedMode) {
                    libraryResults.showsGrid && libraryResults.grid.grid.hasVisibleCard()
                } else {
                    state.includedSearchableTypes.any { typeRows[it]?.hasVisibleCard() == true }
                }
            if (visible) {
                timedEdit = state.edit
                PerfTrace.stage("search_result", state.trace)
                if (inputNanos != 0L) {
                    Timber.i(
                        "Nav timing: Search input to first visible library match %d ms",
                        (NavTiming.nanoTime() - inputNanos) / 1_000_000,
                    )
                }
            }
        }
    }

    private fun ViewGroup.hasVisibleCard(): Boolean {
        if (!isShown) return false
        val rect = Rect()
        return (0 until childCount).any { i ->
            val child = getChildAt(i)
            child.hasFocusable() && child.getGlobalVisibleRect(rect)
        }
    }

    // ---- focus ----

    private fun cancelPendingFocus() {
        if (PerfFeatures.search) {
            pendingFocus++
            searchClicked = false
        }
    }

    /** Only an explicit submit from the field can move focus. Ignore subsequent merges and stale layout callbacks. */
    private fun focusSubmittedMatch(state: SearchState) {
        if (!searchClicked || !field.box.editText.isFocused || !isTopScreen) return
        val tab = selectedTab
        val combined = combinedMode
        val type = state.includedSearchableTypes.firstOrNull { state.results[it].hasMatches() }
        when {
            combined && tab == 0 && !state.combinedResults.hasMatches() -> return

            combined && tab != 0 && !state.seerrResults.hasMatches() -> return

            !combined && type == null &&
                (!state.seerrResults.hasMatches() || state.results.values.any { it == SearchResult.Searching }) -> return
        }
        val request = ++pendingFocus
        searchClicked = false
        root.doOnPreDraw { page ->
            fun current() =
                request == pendingFocus && view === page && isTopScreen && page.hasWindowFocus() && field.box.editText.isFocused &&
                    combined == combinedMode && selectedTab == tab && renderedEdit == state.edit && viewModel.isCurrent(state.edit)
            if (!current()) return@doOnPreDraw
            when {
                combined && tab == 0 -> {
                    if (libraryResults.showsGrid) libraryResults.grid.grid.requestFocus()
                }

                !combined && type != null -> {
                    typeRows[type]?.focus(rowsList, ::current)
                }

                else -> {
                    requestRows.focusFirst(::current)
                }
            }
        }
        root.invalidate()
    }

    private fun SearchResult?.hasMatches() =
        when (this) {
            is SearchResult.Success -> items.isNotEmpty()
            is SearchResult.SuccessSeerr -> items.isNotEmpty()
            else -> false
        }

    /**
     * The old effect after a submitted search: once the first section with results has no searching section before it,
     * focus its row. Kept as it was, including that a row-per-type page passes the section's index as the focus row
     * (0 is the search bar, 2 the Requests row), so the field usually keeps focus there.
     */
    private fun autoFocusResults(
        state: SearchState,
        seerrActive: Boolean,
    ) {
        if (PerfFeatures.search) {
            focusSubmittedMatch(state)
            return
        }
        if (!searchClicked || viewModel.position.value.row > TAB_ROW || !isTopScreen) return
        val isLibraryTab = selectedTab == 0
        val results =
            if (isLibraryTab) {
                if (combinedMode) listOf(state.combinedResults) else state.includedSearchableTypes.map { state.results[it] }
            } else {
                listOf(state.seerrResults)
            }
        val firstSuccess = results.indexOfFirst { it is SearchResult.Success || it is SearchResult.SuccessSeerr }
        if (firstSuccess < 0) return
        if (results.subList(0, firstSuccess).any { it is SearchResult.Searching }) return
        val target =
            if (isLibraryTab) {
                if (combinedMode) COMBINED_ROW else firstSuccess
            } else {
                SEERR_ROW
            }
        // Let the rows settle into the list before moving focus
        root.post { if (isTopScreen) focusRow(target) }
        Timber.v("seerrActive=%s target=%s", seerrActive, target)
    }

    /** Focus one of the old page's focus rows, if it is showing; true when focus moved */
    private fun focusRow(row: Int): Boolean {
        val isLibraryTab = selectedTab == 0
        return when {
            row == SEARCH_ROW -> {
                field.box.editText.requestFocus()
            }

            row == TAB_ROW -> {
                tabs.visibility == View.VISIBLE && tabs.requestFocus()
            }

            combinedMode && isLibraryTab && row == COMBINED_ROW -> {
                libraryResults.view.visibility == View.VISIBLE && libraryResults.grid.grid.requestFocus()
            }

            row == SEERR_ROW -> {
                requestRows.focusFirst()
            }

            !combinedMode && row >= RESULTS_START -> {
                val type =
                    viewModel.state.value.includedSearchableTypes
                        .getOrNull(row - RESULTS_START)
                type?.let { typeRows[it] }?.focus(rowsList) == true
            }

            else -> {
                false
            }
        }
    }

    private fun isDescendant(
        view: View,
        ancestor: View,
    ): Boolean {
        var v: View? = view
        while (v != null) {
            if (v === ancestor) return true
            v = v.parent as? View
        }
        return false
    }

    // ---- dialogs ----

    private fun showViewOptions() {
        if (viewOptionsDialog?.isShowing == true) return
        viewOptionsDialog =
            SearchViewOptionsDialog(
                requireContext(),
                opener = viewOptionsButton,
                combinedResults = combinedMode,
                voiceSearchButtonVisible = voiceButtonVisible,
                onCombinedResultsChange = viewModel::setCombinedResults,
                onVoiceSearchButtonVisibleChange = viewModel::setVoiceSearchButtonVisible,
                onClickFilterTypes = { showTypeOptions() },
            ).apply {
                onDismissRequest = { viewOptionsDialog = null }
                show()
            }
    }

    private fun showTypeOptions() {
        if (typeDialog?.isShowing == true) return
        val state = viewModel.state.value
        val seerrActive = viewModel.seerrActive.value
        typeDialog =
            SearchTypeOptionsDialog(
                requireContext(),
                opener = viewOptionsButton,
                pageStyle = pageStyle,
                searchableTypes =
                    if (AppTheme.isNeon) {
                        state.possibleSearchableTypes.filterNot { it in PrimarySearchTypes }
                    } else {
                        state.possibleSearchableTypes
                    },
                excludedSearchableTypes = state.excludedSearchableTypes,
                discoverAvailable = seerrActive,
                discoverEnabled = state.discoverEnabled,
                onClick = viewModel::onClickExcludeSearchableType,
                onClickDiscover = viewModel::onClickExcludeDiscover,
            ).apply {
                onDismissRequest = { typeDialog = null }
                show()
            }
    }

    private fun scheduleCardWarmup(combined: Boolean) {
        if (!PerfFeatures.search || cardWarmupHandler != null || view == null) return
        val ctx = context ?: return
        val target = if (combined) WARM_GRID_CARDS else WARM_POSTER_CARDS
        val current = if (combined) warmGridCards.size else warmPosterCards.size
        if (current >= target) return
        val handler =
            MessageQueue.IdleHandler {
                val host = view
                if (host == null || !isAdded || isHidden) {
                    cardWarmupHandler = null
                    return@IdleHandler false
                }
                val prepareBadge = PerfFeatures.cards && AppTheme.isNeon && !pageStyle.hidePosterTypeBadge
                val more =
                    if (combined) {
                        repeat(WARM_CARDS_PER_IDLE) {
                            if (warmGridCards.size < WARM_GRID_CARDS) {
                                val card = GridCardView(ctx)
                                if (prepareBadge) card.image.prepareTypeBadge()
                                warmGridCards.addLast(card)
                            }
                        }
                        warmGridCards.size < WARM_GRID_CARDS
                    } else {
                        repeat(WARM_CARDS_PER_IDLE) {
                            if (warmPosterCards.size < WARM_POSTER_CARDS) {
                                val card = SeasonCardView(ctx)
                                if (prepareBadge) card.image.prepareTypeBadge()
                                warmPosterCards.addLast(card)
                            }
                        }
                        warmPosterCards.size < WARM_POSTER_CARDS
                    }
                if (!more) cardWarmupHandler = null
                more
            }
        cardWarmupHandler = handler
        Looper.myQueue().addIdleHandler(handler)
    }

    private fun cancelCardWarmup() {
        cardWarmupHandler?.let {
            Looper.myQueue().removeIdleHandler(it)
            cardWarmupHandler = null
        }
    }

    // ---- result views ----

    /**
     * One results row (`SearchRowResult`): "Searching…" or the error under the row title, or the cards; nothing
     * without a query or results. One adapter for the row's life, so its scroll and focus survive updates.
     */
    private inner class ResultRow<T : CardGridItem>(
        context: Context,
        var rowIndex: Int,
        presenter: CardPresenter<T>,
        pool: CardViewPool? = null,
    ) {
        val view = FrameLayout(context).apply { clipChildren = false }
        private val placeholder = PlaceholderRowView(context)
        private val cards = CardRowView(context)
        private val adapter = CardRowAdapter(presenter)
        private var lastWasCards = false
        private var lastResult: SearchResult? = null
        private var lastStyle: CardRowStyle? = null
        private var lastPageStyle = pageStyle
        private var lastTheme = AppTheme.theme
        private var setupTitle: String? = null
        private var setupStyle: CardRowStyle? = null
        private var setupPageStyle: PageStyle? = null
        private var setupTheme: AppThemeColors? = null
        private var title = ""
        var callbacks: CardCallbacks<T>
            get() = adapter.callbacks
            set(value) {
                adapter.callbacks = value
            }

        init {
            if (pool != null) cards.strip.setRecycledViewPool(pool)
            view.addView(placeholder, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            view.addView(cards, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        private fun ensureCardsSetup(
            title: String,
            style: CardRowStyle,
        ) {
            if (setupTitle != title || setupStyle != style || setupPageStyle != pageStyle || setupTheme != AppTheme.theme) {
                cards.setup(title, pageStyle.sectionAccent, pageStyle, style)
                setupTitle = title
                setupStyle = style
                setupPageStyle = pageStyle
                setupTheme = AppTheme.theme
            }
            if (cards.strip.adapter == null) cards.strip.adapter = adapter
        }

        private fun style(): CardRowStyle =
            CardRowStyle(
                contentInsetStartPx = view.context.gutterStartPx() + view.context.dp(16),
                contentInsetEndPx = view.context.gutterEndPx() + view.context.dp(16),
            )

        /** @return whether the row shows */
        @Suppress("UNCHECKED_CAST")
        fun bind(
            title: String,
            result: SearchResult,
        ): Boolean {
            val style = style()
            // Other sections publish independently. Updating the same "Searching…" view
            // rewrites its text, typography and margins during the first result's layout.
            if (PerfFeatures.search && lastResult === result && this.title == title &&
                (lastWasCards || result === SearchResult.Searching) &&
                lastStyle == style && lastPageStyle == pageStyle && lastTheme == AppTheme.theme
            ) {
                return true
            }
            lastResult = result
            this.title = title
            lastStyle = style
            lastPageStyle = pageStyle
            lastTheme = AppTheme.theme

            fun message(
                text: String,
                error: Boolean,
            ): Boolean {
                lastWasCards = false
                cards.visibility = View.GONE
                if (PerfFeatures.search && !error) ensureCardsSetup(title, style)
                placeholder.visibility = View.VISIBLE
                placeholder.bind(
                    title,
                    text,
                    pageStyle.sectionAccent,
                    isError = error,
                    focusableRow = false,
                    insetStartPx = style.contentInsetStartPx,
                    insetEndPx = style.contentInsetEndPx,
                )
                return true
            }

            fun showCards(items: List<T?>): Boolean {
                if (items.isEmpty()) return false
                placeholder.visibility = View.GONE
                cards.visibility = View.VISIBLE
                ensureCardsSetup(title, style)
                val keep =
                    if (lastWasCards && cards.hasFocus()) searchSelection(adapter.items, items, cards.strip.selectedPosition) else null
                cards.setCards(adapter, items)
                if (keep != null && keep != cards.strip.selectedPosition) cards.strip.selectedPosition = keep
                // A row that comes back after "Searching…" starts at its first card, like a new Compose row
                if (!lastWasCards) cards.strip.selectedPosition = 0
                lastWasCards = true
                return true
            }
            return when (result) {
                is SearchResult.Error -> message(result.ex.localizedMessage ?: "Error occurred during search", true)
                SearchResult.NoQuery -> false.also { lastWasCards = false }
                SearchResult.Searching -> message(getString(R.string.searching), false)
                is SearchResult.Success -> showCards(result.items as List<T?>).also { if (!it) lastWasCards = false }
                is SearchResult.SuccessSeerr -> showCards(result.items as List<T?>).also { if (!it) lastWasCards = false }
            }
        }

        fun restyle() {
            if (lastWasCards) {
                val style = style()
                cards.setup(title, pageStyle.sectionAccent, pageStyle, style)
                setupTitle = title
                setupStyle = style
                setupPageStyle = pageStyle
                setupTheme = AppTheme.theme
                adapter.notifyDataSetChanged()
            } else {
                lastResult?.let { bind(title, it) }
            }
        }

        fun hasVisibleCard() = lastWasCards && cards.strip.hasVisibleCard()

        fun focus(
            list: PageRowsView,
            stillWanted: () -> Boolean = { true },
        ): Boolean {
            if (cards.visibility != View.VISIBLE || view !in list.rows) return false
            // Focus the row's cards once the list has laid the row out
            list.selectRow(view) {
                if (stillWanted() && lastWasCards && cards.isShown) cards.strip.requestFocus()
            }
            return true
        }
    }

    companion object {
        private const val WARM_POSTER_CARDS = 8
        private const val WARM_GRID_CARDS = 12
        private const val WARM_CARDS_PER_IDLE = 2

        /** For [SearchScreens] */
        fun newInstance(
            @Suppress("UNUSED_PARAMETER") preferences: UserPreferences,
        ): SearchFragment = SearchFragment()
    }
}

/**
 * A row that, entered from above or below, gives focus back to the child that had it last (else [defaultFocus]):
 * Compose `focusGroup().focusRestorer(field)` on the search bar.
 */
internal open class FocusRestoreRow(
    context: Context,
) : LinearLayout(context) {
    var defaultFocus: View? = null
    private var lastFocused: View? = null

    override fun requestChildFocus(
        child: View?,
        focused: View?,
    ) {
        super.requestChildFocus(child, focused)
        lastFocused = focused
    }

    override fun addFocusables(
        views: ArrayList<View>,
        direction: Int,
        focusableMode: Int,
    ) {
        if (!hasFocus() && (direction == FOCUS_UP || direction == FOCUS_DOWN)) {
            val target = lastFocused?.takeIf { it.isShown && it.isFocusable && isAncestorOf(it) } ?: defaultFocus
            if (target != null && target.isShown) {
                views.add(target)
                return
            }
        }
        super.addFocusables(views, direction, focusableMode)
    }

    private fun isAncestorOf(view: View): Boolean {
        var v: View? = view
        while (v != null) {
            if (v === this) return true
            v = v.parent as? View
        }
        return false
    }
}
