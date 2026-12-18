package com.github.damontecres.wholphin.leanback.detail

import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import androidx.fragment.app.viewModels
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.studioNames
import com.github.damontecres.wholphin.leanback.theme.CardDimens
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.provideButtonsOverArtwork
import com.github.damontecres.wholphin.leanback.theme.provideNeonAccent
import com.github.damontecres.wholphin.leanback.widget.card.CardCallbacks
import com.github.damontecres.wholphin.leanback.widget.card.CardGridAdapter
import com.github.damontecres.wholphin.leanback.widget.card.CardImages
import com.github.damontecres.wholphin.leanback.widget.card.CardRowAdapter
import com.github.damontecres.wholphin.leanback.widget.dialog.ConfirmDialog
import com.github.damontecres.wholphin.leanback.widget.text.FittedDetailHeaderLayout
import com.github.damontecres.wholphin.leanback.widget.text.GenreTextView
import com.github.damontecres.wholphin.leanback.widget.text.HeaderDimens
import com.github.damontecres.wholphin.leanback.widget.text.OverviewTextView
import com.github.damontecres.wholphin.leanback.widget.text.QuickDetailsView
import com.github.damontecres.wholphin.leanback.widget.text.TitleOrLogoView
import com.github.damontecres.wholphin.leanback.widget.text.enabledDisplayToggles
import com.github.damontecres.wholphin.leanback.widget.text.reportDetailActionHeight
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.NavTiming
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.TrailerService
import com.github.damontecres.wholphin.ui.components.ContextMenu
import com.github.damontecres.wholphin.ui.components.ContextMenuActions
import com.github.damontecres.wholphin.ui.components.PersonContextActions
import com.github.damontecres.wholphin.ui.data.ItemDetailsDialogInfo
import com.github.damontecres.wholphin.ui.detail.KidAction
import com.github.damontecres.wholphin.ui.detail.KidTitlePage
import com.github.damontecres.wholphin.ui.detail.series.SeriesPageType
import com.github.damontecres.wholphin.ui.detail.series.SeriesState
import com.github.damontecres.wholphin.ui.detail.series.SeriesViewModel
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.seriesProductionYears
import com.github.damontecres.wholphin.util.DataLoadingState
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.withCreationCallback
import org.jellyfin.sdk.model.serializer.toUUID

/** `SeasonsRowReserve`: the space kept below the buttons for the Seasons row (title, posters and captions) */
internal val SEASONS_ROW_RESERVE_DP: Float get() = CardDimens.HEIGHT_2X3_DP + 116f

/** Fixed adult Series action bar (40dp button + 16dp bottom padding = 56dp) + 32dp viewport gutter -> synchronous alpha=1f lock. */
private const val SERIES_ACTION_BAR_RESERVE_DP = 88f

private const val SEASONS_ROW = 1
private const val PEOPLE_ROW = 2
private const val EXTRAS_ROW = 4
private const val SIMILAR_ROW = 5

/**
 * The series page (SeriesDetails.kt): the header (title or logo, quick details, studios and genres, overview) fitted
 * above the Seasons row, the buttons (Watchlist, Trailers, Watched, Random and Shuffle expanding on focus, Delete; no
 * Play: pick a season first), then Seasons (n), People, Extras, More like this and (other flavors) Discover. Marking
 * the whole series watched asks first. The kid page (owner 2026-10-23) shows the kid header and buttons (Play arrives
 * once the next episode is found) and only Seasons and More like this, with no long-press menus.
 *
 * Focus starts on Watchlist (the kid page's Play, else Watchlist) and returns to where it was.
 */
@AndroidEntryPoint
class SeriesDetailsFragment : DetailPageFragment() {
    private val viewModel: SeriesViewModel by viewModels(
        extrasProducer = {
            defaultViewModelCreationExtras.withCreationCallback<SeriesViewModel.Factory> {
                it.create(requireDestination<Destination.MediaItem>().itemId, null, SeriesPageType.DETAILS)
            }
        },
    )

    private var page: SeriesPage? = null
    private val fast = PerfFeatures.navigation
    private var resumedPage = false
    private var trip: NavTiming.Trip? = null

    private val itemId get() = requireDestination<Destination.MediaItem>().itemId

    private val contextActions by lazy {
        ContextMenuActions(
            navigateTo = viewModel::navigateTo,
            onClickWatch = { id, watched ->
                // Confirm if marking the whole series
                if (id == itemId) confirmWatched() else viewModel.setWatched(id, watched, null)
            },
            onClickFavorite = { id, favorite -> viewModel.setFavorite(id, favorite, null) },
            onClickAddPlaylist = { showPlaylistDialog(it) },
            onSendMediaInfo = viewModel.serverReportService::sendMediaReportFor,
            onDeleteItem = viewModel::deleteItem,
            onChooseVersion = { item, source -> viewModel.savePlayVersion(item, source.id!!.toUUID()) },
            onChooseTracks = { result ->
                viewModel.saveTrackSelection(result.item, result.itemPlayback, result.trackIndex, result.streamType)
            },
            onShowOverview = { showOverviewDialog(ItemDetailsDialogInfo(it), false) },
            onClearChosenStreams = {},
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Creating the view model here starts server reads (or synchronous adult preview) before view creation
        viewModel.kidPage
    }

    override fun hasInitialContent(): Boolean =
        viewModel.currentSession && viewModel.state.value.series is DataLoadingState.Success

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        page = null
        trip = NavTiming.current()
        viewModel.state.renderWhileVisible { render(it) }
    }

    override fun onDestroyView() {
        page = null
        super.onDestroyView()
    }

    override fun onPageActive() {
        viewModel.refresh()
        val s = viewModel.state.value
        if (s.verified && s.series is DataLoadingState.Success) {
            resumedPage = true
            viewModel.onResumePage()
        }
    }

    override fun onPageInactive() {
        resumedPage = false
        viewModel.onLeavePage()
        viewModel.cancelPendingActions()
        viewModel.release()
    }

    override fun onPageStyleChanged(style: PageStyle) {
        render(viewModel.state.value)
    }

    override fun onScreenFocus(restoring: Boolean) {
        if (!viewModel.currentSession) return
        if (!restoring) page?.firstFocus()?.let { if (it.isAttachedToWindow && it.requestFocus()) return }
        super.onScreenFocus(restoring)
    }

    private fun confirmWatched() {
        viewModel.whenVerified { series ->
            val played = series.data.userData?.played ?: false
            ConfirmDialog.show(
                context = requireContext(),
                title = series.name ?: "",
                body = getString(if (played) R.string.mark_entire_series_as_unplayed else R.string.mark_entire_series_as_played),
                onConfirm = { viewModel.setWatchedSeries(!played) },
                opener = view?.findFocus(),
            )
        }
    }

    private fun render(state: SeriesState) {
        if (!viewModel.currentSession) {
            showLoading()
            return
        }
        when (val st = state.series) {
            is DataLoadingState.Error -> {
                showError(st)
            }

            DataLoadingState.Loading, DataLoadingState.Pending -> {
                showLoading()
            }

            is DataLoadingState.Success -> {
                var created: SeriesPage? = null
                val first =
                    showContent {
                        SeriesPage(requireContext(), viewModel.kidPage, pageStyle.accentFor(st.data))
                            .also {
                                created = it
                                page = it
                            }.content.viewport
                    }
                val p = page ?: return
                p.bind(st.data, state, preferences)
                if (state.verified) {
                    NavTiming.mark("details verified", trip, once = true)
                    if (isPageActive && !resumedPage) {
                        resumedPage = true
                        viewModel.onResumePage()
                    }
                }
                if (first) {
                    val token = PerfTrace.token()
                    PerfTrace.stage("series_bound", token)
                    created?.let { c ->
                        c.content.afterLayout {
                            if (page !== c || !viewModel.currentSession) return@afterLayout
                            if (isTopScreen) {
                                PerfTrace.stage("series_layout", token)
                                c.firstFocus()?.let { target ->
                                    if (requestInitialFocus(target)) {
                                        PerfTrace.stage("series_focused", token)
                                        NavTiming.mark("first focused card", trip, once = true)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private inner class SeriesPage(
        context: Context,
        val kid: Boolean,
        accentAtStart: Int,
    ) {
        val content = DetailPageContent(context, spacingDp = 16f, bottomPaddingDp = 80f)
        private var series: BaseItem? = null
        private var lastState: SeriesState? = null
        private var lastStyle: PageStyle? = null
        private var lastPreferences: UserPreferences? = null
        private val boundRows = mutableMapOf<String, Any>()
        private var measuredFocus = false

        val header = SeriesHeaderView(context, kid).also { if (!kid) showMonitoredTitle(it) }
        private val fitted =
            FittedDetailHeaderLayout(
                context,
                reservedHeightDp = if (kid) null else SERIES_ACTION_BAR_RESERVE_DP,
                firstRowHeightDp = if (kid) KID_ROW_PEEK_DP else SEASONS_ROW_RESERVE_DP,
            ).apply {
                addView(header)
                onCompactChanged = { header.compact = it }
            }

        // Over the series artwork: white outlines and a dark backing for readability (adult-only)
        private val buttons: ActionButtonRow? = if (kid) null else ActionButtonRow(context, 16f, BUTTON_GLOW_ROOM_DP)
        private val favoriteButton: ExpandableButton? =
            if (kid) {
                null
            } else {
                DetailButtons.fa(context, R.string.add_favorite, R.string.fa_heart) {
                    series?.let { viewModel.setFavorite(it.id, !(it.data.userData?.isFavorite ?: false), null) }
                }
            }
        private val trailerHolder: TrailerButtonHolder? =
            if (kid) {
                null
            } else {
                DetailButtons.trailers(context) { TrailerService.onClick(requireContext(), it, viewModel::navigateTo) }
            }
        private val watchedButton: ExpandableButton? =
            if (kid) null else DetailButtons.fa(context, R.string.mark_watched, R.string.fa_eye_slash) { confirmWatched() }
        private val randomButton: ExpandableButton? =
            if (kid) {
                null
            } else {
                DetailButtons.fa(context, R.string.sort_by_random, R.string.fa_dice, collapsed = true) { viewModel.onClickRandomEpisode() }
            }
        private val shuffleButton: ExpandableButton? =
            if (kid) {
                null
            } else {
                DetailButtons.fa(context, R.string.shuffle, R.string.fa_shuffle, collapsed = true) {
                    viewModel.whenVerified { verifiedSeries ->
                        viewModel.navigateTo(Destination.PlaybackList(itemId = verifiedSeries.id, shuffle = true))
                    }
                }
            }
        private var deleteButton: ExpandableButton? = null

        private fun ensureDeleteButton(): ExpandableButton? {
            val row = buttons ?: return null
            return deleteButton ?: DetailButtons
                .delete(row.context, title = { series?.title ?: "" }) {
                    viewModel.whenVerified { contextActions.onDeleteItem.invoke(it) }
                }.also { button ->
                    deleteButton = button
                    row.addButton(button)
                }
        }

        private val kidButtons: KidTitleButtonsView? =
            if (kid) {
                KidTitleButtonsView(
                    context,
                    accent = accentAtStart,
                    onPlay = { viewModel.navigateTo(Destination.Playback(it.itemId, it.positionMs)) },
                    onButtonFocused = ::onFirstFocused,
                    onAction = { action ->
                        val s = series ?: return@KidTitleButtonsView
                        when (action) {
                            KidAction.WATCHLIST -> {
                                viewModel.setFavorite(s.id, !(s.data.userData?.isFavorite ?: false), null)
                            }

                            KidAction.SHUFFLE -> {
                                viewModel.navigateTo(Destination.PlaybackList(itemId = s.id, shuffle = true))
                            }

                            KidAction.START_OVER -> {}
                        }
                    },
                )
            } else {
                null
            }

        private val headerBlock =
            verticalBlock(context).apply {
                content.headerPadding(this)
                addView(fitted, LinearLayout.LayoutParams(MATCH, WRAP))
                buttons?.let { row ->
                    row.provideButtonsOverArtwork()
                    listOfNotNull(
                        favoriteButton,
                        trailerHolder?.button,
                        watchedButton,
                        randomButton,
                        shuffleButton,
                    ).forEach { button ->
                        row.addButton(button)
                        button.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) onFirstFocused() }
                    }
                    row.firstFocus = favoriteButton
                    // `padding(start = startPadding + 16, end = 16)` inside a row bled 16dp to the start, 16dp below
                    row.strip.setPaddingRelative(
                        context.dp(HeaderDimens.START_PADDING + BUTTON_GLOW_ROOM_DP),
                        0,
                        context.dp(BUTTON_GLOW_ROOM_DP),
                        0,
                    )
                    row.setPaddingRelative(0, 0, 0, context.dp(16))
                    row.reportDetailActionHeight()
                    addView(
                        row,
                        LinearLayout.LayoutParams(MATCH, WRAP).apply { marginStart = -context.dp(BUTTON_GLOW_ROOM_DP) },
                    )
                }
                kidButtons?.let { addView(it, LinearLayout.LayoutParams(MATCH, WRAP)) }
            }

        private fun <T> optionalView(create: () -> T): Lazy<T> = if (fast) lazy(LazyThreadSafetyMode.NONE, create) else lazyOf(create())

        private val seasonsRow = detailCardRow(context, SEASONS_ROW)
        private val peopleRow by optionalView { detailCardRow(context, PEOPLE_ROW) }
        private val extrasRow by optionalView { detailCardRow(context, EXTRAS_ROW) }
        private val similarRow by optionalView { detailCardRow(context, SIMILAR_ROW) }
        private val discoverRow by optionalView { detailCardRow(context) }
        private val seasonBinder = SeasonRowBinder(pageStyle, CardDimens.HEIGHT_2X3_DP.toFloat(), namesShow = false)
        private val seasonsAdapter =
            CardGridAdapter(
                seasonBinder.presenter,
                CardCallbacks(
                    onClick = { _, item ->
                        val dest = item.destination()
                        if (dest is Destination.SeriesOverview && !kid) {
                            dest.openingSeries = series
                            dest.openingCard = item
                            dest.stampOpening(viewModel.sessionEpoch, viewModel.ownerId)
                        }
                        viewModel.navigateTo(dest)
                    },
                    onLongClick = { _, season ->
                        showMenu(
                            ContextMenu.ForBaseItem(
                                fromLongClick = true,
                                item = season,
                                chosenStreams = null,
                                showGoTo = true,
                                showStreamChoices = false,
                                canDelete = viewModel.canDelete(season, preferences.appPreferences),
                                canRemoveContinueWatching = false,
                                canRemoveNextUp = false,
                                actions = contextActions,
                            ),
                        )
                    },
                ),
            )
        private val similarBinder by optionalView { SeasonRowBinder(pageStyle, CardDimens.HEIGHT_2X3_DP.toFloat()) }
        private val similarAdapter by optionalView {
            CardRowAdapter(
                similarBinder.presenter,
                CardCallbacks(
                    onClick = { _, item ->
                        val dest = item.destination()
                        if (!kid && dest is Destination.MediaItem) dest.stampOpening(viewModel.sessionEpoch, viewModel.ownerId)
                        viewModel.navigateTo(dest)
                    },
                    onLongClick = { _, item ->
                        showMenu(
                            ContextMenu.ForBaseItem(
                                fromLongClick = true,
                                item = item,
                                chosenStreams = null,
                                showGoTo = true,
                                showStreamChoices = false,
                                canDelete = false,
                                canRemoveContinueWatching = false,
                                canRemoveNextUp = false,
                                actions = contextActions,
                            ),
                        )
                    },
                ),
            )
        }
        private val discoverBinder: DiscoverRowBinder? by optionalView {
            if (BuildConfig.FLAVOR == "weaselfin") {
                null
            } else {
                DiscoverRowBinder(this@SeriesDetailsFragment, pageStyle) { _, item -> viewModel.navigateTo(item.destination) }
            }
        }

        fun firstFocus(): View? = buttons?.restoreTarget ?: kidButtons?.firstFocusView

        private fun onFirstFocused() {
            if (!measuredFocus && isTopScreen && viewModel.currentSession) {
                measuredFocus = true
                PerfTrace.stage("series_focused")
                NavTiming.mark("first focused card", trip, once = true)
            }
        }

        private fun showMenu(menu: ContextMenu) = showContextMenu(menu, kid, viewModel.streamChoiceService::chooseSource, null)

        private fun row(
            key: String,
            data: Any,
            create: (Context) -> View,
            bind: () -> Unit,
        ) = DetailRowSpec(key, create) {
            if (!fast || boundRows[key] != data) {
                bind()
                boundRows[key] = data
            }
        }

        fun bind(
            series: BaseItem,
            state: SeriesState,
            preferences: UserPreferences,
        ) {
            val old = lastState
            val accent = pageStyle.accentFor(series)
            val styleChanged = !fast || lastStyle != pageStyle || this.series?.type != series.type
            val seriesChanged = styleChanged || this.series !== series
            val seasonsCountChanged = old == null || old.seasons.size != state.seasons.size
            this.series = series
            lastState = state
            if (styleChanged) {
                content.viewport.provideNeonAccent(accent)
                boundRows.clear()
            }
            if (seriesChanged || seasonsCountChanged || lastPreferences != preferences) {
                header.bind(series, state.seasons.size, preferences) { showOverviewDialog(ItemDetailsDialogInfo(series), false) }
            }
            lastStyle = pageStyle
            lastPreferences = preferences

            val favorite = series.data.userData?.isFavorite ?: false
            val played = series.data.userData?.played ?: false
            if (seriesChanged || old == null || old.trailers != state.trailers ||
                old.canDeleteSeries != state.canDeleteSeries || old.kidPlay != state.kidPlay
            ) {
                if (buttons != null) {
                    favoriteButton?.let {
                        DetailButtons.updateFa(
                            it,
                            getString(if (favorite) R.string.remove_favorite else R.string.add_favorite),
                            R.string.fa_heart,
                            if (favorite) FAVORITE_RED else null,
                        )
                    }
                    trailerHolder?.bind(state.trailers)
                    watchedButton?.let {
                        DetailButtons.updateFa(
                            it,
                            getString(if (played) R.string.mark_unwatched else R.string.mark_watched),
                            if (played) R.string.fa_eye else R.string.fa_eye_slash,
                        )
                    }
                    if (state.canDeleteSeries) {
                        ensureDeleteButton()?.visibility = View.VISIBLE
                    } else {
                        deleteButton?.let { button ->
                            if (button.hasFocus()) favoriteButton?.requestFocus()
                            button.visibility = View.GONE
                        }
                    }
                }
                kidButtons?.bind(state.kidPlay, KidTitlePage.seriesActions, favorite)
            }

            watchPager("seasons", state.seasons) {
                boundRows.remove("seasons")
                bindSeasons(viewModel.state.value.seasons, pageStyle.accentFor(series))
            }

            if (styleChanged || old == null || old.seasons !== state.seasons || old.people !== state.people ||
                old.extras !== state.extras || old.similar !== state.similar || old.discovered !== state.discovered
            ) {
                val rows = mutableListOf(DetailRowSpec("header", { headerBlock }))
                if (state.seasons.isNotEmpty() || state.verified) {
                    rows +=
                        row("seasons", state.seasons to state.seasons.size, { seasonsRow }) {
                            seasonBinder.update(pageStyle, CardDimens.HEIGHT_2X3_DP.toFloat())
                            bindSeasons(state.seasons, accent)
                        }
                }
                // Kids get only Seasons and More like this (owner 2026-10-23)
                if (state.people.isNotEmpty() && !kid) {
                    rows +=
                        row("people", state.people, { peopleRow }) {
                            peopleRow.showPeople(
                                state.people,
                                pageStyle,
                                onClick = { person ->
                                    val dest = Destination.MediaItem(person)
                                    if (!kid) dest.stampOpening(viewModel.sessionEpoch, viewModel.ownerId)
                                    viewModel.navigateTo(dest)
                                },
                                onLongClick = { _, person ->
                                    showMenu(
                                        ContextMenu.ForPerson(
                                            fromLongClick = true,
                                            person = person,
                                            actions = PersonContextActions(contextActions.navigateTo, contextActions.onClickFavorite),
                                        ),
                                    )
                                },
                                titleAccent = accent,
                                style = detailPersonRowStyle(requireContext()),
                                accent = accent,
                            )
                        }
                }
                if (state.extras.isNotEmpty() && !kid) {
                    rows +=
                        row("extras", state.extras, { extrasRow }) {
                            extrasRow.showExtras(
                                state.extras,
                                pageStyle,
                                onClickItem = { _, extra -> viewModel.navigateTo(extra.destination) },
                                onLongClickItem = { _, _ -> },
                                titleAccent = accent,
                                style = detailItemRowStyle(requireContext()),
                                accent = accent,
                            )
                        }
                }
                if (state.similar.isNotEmpty()) {
                    rows +=
                        row("similar", state.similar, { similarRow }) {
                            similarBinder.update(pageStyle, CardDimens.HEIGHT_2X3_DP.toFloat())
                            similarRow.setup(getString(R.string.more_like_this), accent, pageStyle, detailItemRowStyle(requireContext()))
                            similarRow.setCards(similarAdapter, state.similar)
                        }
                }
                if (state.discovered.isNotEmpty() && !kid) {
                    discoverBinder?.let { binder ->
                        rows +=
                            row("discover", state.discovered, { discoverRow }) {
                                binder.bind(discoverRow, pageStyle, accent, state.discovered)
                            }
                    }
                }
                content.list.listAdapter.submit(rows)
            }
        }

        private fun bindSeasons(
            seasons: List<BaseItem?>,
            accent: Int,
        ) {
            seasonsRow.showPaged(
                getString(R.string.tv_seasons) + " (${seasons.size})",
                accent,
                pageStyle,
                detailItemRowStyle(requireContext()),
                seasonsAdapter,
                seasons,
            )
        }
    }
}

/**
 * `SeriesDetailsHeader`: the title or logo (75 % wide), then in a column 60 % wide the quick details, the studios
 * (bodyLarge) and genres, and the overview (3 lines); a compact header puts studios and genres on one line. The kid
 * page shows the years aired, the number of seasons and the rating badge, the genres and up to 8 lines of the
 * description.
 */
class SeriesHeaderView(
    context: Context,
    private val kid: Boolean,
) : FractionColumn(context, 1f, 4f) {
    private val scale = HeaderDimens.detailInfoTextScale()
    private val titleColumn = FractionColumn(context, .75f)
    private val title = TitleOrLogoView(context)
    private val info = FractionColumn(context, .60f, 4f)
    private val quickDetails: QuickDetailsView? =
        if (kid) null else QuickDetailsView(context).apply { setTextStyle(scaledRole(TextRole.TITLE_SMALL, scale)) }
    private val combined: GenreTextView? =
        if (kid) null else GenreTextView(context).apply { setTextAppearanceStyle(scaledRole(TextRole.BODY_MEDIUM, scale)) }
    private val studios: GenreTextView? =
        if (kid) null else GenreTextView(context).apply { setTextAppearanceStyle(scaledRole(TextRole.BODY_LARGE, scale)) }
    private val genres = GenreTextView(context).apply { setTextAppearanceStyle(scaledRole(TextRole.BODY_MEDIUM, scale)) }
    private val overview =
        OverviewTextView(context).apply {
            maxLines = if (kid) KidTitlePage.overviewLines(compact = false) else 3
            if (kid) compactMaxLines = KidTitlePage.overviewLines(compact = true)
            setTextStyle(scaledRole(TextRole.BODY_MEDIUM, scale))
        }
    private val kidLine: KidMetadataLineView? = if (kid) KidMetadataLineView(context, scaledRole(TextRole.TITLE_SMALL, scale)) else null
    private var series: BaseItem? = null
    private var seasonCount = 0

    init {
        setPadding(0, context.dp(HeaderDimens.detailTopPadding()), 0, context.dp(8f))
        titleColumn.addPadded(title)
        addView(titleColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (kid) {
            kidLine?.let { info.addPadded(it, topDp = 4f) }
            info.addPadded(genres)
        } else {
            quickDetails?.let { info.addPadded(it) }
            combined?.let { info.addPadded(it) }
            studios?.let { info.addPadded(it) }
            info.addPadded(genres, bottomDp = 4f)
        }
        info.addView(overview, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(info, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    var compact: Boolean = false
        set(value) {
            field = value
            title.compactHeader = value
            overview.compact = value
            combined?.compact = value
            studios?.compact = value
            genres.compact = value
            series?.let { applyGenres(it) }
        }

    fun bind(
        series: BaseItem,
        seasonCount: Int,
        preferences: UserPreferences,
        overviewOnClick: () -> Unit,
    ) {
        this.series = series
        this.seasonCount = seasonCount
        val dto = series.data
        title.bind(series, preferences.appPreferences.interfacePreferences.showLogos, CardImages.imageUrlService(context))
        overview.onClick = overviewOnClick
        if (kid) {
            val seasons =
                if (seasonCount >
                    0
                ) {
                    context.resources.getQuantityString(R.plurals.kid_seasons, seasonCount, seasonCount)
                } else {
                    null
                }
            kidLine?.bind(listOfNotNull(dto.seriesProductionYears, seasons), dto.officialRating)
            val genreList = dto.genres.orEmpty()
            genres.visibility = if (genreList.isNotEmpty()) View.VISIBLE else View.GONE
            genres.setGenres(genreList)
            val text = dto.overview?.takeIf { it.isNotBlank() }
            overview.visibility = if (text != null) View.VISIBLE else View.GONE
            overview.setText(text)
            return
        }
        quickDetails?.bind(series.ui.quickDetailsText, null, enabledToggles = enabledDisplayToggles(preferences.appPreferences))
        applyGenres(series)
        overview.visibility = if (dto.overview != null) View.VISIBLE else View.GONE
        overview.setText(dto.overview)
    }

    private fun applyGenres(series: BaseItem) {
        if (kid) return
        val dto = series.data
        if (compact) {
            combined?.let {
                it.visibility = View.VISIBLE
                it.setGenres(series.studioNames + dto.genres.orEmpty())
            }
            studios?.visibility = View.GONE
            genres.visibility = View.GONE
        } else {
            combined?.visibility = View.GONE
            studios?.let {
                it.visibility = if (dto.studios != null) View.VISIBLE else View.GONE
                it.setGenres(series.studioNames)
            }
            val genreList = dto.genres.orEmpty()
            genres.visibility = if (genreList.isNotEmpty()) View.VISIBLE else View.GONE
            genres.setGenres(genreList)
        }
    }
}
