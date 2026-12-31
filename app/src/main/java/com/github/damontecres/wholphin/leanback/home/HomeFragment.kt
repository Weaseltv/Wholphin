package com.github.damontecres.wholphin.leanback.home

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.view.ancestors
import androidx.core.view.doOnPreDraw
import androidx.fragment.app.viewModels
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowConfig
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.shell.SideMenuView
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.applyTextRole
import com.github.damontecres.wholphin.leanback.widget.control.ErrorView
import com.github.damontecres.wholphin.leanback.widget.control.LoadingPageView
import com.github.damontecres.wholphin.leanback.widget.dialog.ContextMenuDialog
import com.github.damontecres.wholphin.leanback.widget.dialog.ItemDetailsDialog
import com.github.damontecres.wholphin.leanback.widget.dialog.PlaylistPickerDialog
import com.github.damontecres.wholphin.leanback.widget.text.enabledDisplayToggles
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.ui.coachmark.CoachMarkTour
import com.github.damontecres.wholphin.ui.components.ContextMenu
import com.github.damontecres.wholphin.ui.components.ContextMenuActions
import com.github.damontecres.wholphin.ui.components.ErrorViewModel
import com.github.damontecres.wholphin.ui.components.isKidOrUnknown
import com.github.damontecres.wholphin.ui.data.AddPlaylistViewModel
import com.github.damontecres.wholphin.ui.data.ItemDetailsDialogInfo
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.main.HomeState
import com.github.damontecres.wholphin.ui.main.HomeViewModel
import com.github.damontecres.wholphin.ui.main.kidHomeRowKeys
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.RequestPager
import dagger.hilt.android.AndroidEntryPoint
import org.jellyfin.sdk.model.api.BaseItemKind
import java.lang.ref.WeakReference
import javax.inject.Inject

/**
 * Home (no-Compose rewrite of ui/main/HomePage.kt): the loading page, the error page with Try again, a kids Home that
 * loaded empty, or [HomeRowsView] with Home's header and rows. Behaviour as before:
 *
 * - Entering Home (first time and every return) asks [HomeViewModel.init], which leaves a fresh Home as it is.
 * - Home starts at its top row whenever it is opened from the side menu or by backing out of another side menu page
 *   (`NavigationManager.homeVisit` changed since Home was last shown), and keeps its row and card only when coming
 *   back from a title opened from one of its rows (owner, 2026-11-11).
 * - OK opens the title (Continue Watching / Next Up play it with "click to play"), the play key plays, OK held opens
 *   the context menu (remove from Continue Watching / Next Up, watched, favourite, playlist, delete, information, and
 *   on Streaming Services reorder / reset order), View more opens the row's grid (MoreHomeRow).
 * - Reordering Streaming Services: LEFT / RIGHT move the card, OK saves the order, BACK puts it back.
 */
@AndroidEntryPoint
class HomeFragment : DestinationFragment() {
    private val viewModel: HomeViewModel by viewModels()
    private val playlistViewModel: AddPlaylistViewModel by viewModels()
    private val errorViewModel: ErrorViewModel by viewModels()

    @Inject
    lateinit var coachMarkTour: CoachMarkTour

    private lateinit var root: FrameLayout
    private var rowsView: HomeRowsView? = null
    private var prepared: EmptyRows? = null
    private var stateKind: Int = STATE_NONE

    /** The `homeVisit` Home was last shown under; a different one on return means "start at the top" */
    private var shownVisit = -1
    private var resetToTop = false

    /** Reordering the Streaming Services row: the row, the moving card and the order to restore on BACK */
    private var reorderState: ReorderState? = null
    private var homeState: HomeState = HomeState.EMPTY
    private var deferredSubmitPending = false
    private var contextMenu: Dialog? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        root =
            FrameLayout(ctx).apply {
                clipChildren = false
                clipToPadding = false
            }
        if (PerfFeatures.home && prepared == null && carriedPosition == null) {
            prepareEmptyRows(ctx)
        }
        return root
    }

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        // Read once per opening: it must not change while Home is on screen or on its way out
        shownVisit = viewModel.navigationManager.homeVisit
        viewModel.shown.renderWhileVisible { render(it) }
        preferencesFlow.collectWhileStarted { applyPreferences(it) }
        coachMarkTour.pendingFlow.collectWhileStarted { if (it) rowsView?.checkTour() }
        coachMarkTour.homeRowReadyFlow.collectWhileStarted { rowsView?.checkTour() }
        coachMarkTour.homeToTopFlow.collectWhileStarted { if (it) rowsView?.onTourHomeToTop() }
    }

    override fun onStart() {
        super.onStart()
        if (!isHidden) viewModel.init()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            viewModel.cancelReturnRefresh()
            viewModel.cancelStreamingPrevalidation()
            return
        }
        val visit = viewModel.navigationManager.homeVisit
        if (visit != shownVisit) {
            viewModel.init()
            shownVisit = visit
            resetToTop = true
        } else {
            viewModel.onReturn(preferences.appPreferences.homePagePreferences)
        }
    }

    override fun onStop() {
        viewModel.cancelReturnRefresh()
        viewModel.cancelStreamingPrevalidation()
        super.onStop()
    }

    // Home selected in the drawer may take focus from that button. A move to another button supersedes it.
    private var menuAtEntry: View? = null

    private fun focusedMenuItem(): View? = root.rootView.findFocus()?.takeIf { view -> view.ancestors.any { it is SideMenuView } }

    override fun onScreenFocus(restoring: Boolean) {
        if (PerfFeatures.home) menuAtEntry = focusedMenuItem()
        val rows = rowsView
        if (resetToTop) {
            resetToTop = false
            if (rows != null && rows.parent != null) {
                rows.resetToTop(focusNow = true)
                return
            }
            // Rows still loading: they open on the top row when they arrive
            carriedPosition = null
        }
        if (!restoring && rows != null && rows.parent != null && rows.focusCurrentRow()) return
        super.onScreenFocus(restoring)
    }

    override fun onBackPressed(): Boolean {
        val reordering = reorderState ?: return false
        viewModel.setRowItems(reordering.row, reordering.original)
        setReorder(null)
        return true
    }

    override fun onPageStyleChanged(style: PageStyle) {
        rowsView?.pageStyle = style
    }

    override fun onDestroyView() {
        prepared = null
        deferredSubmitPending = false
        contextMenu?.dismiss()
        contextMenu = null
        menuAtEntry = null
        rowsView = null
        stateKind = STATE_NONE
        super.onDestroyView()
    }

    private fun applyPreferences(preferences: UserPreferences) {
        val rows = rowsView ?: return
        val ui = preferences.appPreferences.interfacePreferences
        rows.showClock = ui.showClock
        (rows.headerView as? HomeHeaderView)?.let { header ->
            val toggles = enabledDisplayToggles(preferences.appPreferences)
            if (header.showLogo != ui.showLogos || header.displayToggles != toggles) {
                header.showLogo = ui.showLogos
                header.displayToggles = toggles
                rows.refreshHeader()
            }
        }
    }

    private fun render(state: HomeState) {
        if (state.loadingState == LoadingState.Success && !viewModel.canShow(state)) {
            homeState = HomeState.EMPTY
            deferredSubmitPending = false
            show(STATE_LOADING) { LoadingPageView(requireContext()) }
            return
        }
        if (state === homeState && rowsView != null && !deferredSubmitPending) return
        homeState = state
        val loading =
            if (rowsView == null && state.waitingForTopRow()) LoadingState.Loading else state.loadingState
        when (loading) {
            is LoadingState.Error -> {
                deferredSubmitPending = false
                show(STATE_ERROR) {
                    ErrorView(requireContext(), loading, onSendLogs = errorViewModel::sendLogs, onRetry = viewModel::retry)
                }
            }

            LoadingState.Loading, LoadingState.Pending -> {
                deferredSubmitPending = false
                show(STATE_LOADING) { LoadingPageView(requireContext()) }
            }

            LoadingState.Success -> {
                val keys = kidHomeRowKeys(state.settings)
                // A kids Home that loaded with nothing to show says so, rather than leaving the page empty
                if (state.refreshState == LoadingState.Success &&
                    state.homeRows.none { it is HomeRowLoadingState.Success && it.items.isNotEmpty() }
                ) {
                    deferredSubmitPending = false
                    show(STATE_KID_EMPTY) { homeEmpty(keys != null) }
                } else {
                    val opening = rowsView?.isLaidOut != true && carriedPosition == null && keys == null && !coachMarkTour.pending
                    val rows = showRows()
                    rows.libraries = state.libraries
                    val all = state.homeRows
                    val count = if (PerfFeatures.home && opening) openingRowCount(all) else all.size
                    deferredSubmitPending = count < all.size
                    rows.submit(if (count < all.size) all.take(count) else all, keys, state.refreshState, state.settings.rows)
                    if (count < all.size) {
                        // A refresh can supersede this post. Keep even that newer submit small until the first layout.
                        rows.doOnPreDraw {
                            rows.post {
                                if (rowsView === rows && homeState === state && isTopScreen && viewModel.canShow(state)) {
                                    deferredSubmitPending = false
                                    rows.submit(all, keys, state.refreshState, state.settings.rows)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun prepareEmptyRows(context: Context) {
        if (prepared != null) return
        val trace = PerfTrace.token()
        PerfTrace.stage("home_views_start", trace)
        prepared = claimPrebuiltEmptyRows(context) ?: EmptyRows(context)
        PerfTrace.stage("home_views_ready", trace)
    }

    private fun show(
        kind: Int,
        create: () -> View,
    ) {
        if (stateKind == kind) return
        stateKind = kind
        root.removeAllViews()
        rowsView?.let { carriedPosition = it.position }
        rowsView = null
        val v = create()
        root.addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        if (kind != STATE_LOADING) prepared = null
        if (PerfFeatures.home && kind == STATE_LOADING && carriedPosition == null && prepared == null) {
            prepareEmptyRows(v.context)
        }
        if (kind == STATE_ERROR) requestInitialFocus(v)
    }

    private class EmptyRows(
        context: Context,
    ) {
        val theme = AppTheme.theme
        val rows = HomeRowsView(context)
        val header = HomeHeaderView(context, cards = rows, showLogo = false)
    }

    /** The focused card while the rows were replaced by a loading or error page */
    private var carriedPosition: RowColumn? = null

    private fun showRows(): HomeRowsView {
        rowsView?.let { if (stateKind == STATE_ROWS) return it }
        stateKind = STATE_ROWS
        root.removeAllViews()
        val prefs = preferences.appPreferences
        val opening = prepared?.takeIf { it.theme == AppTheme.theme } ?: EmptyRows(requireContext())
        prepared = null
        val rows = opening.rows
        rows.pageStyle = pageStyle
        rows.splitHomeTitles = true
        rows.showClock = prefs.interfacePreferences.showClock
        rows.coachMarkTour = coachMarkTour
        rows.callbacks = Callbacks()
        rows.setHeader(
            opening.header.apply {
                showLogo = prefs.interfacePreferences.showLogos
                displayToggles = enabledDisplayToggles(prefs)
            },
        )
        carriedPosition?.let { rows.restorePosition(it) }
        carriedPosition = null
        root.addView(rows, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        rowsView = rows
        reorderState?.let { setReorder(it) }
        return rows
    }

    /** A kids Home with no rows to show yet */
    private fun homeEmpty(kid: Boolean): View =
        FrameLayout(requireContext()).apply {
            addView(
                AppCompatTextView(context).apply {
                    applyTextRole(TextRole.TITLE_LARGE)
                    setTextColor(AppTheme.palette.onSurface)
                    setText(if (kid) R.string.kid_home_empty else R.string.no_results)
                },
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
            )
        }

    private fun setReorder(state: ReorderState?) {
        reorderState = state
        viewModel.reorderingServices = state != null
        rowsView?.reorder =
            state?.let { reordering ->
                HomeRowReorder(
                    row = reordering.row,
                    index = reordering.index,
                    onMove = { delta ->
                        val current = reorderState ?: return@HomeRowReorder
                        val size = (homeState.homeRows.getOrNull(current.row) as? HomeRowLoadingState.Success)?.items?.size ?: 0
                        val to = current.index + delta
                        if (to in 0 until size) {
                            viewModel.moveRowItem(current.row, current.index, to)
                            setReorder(current.copy(index = to))
                        }
                    },
                    onDone = {
                        viewModel.saveStreamingOrder(reordering.row)
                        setReorder(null)
                    },
                )
            }
    }

    private fun stampDestination(destination: Destination): Destination {
        val owner = homeState.settings.owner
        val epoch =
            owner?.epoch ?: ((viewModel.serverRepository.sessionEpoch as kotlinx.coroutines.flow.StateFlow<*>).value as? Long) ?: -1L
        val userId = owner?.userId ?: viewModel.serverRepository.currentUser?.id
        when (destination) {
            is Destination.MediaItem -> destination.stampOpening(epoch, userId)
            is Destination.SeriesOverview -> destination.stampOpening(epoch, userId)
            else -> Unit
        }
        return destination
    }

    private inner class Callbacks : HomeRowsCallbacks {
        override fun onClickItem(
            position: RowColumn,
            item: BaseItem,
        ) {
            val prefs = preferences.appPreferences.homePagePreferences
            if (prefs.clickToPlay && homeState.homeRows.getOrNull(position.row).isWatchingRow) {
                viewModel.cancelReturnRefresh()
                viewModel.navigationManager.navigateTo(Destination.Playback(item))
            } else {
                val destination = stampDestination(item.destination())
                if (destination is Destination.MediaItem && destination.type == BaseItemKind.BOX_SET && destination.openingCard != null) {
                    viewModel.openCollection(homeState, destination)
                } else {
                    viewModel.cancelReturnRefresh()
                    viewModel.navigationManager.navigateTo(destination)
                }
            }
        }

        override fun onLongClickItem(
            position: RowColumn,
            item: BaseItem,
        ) = showContextMenu(position, item)

        override fun onClickPlay(
            position: RowColumn,
            item: BaseItem,
        ) {
            viewModel.navigationManager.navigateTo(Destination.Playback(item))
        }

        override fun onClickViewMore(
            position: RowColumn,
            row: HomeRowLoadingState.Success,
        ) {
            val type = row.rowType ?: return
            val destination = Destination.MoreHomeRow(row.title, type, row.items.size)
            if (row.items !is RequestPager<*> && row.items.isNotEmpty() && !isKidOrUnknown(viewModel.serverRepository.currentUser)) {
                destination.openingRow = viewModel.serverRepository.sessionEpoch.value to row
            }
            viewModel.navigationManager.navigateTo(destination)
        }

        override fun onServiceDwell(item: BaseItem) {
            if (isTopScreen && isResumed) viewModel.prepareService(homeState, item)
        }

        override fun onServicePrevalidate(item: BaseItem) {
            if (isTopScreen && isResumed) viewModel.prevalidateStreamingTile(item.id)
        }

        override fun onCancelServicePrevalidation() {
            viewModel.cancelStreamingPrevalidation()
        }

        override fun onUpdateBackdrop(item: BaseItem) = viewModel.updateBackdrop(item)

        override fun onFocusPosition(position: RowColumn) {
            menuAtEntry = null
        }

        override fun requestResetFocus(view: View): Boolean {
            val menu = focusedMenuItem()
            if (!isTopScreen || (menu != null && menu !== menuAtEntry)) return false
            return view.requestFocus()
        }

        override fun requestInitialFocus(view: View): Boolean {
            if (PerfFeatures.home) {
                val menu = focusedMenuItem()
                if (menu != null && menu !== menuAtEntry) return false
                menuAtEntry = null
            }
            return this@HomeFragment.requestInitialFocus(view)
        }
    }

    private fun showContextMenu(
        position: RowColumn,
        item: BaseItem,
    ) {
        val context = requireContext()
        val row = homeState.homeRows.getOrNull(position.row) as? HomeRowLoadingState.Success
        val canRemoveContinueWatching =
            row?.rowType is HomeRowConfig.ContinueWatching || row?.rowType is HomeRowConfig.ContinueWatchingCombined
        val canRemoveNextUp = row?.rowType is HomeRowConfig.NextUp || row?.rowType is HomeRowConfig.ContinueWatchingCombined
        val streaming = isStreamingRow(row?.rowType)
        val accent = pageStyle.sectionAccent
        val menu =
            ContextMenu.ForBaseItem(
                fromLongClick = true,
                item = item,
                chosenStreams = null,
                showGoTo = true,
                showStreamChoices = false,
                canDelete = viewModel.canDelete(item, preferences.appPreferences),
                canRemoveContinueWatching = canRemoveContinueWatching,
                canRemoveNextUp = canRemoveNextUp,
                showWatchedAndFavorite = !streaming,
                actions =
                    ContextMenuActions(
                        navigateTo = viewModel.navigationManager::navigateTo,
                        onClickWatch = { id, watched -> viewModel.setWatched(id, watched) },
                        onClickFavorite = { id, favorite -> viewModel.setFavorite(id, favorite) },
                        onClickAddPlaylist = { itemId ->
                            playlistViewModel.loadPlaylists()
                            PlaylistPickerDialog(
                                context = context,
                                title = getString(R.string.add_to_playlist),
                                state = playlistViewModel.playlistState,
                                onClick = { playlistViewModel.addToPlaylist(it.id, itemId) },
                                onSearch = playlistViewModel::loadPlaylists,
                                createEnabled = true,
                                onCreatePlaylist = { playlistViewModel.createPlaylistAndAddItem(it, itemId) },
                                elevationDp = 3f,
                                accent = accent,
                            ).show()
                        },
                        onSendMediaInfo = viewModel.serverReportService::sendMediaReportFor,
                        onDeleteItem = { viewModel.deleteItem(position, it) },
                        // Not supported on this page
                        onChooseVersion = { _, _ -> },
                        onChooseTracks = {},
                        onShowOverview = {
                            ItemDetailsDialog(context, ItemDetailsDialogInfo(it), showFilePath = false, accent = accent).show()
                        },
                        onClearChosenStreams = {},
                        onClickRemoveFromNextUp = viewModel::removeFromNextUp,
                        onReorder =
                            if (streaming) {
                                {
                                    val items =
                                        (homeState.homeRows.getOrNull(position.row) as? HomeRowLoadingState.Success)?.items.orEmpty()
                                    // The row can have changed under the open menu
                                    val at = items.indexOfFirst { it?.id == item.id }.takeIf { it >= 0 } ?: position.column
                                    setReorder(ReorderState(position.row, at, items))
                                }
                            } else {
                                null
                            },
                        onResetOrder = if (streaming) ({ viewModel.resetStreamingOrder(position.row) }) else null,
                    ),
            )
        contextMenu =
            ContextMenuDialog.show(
                context = context,
                contextMenu = menu,
                getMediaSource = null,
                preferredSubtitleLanguage = null,
                onDismissRequest = { contextMenu = null },
                accent = accent,
                opener = rowsView,
            )
    }

    private data class ReorderState(
        val row: Int,
        val index: Int,
        val original: List<BaseItem?>,
    )

    companion object {
        private const val STATE_NONE = 0
        private const val STATE_LOADING = 1
        private const val STATE_ERROR = 2
        private const val STATE_KID_EMPTY = 3
        private const val STATE_ROWS = 4

        private class PrebuiltRows(
            val activity: WeakReference<Activity>,
            val empty: EmptyRows,
        )

        @Volatile
        private var prebuilt: PrebuiltRows? = null

        /**
         * Pre-build account-free Home views ([HomeRowsView] + [HomeHeaderView]) during cold-start
         * network wait after frame 1 so [HomeFragment.onCreateView] claims them in 0 ms.
         */
        internal fun prebuildEmptyRows(activity: Activity) {
            if (!PerfFeatures.home || activity.isDestroyed || activity.isFinishing) return
            val existing = prebuilt
            if (existing != null && existing.activity.get() === activity && existing.empty.theme == AppTheme.theme) {
                return
            }
            val trace = PerfTrace.token()
            PerfTrace.stage("home_views_prebuild_start", trace)
            prebuilt = PrebuiltRows(WeakReference(activity), EmptyRows(activity))
            PerfTrace.stage("home_views_prebuild_ready", trace)
        }

        /** Incrementally pre-seed empty banner cards into the unclaimed pre-built [HomeRowsView] pool. */
        internal fun preseedEmptyRowsCards(
            activity: Activity,
            count: Int,
        ) {
            if (!PerfFeatures.home || activity.isDestroyed || activity.isFinishing) return
            val existing = prebuilt ?: return
            if (existing.activity.get() !== activity || existing.empty.theme != AppTheme.theme) return
            existing.empty.rows.preseedCardPool(count)
        }

        internal fun clearPrebuiltEmptyRows(activity: Activity? = null) {
            val current = prebuilt ?: return
            if (activity == null || current.activity.get() === activity || current.activity.get() == null) {
                prebuilt = null
            }
        }

        private fun findActivity(context: Context): Activity? {
            var c: Context? = context
            while (c is ContextWrapper) {
                if (c is Activity) return c
                c = c.baseContext
            }
            return c as? Activity
        }

        private fun claimPrebuiltEmptyRows(context: Context): EmptyRows? {
            val current = prebuilt ?: return null
            val owner = current.activity.get()
            val target = findActivity(context)
            if (owner == null || target == null || owner !== target || current.empty.theme != AppTheme.theme) {
                if (owner == null || owner === target) prebuilt = null
                return null
            }
            prebuilt = null
            return current.empty
        }
    }
}

/** Rows arrive in parallel. Keep the loading view until we know which row should get the first focus. */
private fun HomeState.waitingForTopRow(): Boolean {
    if (loadingState != LoadingState.Success || refreshState != LoadingState.Loading || settings.owner?.kid == true) return false
    for (row in homeRows) {
        if (!row.completed) return true
        if (row is HomeRowLoadingState.Success && row.items.isNotEmpty()) return false
    }
    return false
}

/** Keep the adjacent service strip reachable with DOWN even before the post following first draw. */
internal fun openingRowCount(rows: List<HomeRowLoadingState>): Int {
    val first = rows.indexOfFirst { it is HomeRowLoadingState.Success && it.items.isNotEmpty() }
    if (first < 0) return rows.size
    val next = rows.getOrNull(first + 1) as? HomeRowLoadingState.Success
    return if (next != null && next.items.isNotEmpty() && isStreamingRow(next.rowType)) first + 2 else first + 1
}
