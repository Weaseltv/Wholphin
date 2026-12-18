package com.github.damontecres.wholphin.leanback.library

import android.annotation.SuppressLint
import android.content.Context
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Space
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.filter.ItemFilterBy
import com.github.damontecres.wholphin.data.model.ApprovedHomeLayout
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.CollectionFolderFilter
import com.github.damontecres.wholphin.data.model.HomeCardAppearance
import com.github.damontecres.wholphin.data.model.HomeRowViewOptions
import com.github.damontecres.wholphin.leanback.settings.PreferencePanel
import com.github.damontecres.wholphin.leanback.settings.viewOptionsPanel
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.shell.PageContainer
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.ApprovedCollectionCardAppearanceView
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.widget.card.CardViewHolder
import com.github.damontecres.wholphin.leanback.widget.card.GridCardView
import com.github.damontecres.wholphin.leanback.widget.control.AppButton
import com.github.damontecres.wholphin.leanback.widget.control.CircularProgressView
import com.github.damontecres.wholphin.leanback.widget.control.ErrorView
import com.github.damontecres.wholphin.leanback.widget.control.LoadingPageView
import com.github.damontecres.wholphin.leanback.widget.text.enabledDisplayToggles
import com.github.damontecres.wholphin.preferences.DisplayToggle
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.StreamingCollections
import com.github.damontecres.wholphin.ui.components.CollectionFolderState
import com.github.damontecres.wholphin.ui.components.CollectionFolderViewActions
import com.github.damontecres.wholphin.ui.components.ErrorViewModel
import com.github.damontecres.wholphin.ui.components.ViewOptions
import com.github.damontecres.wholphin.ui.components.ViewOptionsType
import com.github.damontecres.wholphin.ui.components.collectionPosition
import com.github.damontecres.wholphin.ui.main.settings.Library
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.RequestPager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.serializer.toUUIDOrNull

/** The fixed parameters of a [CollectionFolderContentView] (`CollectionFolderView` / `CollectionFolderViewContent`) */
data class CollectionFolderConfig(
    val itemId: String,
    val initialFilter: CollectionFolderFilter,
    val recursive: Boolean,
    val sortOptions: List<ItemSortBy>,
    val filterOptions: List<ItemFilterBy<*>>,
    val defaultViewOptions: ViewOptions,
    /** The Collections page's card and heading options: every retired Picks row's values */
    val collectionHomeOptions: HomeRowViewOptions =
        ApprovedHomeLayout.apply(HomeRowViewOptions(useSeries = false, cardAppearance = ApprovedCollectionCardAppearanceView)),
    /** Watchlist cards take their library's colours (`WatchlistCardStyle`) */
    val watchlistLibraries: List<Library>? = null,
)

/** What a [CollectionFolderContentView] does on its items (`GridClickActions` and the page around it) */
class CollectionFolderActions(
    val onClickItem: (index: Int, item: BaseItem) -> Unit,
    /** Long press; null opens the page's context menu ([showContextMenu]) */
    val onLongClickItem: ((index: Int, item: BaseItem, view: View) -> Unit)? = null,
    val showContextMenu: (index: Int, item: BaseItem, view: View) -> Unit,
    val isContextMenuShowing: () -> Boolean,
    /** The play key on a card; null plays it (a photo album starts its slideshow) */
    val onClickPlayRemoteButton: ((index: Int, item: BaseItem) -> Unit)? = null,
    /** `positionCallback`: every focused card */
    val positionCallback: ((columns: Int, position: Int) -> Unit)? = null,
    /** `focusRequesterOnEmpty`: focus this (the tab row) instead of the header when there is nothing to focus */
    val focusOnEmpty: (() -> Boolean)? = null,
)

/**
 * A library folder's content (`CollectionFolderViewContent`): loading, error, or the header (the page title when
 * [showTitle], the toolbar: sort, filter, View options, and Random at the end; the Collections page's group buttons)
 * over the grid or list of items, with a spinner while it refreshes in the background.
 *
 * Behaviour kept from the old page:
 * - The header collapses while a card below the first row is focused and comes back on the first row (always shown
 *   while the items load).
 * - When the items arrive: focus goes to the filter button if its menu is open, to Random or the chosen group button
 *   after those were used, else to the grid, or (nothing to show / error) to [CollectionFolderActions.focusOnEmpty] or
 *   the first header button. Nothing moves while a context menu is open.
 * - The focused item feeds the backdrop when the view options show it, and the details header.
 * - View options open the side panel; each change is saved at once, and again when it closes.
 * - The first visit's opening group ([CollectionFolderState.openingGroup], [isOpening]) shows real cards at once, but
 *   they are only the start of the list: no total, letter jumps, Random or group shortcuts until the rest arrives.
 *   The shortcuts' two rows keep their height meanwhile, and the rest is added after the shown cards.
 */
@SuppressLint("ViewConstructor")
class CollectionFolderContentView(
    context: Context,
    private val fragment: DestinationFragment,
    private val config: CollectionFolderConfig,
    private val viewActions: CollectionFolderViewActions,
    private val actions: CollectionFolderActions,
    private val errorViewModel: ErrorViewModel,
) : FrameLayout(context) {
    private val neon = AppTheme.isNeon
    private var state: CollectionFolderState? = null
    private var position = 0
    private var positionSet = false
    private var pendingFocus: OneShotPreDrawListener? = null
    private var focusedLoader: LoadingPageView? = null
    private var loadingFocus: View? = null
    private var warmedGridView: LibraryGridView? = null
    private var warmingCards = false
    private var warmedCardCount = 0
    private var detached = false
    private var preparedForMenu = false
    private var measuredLayout = false
    private var waitingForAll = false
    private var pendingTabTrace: Long? = null
    private var selectedGroup: String? = null
    private var boundGroup = false

    /** The page title (hidden by tabbed pages and while scrolled down) */
    var showTitle: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            state?.let { bindHeader(it) }
        }

    var pageStyle: PageStyle = fragment.pageStyle
        set(value) {
            if (field == value) return
            field = value
            refreshCards()
        }

    var streamingAppearance: HomeCardAppearance = StreamingCollections.row.viewOptions.cardAppearance
        set(value) {
            if (field != value) {
                field = value
                refreshCards()
            }
        }

    // Flags of the old page (rememberSaveable)
    private var clickedRandom = false
    private var clickedGroup = false
    private var filterDropdownShowing = false
    private var showHeader = true

    // Item states
    private var shownItemKind: Int = -1
    private var shownItemsKind: Int = -1
    private var shownItems: List<BaseItem?>? = null
    private var shownType: ViewOptionsType? = null
    private var shownViewOptions: ViewOptions? = null
    private var shownSortByName: Boolean = false
    private var shownLook: LibraryCardLook? = null
    private var shownCollectionType: CollectionType? = null
    private var shownPartial: Boolean = false
    private var shownShowLogo: Boolean = false
    private var shownToggles: Set<DisplayToggle>? = null
    private var focusedItem: BaseItem? = null
    private var changesJob: Job? = null

    // Views
    private val successColumn = LinearLayout(context)
    private val headerFrame = CollapsibleFrame(context)
    private val headerColumn = LinearLayout(context)
    private val titleView = LibraryGridTitleView(context)
    private val toolbar = LinearLayout(context)
    private val toolbarStart = LinearLayout(context)
    private val toolbarEnd = LinearLayout(context)
    private val groupsColumn = LinearLayout(context)
    private val contentBox = FrameLayout(context)
    private val contentHolder = FrameLayout(context)
    private val spinner = BackgroundSpinnerView(context)
    private var gridView: LibraryGridView? = null
    private var listView: LibraryListView? = null
    private var pageOverlay: View? = null

    private var sortButton: AppButton? = null
    private var sortMenu: SortMenuController<ItemSortBy, com.github.damontecres.wholphin.ui.data.SortAndDirection>? = null
    private var filterButton: FilterButtonView? = null
    private var filterMenu: FilterMenuController<com.github.damontecres.wholphin.data.model.GetItemsFilter, ItemFilterBy<*>>? = null
    private val viewOptionsButton: AppButton
    private val randomButton: AppButton
    private var groupButtons: List<Pair<String?, QuickListButtonView>> = emptyList()
    private var shownGroups: List<String>? = null
    private var reservedGroups = false
    private var optionsPanel: PreferencePanel<ViewOptions>? = null

    init {
        clipChildren = false
        clipToPadding = false
        successColumn.orientation = LinearLayout.VERTICAL
        successColumn.clipChildren = false
        successColumn.clipToPadding = false
        headerColumn.orientation = LinearLayout.VERTICAL
        headerColumn.clipChildren = false
        headerColumn.clipToPadding = false
        headerColumn.addView(titleView, LinearLayout.LayoutParams(MATCH, WRAP))

        val spacing = context.dp(if (neon) 16 else 8)
        toolbar.orientation = LinearLayout.HORIZONTAL
        toolbar.gravity = Gravity.CENTER_VERTICAL
        toolbar.clipChildren = false
        toolbar.clipToPadding = false
        toolbarStart.orientation = LinearLayout.HORIZONTAL
        toolbarStart.gravity = Gravity.CENTER_VERTICAL
        toolbarStart.clipChildren = false
        toolbarEnd.orientation = LinearLayout.HORIZONTAL
        toolbarEnd.gravity = Gravity.CENTER_VERTICAL
        toolbarEnd.clipChildren = false

        fun addButton(
            parent: LinearLayout,
            view: View,
        ) {
            parent.addView(
                view,
                LinearLayout.LayoutParams(WRAP, WRAP).apply { if (parent.childCount > 0) marginStart = spacing },
            )
        }
        if (config.sortOptions.isNotEmpty()) {
            val button = AppButton.text(context, "") {}
            sortButton = button
            addButton(toolbarStart, button)
        }
        if (config.filterOptions.isNotEmpty()) {
            val button = FilterButtonView(context, allCaps = neon)
            filterButton = button
            addButton(toolbarStart, button)
        }
        viewOptionsButton = expandableFaButton(context, R.string.view_options, R.string.fa_sliders, allCaps = neon)
        viewOptionsButton.setOnClickListener { showViewOptions() }
        addButton(toolbarStart, viewOptionsButton)
        randomButton = expandableFaButton(context, R.string.sort_by_random, R.string.fa_dice, allCaps = neon)
        randomButton.setOnClickListener {
            clickedRandom = true
            viewActions.onClickRandom()
        }
        addButton(toolbarEnd, randomButton)
        toolbar.addView(toolbarStart, LinearLayout.LayoutParams(WRAP, WRAP))
        toolbar.addView(Space(context), LinearLayout.LayoutParams(0, 0, 1f))
        toolbar.addView(toolbarEnd, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = spacing })
        headerColumn.addView(toolbar, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(8) })

        groupsColumn.orientation = LinearLayout.VERTICAL
        groupsColumn.clipChildren = false
        groupsColumn.clipToPadding = false
        groupsColumn.setPadding(0, 0, 0, context.dp(8))
        groupsColumn.visibility = GONE
        headerColumn.addView(groupsColumn, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = context.dp(8) })

        headerFrame.addView(headerColumn, FrameLayout.LayoutParams(MATCH, WRAP))
        successColumn.addView(headerFrame, LinearLayout.LayoutParams(MATCH, WRAP))

        contentBox.clipChildren = false
        contentBox.clipToPadding = false
        contentHolder.clipChildren = false
        contentHolder.clipToPadding = false
        contentBox.addView(contentHolder, FrameLayout.LayoutParams(MATCH, MATCH))
        contentBox.addView(
            spinner,
            FrameLayout.LayoutParams(context.dp(64), context.dp(64), Gravity.CENTER).apply {
                val m = context.dp(16)
                setMargins(m, m, m, m)
            },
        )
        successColumn.addView(contentBox, LinearLayout.LayoutParams(MATCH, 0, 1f))
        successColumn.visibility = GONE
        addView(successColumn, LayoutParams(MATCH, MATCH))
    }

    /** Show [state]; [savedPosition] (the ViewModel's position) is where the grid starts the first time */
    fun bind(
        state: CollectionFolderState,
        savedPosition: Int,
    ) {
        if (preparedForMenu) {
            preparedForMenu = false
            // renderWhileVisible replays on entry. Sending the identical list to the grid would
            // refresh every attached card, including the ones whose posters are already drawn.
            if (this.state === state) return
        } else if (this.state === state && shownItemKind != -1) {
            return
        }
        if (!positionSet && state.items is DataLoadingState.Success) {
            position = savedPosition
            positionSet = true
        }
        this.state = state
        when (val st = state.item) {
            DataLoadingState.Loading, DataLoadingState.Pending -> {
                if (shownItemKind != KIND_LOADING) {
                    shownItemKind = KIND_LOADING
                    showOverlay(LoadingPageView(context, focusEnabled = false))
                    warmGridCards(state, item = null)
                }
            }

            is DataLoadingState.Error -> {
                if (shownItemKind != KIND_ERROR) {
                    shownItemKind = KIND_ERROR
                    pendingTabTrace = null
                    stopCardWarming()
                    showOverlay(ErrorView(context, st, errorViewModel::sendLogs))
                }
            }

            is DataLoadingState.Success -> {
                val entered = shownItemKind != KIND_SUCCESS
                shownItemKind = KIND_SUCCESS
                if (entered) successColumn.visibility = VISIBLE
                bindHeader(state)
                bindItems(state, st.data)
                // Only now, with the new content holding focus, remove the page's loading picture (removing a focused
                // view first would drop focus out of the page)
                if (entered) showOverlay(null)
            }
        }
        optionsPanel?.takeIf { it.isShowing }?.update(state.viewOptions)
    }

    private fun showOverlay(view: View?) {
        val old = pageOverlay
        pageOverlay = view
        if (view != null) {
            if (view is LoadingPageView && loadingFocus == null) loadingFocus = rootView?.findFocus()
            addView(view, LayoutParams(MATCH, MATCH))
            successColumn.visibility = GONE
        }
        old?.let(::removeAfterHandoff)
        if (view == null && focusedLoader == null && shownItemsKind != KIND_LOADING) loadingFocus = null
    }

    // A focused loader is the page's focus owner until the selected card is laid out. Detaching
    // it early lets Android assign focus to Name, indistinguishable from a deliberate toolbar move.
    private fun removeAfterHandoff(view: View) {
        if (view is LoadingPageView && view.hasFocus() && pendingFocus != null) {
            view.alpha = 0f
            focusedLoader = view
        } else {
            (view.parent as? ViewGroup)?.removeView(view)
        }
    }

    private fun movedAwayFromLoader(): Boolean {
        val loader = focusedLoader ?: pageOverlay as? LoadingPageView ?: staleContent.firstOrNull() as? LoadingPageView
        if (loader == null || loader.hasFocus()) return false
        val now = rootView.findFocus() ?: return false
        if (hasFocus() || (now.parent as? PageContainer)?.sink === now) return false
        if (!loader.focusEnabled && now === loadingFocus) return false
        return true
    }

    private fun releaseLoader() {
        loadingFocus = null
        val loader = focusedLoader ?: return
        focusedLoader = null
        (loader.parent as? ViewGroup)?.removeView(loader)
    }

    /**
     * Pre-warm the grid's recycled card pool while this tab view is prepared off-screen during idle.
     * Touches no focus, backdrop or timing markers; call [cancelPrewarm] if the view is discarded unused.
     */
    internal fun prewarmForTab(
        state: CollectionFolderState,
        collectionType: CollectionType?,
    ) {
        warmGridCards(state, item = null, collectionTypeHint = collectionType)
    }

    internal fun cancelPrewarm() {
        detached = true
        stopCardWarming()
    }

    /** Record the bound and first laid-out frame of a tab switch to this folder view. */
    internal fun traceTabSwitch(token: Long? = PerfTrace.token()) {
        if (token == null) return
        val items = shownItems
        if (shownItemsKind == KIND_SUCCESS && !items.isNullOrEmpty()) {
            pendingTabTrace = null
            emitTabGridReady(token, forceInvalidate = true)
        } else {
            pendingTabTrace = token
        }
    }

    private fun emitTabGridReady(
        token: Long,
        forceInvalidate: Boolean = false,
    ) {
        PerfTrace.stage("tab_grid_bound", token)
        contentHolder.doOnPreDraw {
            if (fragment.isTopScreen && isShown) PerfTrace.stage("tab_grid_ready", token)
        }
        if (forceInvalidate) contentHolder.invalidate()
    }

    /**
     * While waiting on a cold open, pre-create up to [WARM_CARD_COUNT] [GridCardView]s (2 per idle slice)
     * into a prepared [LibraryGridView]'s recycled pool using its real adapter, eliminating first-layout
     * card inflation stalls when items arrive.
     */
    private fun warmGridCards(
        state: CollectionFolderState,
        item: BaseItem?,
        collectionTypeHint: CollectionType? = null,
    ) {
        if (!PerfFeatures.collections || warmingCards || gridView != null || detached ||
            state.viewOptions.type != ViewOptionsType.GRID
        ) {
            return
        }
        val effectiveType = item?.data?.collectionType ?: collectionTypeHint
        val hideTypeBadge = neon && effectiveType in listOf(CollectionType.MOVIES, CollectionType.TVSHOWS)
        val target =
            warmedGridView ?: LibraryGridView(context).also { candidate ->
                val viewOptions = if (isCollectionsLayout(item)) state.viewOptions.copy(showTitles = false) else state.viewOptions
                candidate.setItems(
                    owner = fragment.viewLifecycleOwner,
                    items = emptyList(),
                    viewOptions = viewOptions,
                    sortByName = state.sortAndDirection.sort == ItemSortBy.SORT_NAME,
                    look = cardLook(item, collectionTypeHint),
                    initialPosition = 0,
                    callbacks = gridCallbacks(state),
                    showLogo = fragment.preferences.appPreferences.interfacePreferences.showLogos,
                    toggles = enabledDisplayToggles(fragment.preferences.appPreferences),
                    partial = false,
                )
                warmedGridView = candidate
            }
        val verticalGrid = target.grid.grid
        val adapter = verticalGrid.adapter ?: return
        if (warmedCardCount >= WARM_CARD_COUNT) return
        warmingCards = true
        Looper.myQueue().addIdleHandler {
            val active = !detached && warmedGridView === target && gridView == null
            if (!active) {
                warmingCards = false
                return@addIdleHandler false
            }
            repeat(2) {
                if (!detached && warmedGridView === target && gridView == null && warmedCardCount < WARM_CARD_COUNT) {
                    val holder = adapter.createViewHolder(verticalGrid, 0)
                    if (PerfFeatures.cards && AppTheme.isNeon && !pageStyle.hidePosterTypeBadge && !hideTypeBadge) {
                        ((holder as? CardViewHolder)?.card as? GridCardView)?.image?.prepareTypeBadge()
                    }
                    verticalGrid.recycledViewPool.putRecycledView(holder)
                    warmedCardCount++
                }
            }
            warmingCards = !detached && warmedGridView === target && gridView == null && warmedCardCount < WARM_CARD_COUNT
            warmingCards
        }
    }

    private fun stopCardWarming() {
        warmingCards = false
        warmedCardCount = 0
        warmedGridView = null
    }

    private fun isCollectionsLayout(item: BaseItem?): Boolean =
        neon && (
            item?.data?.collectionType == CollectionType.BOXSETS ||
                config.initialFilter.filter.includeItemTypes == listOf(BaseItemKind.BOX_SET)
        )

    private fun bindHeader(state: CollectionFolderState) {
        val item = (state.item as? DataLoadingState.Success)?.data
        val collectionsLayout = isCollectionsLayout(item)
        val title =
            config.initialFilter.nameOverride
                ?: item?.name
                ?: item?.data?.collectionType?.name
                ?: context.getString(R.string.collection)
        val collectionsOptions = config.collectionHomeOptions.takeIf { collectionsLayout }
        titleView.visibility = if (showTitle) VISIBLE else GONE
        if (showTitle) titleView.bind(title, pageStyle.sectionAccent, collectionsOptions = collectionsOptions)

        val sortByName = state.sortAndDirection.sort == ItemSortBy.SORT_NAME
        toolbar.setPaddingRelative(
            if (neon) 0 else context.dp(16),
            if (collectionsOptions != null) context.dp(4) else 0,
            context.dp(16 + if (sortByName) 24 else 0),
            if (neon) context.dp(8) else 0,
        )
        val scope = fragment.viewLifecycleOwner.lifecycleScope
        sortButton?.let { button ->
            val menu =
                sortMenu ?: itemSortMenu(button, config.sortOptions, state.sortAndDirection, neon) {
                    viewActions.onSortChange(it, config.recursive, currentFilter())
                }.also { sortMenu = it }
            menu.update(state.sortAndDirection)
        }
        filterButton?.let { button ->
            val menu =
                filterMenu ?: itemFilterMenu(
                    button = button,
                    filterOptions = config.filterOptions,
                    scope = scope,
                    initial = state.filter,
                    getPossibleValues = { viewActions.getFilterOptionValues(it) },
                    onFilterChange = { viewActions.onFilterChange(it, config.recursive) },
                    onShow = { filterDropdownShowing = it },
                ).also { filterMenu = it }
            menu.update(state.filter)
        }
        val items = (state.items as? DataLoadingState.Success)?.data
        val opening = isOpening(state)
        // Random and the shortcuts pick from the list shown, which is only its first group while the rest loads
        randomButton.isActionEnabled = items?.isNotEmpty() == true && !opening
        bindGroups(
            if (collectionsLayout && !opening) state.collectionGroups else emptyList(),
            state.collectionGroup,
            reserve = collectionsLayout && opening,
        )
        headerFrame.setExpanded(showHeader || state.items !is DataLoadingState.Success)
    }

    private fun currentFilter() = state?.filter ?: config.initialFilter.filter

    /** The cards are the opening group only, the start of the whole list, which is still loading */
    private fun isOpening(state: CollectionFolderState): Boolean = state.openingGroup && state.items is DataLoadingState.Success

    /**
     * The Collections page's group shortcuts on two rows, ALL first: 28dp quick-list buttons, 8dp apart, 11sp, grey
     * outlines at rest; the accent shows on focus and on the group that is showing.
     *
     * [reserve] with no groups yet (the opening group is showing): the strip keeps its two rows' height, so the cards
     * below stay put when the shortcuts arrive. The reserved rows hold one ALL button each for the height only; they
     * are invisible, without click or focus.
     */
    private fun bindGroups(
        groups: List<String>,
        selected: String?,
        reserve: Boolean = false,
    ) {
        val reserved = reserve && groups.isEmpty()
        if (groups != shownGroups || reserved != reservedGroups) {
            // A rebuilt row keeps focus on the same group's button
            val focusedGroup = groupButtons.firstOrNull { it.second.isFocused }
            shownGroups = groups
            reservedGroups = reserved
            groupsColumn.removeAllViews()
            groupButtons = emptyList()
            if (groups.isEmpty() && !reserved) {
                groupsColumn.visibility = GONE
            } else {
                groupsColumn.visibility = VISIBLE
                val buttons: List<String?> = if (reserved) listOf(null, null) else listOf(null) + groups
                val rows = buttons.chunked((buttons.size + 1) / 2)
                val all = context.getString(R.string.streaming_all).uppercase()
                val created = mutableListOf<Pair<String?, QuickListButtonView>>()
                rows.forEachIndexed { rowIndex, row ->
                    val line =
                        LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            clipChildren = false
                            clipToPadding = false
                        }
                    if (reserved && rowIndex == 0) {
                        // Keep the progress indicator above the selectable cards.
                        line.addView(CircularProgressView(context), LinearLayout.LayoutParams(context.dp(24), context.dp(24)))
                    }
                    row.forEach { group ->
                        val button =
                            QuickListButtonView(context, heightDp = 28f, horizontalPaddingDp = 8f, fontSizeSp = 11f).apply {
                                setLabel(group?.uppercase() ?: all)
                                if (reserved) {
                                    isFocusable = false
                                    visibility = INVISIBLE
                                } else {
                                    setOnClickListener {
                                        clickedGroup = true
                                        viewActions.onCollectionGroupChange(group)
                                    }
                                }
                            }
                        if (!reserved) created += group to button
                        line.addView(
                            button,
                            LinearLayout.LayoutParams(WRAP, WRAP).apply { if (line.childCount > 0) marginStart = context.dp(8) },
                        )
                    }
                    groupsColumn.addView(
                        line,
                        LinearLayout.LayoutParams(WRAP, WRAP).apply { if (rowIndex > 0) topMargin = context.dp(8) },
                    )
                }
                groupButtons = created
                if (focusedGroup != null) groupButtons.firstOrNull { it.first == focusedGroup.first }?.second?.requestFocus()
            }
        }
        groupButtons.forEach { (group, button) -> button.selectedList = group == selected }
    }

    private fun bindItems(
        state: CollectionFolderState,
        item: BaseItem?,
    ) {
        spinner.setShown(!isOpening(state) && state.items is DataLoadingState.Success && state.backgroundLoading == LoadingState.Loading)
        when (val items = state.items) {
            DataLoadingState.Loading, DataLoadingState.Pending -> {
                if (shownItemsKind != KIND_LOADING) {
                    shownItemsKind = KIND_LOADING
                    replaceContent(LoadingPageView(context, focusEnabled = false))
                    warmGridCards(state, item)
                }
            }

            is DataLoadingState.Error -> {
                if (shownItemsKind != KIND_ERROR) {
                    shownItemsKind = KIND_ERROR
                    pendingTabTrace = null
                    stopCardWarming()
                    replaceContent(ErrorView(context, items, errorViewModel::sendLogs))
                    takeFocus(actions.focusOnEmpty?.let { { it() } } ?: { focusHeader() })
                }
            }

            is DataLoadingState.Success -> {
                val entered = shownItemsKind != KIND_SUCCESS
                shownItemsKind = KIND_SUCCESS
                val collections = isCollectionsLayout(item)
                val stable = PerfFeatures.collections && collections
                val cardsFocused = gridView?.grid?.grid?.hasFocus() == true || listView?.list?.hasFocus() == true
                val keepFocus = stable && cardsFocused && items.data !== shownItems
                val groupChanged = stable && boundGroup && selectedGroup != state.collectionGroup
                if (stable) {
                    if (groupChanged) {
                        position = 0
                    } else if (items.data !is RequestPager<*>) {
                        position = collectionPosition(items.data, focusedItem?.id, position)
                    }
                    selectedGroup = state.collectionGroup
                    boundGroup = true
                }
                showItems(state, item, items.data, entered)
                if (collections && waitingForAll && !state.openingGroup) {
                    val trace = PerfTrace.token()
                    PerfTrace.stage("collections_full_bound", trace)
                    contentHolder.doOnPreDraw {
                        if (fragment.isTopScreen && isShown) PerfTrace.stage("collections_full_layout", trace)
                    }
                }
                waitingForAll = collections && state.openingGroup
                if (groupChanged && items.data.isNotEmpty()) {
                    (gridView?.grid?.grid ?: listView?.list)?.selectedPosition = 0
                }
                if (collections && !measuredLayout && items.data.isNotEmpty()) {
                    measuredLayout = true
                    val trace = PerfTrace.token()
                    PerfTrace.stage("collections_bound", trace)
                    contentHolder.doOnPreDraw {
                        gridView?.grid?.grid?.let { g ->
                            val cellWidth = g.cellWidthFor(g.width)
                            if (cellWidth > 0) viewActions.recordCardWidth(cellWidth)
                        }
                        if (fragment.isTopScreen && isShown) PerfTrace.stage("collections_layout", trace)
                    }
                }
                val tabTrace = pendingTabTrace
                if (tabTrace != null && items.data.isNotEmpty()) {
                    pendingTabTrace = null
                    emitTabGridReady(tabTrace)
                }
                if (entered || keepFocus || (stable && pendingFocus != null)) {
                    val target: (() -> Boolean)? =
                        when {
                            actions.isContextMenuShowing() -> null
                            filterDropdownShowing -> ({ filterButton?.requestFocus() == true })
                            clickedRandom -> ({ randomButton.requestFocus() })
                            clickedGroup -> ({ groupButtons.firstOrNull { it.second.selectedList }?.second?.requestFocus() == true })
                            stable && headerFrame.hasFocus() -> null
                            stable && movedAwayFromLoader() -> null
                            stable && items.data.isNotEmpty() -> ({ focusCollectionCard() })
                            items.data.isNotEmpty() -> ({ focusItems() })
                            else -> actions.focusOnEmpty ?: { focusHeader() }
                        }
                    clearPendingFocus()
                    target?.let(::takeFocus)
                    if (pendingFocus == null) releaseLoader()
                    clickedRandom = false
                    clickedGroup = false
                }
                removeStaleContent()
            }
        }
    }

    /**
     * One focus request on the right view, only while this content shows on the visible top page (the old
     * LaunchedEffect ran only for the composed tab of the shown page)
     */
    private fun takeFocus(request: () -> Boolean) {
        if (fragment.isTopScreen && isShown) request()
    }

    private fun focusHeader(): Boolean {
        if (!headerFrame.expanded) headerFrame.setExpanded(true, animate = false)
        return (0 until toolbarStart.childCount).any { toolbarStart.getChildAt(it).requestFocus() }
    }

    /** A fresh drawer entry starts on ALL at card zero, resetting group and selection in place when possible. */
    internal fun prepareMenuEntry(current: CollectionFolderState): Boolean {
        val displayed = state ?: return false
        val grid = gridView?.grid?.grid ?: return false
        val previous = shownItems ?: return false
        val cards = (current.items as? DataLoadingState.Success)?.data ?: return false
        if (!neon || current.collectionGroup != null ||
            current.viewOptions.showBackdrop || filterDropdownShowing || optionsPanel?.isShowing == true ||
            actions.isContextMenuShowing() || pendingFocus != null || grid.hasPendingAdapterUpdates() ||
            grid.scrollState != RecyclerView.SCROLL_STATE_IDLE ||
            previous is RequestPager<*> || cards is RequestPager<*> || cards.isEmpty()
        ) {
            return false
        }
        val resettingGroup = displayed.collectionGroup != null
        if (displayed !== current) {
            // A status pass or group reset may apply in place. A different order, missing collection
            // or changed display setting needs a new page.
            if (displayed.copy(items = current.items, collectionGroup = current.collectionGroup) != current) {
                return false
            }
            if (!resettingGroup &&
                (previous.size != cards.size || previous.indices.any { previous[it]?.id != cards[it]?.id })
            ) {
                return false
            }
            bind(current, 0)
        }
        if (resettingGroup || position != 0 || grid.selectedPosition != 0 || !showHeader) {
            position = 0
            selectedGroup = null
            showHeader = true
            headerFrame.setExpanded(true, animate = false)
            actions.positionCallback?.invoke(current.viewOptions.columns, 0)
            if (grid.selectedPosition != 0) grid.selectedPosition = 0
            updateFocusedItem()
        }
        preparedForMenu = true
        return true
    }

    /** The shell's saved View can be a recycled card. Only restore a control directly. */
    internal fun focusCollectionEntry(
        restoring: Boolean,
        last: View?,
    ): Boolean {
        if (!PerfFeatures.collections || !neon) return false
        val parent = (state?.item as? DataLoadingState.Success)?.data
        if (!isCollectionsLayout(parent) && (fragment.destination as? Destination.MediaItem)?.collectionType != CollectionType.BOXSETS) {
            return false
        }
        if (restoring && last != null && last.isShown && generateSequence(last) { it.parent as? View }.any { it === headerFrame }) {
            cancelCollectionFocus()
            return last.requestFocus()
        }
        if (state?.item is DataLoadingState.Error || state?.items is DataLoadingState.Error) return false
        val items = (state?.items as? DataLoadingState.Success)?.data ?: return true
        return if (items.isEmpty()) focusHeader() else focusCollectionCard()
    }

    internal fun cancelCollectionFocus() {
        clearPendingFocus()
        releaseLoader()
    }

    private fun clearPendingFocus() {
        pendingFocus?.removeListener()
        pendingFocus = null
    }

    private fun focusCollectionCard(): Boolean {
        val grid = gridView?.grid?.grid ?: listView?.list ?: return false
        val items = shownItems ?: return false
        if (items.isEmpty() || !fragment.isTopScreen || !isShown) return false
        clearPendingFocus()
        val target = position.coerceIn(items.indices)
        val trace = PerfTrace.token()
        if (grid.selectedPosition == target && !grid.isLayoutRequested && !grid.hasPendingAdapterUpdates() &&
            fragment.isResumed && !actions.isContextMenuShowing() && !filterDropdownShowing && optionsPanel?.isShowing != true
        ) {
            val card = grid.findViewHolderForAdapterPosition(target)?.itemView
            if (card != null && card.isAttachedToWindow && card.isLaidOut && (card.hasFocus() || card.requestFocus())) {
                releaseLoader()
                PerfTrace.stage("collections_focus", trace)
                return true
            }
        }
        if (grid.selectedPosition != target) grid.selectedPosition = target
        val previous = rootView.findFocus()
        pendingFocus =
            grid.doOnPreDraw {
                pendingFocus = null
                try {
                    if (!fragment.isTopScreen || !grid.isShown || !fragment.isResumed || items !== shownItems ||
                        actions.isContextMenuShowing() || filterDropdownShowing || optionsPanel?.isShowing == true
                    ) {
                        return@doOnPreDraw
                    }
                    val now = rootView.findFocus()
                    if (now != null && now !== previous && !grid.hasFocus() &&
                        (now.parent as? PageContainer)?.sink !== now
                    ) {
                        return@doOnPreDraw
                    }
                    if (position != target && grid.hasFocus()) return@doOnPreDraw
                    val card = grid.findViewHolderForAdapterPosition(target)?.itemView ?: return@doOnPreDraw
                    if (card.isAttachedToWindow && (card.hasFocus() || card.requestFocus())) PerfTrace.stage("collections_focus", trace)
                } finally {
                    releaseLoader()
                }
            }
        grid.invalidate()
        return true
    }

    private fun focusItems(): Boolean = gridView?.focusGrid() ?: listView?.focusList() ?: false

    /** Show [view] in the content area; it is added before the old content goes, so focus never leaves the page */
    private fun replaceContent(view: View) {
        val priorLoadingFocus = if (view is LoadingPageView) loadingFocus else null
        cancelCollectionFocus()
        changesJob?.cancel()
        if (view is LoadingPageView) loadingFocus = priorLoadingFocus ?: rootView?.findFocus()
        val old = (0 until contentHolder.childCount).map { contentHolder.getChildAt(it) }
        gridView = null
        listView = null
        shownItems = null
        shownType = null
        shownViewOptions = null
        shownLook = null
        shownToggles = null
        contentHolder.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
        old.forEach { contentHolder.removeView(it) }
    }

    private val staleContent = mutableListOf<View>()

    private fun removeStaleContent() {
        staleContent.forEach(::removeAfterHandoff)
        staleContent.clear()
        if (focusedLoader == null && pageOverlay !is LoadingPageView) loadingFocus = null
    }

    private fun cardLook(
        item: BaseItem?,
        collectionTypeHint: CollectionType? = null,
    ): LibraryCardLook =
        LibraryCardLook(
            pageStyle = pageStyle,
            collectionAppearance = config.collectionHomeOptions.cardAppearance,
            streamingAppearance = streamingAppearance,
            watchlistLibraries = config.watchlistLibraries,
            hideTypeBadge =
                neon && (item?.data?.collectionType ?: collectionTypeHint) in listOf(CollectionType.MOVIES, CollectionType.TVSHOWS),
        )

    private fun showItems(
        state: CollectionFolderState,
        item: BaseItem?,
        items: List<BaseItem?>,
        entered: Boolean,
    ) {
        val type = state.viewOptions.type
        val collectionType = item?.data?.collectionType
        val sortByName = state.sortAndDirection.sort == ItemSortBy.SORT_NAME
        val callbacks = gridCallbacks(state)
        val owner = fragment.viewLifecycleOwner
        val prefs = fragment.preferences.appPreferences
        val viewOptions = if (isCollectionsLayout(item)) state.viewOptions.copy(showTitles = false) else state.viewOptions
        val partial = isOpening(state)
        val look = cardLook(item)
        val showLogo = prefs.interfacePreferences.showLogos
        val toggles = enabledDisplayToggles(prefs)
        if (!entered && items === shownItems && type == shownType && (gridView != null || listView != null) &&
            viewOptions == shownViewOptions && sortByName == shownSortByName && look == shownLook &&
            collectionType == shownCollectionType && partial == shownPartial &&
            showLogo == shownShowLogo && toggles == shownToggles
        ) {
            updateFocusedItem()
            return
        }
        if (type != shownType || (gridView == null && listView == null)) {
            changesJob?.cancel()
            // The old content (loading picture, the other layout) goes once the new one is in place and focused
            staleContent += (0 until contentHolder.childCount).map { contentHolder.getChildAt(it) }
            gridView = null
            listView = null
            if (type == ViewOptionsType.GRID) {
                val adopted = warmedGridView
                warmedGridView = null
                warmingCards = false
                warmedCardCount = 0
                gridView = (adopted ?: LibraryGridView(context)).also { contentHolder.addView(it, FrameLayout.LayoutParams(MATCH, MATCH)) }
            } else {
                stopCardWarming()
                listView = LibraryListView(context).also { contentHolder.addView(it, FrameLayout.LayoutParams(MATCH, MATCH)) }
            }
            shownType = type
            shownItems = null
        }
        gridView?.setItems(
            owner = owner,
            items = items,
            viewOptions = viewOptions,
            sortByName = sortByName,
            look = look,
            initialPosition = position,
            callbacks = callbacks,
            showLogo = showLogo,
            toggles = toggles,
            partial = partial,
        )
        listView?.setItems(
            owner = owner,
            items = items,
            viewOptions = state.viewOptions,
            collectionType = collectionType,
            sortByName = sortByName,
            accent = pageStyle.sectionAccent,
            initialPosition = position,
            callbacks = callbacks,
            partial = partial,
        )
        shownViewOptions = viewOptions
        shownSortByName = sortByName
        shownLook = look
        shownCollectionType = collectionType
        shownPartial = partial
        shownShowLogo = showLogo
        shownToggles = toggles
        if (items !== shownItems) {
            shownItems = items
            changesJob?.cancel()
            changesJob =
                (items as? RequestPager<*>)?.let { pager ->
                    owner.lifecycleScope.launch {
                        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                            pager.changes.collect { updateFocusedItem() }
                        }
                    }
                }
        }
        updateFocusedItem()
    }

    private fun gridCallbacks(state: CollectionFolderState): LibraryGridCallbacks {
        // The views hide their letter bars while opening; never look a letter up in the opening group either
        val opening = isOpening(state)
        return LibraryGridCallbacks(
            onClickItem = { index, item ->
                position = index
                val stampedItem =
                    if (item.destinationOverride == null && item.type != BaseItemKind.PHOTO) {
                        val dest = item.destination(index)
                        if (viewActions.stampDestination(dest)) item.copy(destinationOverride = dest) else item
                    } else {
                        item
                    }
                actions.onClickItem(index, stampedItem)
            },
            onLongClickItem = { index, item, view ->
                position = index
                val long = actions.onLongClickItem
                if (long != null) long(index, item, view) else actions.showContextMenu(index, item, view)
            },
            onClickPlay = { index, item ->
                val custom = actions.onClickPlayRemoteButton
                if (custom != null) custom(index, item) else playItem(index, item)
            },
            letterPosition = { if (opening) -1 else viewActions.positionOfLetter(it) ?: -1 },
            onPosition = { columns, pos ->
                clickedGroup = false
                clickedRandom = false
                val header = pos < columns
                if (header != showHeader) {
                    showHeader = header
                    headerFrame.setExpanded(showHeader || this.state?.items !is DataLoadingState.Success)
                }
                position = pos
                actions.positionCallback?.invoke(columns, pos)
                updateFocusedItem()
                prioritizeVisibleMarks(columns, pos)
            },
        )
    }

    private fun prioritizeVisibleMarks(
        columns: Int,
        pos: Int,
    ) {
        val items = shownItems ?: return
        if (items is RequestPager<*> || items.isEmpty() || columns <= 0) return
        val end = (pos + columns * 3).coerceAtMost(items.size)
        val missing =
            (pos until end).mapNotNull { i ->
                val card = items[i]
                if (card != null && card.type == BaseItemKind.BOX_SET && card.data.childCount == null) card.id else null
            }
        if (missing.isNotEmpty()) viewActions.prioritizeMarks(missing)
    }

    /** `onClickPlayRemoteButton`'s default: a photo album starts its slideshow, anything else plays */
    private fun playItem(
        index: Int,
        item: BaseItem,
    ) {
        val st = state ?: return
        val destination =
            if (item.type == BaseItemKind.PHOTO_ALBUM) {
                Destination.Slideshow(
                    parentId = item.id,
                    index = index,
                    filter = CollectionFolderFilter(filter = st.filter),
                    sortAndDirection = st.sortAndDirection,
                    recursive = true,
                    startSlideshow = true,
                )
            } else {
                Destination.Playback(item)
            }
        viewActions.navigateTo(destination)
    }

    /** `onClickPlayAll`'s default (kept for callers; the old header showed no play-all button) */
    fun playAll(shuffle: Boolean) {
        val st = state ?: return
        val id = config.itemId.toUUIDOrNull() ?: return
        val destination =
            if ((st.item as? DataLoadingState.Success)?.data?.type == BaseItemKind.PHOTO_ALBUM) {
                Destination.Slideshow(
                    parentId = id,
                    index = 0,
                    filter = CollectionFolderFilter(filter = st.filter),
                    sortAndDirection = st.sortAndDirection,
                    recursive = true,
                    startSlideshow = true,
                )
            } else {
                Destination.PlaybackList(
                    itemId = id,
                    startIndex = 0,
                    shuffle = shuffle,
                    recursive = config.recursive,
                    sortAndDirection = st.sortAndDirection,
                    filter = st.filter,
                )
            }
        viewActions.navigateTo(destination)
    }

    private fun updateFocusedItem() {
        val items = shownItems ?: return
        val item = items.getOrNull(position)
        if (item == focusedItem) return
        focusedItem = item
        gridView?.setFocusedItem(item)
        if (state?.viewOptions?.showBackdrop == true && item != null) viewActions.updateBackdrop(item)
    }

    private fun refreshCards() {
        val st = state ?: return
        if (st.items is DataLoadingState.Success) bindItems(st, (st.item as? DataLoadingState.Success)?.data)
    }

    private fun showViewOptions() {
        val st = state ?: return
        optionsPanel =
            viewOptionsPanel(
                value = st.viewOptions,
                defaults = config.defaultViewOptions,
                accent = pageStyle.sectionAccent,
                onChange = viewActions::saveViewOptions,
            ).also { panel ->
                panel.onDismissRequest = { state?.let { viewActions.saveViewOptions(it.viewOptions) } }
                panel.show(fragment.childFragmentManager)
            }
    }

    /** The page was shown again (BACK from a later page): the old page's one-shot focus flags start over */
    fun onPageShown() {
        clickedRandom = false
        clickedGroup = false
    }

    /** BACK: the grid / list jumps to its first item first */
    fun onBackPressed(): Boolean = gridView?.onBackPressed() ?: listView?.onBackPressed() ?: false

    /** Focus the items (grid or list), else the header */
    fun focusContent(): Boolean = focusItems() || focusHeader()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        detached = false
    }

    override fun onDetachedFromWindow() {
        detached = true
        pendingTabTrace = null
        stopCardWarming()
        cancelCollectionFocus()
        changesJob?.cancel()
        optionsPanel?.dismiss()
        optionsPanel = null
        super.onDetachedFromWindow()
    }

    private companion object {
        const val KIND_LOADING = 0
        const val KIND_ERROR = 1
        const val KIND_SUCCESS = 2
        const val WARM_CARD_COUNT = 18
    }
}
