package com.github.damontecres.wholphin.leanback.library

import android.annotation.SuppressLint
import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.doOnPreDraw
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.GridLayoutManager
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.ApprovedHomeLayout
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowViewOptions
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.CardDimens
import com.github.damontecres.wholphin.leanback.theme.NeonSections
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.forHomeRowCard
import com.github.damontecres.wholphin.leanback.theme.typeAccent
import com.github.damontecres.wholphin.leanback.widget.card.BannerCardView
import com.github.damontecres.wholphin.leanback.widget.card.BaseCardView
import com.github.damontecres.wholphin.leanback.widget.card.CardCallbacks
import com.github.damontecres.wholphin.leanback.widget.card.CardImageScale
import com.github.damontecres.wholphin.leanback.widget.card.CardPresenter
import com.github.damontecres.wholphin.leanback.widget.card.CardRowAdapter
import com.github.damontecres.wholphin.leanback.widget.card.CardRowStyle
import com.github.damontecres.wholphin.leanback.widget.card.CardRowView
import com.github.damontecres.wholphin.leanback.widget.card.CardViewPool
import com.github.damontecres.wholphin.leanback.widget.card.GenreCardView
import com.github.damontecres.wholphin.leanback.widget.card.PendingPosterRowView
import com.github.damontecres.wholphin.leanback.widget.card.PlaceholderRowView
import com.github.damontecres.wholphin.leanback.widget.card.StudioCardView
import com.github.damontecres.wholphin.leanback.widget.card.ViewMoreSpec
import com.github.damontecres.wholphin.leanback.widget.card.clipToOwnHeight
import com.github.damontecres.wholphin.leanback.widget.card.steadyWhenHeld
import com.github.damontecres.wholphin.leanback.widget.control.ErrorView
import com.github.damontecres.wholphin.leanback.widget.control.LoadingPageView
import com.github.damontecres.wholphin.leanback.widget.dialog.ContextMenuHelper
import com.github.damontecres.wholphin.leanback.widget.text.FittedDetailHeaderLayout
import com.github.damontecres.wholphin.leanback.widget.text.HeaderDimens
import com.github.damontecres.wholphin.leanback.widget.text.enabledDisplayToggles
import com.github.damontecres.wholphin.leanback.widget.text.focusClearancePx
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.ui.components.ContextMenuProvider
import com.github.damontecres.wholphin.ui.components.ErrorViewModel
import com.github.damontecres.wholphin.ui.components.RecommendedState
import com.github.damontecres.wholphin.ui.components.RecommendedViewModel
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.ui.util.ResArgStringProvider
import com.github.damontecres.wholphin.ui.util.ResStringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.BaseItemKind
import java.util.UUID
import kotlin.math.max

/**
 * A library's Recommended tab (`RecommendedContent` with Home's row list, `HomePageContent`): the focused item's header
 * above rows of cards (Continue watching, Recently released / added, Top unwatched, Suggestions, the streaming services'
 * Top 10). Rows still loading or failed keep their slots. Empty rows take no space.
 *
 * - The rows use the library's Home card appearance (WeaselTV: the approved Home presentation).
 * - [splitTitles] (Movies and TV Shows, WeaselTV): split headings ("JUST" over "RELEASED"), and while the first row
 *   with cards is focused the header is the compact one; below it the normal Home header.
 * - WeaselTV: the header is scaled to leave room for the focused row and the next row's heading; it stays hidden until
 *   the focused row has been measured. The focused row scrolls to 4dp below the header (50dp on other themes).
 * - Focus enters the rows at the row and card focused last; the first time at the first row with cards.
 * - The focused item feeds the backdrop. OK opens an item, the play key plays it, OK held opens its context menu, View
 *   more opens the full list.
 */
@SuppressLint("ViewConstructor")
class RecommendedContentView(
    context: Context,
    private val fragment: DestinationFragment,
    private val page: LibraryTabbedPageView,
    private val viewModel: RecommendedViewModel,
    private val errorViewModel: ErrorViewModel,
    private val splitTitles: Boolean,
    private val headerBox: HeaderDimens.HeaderBox,
    /** The focused row and card, counting only rows that are shown (`onFocusPosition`) */
    private val onFocusPosition: (RowColumn) -> Unit,
) : FrameLayout(context),
    LibraryTabContent {
    override val view: View get() = this

    private val neon = AppTheme.isNeon
    private val fast = PerfFeatures.navigation
    private val presentation = mutableMapOf<HomeRowViewOptions, HomeRowViewOptions>()
    private var shownKind = -1
    private var rowsView: RowsView? = null
    private var overlay: View? = null
    private var entryCancelled = false
    private var lastState: RecommendedState? = null

    /** The row and card the context menu is for (the old page read its focus position) */
    private var menuPosition = RowColumn(-1, -1)

    private val contextMenu by lazy {
        ContextMenuHelper(
            fragment,
            object : ContextMenuProvider {
                override fun isAdministrator(): Boolean =
                    viewModel.serverRepository.currentUserDto
                        ?.policy
                        ?.isAdministrator == true

                override fun navigateTo(destination: Destination) = viewModel.navigationManager.navigateTo(destination)

                override fun canDelete(
                    item: BaseItem,
                    appPreferences: AppPreferences,
                ): Boolean = viewModel.canDelete(item, appPreferences)

                override fun deleteItem(
                    index: Int,
                    item: BaseItem,
                ) = viewModel.deleteItem(menuPosition, item)

                override fun setWatched(
                    position: Int,
                    itemId: UUID,
                    played: Boolean,
                ) = viewModel.setWatched(menuPosition, itemId, played)

                override fun setFavorite(
                    position: Int,
                    itemId: UUID,
                    favorite: Boolean,
                ) = viewModel.setFavorite(menuPosition, itemId, favorite)

                override fun sendReportFor(itemId: UUID) = viewModel.serverReportService.sendMediaReportFor(itemId)
            },
        ) { fragment.preferences }
    }

    init {
        clipChildren = false
        clipToPadding = false
    }

    /** Show the ViewModel's state */
    fun bind(state: RecommendedState) {
        if (!viewModel.currentSession) {
            rowsView?.cancelFocus()
            visibility = GONE
            return
        }
        lastState = state
        when (val loading = state.loading) {
            is LoadingState.Error -> {
                if (shownKind != KIND_ERROR) {
                    shownKind = KIND_ERROR
                    showOverlay(ErrorView(context, loading, errorViewModel::sendLogs))
                }
            }

            LoadingState.Pending -> {
                // On the fast path the shell focuses the selected tab once. Replacing a
                // focused loader can make Android restore that tab in the middle of layout.
                if (shownKind != KIND_PENDING) {
                    shownKind = KIND_PENDING
                    if (fast) return
                    val holder =
                        View(context).apply {
                            isFocusable = true
                            isFocusableInTouchMode = false
                            if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
                        }
                    showOverlay(holder)
                    if (fragment.isTopScreen && isShown) holder.requestFocus()
                }
            }

            LoadingState.Loading -> {
                if (shownKind != KIND_LOADING) {
                    shownKind = KIND_LOADING
                    showOverlay(LoadingPageView(context, focusEnabled = !fast))
                }
            }

            LoadingState.Success -> {
                if (shownKind != KIND_SUCCESS) {
                    shownKind = KIND_SUCCESS
                    showOverlay(null)
                }
                val rows =
                    rowsView ?: RowsView(context).also {
                        rowsView = it
                        addView(it, LayoutParams(MATCH, MATCH))
                    }
                rows.visibility = VISIBLE
                rows.setRows(if (fast) state.rows else presentRows(state.rows))
            }
        }
    }

    /** WeaselTV: the approved Home presentation with the library's card appearance (`LocalHomeCardAppearance`) */
    private fun presentRows(rows: List<HomeRowLoadingState>): List<HomeRowLoadingState> {
        if (!neon) return rows
        val appearance = fragment.pageStyle.homeCardAppearance
        return rows.map { row ->
            if (row is HomeRowLoadingState.Success) {
                row.copy(viewOptions = ApprovedHomeLayout.applyPresentation(row.viewOptions).copy(cardAppearance = appearance))
            } else {
                row
            }
        }
    }

    private fun showOverlay(view: View?) {
        val old = overlay
        overlay = view
        if (view != null) {
            rowsView?.cancelFocus()
            addView(view, LayoutParams(MATCH, MATCH))
            rowsView?.visibility = GONE
        }
        old?.let { removeView(it) }
    }

    override fun onShown(firstTime: Boolean) {
        entryCancelled = false
        viewModel.init(if (fast) fragment.preferences else null)
        if (fast || !firstTime) rowsView?.resumeFocus()
    }

    override fun canReuseFromMenu(): Boolean = fast && rowsView != null && lastState?.let(viewModel::canReuseFromMenu) == true

    internal fun pauseOffStack() = viewModel.pauseOffStack()

    internal fun cancelEntry() {
        if (!fast) return
        entryCancelled = true
        rowsView?.cancelEntry()
    }

    /** A fresh drawer selection may already have a laid-out row from the same verified session. */
    internal fun focusEntry(restoring: Boolean): Boolean {
        if (!fast || !viewModel.currentSession || shownKind == KIND_ERROR) return false
        entryCancelled = false
        if (shownKind == KIND_SUCCESS && rowsView?.focusEntry(restoring) == true) return true
        return page.focusSelectedTab()
    }

    override fun onPageShownAgain() {
        viewModel.init(if (fast) fragment.preferences else null)
    }

    override fun onPageStyleChanged() {
        presentation.clear()
        if (!fast) lastState?.let { bind(it) }
        rowsView?.rebindAll()
    }

    /** Only materialize the approved options for rows that are actually bound. */
    private fun optionsFor(row: HomeRowLoadingState.Success): HomeRowViewOptions =
        if (!fast || !neon) {
            row.viewOptions
        } else {
            presentation.getOrPut(row.viewOptions) {
                ApprovedHomeLayout.applyPresentation(row.viewOptions).copy(cardAppearance = fragment.pageStyle.homeCardAppearance)
            }
        }

    /** `recommendedRowHeading`: split WeaselTV headings as (title, kicker) */
    private fun heading(row: HomeRowLoadingState): Pair<String, String?> {
        val title = row.title
        return when ((title as? ResStringProvider)?.stringResId) {
            R.string.continue_watching, R.string.next_up -> {
                context.getString(R.string.continue_watching) to "${context.getString(R.string.next_up)} &"
            }

            R.string.recently_released -> {
                context.getString(R.string.recommended_title_released) to context.getString(R.string.recommended_kicker_just)
            }

            R.string.recently_added -> {
                context.getString(R.string.recommended_title_added) to context.getString(R.string.recommended_kicker_just)
            }

            R.string.top_unwatched -> {
                context.getString(R.string.recommended_title_unwatched) to context.getString(R.string.recommended_kicker_top_rated)
            }

            R.string.suggestions -> {
                context.getString(R.string.suggestions) to context.getString(R.string.recommended_kicker_your)
            }

            else -> {
                if ((title as? ResArgStringProvider)?.stringResId == R.string.recommended_title_on_service) {
                    // A streaming service's Top 10: "TOP 10" over "ON NETFLIX"
                    title.getString(context) to context.getString(R.string.quick_list_top_10)
                } else {
                    title.getString(context) to null
                }
            }
        }
    }

    /** The header, the rows, focus and measurements (`HomePageContent`) */
    private inner class RowsView(
        context: Context,
    ) : LinearLayout(context) {
        private val headerFit = FittedDetailHeaderLayout(context)
        private val list = VerticalGridView(context)
        private val header = LibraryItemHeaderView(context, cards = list)
        private val adapter = RowsAdapter()
        private var rows: List<HomeRowLoadingState> = emptyList()
        private var position = RowColumn(-1, -1)
        private var firstFocused = false
        private var firstBound = false
        private var measuredFocus = false
        private var pendingFocus: OneShotPreDrawListener? = null
        private var pendingPlay: Job? = null
        private val rowAdapters = HashMap<Int, CardRowAdapter<BaseItem>>()

        /** The rows' cards, shared between rows (every row's [HomeCardPresenter] makes the same card for a view type) */
        private val cardPool = CardViewPool()
        private val rowSelections = HashMap<Int, Int>()
        private val rowHeights = HashMap<Int, Int>()
        private val titleHeights = HashMap<Int, Int>()
        private var focusedItem: BaseItem? = null
        private var headerShown: Pair<BaseItem?, Boolean>? = null
        private val insetStart = if (neon) context.dp(CardDimens.NEON_RULE_INSET_START_DP) else 0
        private val insetEnd = if (neon) context.dp(CardDimens.NEON_RULE_INSET_END_DP) else 0

        init {
            orientation = VERTICAL
            clipChildren = false
            clipToPadding = false
            list.clipToOwnHeight()
            headerFit.addView(header, ViewGroup.LayoutParams(MATCH, WRAP))
            HeaderDimens.apply(header, headerBox)
            addView(headerFit, LayoutParams(MATCH, WRAP))
            list.clipChildren = false
            list.clipToPadding = false
            list.itemAnimator = null
            list.setNumColumns(1)
            // UP from the first row leaves the list (to the tabs and buttons above it), as the Compose list did; a Leanback list keeps focus at its ends by default
            (list.layoutManager as? GridLayoutManager)?.setFocusOutAllowed(true, false)
            list.setPadding(0, 0, 0, context.dp(CardDimens.HEIGHT_2X3_DP))
            // The focused row's top at 4dp (WeaselTV) / 50dp below the list's top; the first row stays at the top
            list.windowAlignment = BaseGridView.WINDOW_ALIGN_LOW_EDGE
            list.windowAlignmentOffset = context.dp(if (neon) 4 else 50)
            list.windowAlignmentOffsetPercent = BaseGridView.WINDOW_ALIGN_OFFSET_PERCENT_DISABLED
            list.itemAlignmentOffset = 0
            list.itemAlignmentOffsetPercent = 0f
            list.isItemAlignmentOffsetWithPadding = false
            list.adapter = adapter
            list.steadyWhenHeld()
            addView(
                list,
                LayoutParams(MATCH, 0, 1f).apply {
                    // The rows lie across the page gutters so their rules reach the side menu and the screen edge
                    marginStart = -insetStart
                    marginEnd = -insetEnd
                },
            )
        }

        private fun hasContent(row: HomeRowLoadingState?) = row is HomeRowLoadingState.Success && row.items.isNotEmpty()

        private var firstContent = -1

        // A Recommended library uses the same presentation for every request, including service rows.
        private val firstRow get() = rows.getOrNull(firstContent) as? HomeRowLoadingState.Success

        fun setRows(newRows: List<HomeRowLoadingState>) {
            val old = rows
            if (fast && newRows === old) {
                takeFirstFocus()
                return
            }
            if (!firstFocused && position.row < 0) {
                viewModel.savedPosition(newRows)?.let {
                    position = it
                    rowSelections[it.row] = it.column
                }
            }
            val oldFirst = firstContent
            val oldOptions = firstRow?.viewOptions
            val visualBefore = if (fast && list.hasFocus()) visualPosition() else null
            rows = newRows
            firstContent = newRows.indexOfFirst { hasContent(it) }
            if (fast) {
                val optionsChanged = oldOptions != firstRow?.viewOptions
                val before = position
                if (old.isNotEmpty() && before.row >= 0) {
                    position = recommendedPosition(old, newRows, before)
                    if (position.row >= 0) rowSelections[position.row] = position.column
                } else if (before.row < 0) {
                    if (firstContent >= 0) position = RowColumn(firstContent, 0)
                }
                val restore = list.hasFocus() && before.row != position.row
                for (i in 0 until minOf(old.size, newRows.size)) {
                    val prior = old[i]
                    val next = newRows[i]
                    if (prior === next || prior == next) {
                        if (!next.completed && (optionsChanged || (i < oldFirst) != (i < firstContent))) {
                            adapter.notifyItemChanged(i)
                        }
                        continue
                    }
                    if (prior is HomeRowLoadingState.Success && next is HomeRowLoadingState.Success &&
                        prior.title == next.title && prior.viewOptions == next.viewOptions && hasContent(prior) && hasContent(next)
                    ) {
                        if (i != position.row) rowSelections[i]?.let { rowSelections[i] = recommendedColumn(prior, next, it) }
                        adapter.notifyItemChanged(i, CARDS_CHANGED)
                    } else {
                        if (i != position.row) rowSelections.remove(i)
                        adapter.notifyItemChanged(i)
                    }
                }
                if (old.size < newRows.size) adapter.notifyItemRangeInserted(old.size, newRows.size - old.size)
                if (old.size > newRows.size) {
                    adapter.notifyItemRangeRemoved(newRows.size, old.size - newRows.size)
                    for (i in newRows.size until old.size) rowSelections.remove(i)
                }
                if (restore || (pendingFocus != null && before != position)) {
                    cancelFocus()
                    firstFocused = false
                }
                // A previously hidden row can arrive above an attached, still-focused card.
                // Recalculate the tab state even when Leanback fires no new focus callback.
                if (!restore && visualBefore != null) {
                    visualPosition()?.takeIf { it != visualBefore }?.let(onFocusPosition)
                }
            } else if (old.isNotEmpty() && old.size < newRows.size && old == newRows.take(old.size)) {
                adapter.notifyItemRangeInserted(old.size, newRows.size - old.size)
            } else if (old.size != newRows.size) {
                @Suppress("NotifyDataSetChanged")
                adapter.notifyDataSetChanged()
            } else {
                newRows.indices.forEach { if (old[it] != newRows[it]) adapter.notifyItemChanged(it) }
            }
            updateFocusedItem()
            takeFirstFocus()
        }

        fun rebindAll() {
            rowAdapters.clear()
            @Suppress("NotifyDataSetChanged")
            adapter.notifyDataSetChanged()
            bindHeader(force = true)
        }

        /** `takeFocus`: once, on the remembered row, else on the first row with cards when it arrives */
        private fun takeFirstFocus() {
            if (entryCancelled || firstFocused || pendingFocus != null || rows.isEmpty()) return
            if (!fragment.isTopScreen || !isAttachedToWindow || !viewModel.currentSession) return
            val target =
                if (position.row >= 0 && (!fast || hasContent(rows.getOrNull(position.row)))) {
                    position.row.coerceIn(0, rows.lastIndex)
                } else {
                    firstContent.takeIf { it >= 0 } ?: return
                }
            PerfTrace.stage("library_focus_requested")
            if (fast) {
                focusAttachedCard(target)
            } else {
                firstFocused = true
                focusRow(target)
            }
        }

        fun cancelFocus() {
            pendingFocus?.removeListener()
            pendingFocus = null
        }

        fun cancelEntry() {
            cancelFocus()
            pendingPlay?.cancel()
        }

        fun focusEntry(restoring: Boolean): Boolean {
            cancelFocus()
            if (!restoring) focusedItem?.let(viewModel::updateBackdrop)
            if (isShown && focusCard(position.row)) return true
            resumeFocus()
            return false
        }

        private fun focusCard(index: Int): Boolean {
            val target = rows.getOrNull(index) as? HomeRowLoadingState.Success ?: return false
            val column = rowSelections[index]?.takeIf { it >= 0 } ?: 0
            if (target.items.getOrNull(column) == null && !(target.showViewMore && column == target.items.size)) return false
            val row = list.findViewHolderForAdapterPosition(index)?.itemView as? CardRowView ?: return false
            val card = row.strip.findViewHolderForAdapterPosition(column)?.itemView as? BaseCardView ?: return false
            return card.isAttachedToWindow && card.isShown && card.isLaidOut && card.frame.requestFocus()
        }

        private fun focusAttachedCard(index: Int) {
            if (list.selectedPosition != index) list.selectedPosition = index
            pendingFocus =
                list.doOnPreDraw {
                    pendingFocus = null
                    if (entryCancelled || firstFocused || !isShown || !fragment.isTopScreen ||
                        !viewModel.currentSession || !hasContent(rows.getOrNull(index))
                    ) {
                        return@doOnPreDraw
                    }
                    if (!page.permitsEntry(this@RecommendedContentView)) {
                        entryCancelled = true
                        return@doOnPreDraw
                    }
                    focusCard(index)
                }
            list.invalidate()
        }

        override fun onDetachedFromWindow() {
            cancelEntry()
            super.onDetachedFromWindow()
        }

        private fun focusRow(index: Int) {
            list.setSelectedPosition(index) { holder -> holder.itemView.requestFocus() }
            // Before the row is laid out the list holds focus and hands it to the row (Leanback)
            if (!list.hasFocus()) list.requestFocus()
        }

        fun resumeFocus() {
            cancelFocus()
            firstFocused = false
            takeFirstFocus()
        }

        private fun onCardFocused(
            row: Int,
            column: Int,
        ) {
            if (row !in rows.indices || !viewModel.currentSession) return
            if (fast) {
                pendingPlay?.cancel()
                cancelFocus()
                entryCancelled = false
                firstFocused = true
            }
            if (!measuredFocus && fragment.isTopScreen && isShown &&
                (rows[row] as? HomeRowLoadingState.Success)?.items?.getOrNull(column) != null
            ) {
                measuredFocus = true
                PerfTrace.stage("library_card_focused")
            }
            position = RowColumn(row, column)
            viewModel.approaching(row, column, rows)
            rowSelections[row] = column
            visualPosition()?.let(onFocusPosition)
            updateFocusedItem()
            updateHeaderBudget()
        }

        private fun visualPosition(): RowColumn? {
            val row = position.row
            if (row !in rows.indices) return null
            val emptyBefore = (0 until row).count { adapter.getItemViewType(it) == TYPE_EMPTY }
            return RowColumn(row - emptyBefore, position.column)
        }

        private fun updateFocusedItem() {
            val item = (rows.getOrNull(position.row) as? HomeRowLoadingState.Success)?.items?.getOrNull(position.column)
            if (item != focusedItem) {
                focusedItem = item
                item?.let(viewModel::updateBackdrop)
            }
            bindHeader()
        }

        private fun bindHeader(force: Boolean = false) {
            val split = splitTitles && neon
            val compact = split && position.row <= firstContent
            val key = focusedItem to compact
            if (!force && key == headerShown) return
            headerShown = key
            // Below the first row the normal Home header and its padding
            HeaderDimens.apply(header, if (split && position.row > firstContent) HeaderDimens.home() else headerBox)
            val prefs = fragment.preferences.appPreferences
            header.bind(
                focusedItem,
                fragment.pageStyle,
                showLogo = prefs.interfacePreferences.showLogos,
                compactLogo = split,
                compactDetails = compact,
                toggles = enabledDisplayToggles(prefs),
            )
        }

        /**
         * Initial Neon row height estimate directly from [ApprovedHomeLayout] / [HomeRowViewOptions]
         * so [headerFit] lays out at full opacity on the very first measure pass without a second pass.
         */
        private fun estimatedRowMetrics(): Pair<Int, Int> {
            val options = firstRow?.let(::optionsFor) ?: ApprovedHomeLayout.apply(HomeRowViewOptions())
            val titleSize = options.titleSizeSp.toFloat()
            val titleLineDp = titleSize * 1.2f
            val kickerLineDp = if (splitTitles) titleSize * 0.5f * 1.2f else 0f
            val ruleDp = options.titleDividerGapDp + options.dividerThicknessDp
            val titleHeightPx = context.dp(titleLineDp + kickerLineDp + ruleDp)
            val cardHeightPx = context.dp(options.heightDp)
            val baseVerticalPx = context.dp(options.verticalPaddingDp + (options.extraVerticalPaddingDp ?: 0))
            val clearancePx = focusClearancePx(context, options.cardAppearance, cardHeightPx)
            val stripVerticalPx = max(baseVerticalPx, clearancePx) * 2
            val rowHeightPx =
                titleHeightPx + context.dp(options.dividerGapDp) + cardHeightPx + stripVerticalPx + context.dp(options.rowGapDp)
            return rowHeightPx to titleHeightPx
        }

        private fun computeHeaderBudget(totalHeight: Int): Int? {
            if (!neon || totalHeight <= 0) return null
            val focusedIndex = position.row.coerceAtLeast(0)
            val measuredRowHeight = rowHeights[focusedIndex]
            val measuredTitleHeight = titleHeights[focusedIndex]
            val (estRowHeight, estTitleHeight) =
                if (measuredRowHeight == null || measuredTitleHeight == null) {
                    estimatedRowMetrics()
                } else {
                    measuredRowHeight to measuredTitleHeight
                }
            val rowHeight = measuredRowHeight ?: estRowHeight
            val titleHeight = measuredTitleHeight ?: estTitleHeight
            val nextIndex = ((focusedIndex + 1) until rows.size).firstOrNull { hasContent(rows[it]) }
            val nextTitle = nextIndex?.let { titleHeights[it] ?: titleHeight } ?: 0
            return max(totalHeight - (rowHeight + nextTitle) - context.dp(16), context.dp(1))
        }

        /** WeaselTV: keep the focused row and the next row's heading below the header */
        private fun updateHeaderBudget(totalHeight: Int = height) {
            val budget = computeHeaderBudget(totalHeight) ?: return
            headerFit.fillHeight = true
            if (headerFit.maxHeightPx != budget) headerFit.maxHeightPx = budget
            if (headerFit.alpha < 1f) headerFit.alpha = 1f
        }

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            if (neon) {
                val specHeight = MeasureSpec.getSize(heightMeasureSpec)
                if (specHeight > 0) updateHeaderBudget(specHeight)
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        override fun onSizeChanged(
            w: Int,
            h: Int,
            oldw: Int,
            oldh: Int,
        ) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (neon && h > 0 && computeHeaderBudget(h) != headerFit.maxHeightPx) {
                post { updateHeaderBudget() }
            }
        }

        private fun rowAccentFor(item: BaseItem?): Int {
            val rowColor = fragment.pageStyle.sectionAccent
            return if (item != null &&
                item.type in listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES, BaseItemKind.SEASON, BaseItemKind.EPISODE)
            ) {
                if (rowColor == NeonSections.StandUpComedy.border ||
                    rowColor == NeonSections.Sports.border
                ) {
                    rowColor
                } else {
                    typeAccent(item.type)
                }
            } else {
                rowColor
            }
        }

        private fun adapterFor(rowIndex: Int): CardRowAdapter<BaseItem> =
            rowAdapters.getOrPut(rowIndex) {
                CardRowAdapter(
                    presenter = HomeCardPresenter { rows.getOrNull(rowIndex) as? HomeRowLoadingState.Success },
                    callbacks =
                        CardCallbacks(
                            onClick = {
                                _,
                                item,
                                ->
                                if (viewModel.currentSession) {
                                    val destination = item.destination()
                                    val epoch =
                                        ((viewModel.serverRepository.sessionEpoch as kotlinx.coroutines.flow.StateFlow<*>).value as? Long)
                                            ?: -1L
                                    val userId = viewModel.serverRepository.currentUser?.id
                                    when (destination) {
                                        is Destination.MediaItem -> destination.stampOpening(epoch, userId)
                                        is Destination.SeriesOverview -> destination.stampOpening(epoch, userId)
                                        else -> Unit
                                    }
                                    viewModel.navigationManager.navigateTo(destination)
                                }
                            },
                            onLongClick = { index, item ->
                                if (!viewModel.currentSession) return@CardCallbacks
                                menuPosition = RowColumn(rowIndex, index)
                                position = menuPosition
                                contextMenu.showContextMenu(index, item, findFocus())
                            },
                            onFocus = { index, _ -> onCardFocused(rowIndex, index) },
                            onKey = { _, item, event ->
                                if (event.action == KeyEvent.ACTION_UP && isPlayKey(event.keyCode) && item?.playable == true &&
                                    viewModel.currentSession
                                ) {
                                    if (fast) play(rowIndex, item) else viewModel.navigationManager.navigateTo(Destination.Playback(item))
                                    true
                                } else {
                                    false
                                }
                            },
                        ),
                )
            }

        private fun play(
            index: Int,
            item: BaseItem,
        ) {
            pendingPlay?.cancel()
            pendingPlay =
                fragment.viewLifecycleOwner.lifecycleScope.launch {
                    val target = viewModel.playbackFor(index, item)
                    if (!fragment.isTopScreen || !isShown || !list.hasFocus() || !viewModel.currentSession ||
                        position.row != index || focusedItem?.id != item.id
                    ) {
                        return@launch
                    }
                    if (target != null) {
                        viewModel.navigationManager.navigateTo(target)
                    } else {
                        showToast(context, context.getString(R.string.no_results))
                    }
                }
        }

        /** `HomePageCardContent` for a Recommended row: genre and studio cards, else banner cards (with titles if set) */
        private inner class HomeCardPresenter(
            private val row: () -> HomeRowLoadingState.Success?,
        ) : CardPresenter<BaseItem>() {
            private val keys = hashSetOf<UUID>()

            override fun viewType(
                item: BaseItem?,
                position: Int,
            ): Int =
                when (item?.type) {
                    BaseItemKind.GENRE -> 1
                    BaseItemKind.STUDIO -> 2
                    else -> 0
                }

            override fun create(
                parent: ViewGroup,
                viewType: Int,
            ): BaseCardView =
                when (viewType) {
                    1 -> GenreCardView(parent.context)
                    2 -> StudioCardView(parent.context)
                    else -> BannerCardView(parent.context)
                }

            override fun key(
                item: BaseItem?,
                position: Int,
            ): Any {
                if (!fast) return position
                // CardRowAdapter builds keys once, in order. A repeated service-list ID still needs a unique key.
                if (position == 0) keys.clear()
                return if (item != null && keys.add(item.id)) item.id else position
            }

            override fun bind(
                card: BaseCardView,
                item: BaseItem?,
                position: Int,
                cellWidthPx: Int,
            ) {
                val options = row()?.let(::optionsFor) ?: HomeRowViewOptions()
                val style = fragment.pageStyle.forHomeRowCard(options, rowAccentFor(item), null)
                val heightPx = card.context.dp(options.heightDp)
                when (card) {
                    is GenreCardView -> {
                        card.bind(item?.id, item?.name, item?.imageUrlOverride, style, heightPx = heightPx)
                    }

                    is StudioCardView -> {
                        card.bind(item?.id, item?.name, item?.imageUrlOverride, style, heightPx = heightPx)
                    }

                    is BannerCardView -> {
                        val episode = item?.type == BaseItemKind.EPISODE
                        card.bind(
                            item = item,
                            style = style,
                            name = item?.data?.seriesName ?: item?.name,
                            cardHeightDp = options.heightDp.toFloat(),
                            aspectRatio = (if (episode) options.episodeAspectRatio else options.aspectRatio).ratio,
                            cornerText = item?.episodeUnplayedCornerText,
                            played = item?.data?.userData?.played ?: false,
                            favorite = item?.favorite ?: false,
                            playPercent = item?.data?.userData?.playedPercentage ?: 0.0,
                            imageType = (if (episode) options.episodeImageType else options.imageType).imageType,
                            imageScale = CardImageScale.from(if (episode) options.episodeContentScale else options.contentScale),
                            useSeriesForPrimary = options.useSeries,
                            withTitle = options.showTitles,
                            title = item?.cardTitle,
                            subtitle = item?.cardSubtitle,
                        )
                    }
                }
            }
        }

        private inner class RowsAdapter : RecyclerView.Adapter<RowHolder>() {
            init {
                setHasStableIds(true)
            }

            override fun getItemCount(): Int = rows.size

            override fun getItemId(position: Int): Long = position.toLong()

            override fun getItemViewType(position: Int): Int =
                when (val row = rows[position]) {
                    is HomeRowLoadingState.Success -> {
                        if (row.items.isNotEmpty()) TYPE_ROW else TYPE_EMPTY
                    }

                    is HomeRowLoadingState.Error -> {
                        TYPE_PLACEHOLDER
                    }

                    // No stack of placeholders above the first selectable title. Keep adapter indices stable.
                    else -> {
                        when {
                            !fast -> TYPE_PLACEHOLDER
                            position < firstContent -> TYPE_EMPTY
                            else -> TYPE_PENDING
                        }
                    }
                }

            override fun onCreateViewHolder(
                parent: ViewGroup,
                viewType: Int,
            ): RowHolder {
                val view: View =
                    when (viewType) {
                        TYPE_ROW -> CardRowView(parent.context).also { it.strip.setRecycledViewPool(cardPool) }
                        TYPE_PLACEHOLDER -> PlaceholderRowView(parent.context)
                        TYPE_PENDING -> PendingPosterRowView(parent.context)
                        else -> View(parent.context)
                    }
                view.layoutParams = RecyclerView.LayoutParams(MATCH, if (viewType == TYPE_EMPTY) 0 else WRAP)
                val holder = RowHolder(view)
                if (fast && view is CardRowView) {
                    // A nested strip can lay out after the parent's first pre-draw. Focus the card directly
                    // instead of bouncing through takeFirstFocus() -> doOnPreDraw for another frame.
                    view.strip.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                        val rowIndex = holder.bindingAdapterPosition
                        if (rowIndex != RecyclerView.NO_POSITION && rowIndex == position.row) {
                            if (!entryCancelled && !firstFocused && isShown && fragment.isTopScreen &&
                                viewModel.currentSession && hasContent(rows.getOrNull(rowIndex))
                            ) {
                                if (!page.permitsEntry(this@RecommendedContentView)) {
                                    entryCancelled = true
                                } else if (focusCard(rowIndex)) {
                                    cancelFocus()
                                    firstFocused = true
                                } else if (pendingFocus == null) {
                                    takeFirstFocus()
                                }
                            }
                        }
                    }
                }
                view.addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
                    val index = holder.bindingAdapterPosition
                    if (index == RecyclerView.NO_POSITION) return@addOnLayoutChangeListener
                    val lp = v.layoutParams as? ViewGroup.MarginLayoutParams
                    val h = bottom - top + (lp?.bottomMargin ?: 0)
                    val titleH = (v as? CardRowView)?.titleView?.height ?: (v as? PendingPosterRowView)?.titleView?.height
                    var changed = rowHeights.put(index, h) != h
                    if (titleH != null) changed = (titleHeights.put(index, titleH) != titleH) || changed
                    if (changed && computeHeaderBudget(height) != headerFit.maxHeightPx) post { updateHeaderBudget() }
                }
                if (view is PlaceholderRowView) {
                    view.setOnFocusChangeListener { _, focused -> if (focused) onCardFocused(holder.bindingAdapterPosition, 0) }
                }
                return holder
            }

            override fun onBindViewHolder(
                holder: RowHolder,
                position: Int,
            ) = bindRow(holder, position, cardsOnly = false)

            override fun onBindViewHolder(
                holder: RowHolder,
                position: Int,
                payloads: MutableList<Any>,
            ) = bindRow(holder, position, cardsOnly = CARDS_CHANGED in payloads)

            private fun bindRow(
                holder: RowHolder,
                position: Int,
                cardsOnly: Boolean,
            ) {
                val row = rows[position]
                val view = holder.itemView
                val margins = view.layoutParams as RecyclerView.LayoutParams
                if (holder.itemViewType == TYPE_EMPTY) {
                    margins.bottomMargin = 0
                    return
                }
                val accent = fragment.pageStyle.sectionAccent
                if (view is PendingPosterRowView) {
                    val options = firstRow?.let(::optionsFor) ?: HomeRowViewOptions()
                    val (title, kicker) = if (splitTitles && neon) heading(row) else row.title.getString(context) to null
                    view.bind(
                        title,
                        kicker,
                        accent,
                        fragment.pageStyle,
                        options,
                        insetStart,
                        insetEnd,
                        episode = (row.title as? ResStringProvider)?.stringResId == R.string.next_up,
                    )
                    margins.bottomMargin = context.dp(if (neon) options.rowGapDp else 8)
                    return
                }
                val gap = if (neon && row is HomeRowLoadingState.Success) optionsFor(row).rowGapDp else 8
                margins.bottomMargin = view.context.dp(gap)
                when (row) {
                    is HomeRowLoadingState.Loading, is HomeRowLoadingState.Pending -> {
                        (view as PlaceholderRowView).bind(
                            row.title.getString(context),
                            context.getString(R.string.loading),
                            accent,
                            focusableRow = !fast,
                            insetStartPx = insetStart,
                            insetEndPx = insetEnd,
                        )
                    }

                    is HomeRowLoadingState.Error -> {
                        (view as PlaceholderRowView).bind(
                            row.title.getString(context),
                            row.localizedMessage,
                            accent,
                            isError = true,
                            focusableRow = !fast,
                            insetStartPx = insetStart,
                            insetEndPx = insetEnd,
                        )
                    }

                    is HomeRowLoadingState.Success -> {
                        val rowView = view as? CardRowView ?: return
                        val options = optionsFor(row)
                        if (!cardsOnly) {
                            val (title, kicker) = if (splitTitles && neon) heading(row) else row.title.getString(context) to null
                            rowView.setup(
                                title = title,
                                titleAccent = accent,
                                pageStyle = fragment.pageStyle,
                                style = CardRowStyle.forHomeRow(options, insetStart, insetEnd),
                                kicker = kicker,
                            )
                        }
                        val adapter = adapterFor(position)
                        rowView.setCards(
                            adapter,
                            row.items,
                            viewMore =
                                if (row.showViewMore) {
                                    val viewMoreStyle = fragment.pageStyle.forHomeRowCard(options, accent, null)
                                    val episode = row.items.lastOrNull()?.type == BaseItemKind.EPISODE
                                    ViewMoreSpec(
                                        bind = {
                                            it.bind(
                                                viewMoreStyle,
                                                aspectRatio = (if (episode) options.episodeAspectRatio else options.aspectRatio).ratio,
                                                heightPx = context.dp(options.heightDp),
                                                showTitle = options.showTitles,
                                            )
                                        },
                                        onClick = { viewModel.onClickViewMore(RowColumn(position, row.items.size), row) },
                                        onFocus = { onCardFocused(position, row.items.size) },
                                    )
                                } else {
                                    null
                                },
                        )
                        rowSelections[position]?.let { if (rowView.strip.selectedPosition != it) rowView.strip.selectedPosition = it }
                        if (!firstBound) {
                            firstBound = true
                            val token = PerfTrace.token()
                            PerfTrace.stage("library_row_bound", token)
                            list.doOnPreDraw {
                                if (isShown && fragment.isTopScreen) PerfTrace.stage("library_layout", token)
                            }
                        }
                    }
                }
            }

            override fun onViewRecycled(holder: RowHolder) {
                val index = holder.bindingAdapterPosition
                val view = holder.itemView
                if (view is CardRowView && index != RecyclerView.NO_POSITION && view.strip.selectedPosition >= 0) {
                    rowSelections[index] = view.strip.selectedPosition
                }
            }
        }
    }

    private class RowHolder(
        view: View,
    ) : RecyclerView.ViewHolder(view)

    private companion object {
        val CARDS_CHANGED = Any()
        const val KIND_ERROR = 0
        const val KIND_PENDING = 1
        const val KIND_LOADING = 2
        const val KIND_SUCCESS = 3

        const val TYPE_ROW = 0
        const val TYPE_PLACEHOLDER = 1
        const val TYPE_EMPTY = 2
        const val TYPE_PENDING = 3
    }
}

/** A refresh can insert a new release before the selected card or remove it altogether. */
internal fun recommendedColumn(
    old: HomeRowLoadingState.Success,
    next: HomeRowLoadingState.Success,
    column: Int,
): Int {
    if (old.showViewMore && column == old.items.size && next.showViewMore) return next.items.size
    val id = old.items.getOrNull(column)?.id
    if (id != null) {
        val updated = next.items.indexOfFirst { it?.id == id }
        if (updated >= 0) return updated
    }
    return column.coerceIn(0, next.items.lastIndex.coerceAtLeast(0))
}

internal fun recommendedPosition(
    old: List<HomeRowLoadingState>,
    rows: List<HomeRowLoadingState>,
    position: RowColumn,
): RowColumn {
    val previous = old.getOrNull(position.row) as? HomeRowLoadingState.Success
    if (previous != null && rows.getOrNull(position.row) === previous) return position
    val sameRow = rows.indexOfFirst { it.title == previous?.title }
    val next = rows.getOrNull(sameRow) as? HomeRowLoadingState.Success
    if (previous != null && next != null && next.items.isNotEmpty()) {
        return RowColumn(sameRow, recommendedColumn(previous, next, position.column))
    }
    val nearest =
        rows.indices
            .filter { (rows[it] as? HomeRowLoadingState.Success)?.items?.isNotEmpty() == true }
            .minByOrNull { kotlin.math.abs(it - position.row) } ?: return RowColumn(-1, -1)
    return RowColumn(nearest, 0)
}
