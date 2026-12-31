package com.github.damontecres.wholphin.leanback.detail

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.doOnPreDraw
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowViewOptions
import com.github.damontecres.wholphin.leanback.home.HomeHeaderView
import com.github.damontecres.wholphin.leanback.settings.collectionViewOptionsPanel
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.CardDimens
import com.github.damontecres.wholphin.leanback.theme.NeonSections
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.forHomeRowCard
import com.github.damontecres.wholphin.leanback.theme.typeAccent
import com.github.damontecres.wholphin.leanback.widget.card.BannerCardView
import com.github.damontecres.wholphin.leanback.widget.card.CardCallbacks
import com.github.damontecres.wholphin.leanback.widget.card.CardGridAdapter
import com.github.damontecres.wholphin.leanback.widget.card.CardGridCallbacks
import com.github.damontecres.wholphin.leanback.widget.card.CardGridConfig
import com.github.damontecres.wholphin.leanback.widget.card.CardGridView
import com.github.damontecres.wholphin.leanback.widget.card.CardImageScale
import com.github.damontecres.wholphin.leanback.widget.card.CardRowStyle
import com.github.damontecres.wholphin.leanback.widget.card.CardRowView
import com.github.damontecres.wholphin.leanback.widget.card.CardViewHolder
import com.github.damontecres.wholphin.leanback.widget.card.GridCardView
import com.github.damontecres.wholphin.leanback.widget.card.GridScrollMode
import com.github.damontecres.wholphin.leanback.widget.card.HiddenFocusView
import com.github.damontecres.wholphin.leanback.widget.card.PlaceholderRowView
import com.github.damontecres.wholphin.leanback.widget.card.cardPresenter
import com.github.damontecres.wholphin.leanback.widget.card.isPlayKeyUp
import com.github.damontecres.wholphin.leanback.widget.control.LoadingPageView
import com.github.damontecres.wholphin.leanback.widget.observeGlobalFocusWhileAttached
import com.github.damontecres.wholphin.leanback.widget.text.FittedDetailHeaderLayout
import com.github.damontecres.wholphin.leanback.widget.text.HeaderDimens
import com.github.damontecres.wholphin.leanback.widget.text.detailViewport
import com.github.damontecres.wholphin.leanback.widget.text.enabledDisplayToggles
import com.github.damontecres.wholphin.leanback.widget.text.reportDetailRowHeight
import com.github.damontecres.wholphin.preferences.AppThemeColors
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.ui.AspectRatio
import com.github.damontecres.wholphin.ui.components.ContextMenu
import com.github.damontecres.wholphin.ui.components.ContextMenuActions
import com.github.damontecres.wholphin.ui.data.ItemDetailsDialogInfo
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.detail.collection.CollectionState
import com.github.damontecres.wholphin.ui.detail.collection.CollectionViewModel
import com.github.damontecres.wholphin.ui.detail.collection.CollectionViewOptions
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.withCreationCallback
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemSortBy
import java.lang.ref.WeakReference

/**
 * A collection (box set) page (CollectionDetails.kt): the collection's header (title or logo, quick details, genres,
 * tagline, overview; a streaming service's wordmark) and buttons above its items, in one grid (CollectionMixedGrid) or
 * one row per type (CollectionRows, "Separate types"). Streaming collections keep their header and buttons while their
 * posters reload.
 *
 * When focus moves into the items the header gives way to the focused item's header (with "Show details", else just
 * an invisible focus target); UP from the items' first row brings the collection's header and buttons back, with focus
 * on the last focused button. The focused item is the backdrop (the collection while its header shows). BACK in the
 * grid jumps to its first card, as before.
 */
@AndroidEntryPoint
class CollectionDetailsFragment : DetailPageFragment() {
    private val viewModel: CollectionViewModel by viewModels(
        extrasProducer = {
            defaultViewModelCreationExtras.withCreationCallback<CollectionViewModel.Factory> {
                it.create(requireDestination<Destination.MediaItem>().itemId)
            }
        },
    )

    private var page: CollectionPage? = null

    /** "Try again" was pressed: focus leaves with the error */
    private var retried = false

    private val isAdmin: Boolean get() =
        viewModel.serverRepository.currentUserDto
            ?.policy
            ?.isAdministrator == true

    private fun contextActionsFor(position: RowColumn?) =
        ContextMenuActions(
            navigateTo = viewModel::navigateTo,
            onClickWatch = { id, watched -> viewModel.setWatched(id, watched, position) },
            onClickFavorite = { id, favorite -> viewModel.setFavorite(id, favorite, position) },
            onClickAddPlaylist = { showPlaylistDialog(it) },
            onSendMediaInfo = viewModel.serverReportService::sendMediaReportFor,
            onDeleteItem = { viewModel.deleteItem(it, position) },
            onShowOverview = { showOverviewDialog(ItemDetailsDialogInfo(it), isAdmin) },
            // Not supported on this page
            onChooseVersion = { _, _ -> },
            onChooseTracks = { },
            onClearChosenStreams = { },
        )

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        page = null
        // A restored stack may create this view under a movie or playback. Its first
        // visible frame is a return, and the title above it may have changed status.
        if (isHidden || !isTopScreen) viewModel.pageInactive()
        viewModel.state.renderWhileVisible { render(it) }
    }

    override fun onDestroyView() {
        page?.release()
        page = null
        super.onDestroyView()
    }

    override fun onPageStyleChanged(style: PageStyle) {
        render(viewModel.state.value)
    }

    // Coming back to a streaming page (eg after watching a title): its cards' watched status may have changed
    override fun onPageActive() {
        viewModel.pageActive()
    }

    override fun onPageInactive() {
        viewModel.pageInactive()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        // A second navigation can cover the page before its first onResume.
        if (hidden && !isPageActive && view != null) viewModel.pageInactive()
        super.onHiddenChanged(hidden)
    }

    override fun canReuseOnPop(): Boolean = PerfFeatures.navigation && page != null && viewModel.canReuseOnPop()

    override fun onKeptOnPop() {
        viewModel.onKeptOnPop()
        page?.onKeptOnPop()
    }

    override fun preparePopReopen(destination: Destination): Boolean {
        val incoming = destination as? Destination.MediaItem ?: return false
        val current = destinationOrNull as? Destination.MediaItem ?: return false
        if (incoming.itemId != current.itemId || incoming.type != BaseItemKind.BOX_SET) return false
        if (page == null || !viewModel.canReuseOnPop()) return false
        if (!viewModel.onReopened(incoming)) return false
        page?.prepareReopen()
        return true
    }

    override fun onScreenFocus(restoring: Boolean) {
        if (!restoring) page?.firstFocus()?.let { if (it.isAttachedToWindow && it.requestFocus()) return }
        super.onScreenFocus(restoring)
    }

    override fun onBackPressed(): Boolean = page?.onBackPressed() ?: false

    private fun render(state: CollectionState) {
        val loading = state.loadingState
        when {
            loading is LoadingState.Error -> {
                retried = false
                val retry: () -> Unit = {
                    retried = true
                    viewModel.retry()
                }
                showError(loading.message, loading.exception, onRetry = retry.takeIf { state.canRetry })
            }

            // Keep tagged collection controls during reloads so D-pad focus stays on the chosen filter / sort
            state.collection != null -> {
                var created: CollectionPage? = null
                val first =
                    showContent {
                        CollectionPage(requireContext(), state)
                            .also {
                                created = it
                                page = it
                            }.viewport
                    }
                page?.bind(state)
                if (first) created?.let { c -> c.afterLayout { c.firstFocus()?.let(::requestInitialFocus) } }
                if (!first && retried) page?.let { p -> p.afterLayout { p.firstFocus()?.let(::requestInitialFocus) } }
                retried = false
            }

            else -> {
                showLoading()
            }
        }
    }

    private fun onLongClickItem(
        position: RowColumn,
        item: BaseItem,
        opener: View?,
    ) {
        showContextMenu(
            ContextMenu.ForBaseItem(
                fromLongClick = true,
                item = item,
                chosenStreams = null,
                showGoTo = true,
                showStreamChoices = false,
                canDelete = viewModel.canDelete(item, preferences.appPreferences),
                canRemoveContinueWatching = false,
                canRemoveNextUp = false,
                actions = contextActionsFor(position),
            ),
            kidPage = false,
            getMediaSource = null,
            preferredSubtitleLanguage = null,
            opener = opener,
        )
    }

    private inner class CollectionPage(
        context: Context,
        initialState: CollectionState,
    ) {
        val viewport =
            com.github.damontecres.wholphin.leanback.widget.text
                .DetailPageLayout(context)
        private val column =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
            }
        private var state: CollectionState? = null

        /** What [collectionHeader] was last bound with */
        private var boundHeader: List<Any?>? = null

        /** Focus is in the items: the focused item's header shows instead of the collection's */
        private var itemsContentHasFocus = false
        private var focusedItem: BaseItem? = null
        private var backdropItem: BaseItem? = null
        private var reopenedPendingBind = false

        // Deterministic header budget for grid pages on Neon so DetailPageLayout reveals synchronously at alpha = 1f
        // on Frame 1 with zero postOnAnimation delay, 80ms fade, or 2nd layout pass.
        private val deterministicBudget: Pair<Float, Float>? =
            if (AppTheme.isNeon && !initialState.viewOptions.separateTypes) {
                val widthPx =
                    root.width.takeIf { it > 0 }
                        ?: (context.resources.displayMetrics.widthPixels - context.dp(104))
                (COLLECTION_ACTION_BAR_DP + 32f) to gridRowHeightDp(initialState.viewOptions, widthPx)
            } else {
                null
            }

        // The collection's header and buttons
        private val collectionHeader = CollectionHeaderView(context)
        private val collectionFitted =
            FittedDetailHeaderLayout(
                context,
                reservedHeightDp = deterministicBudget?.first,
                firstRowHeightDp = deterministicBudget?.second,
            ).apply {
                // The wrapper keeps the header's fixed height (other themes), which the fitting would otherwise ignore
                addView(FrameLayout(context).apply { addView(collectionHeader) })
                onCompactChanged = { collectionHeader.compact = it }
            }
        private val buttons =
            CollectionButtonsView(
                this@CollectionDetailsFragment,
                context,
                CollectionButtonsView.Actions(
                    onFilterChange = viewModel::changeFilter,
                    onSortChange = viewModel::changeSort,
                    onClickRandom = viewModel::onClickRandom,
                    onQuickListChange = viewModel::changeQuickList,
                    getPossibleFilterValues = viewModel::getPossibleFilterValues,
                    onClickViewOptions = { showViewOptions() },
                    favoriteOnClick = { state?.collection?.let { viewModel.setFavorite(it.id, !it.favorite, null) } },
                    onConfirmDelete = { state?.collection?.let { viewModel.deleteItem(it, null) } },
                    moreOnClick = { openMore() },
                ),
            )
        private val collectionBlock =
            FractionColumn(context, 1f, 8f).apply {
                addView(collectionFitted, LinearLayout.LayoutParams(MATCH, WRAP))
                addView(buttons, LinearLayout.LayoutParams(MATCH, WRAP))
            }

        // Lazily inflated focused-item header (never needed until focus actually enters the grid, and itemHeader/itemFitted
        // are only created when showDetails is enabled).
        private var itemBlock: LinearLayout? = null
        private var itemHeader: HomeHeaderView? = null
        private var itemFitted: FittedDetailHeaderLayout? = null

        private val headerSwitcher =
            FrameLayout(context).apply {
                clipChildren = false
                clipToPadding = false
                addView(collectionBlock, FrameLayout.LayoutParams(MATCH, WRAP))
            }

        // The items (rows and pendingGrid are lazily inflated only when needed)
        private val contentBox =
            FrameLayout(context).apply {
                clipChildren = false
                clipToPadding = false
            }
        private var pendingGrid: LoadingPageView? = null
        private val grid = CardGridView(context)
        private var boundStyle: PageStyle? = null
        private var boundTheme = AppTheme.theme
        private var rows: DetailPageList? = null
        private val rowViews = mutableMapOf<BaseItemKind, View>()
        private val rowAdapters = mutableMapOf<BaseItemKind, CardGridAdapter<BaseItem>>()

        private var warming = false
        private var gridBound = false
        private var released = false
        private val gridPresenter =
            cardPresenter<BaseItem, GridCardView>(
                { ctx -> sharedCardPoolFor(ctx).acquire(ctx) ?: GridCardView(ctx) },
            ) { card, item, _, cellWidthPx ->
                val options = state?.viewOptions?.cardViewOptions
                if (options != null) {
                    card.bind(
                        item,
                        pageStyle,
                        cellWidthPx,
                        imageAspectRatio = options.aspectRatio.ratio,
                        imageScale = CardImageScale.from(options.contentScale),
                        imageType = options.imageType.imageType,
                        showTitle = options.showTitles,
                    )
                }
            }
        private val gridCallbacks =
            CardGridCallbacks<BaseItem>(
                onClick = { _, item -> viewModel.navigateTo(item.destination()) },
                onLongClick = { index, item -> onLongClickItem(RowColumn(0, index), item, grid.findFocus()) },
                onClickPlay = { _, item -> viewModel.navigateTo(Destination.Playback(item = item)) },
                letterPosition = viewModel::letterPosition,
                onPosition = { _, position ->
                    viewModel.focusedPosition = position
                    onFocusItem(this.state?.items?.getOrNull(position))
                },
            )
        private var cachedGridConfig: CardGridConfig? = null
        private val rowKey = Any()

        private val focusListener =
            ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
                if (newFocus != null && isInside(newFocus, contentBox) && !itemsContentHasFocus) showItemHeader()
                if (newFocus != null && isInside(newFocus, collectionBlock)) state?.collection?.let { setBackdrop(it) }
            }

        init {
            column.addView(headerSwitcher, LinearLayout.LayoutParams(MATCH, WRAP))
            contentBox.addView(grid, FrameLayout.LayoutParams(MATCH, MATCH))
            column.addView(contentBox, LinearLayout.LayoutParams(MATCH, 0, 1f))
            viewport.addView(column, FrameLayout.LayoutParams(MATCH, MATCH))
            viewport.observeGlobalFocusWhileAttached(focusListener)
            // Size the header for the grid's first row up front, so it doesn't shrink once items load
            if (deterministicBudget == null) {
                viewport.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol) reportGridRow() }
            }
        }

        private fun ensurePendingGrid(): LoadingPageView =
            pendingGrid ?: LoadingPageView(viewport.context, focusEnabled = false).also {
                pendingGrid = it
                contentBox.addView(it, FrameLayout.LayoutParams(MATCH, MATCH))
            }

        private fun ensureRows(): DetailPageList =
            rows ?: DetailPageList(viewport.context, spacingDp = 0f).also {
                val ctx = viewport.context
                it.setPadding(0, ctx.dp(8), 0, 0)
                contentBox.addView(
                    it,
                    FrameLayout.LayoutParams(MATCH, MATCH).apply {
                        marginStart = -ctx.neonGutterStartPx()
                        marginEnd = -ctx.neonGutterEndPx()
                    },
                )
                rows = it
            }

        private fun ensureItemBlock(needDetails: Boolean): LinearLayout {
            val existing = itemBlock
            if (existing != null) {
                if (needDetails && itemFitted == null) attachItemHeaderDetails(existing)
                return existing
            }
            val ctx = viewport.context
            val hiddenFocus = HiddenFocusView(ctx) { viewport.post { showCollectionHeader() } }
            val block =
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    clipChildren = false
                    addView(hiddenFocus)
                    visibility = View.GONE
                }
            if (needDetails) attachItemHeaderDetails(block)
            itemBlock = block
            headerSwitcher.addView(block, FrameLayout.LayoutParams(MATCH, WRAP))
            return block
        }

        private fun attachItemHeaderDetails(block: LinearLayout) {
            val ctx = viewport.context
            // HOME's `HomePageHeader` port, in the old box: 8dp in, the detail top padding, 8dp below; 180dp tall off WeaselTV
            val header =
                HomeHeaderView(
                    ctx,
                    cards = contentBox,
                    showLogo = preferences.appPreferences.interfacePreferences.showLogos,
                    box =
                        HeaderDimens.HeaderBox(
                            HeaderDimens.START_PADDING,
                            HeaderDimens.detailTopPadding(),
                            0f,
                            8f,
                            if (AppTheme.isNeon) null else HeaderDimens.HEIGHT,
                        ),
                )
            val fitted =
                FittedDetailHeaderLayout(ctx).apply {
                    addView(FrameLayout(ctx).apply { addView(header) })
                }
            itemHeader = header
            itemFitted = fitted
            block.addView(fitted, LinearLayout.LayoutParams(MATCH, WRAP))
        }

        fun onKeptOnPop() {
            warming = false
        }

        fun prepareReopen() {
            reopenedPendingBind = true
            focusedItem = null
            backdropItem = null
            if (itemsContentHasFocus) {
                itemsContentHasFocus = false
                collectionBlock.animate().cancel()
                collectionBlock.alpha = 1f
                collectionBlock.scaleX = 1f
                collectionBlock.scaleY = 1f
                collectionBlock.visibility = View.VISIBLE
                itemBlock?.visibility = View.GONE
            }
            buttons.resetFocusMemory()
            if (grid.selectedIndex != 0) {
                grid.grid.selectedPosition = 0
            }
        }

        fun release() {
            released = true
            warming = false
            val pool = sharedCardPoolFor(viewport.context)
            val recyclerPool = grid.grid.recycledViewPool
            grid.grid.adapter = null
            while (pool.cards.size < SHARED_CARD_POOL_SIZE) {
                val holder = recyclerPool.getRecycledView(0) as? CardViewHolder ?: break
                val card = holder.card as? GridCardView ?: continue
                pool.release(card)
            }
            recyclerPool.clear()
        }

        /**
         * While a collection page shows its pending grid, pre-warm poster cards into the shared
         * pool when the main thread is idle (two at a time, between spinner frames), so the first
         * titles bind without inflating cards in their frame. Enabled for both streaming and
         * non-streaming grid collections.
         */
        private fun warmCards(state: CollectionState) {
            if (!PerfFeatures.streaming || warming || gridBound || released) return
            if (state.viewOptions.separateTypes) return
            val pool = sharedCardPoolFor(viewport.context)
            val target = minOf(maxOf(state.viewOptions.cardViewOptions.columns * 3, 18), SHARED_CARD_POOL_SIZE)
            if (pool.cards.size >= target) return
            warming = true
            Looper.myQueue().addIdleHandler {
                repeat(2) {
                    if (!gridBound && !released && pool.cards.size < target) {
                        val card = GridCardView(viewport.context)
                        if (PerfFeatures.cards && AppTheme.isNeon && !pageStyle.hidePosterTypeBadge) card.image.prepareTypeBadge()
                        pool.cards.addLast(card)
                    }
                }
                warming = !gridBound && !released && pool.cards.size < target
                warming
            }
        }

        fun afterLayout(block: () -> Unit) {
            androidx.core.view.OneShotPreDrawListener
                .add(viewport) { block() }
        }

        fun firstFocus(): View? = if (itemsContentHasFocus) null else buttons.restoreTarget

        fun onBackPressed(): Boolean = grid.visibility == View.VISIBLE && grid.hasFocus() && grid.onBackPressed()

        private fun isInside(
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

        private fun setBackdrop(item: BaseItem) {
            if (item === backdropItem) return
            backdropItem = item
            viewModel.updateBackdrop(item)
        }

        private fun gridRowHeightDp(
            viewOptions: CollectionViewOptions,
            widthPx: Int,
        ): Float {
            val ctx = requireContext()
            val options = viewOptions.cardViewOptions
            val heightPx =
                CardGridView.rowHeightPx(
                    ctx,
                    widthPx,
                    options.columns,
                    options.spacing.toFloat(),
                    options.aspectRatio.ratio,
                    options.showTitles,
                    collectionGridTopPaddingDp(),
                )
            return heightPx / ctx.resources.displayMetrics.density
        }

        private fun reportGridRow() {
            val s = state ?: return
            if (s.viewOptions.separateTypes) return
            val vp = viewport.detailViewport() ?: return
            val options = s.viewOptions.cardViewOptions
            val height =
                CardGridView.rowHeightPx(
                    requireContext(),
                    viewport.width,
                    options.columns,
                    options.spacing.toFloat(),
                    options.aspectRatio.ratio,
                    options.showTitles,
                    collectionGridTopPaddingDp(),
                )
            vp.reportRow(rowKey, height, 0)
        }

        private val enter = PathInterpolator(0f, 0f, .2f, 1f)

        /** The header switch (AnimatedContent): the new header fades and scales in after 90 ms, the old one goes */
        private fun swapIn(view: View) {
            view.alpha = 0f
            view.scaleX = .92f
            view.scaleY = .92f
            view.pivotX = 0f
            view.pivotY = 0f
            view
                .animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setStartDelay(90)
                .setDuration(220)
                .setInterpolator(enter)
                .start()
        }

        private fun showItemHeader() {
            itemsContentHasFocus = true
            prepareContentMove()
            val details = state?.viewOptions?.cardViewOptions?.showDetails == true
            val block = ensureItemBlock(details)
            collectionBlock.visibility = View.GONE
            block.visibility = View.VISIBLE
            itemFitted?.visibility = if (details) View.VISIBLE else View.GONE
            swapIn(block)
            bindItemHeader()
        }

        private fun showCollectionHeader() {
            if (!itemsContentHasFocus) return
            itemsContentHasFocus = false
            prepareContentMove()
            // Focus moves to the buttons before the item header (holding the focus target) goes away
            collectionBlock.visibility = View.VISIBLE
            buttons.restoreTarget?.requestFocus()
            itemBlock?.visibility = View.GONE
            swapIn(collectionBlock)
            focusedItem = state?.collection
            state?.collection?.let { setBackdrop(it) }
        }

        /**
         * The header is about to switch, which moves the items up or down and changes their height. The items slide to
         * their new place over 220 ms instead of jumping (the old header switch's SizeTransform), and the grid keeps the
         * focused card whole at its new height ([CardGridView.onHeightChanging]).
         */
        private fun prepareContentMove() {
            if (grid.visibility == View.VISIBLE) grid.onHeightChanging()
            val from = contentBox.top + contentBox.translationY
            androidx.core.view.OneShotPreDrawListener.add(contentBox) {
                contentBox.animate().cancel()
                val offset = from - contentBox.top
                contentBox.translationY = offset
                if (offset != 0f) {
                    contentBox
                        .animate()
                        .translationY(0f)
                        .setDuration(220)
                        .setInterpolator(enter)
                        .start()
                }
            }
        }

        private fun bindItemHeader() {
            val s = state ?: return
            val details = s.viewOptions.cardViewOptions.showDetails
            // Without details the item header never shows: binding it anyway laid the whole page out on every move
            if (details) {
                ensureItemBlock(needDetails = true)
                itemFitted?.visibility = View.VISIBLE
                itemHeader?.let { header ->
                    header.pageStyle = pageStyle
                    header.displayToggles = enabledDisplayToggles(preferences.appPreferences)
                    header.showLogo = preferences.appPreferences.interfacePreferences.showLogos
                    header.bind(focusedItem)
                }
            } else {
                itemFitted?.visibility = View.GONE
            }
            focusedItem?.let { setBackdrop(it) }
        }

        private fun onFocusItem(item: BaseItem?) {
            focusedItem = item
            if (itemsContentHasFocus) bindItemHeader()
        }

        fun bind(state: CollectionState) {
            val old = this.state
            this.state = state
            val collection = state.collection ?: return
            if (focusedItem == null) focusedItem = collection
            val ctx = requireContext()
            val streaming = state.isStreaming
            // A type button or a new list leaves the header as it is: binding it again laid the whole page out
            val header = listOf(collection, streaming, state.logoImageUrl, pageStyle, preferences)
            if (header != boundHeader) {
                boundHeader = header
                collectionHeader.bind(collection, streaming, state.logoImageUrl, preferences, pageStyle.sectionAccent) {
                    showOverviewDialog(ItemDetailsDialogInfo(collection), isAdmin)
                }
                val top = if (streaming) 27f else HeaderDimens.detailTopPadding()
                val bottom = if (streaming) 12f else HeaderDimens.BOTTOM_PADDING
                collectionHeader.setPadding(0, ctx.dp(top), 0, ctx.dp(bottom))
                if (!AppTheme.isNeon) collectionHeader.fixHeaderHeight(if (streaming) 150f else HeaderDimens.HEIGHT, top, bottom)
            }
            buttons.bind(state, viewModel.canDelete(collection, preferences.appPreferences), pageStyle.sectionAccent)
            if (!itemsContentHasFocus) setBackdrop(collection) else bindItemHeader()

            // Items
            if (state.loadingState != LoadingState.Success) {
                ensurePendingGrid().visibility = View.VISIBLE
                grid.visibility = View.GONE
                rows?.visibility = View.GONE
                warmCards(state)
            } else if (state.viewOptions.separateTypes) {
                pendingGrid?.visibility = View.GONE
                grid.visibility = View.GONE
                ensureRows().visibility = View.VISIBLE
                bindRows(state)
            } else {
                pendingGrid?.visibility = View.GONE
                rows?.visibility = View.GONE
                grid.visibility = View.VISIBLE
                val forceReopenBind = reopenedPendingBind
                if (forceReopenBind) reopenedPendingBind = false
                val sameGrid =
                    PerfFeatures.streaming && streaming && old?.quickList != null && state.quickList != null &&
                        old.loadingState == LoadingState.Success && old.viewOptions == state.viewOptions &&
                        old.sortAndDirection == state.sortAndDirection &&
                        boundStyle == pageStyle && boundTheme == AppTheme.theme
                if (forceReopenBind || !sameGrid || old?.items !== state.items) {
                    val retain = sameGrid || (forceReopenBind && gridBound && boundStyle == pageStyle && boundTheme == AppTheme.theme)
                    boundStyle = pageStyle
                    boundTheme = AppTheme.theme
                    bindGrid(state, retainPrefix = retain, forceRebindTop = forceReopenBind)
                    if (streaming && state.items.isNotEmpty() &&
                        (forceReopenBind || old?.loadingState != LoadingState.Success || old.items !== state.items)
                    ) {
                        PerfTrace.streamingToken(state.items.size)?.let { trace ->
                            PerfTrace.stage("streaming_grid_bound", trace)
                            traceFirstTitle(state.items, trace)
                        }
                    }
                }
            }
            if (old?.viewOptions != state.viewOptions) {
                if (deterministicBudget == null) {
                    reportGridRow()
                } else if (old != null) {
                    // The saved view options arrived, or were changed: fit the header above cards of that size
                    val widthPx = viewport.width.takeIf { it > 0 } ?: (ctx.resources.displayMetrics.widthPixels - ctx.dp(104))
                    collectionFitted.firstRowHeightDp =
                        if (state.viewOptions.separateTypes) null else gridRowHeightDp(state.viewOptions, widthPx)
                }
            }
        }

        private fun gridConfigFor(state: CollectionState): CardGridConfig {
            val options = state.viewOptions.cardViewOptions
            val showLetters = state.quickList == null && state.sortAndDirection.sort == ItemSortBy.SORT_NAME
            val topPad = collectionGridTopPaddingDp()
            val scrollMode = if (options.showDetails) GridScrollMode.Top(options.spacing.toFloat()) else GridScrollMode.Pivot
            val current = cachedGridConfig
            if (current != null &&
                current.columns == options.columns &&
                current.spacingDp == options.spacing.toFloat() &&
                current.topPaddingDp == topPad &&
                current.showLetterButtons == showLetters &&
                current.scrollMode == scrollMode
            ) {
                return current
            }
            return CardGridConfig(
                columns = options.columns,
                spacingDp = options.spacing.toFloat(),
                topPaddingDp = topPad,
                showLetterButtons = showLetters,
                initialPosition = 0,
                scrollMode = scrollMode,
            ).also { cachedGridConfig = it }
        }

        private fun bindGrid(
            state: CollectionState,
            retainPrefix: Boolean,
            forceRebindTop: Boolean = false,
        ) {
            gridBound = true
            grid.setCards(
                items = state.items,
                presenter = gridPresenter,
                retainPrefix = retainPrefix,
                rebindTop = retainPrefix && (forceRebindTop || buttons.hasFocus()),
                callbacks = gridCallbacks,
                config = gridConfigFor(state),
                pageStyle = pageStyle,
            )
            watchPager("items", state.items) { grid.refresh() }
        }

        private fun traceFirstTitle(
            items: List<BaseItem?>,
            trace: Long,
        ) {
            grid.grid.doOnPreDraw {
                if (released || !isTopScreen || !it.isShown || this.state?.items !== items || PerfTrace.token() != trace) {
                    return@doOnPreDraw
                }
                val ready =
                    grid.grid.hasSelectableCard { position ->
                        if (PerfFeatures.benchmark && position != 0) null else items.getOrNull(position)?.headerTitle
                    }
                if (ready) {
                    PerfTrace.stage("streaming_title", trace)
                } else {
                    // Neon measures with the page transparent. Observe the next natural draw of this
                    // list without invalidating the grid or adding a frame to a visible result.
                    traceFirstTitle(items, trace)
                }
            }
        }

        /** `CollectionRows`: one row per type (episodes and videos wide, playlists square), from the Home row look */
        private fun bindRows(state: CollectionState) {
            val showTitles = state.viewOptions.cardViewOptions.showTitles
            val specs = mutableListOf<DetailRowSpec>()
            state.separateItems.entries.forEachIndexed { rowIndex, (type, row) ->
                val viewOptions =
                    when (type) {
                        BaseItemKind.EPISODE -> {
                            HomeRowViewOptions(
                                heightDp = CardDimens.HEIGHT_EPISODE_DP,
                                episodeAspectRatio = AspectRatio.WIDE,
                                showTitles = showTitles,
                                useSeries = false,
                            )
                        }

                        BaseItemKind.PLAYLIST -> {
                            HomeRowViewOptions(
                                heightDp = CardDimens.HEIGHT_EPISODE_DP,
                                aspectRatio = AspectRatio.SQUARE,
                                showTitles = showTitles,
                            )
                        }

                        BaseItemKind.VIDEO, BaseItemKind.MUSIC_VIDEO -> {
                            HomeRowViewOptions(
                                heightDp = CardDimens.HEIGHT_EPISODE_DP,
                                aspectRatio = AspectRatio.WIDE,
                                showTitles = showTitles,
                            )
                        }

                        else -> {
                            HomeRowViewOptions(showTitles = showTitles)
                        }
                    }
                val view = rowViews.getOrPut(type) { collectionRowView(requireContext()) }
                when (row) {
                    is HomeRowLoadingState.Success -> {
                        if (row.items.isEmpty()) return@forEachIndexed
                        specs +=
                            DetailRowSpec("row-$type", { view }) {
                                bindRow(view, type, rowIndex, row, viewOptions)
                            }
                    }

                    is HomeRowLoadingState.Error -> {
                        specs +=
                            DetailRowSpec(
                                "row-$type",
                                { view },
                            ) { bindPlaceholder(view, row.title.getString(requireContext()), row.localizedMessage, true) }
                    }

                    is HomeRowLoadingState.Loading, is HomeRowLoadingState.Pending -> {
                        specs +=
                            DetailRowSpec(
                                "row-$type",
                                { view },
                            ) { bindPlaceholder(view, row.title.getString(requireContext()), getString(R.string.loading), false) }
                    }
                }
            }
            ensureRows().listAdapter.submit(specs)
        }

        private fun collectionRowView(context: Context): FrameLayout =
            FrameLayout(context).apply {
                clipChildren = false
                clipToPadding = false
                layoutParams = ViewGroup.LayoutParams(MATCH, WRAP)
                addView(CardRowView(context).apply { reportDetailRowHeight() }, FrameLayout.LayoutParams(MATCH, WRAP))
                addView(PlaceholderRowView(context), FrameLayout.LayoutParams(MATCH, WRAP))
            }

        private fun bindPlaceholder(
            view: View,
            title: String,
            message: String,
            error: Boolean,
        ) {
            val frame = view as FrameLayout
            val row = frame.getChildAt(0) as CardRowView
            val placeholder = frame.getChildAt(1) as PlaceholderRowView
            row.visibility = View.GONE
            placeholder.visibility = View.VISIBLE
            val ctx = view.context
            placeholder.bind(
                title,
                message,
                pageStyle.sectionAccent,
                isError = error,
                focusableRow = true,
                insetStartPx = ctx.neonGutterStartPx(),
                insetEndPx = ctx.neonGutterEndPx(),
            )
        }

        private fun bindRow(
            view: View,
            type: BaseItemKind,
            rowIndex: Int,
            row: HomeRowLoadingState.Success,
            viewOptions: HomeRowViewOptions,
        ) {
            val frame = view as FrameLayout
            val rowView = frame.getChildAt(0) as CardRowView
            frame.getChildAt(1).visibility = View.GONE
            rowView.visibility = View.VISIBLE
            val ctx = view.context
            val section = pageStyle.sectionAccent
            val adapter =
                rowAdapters.getOrPut(type) {
                    CardGridAdapter(
                        cardPresenter<BaseItem, BannerCardView>(::BannerCardView) { card, item, _, _ ->
                            bindHomeCard(card, item, viewOptions, section)
                        },
                    )
                }
            adapter.callbacks =
                CardCallbacks(
                    onClick = { _, item -> viewModel.navigateTo(item.destination()) },
                    onLongClick = { index, item -> onLongClickItem(RowColumn(rowIndex, index), item, rowView.findFocus()) },
                    onFocus = { _, item -> onFocusItem(item) },
                    onKey = { _, item, event ->
                        if (item != null && isPlayKeyUp(event) && item.playable) {
                            viewModel.navigateTo(Destination.Playback(item = item))
                            true
                        } else {
                            false
                        }
                    },
                )
            val show = {
                rowView.showPaged(
                    row.title.getString(ctx),
                    section,
                    pageStyle.forHomeRowCard(viewOptions, null),
                    CardRowStyle.forHomeRow(viewOptions, ctx.neonGutterStartPx(), ctx.neonGutterEndPx()),
                    adapter,
                    row.items,
                )
            }
            show()
            watchPager("row-$type", row.items) {
                show()
                // The focused card may have been waiting for its title
                if (rowView.strip.hasFocus()) onFocusItem(adapter.itemAt(rowView.selectedIndex))
            }
        }

        /** `HomePageCardContent` for a collection row: the row's card look, accents as a Home row without a type */
        private fun bindHomeCard(
            card: BannerCardView,
            item: BaseItem?,
            viewOptions: HomeRowViewOptions,
            section: Int,
        ) {
            val rowAccent =
                if (item?.type in listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES, BaseItemKind.SEASON, BaseItemKind.EPISODE)) {
                    if (section == NeonSections.StandUpComedy.border ||
                        section == NeonSections.Sports.border
                    ) {
                        section
                    } else {
                        typeAccent(item?.type)
                    }
                } else {
                    section
                }
            val style = pageStyle.forHomeRowCard(viewOptions, rowAccent)
            val episode = item?.type == BaseItemKind.EPISODE
            card.bind(
                item = item,
                style = style,
                name = item?.data?.seriesName ?: item?.name,
                cardHeightDp = viewOptions.heightDp.toFloat(),
                aspectRatio = if (episode) viewOptions.episodeAspectRatio.ratio else viewOptions.aspectRatio.ratio,
                imageType = if (episode) viewOptions.episodeImageType.imageType else viewOptions.imageType.imageType,
                imageScale = CardImageScale.from(if (episode) viewOptions.episodeContentScale else viewOptions.contentScale),
                cornerText = item?.episodeUnplayedCornerText,
                played = item?.data?.userData?.played ?: false,
                favorite = item?.favorite ?: false,
                playPercent = item?.data?.userData?.playedPercentage ?: 0.0,
                useSeriesForPrimary = viewOptions.useSeries,
                withTitle = viewOptions.showTitles,
                title = item?.cardTitle,
                subtitle = item?.cardSubtitle,
            )
        }

        private var openingMore = false

        /** The menu names the opposite of the collection's state, so it waits a moment when that isn't known yet */
        private fun openMore() {
            if (viewModel.state.value.statusKnown) {
                showMore()
                return
            }
            if (openingMore) return
            openingMore = true
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    viewModel.awaitCollectionStatus()
                } finally {
                    openingMore = false
                }
                if (isTopScreen && !released) showMore()
            }
        }

        private fun showMore() {
            val current = viewModel.state.value
            val collection = current.collection ?: return
            showContextMenu(
                ContextMenu.ForBaseItem(
                    fromLongClick = false,
                    item = collection,
                    chosenStreams = null,
                    showGoTo = false,
                    showStreamChoices = false,
                    canDelete = viewModel.canDelete(collection, preferences.appPreferences),
                    canRemoveContinueWatching = false,
                    canRemoveNextUp = false,
                    showWatchedAndFavorite = current.statusKnown,
                    actions = contextActionsFor(null),
                ),
                kidPage = false,
                getMediaSource = null,
                preferredSubtitleLanguage = null,
            )
        }

        private fun showViewOptions() {
            val s = state ?: return
            collectionViewOptionsPanel(
                value = s.viewOptions,
                accent = pageStyle.sectionAccent,
                onChange = viewModel::changeViewOptions,
            ).show(childFragmentManager)
        }
    }

    private class SharedGridCardPool(
        val activityRef: WeakReference<Context>,
        val theme: AppThemeColors,
    ) {
        val cards = ArrayDeque<GridCardView>(SHARED_CARD_POOL_SIZE)

        fun acquire(context: Context): GridCardView? {
            if (activityRef.get() !== context || theme != AppTheme.theme) {
                cards.clear()
                return null
            }
            while (cards.isNotEmpty()) {
                val card = cards.removeFirst()
                if (card.parent == null) return card
            }
            return null
        }

        fun release(card: GridCardView) {
            if (cards.size >= SHARED_CARD_POOL_SIZE || card.parent != null) return
            card.recycle()
            card.caption.bind(null, null)
            card.frame.contentDescription = null
            card.frame.setOnClickListener(null)
            card.frame.setOnLongClickListener(null)
            card.frame.setOnFocusChangeListener(null)
            card.frame.setOnKeyListener(null)
            cards.addLast(card)
        }
    }

    companion object {
        private const val SHARED_CARD_POOL_SIZE = 24
        private const val COLLECTION_ACTION_BAR_DP = 112f

        private var sharedPool: SharedGridCardPool? = null

        private fun sharedCardPoolFor(activity: Context): SharedGridCardPool {
            val current = sharedPool
            val theme = AppTheme.theme
            if (current != null && current.activityRef.get() === activity && current.theme == theme) {
                return current
            }
            val next = SharedGridCardPool(WeakReference(activity), theme)
            sharedPool = next
            (activity as? LifecycleOwner)?.lifecycle?.addObserver(
                LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_DESTROY && sharedPool === next) {
                        next.cards.clear()
                        sharedPool = null
                    }
                },
            )
            return next
        }
    }
}
