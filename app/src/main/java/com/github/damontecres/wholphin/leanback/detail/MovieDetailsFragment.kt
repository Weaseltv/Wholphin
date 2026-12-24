package com.github.damontecres.wholphin.leanback.detail

import android.content.Context
import android.os.Bundle
import android.view.View
import androidx.fragment.app.viewModels
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.ChosenStreams
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.Person
import com.github.damontecres.wholphin.leanback.theme.CardDimens
import com.github.damontecres.wholphin.leanback.theme.ControlTextStyle
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.applyTextStyle
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.provideNeonAccent
import com.github.damontecres.wholphin.leanback.widget.card.CardCallbacks
import com.github.damontecres.wholphin.leanback.widget.card.CardImages
import com.github.damontecres.wholphin.leanback.widget.card.CardRowAdapter
import com.github.damontecres.wholphin.leanback.widget.card.CardRowView
import com.github.damontecres.wholphin.leanback.widget.text.FittedDetailHeaderLayout
import com.github.damontecres.wholphin.leanback.widget.text.GenreTextView
import com.github.damontecres.wholphin.leanback.widget.text.HeaderDimens
import com.github.damontecres.wholphin.leanback.widget.text.OverviewTextView
import com.github.damontecres.wholphin.leanback.widget.text.QuickDetailsView
import com.github.damontecres.wholphin.leanback.widget.text.TitleOrLogoView
import com.github.damontecres.wholphin.leanback.widget.text.enabledDisplayToggles
import com.github.damontecres.wholphin.leanback.widget.text.logoUrlFor
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.HomeFreshness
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
import com.github.damontecres.wholphin.ui.detail.movie.MovieState
import com.github.damontecres.wholphin.ui.detail.movie.MovieViewModel
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.util.DataLoadingState
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.withCreationCallback
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.extensions.ticks
import org.jellyfin.sdk.model.serializer.toUUID
import kotlin.time.Duration

/** `CastRowReserve`: the space kept below the buttons for the cast row (its title, pictures, names and roles) */
internal const val CAST_ROW_RESERVE_DP = CardDimens.PERSON_CARD_WIDTH_DP + 110f

/** Fixed adult Movie action bar (8 + 40 + 8 + 16 = 72dp) + 32dp viewport gutter -> synchronous alpha=1f lock. */
private const val MOVIE_ACTION_BAR_RESERVE_DP = 104f

/**
 * `KidRowPeek`: the kid page keeps room only for the top of its first row (its title and the top of the posters), as in
 * the owner's mockup: the rows scroll up from below, and the header and its bigger buttons get the room.
 */
internal const val KID_ROW_PEEK_DP = 96f

private const val HEADER_ROW = 0
private const val PEOPLE_ROW = 1
private const val CHAPTER_ROW = 3
private const val EXTRAS_ROW = 4
private const val SIMILAR_ROW = 5

/**
 * The movie page (MovieDetails.kt), also used for videos and music videos: the header (title or logo, quick details,
 * genres, stream chips, tagline, overview, director) fitted above the first row, the play buttons, then People,
 * Chapters, Extras, More like this and (other flavors) Discover. The kid page (owner mockup 2026-10-23) shows a short
 * header, the kid buttons and only More like this, with no long-press or More menus.
 *
 * Focus starts on Play (the kid page's Play) and comes back to where it was; the page reloads when it comes back.
 */
@AndroidEntryPoint
class MovieDetailsFragment : DetailPageFragment() {
    private val viewModel: MovieViewModel by viewModels(
        extrasProducer = {
            defaultViewModelCreationExtras.withCreationCallback<MovieViewModel.Factory> {
                it.create(requireDestination<Destination.MediaItem>().itemId)
            }
        },
    )

    private var page: MoviePage? = null
    private val fast = PerfFeatures.navigation
    private var userDto: UserDto? = null
    private var themeStarted = false

    /** This page's navigation timing, for its "play focused" and "details verified" log lines */
    private var trip: NavTiming.Trip? = null

    /** An adult page builds its views while the server read runs; a kid page's buttons need the movie's accent */
    private var prebuildPage = false

    /** Pop-retained adult page was reopened via [preparePopReopen] (skip duplicate [MovieViewModel.onResume]). */
    private var reopeningFromPop = false

    private val contextActions by lazy {
        ContextMenuActions(
            navigateTo = viewModel::navigateTo,
            onClickWatch = { id, watched -> viewModel.setWatched(id, watched) },
            onClickFavorite = { id, favorite -> viewModel.setFavorite(id, favorite) },
            onClickAddPlaylist = { showPlaylistDialog(it) },
            onSendMediaInfo = viewModel.serverReportService::sendMediaReportFor,
            onDeleteItem = viewModel::deleteItem,
            onChooseVersion = { item, source -> viewModel.savePlayVersion(item, source.id!!.toUUID()) },
            onChooseTracks = { result ->
                viewModel.saveTrackSelection(result.item, result.itemPlayback, result.trackIndex, result.streamType)
            },
            onShowOverview = { showOverviewDialog(ItemDetailsDialogInfo(it), isAdmin) },
            onClearChosenStreams = { viewModel.clearChosenStreams(it) },
        )
    }

    private val isAdmin: Boolean get() = userDto?.policy?.isAdministrator == true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Creating the view model here starts the server read (or synchronous preview/remembered page) before the view is built
        prebuildPage = fast && !viewModel.kidPage
    }

    override fun hasInitialContent(): Boolean = viewModel.currentSession && viewModel.state.value.loading is DataLoadingState.Success

    override fun canReuseOnPop(): Boolean =
        fast && !viewModel.kidPage && viewModel.currentSession &&
            page != null && viewModel.state.value.verified &&
            viewModel.state.value.loading is DataLoadingState.Success

    override fun onKeptOnPop() {
        reopeningFromPop = false
        page?.cancelPendingRowInsertions()
        viewModel.onKeptOnPop()
        if (themeStarted) {
            themeStarted = false
            viewModel.release()
        }
    }

    override fun preparePopReopen(destination: Destination): Boolean {
        val dest = destination as? Destination.MediaItem ?: return false
        if (!fast || viewModel.kidPage || !viewModel.currentSession) return false
        if (dest.itemId != viewModel.itemId || dest.type != BaseItemKind.MOVIE) return false
        if (dest.openingEpoch != -1L && dest.openingEpoch != viewModel.sessionEpoch) return false
        if (dest.openingUserId != null && dest.openingUserId != viewModel.ownerId) return false
        val p = page ?: return false
        if (viewModel.state.value.loading !is DataLoadingState.Success) return false
        if (viewModel.lastVerifiedChanges != HomeFreshness.mark()) return false
        reopeningFromPop = true
        trip = NavTiming.current()
        p.prepareForReopen()
        viewModel.reverifyOnReopen()
        return true
    }

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        page = null
        trip = NavTiming.current()
        viewModel.serverRepository.currentUserDtoFlow.collectWhileStarted { userDto = it }
        // An adult page's views don't depend on the movie: build them while the server read runs
        if (prebuildPage && viewModel.state.value.movie == null) {
            page = MoviePage(requireContext(), kid = false, kidAccent = pageStyle.accentFor(null))
        }
        viewModel.state.renderWhileVisible { render(it) }
        viewModel.playWaiting.collectWhileStarted { page?.showPlayWaiting(it) }
    }

    override fun onDestroyView() {
        page?.cancelPendingRowInsertions()
        page = null
        super.onDestroyView()
    }

    override fun onPageActive() {
        if (reopeningFromPop) {
            reopeningFromPop = false
        } else {
            viewModel.onResume()
        }
        maybeStartTheme(viewModel.state.value)
    }

    override fun onPageInactive() {
        viewModel.cancelPlay()
        if (themeStarted) {
            themeStarted = false
            viewModel.release()
        }
    }

    /** The theme song waits for the server read: a remembered page ([MovieState.verified] false) plays nothing */
    private fun maybeStartTheme(state: MovieState) {
        if (!isPageActive || themeStarted || !state.verified || state.loading !is DataLoadingState.Success) return
        themeStarted = true
        viewModel.maybePlayThemeSong(requireDestination<Destination.MediaItem>().itemId)
    }

    override fun onPageStyleChanged(style: PageStyle) {
        render(viewModel.state.value)
    }

    override fun onScreenFocus(restoring: Boolean) {
        if (!viewModel.currentSession) return
        val p = page
        if (!restoring && p != null) {
            p.firstFocus()?.let {
                if (it.isAttachedToWindow && it.requestFocus()) {
                    p.checkPlayFocused()
                    return
                }
                if (!it.isAttachedToWindow && p.content.list.isLaidOut) {
                    // Reopened after Back from a lower row: Play comes back with the next layout ([MoviePage.prepareForReopen]).
                    // The default focus would take that row, and keep the page scrolled to it
                    p.content.afterLayout {
                        if (page === p && isTopScreen && viewModel.currentSession && view?.hasFocus() != true) {
                            val play = p.firstFocus()
                            if (play?.isAttachedToWindow != true || !play.requestFocus()) super.onScreenFocus(false)
                        }
                    }
                    return
                }
            }
        }
        super.onScreenFocus(restoring)
    }

    private fun render(state: MovieState) {
        if (!viewModel.currentSession) {
            showLoading()
            return
        }
        when (val s = state.loading) {
            is DataLoadingState.Error -> {
                showError(s)
            }

            DataLoadingState.Loading, DataLoadingState.Pending -> {
                showLoading()
            }

            is DataLoadingState.Success -> {
                val hidden = content?.visibility == View.GONE
                val first =
                    showContent {
                        (page ?: MoviePage(requireContext(), viewModel.kidPage, pageStyle.accentFor(s.data)).also { page = it })
                            .content.viewport
                    }
                val p = page ?: return
                p.bind(s.data, state, preferences)
                if (state.verified) NavTiming.mark("details verified", trip, once = true)
                maybeStartTheme(state)
                if (first || hidden) {
                    val token = PerfTrace.token()
                    PerfTrace.stage("movie_bound", token)
                    p.content.afterLayout {
                        if (page !== p || !viewModel.currentSession) return@afterLayout
                        if (isTopScreen) {
                            PerfTrace.stage("movie_layout", token)
                            p.firstFocus()?.let(::requestInitialFocus)
                        }
                        if (fast && first) p.content.list.post { if (page === p) p.showRows() }
                    }
                }
            }
        }
    }

    /** The views of the movie page, built once */
    private inner class MoviePage(
        context: Context,
        val kid: Boolean,
        kidAccent: Int,
    ) {
        val content = DetailPageContent(context, spacingDp = 16f, bottomPaddingDp = 8f)
        private var movie: BaseItem? = null
        private var state: MovieState? = null
        private var lastStyle: PageStyle? = null
        private var lastPreferences: UserPreferences? = null
        private var deferRows = fast
        private val boundRows = mutableMapOf<String, Any>()
        private var measuredPlay = false
        private var pendingRowSpecs: List<DetailRowSpec>? = null
        private var rowStaggerRunnable: Runnable? = null

        /** The page was left before all its rows were in: the next [bind] submits them again */
        private var rowsDropped = false

        val header = MovieHeaderView(context, kid).also { if (!kid) showMonitoredTitle(it) }
        private val fitted =
            FittedDetailHeaderLayout(
                context,
                reservedHeightDp = if (kid) null else MOVIE_ACTION_BAR_RESERVE_DP,
                firstRowHeightDp = if (kid) KID_ROW_PEEK_DP else CAST_ROW_RESERVE_DP,
            ).apply {
                addView(header)
                onCompactChanged = { header.compact = it }
            }
        private val buttons: ExpandablePlayButtonsView? =
            if (kid) {
                null
            } else {
                ExpandablePlayButtonsView(
                    context,
                    PlayButtonsActions(
                        playOnClick = { position ->
                            // The same callback handles both buttons. Only an explicit Restart overrides a new resume point.
                            val restart = position == Duration.ZERO && (movie?.playbackPosition ?: Duration.ZERO) > Duration.ZERO
                            viewModel.play(if (restart) 0L else null)
                        },
                        onButtonFocused = ::onButtonFocused,
                        watchOnClick = { movie?.let { viewModel.setWatched(it.id, !it.played) } },
                        favoriteOnClick = { movie?.let { viewModel.setFavorite(it.id, !it.favorite) } },
                        // The menu's entries act on the movie: open it once the server read confirmed it
                        moreOnClick = { viewModel.whenVerified { if (page === this && isPageActive) showMore(it) } },
                        trailerOnClick = { TrailerService.onClick(requireContext(), it, viewModel::navigateTo) },
                        onConfirmDelete = {
                            viewModel.state.value.movie
                                ?.let { viewModel.deleteItem(it) }
                        },
                        onChooseVersion = { source -> movie?.let { contextActions.onChooseVersion.invoke(it, source) } },
                    ),
                    collapseMore = true,
                    bottomPaddingDp = 16f,
                )
            }
        private val kidButtons: KidTitleButtonsView? =
            if (kid) {
                KidTitleButtonsView(
                    context,
                    accent = kidAccent,
                    onPlay = { viewModel.play() },
                    onButtonFocused = ::onButtonFocused,
                    onAction = { action ->
                        val m = movie ?: return@KidTitleButtonsView
                        when (action) {
                            KidAction.START_OVER -> {
                                viewModel.play(0L)
                            }

                            KidAction.WATCHLIST -> {
                                viewModel.setFavorite(m.id, !m.favorite)
                            }

                            KidAction.SHUFFLE -> {}
                        }
                    },
                )
            } else {
                null
            }
        private val headerBlock =
            verticalBlock(context).apply {
                content.headerPadding(this)
                addView(fitted, android.widget.LinearLayout.LayoutParams(MATCH, WRAP))
                buttons?.let { addView(it, it.bledLayoutParams()) }
                kidButtons?.let { addView(it, android.widget.LinearLayout.LayoutParams(MATCH, WRAP)) }
            }

        private fun <T> optionalView(create: () -> T): Lazy<T> = if (fast) lazy(LazyThreadSafetyMode.NONE, create) else lazyOf(create())

        private val peopleRow by optionalView { detailCardRow(context, PEOPLE_ROW) }
        private val chapterRow by optionalView { detailCardRow(context, CHAPTER_ROW) }
        private val extrasRow by optionalView { detailCardRow(context, EXTRAS_ROW) }
        private val similarRow by optionalView { detailCardRow(context, SIMILAR_ROW) }
        private val discoverRow by optionalView { detailCardRow(context) }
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
                    onLongClick = { _, item -> showSimilarMenu(item) },
                ),
            )
        }
        private val discoverBinder: DiscoverRowBinder? by optionalView {
            if (BuildConfig.FLAVOR == "weaselfin") {
                null
            } else {
                DiscoverRowBinder(this@MovieDetailsFragment, pageStyle) { _, item -> viewModel.navigateTo(item.destination) }
            }
        }

        fun firstFocus(): View? = buttons?.restoreTarget ?: kidButtons?.firstFocusView

        fun showPlayWaiting(waiting: Boolean) {
            buttons?.showWaiting(waiting)
            kidButtons?.showWaiting(waiting)
        }

        fun prepareForReopen() {
            measuredPlay = false
            cancelPendingRowInsertions()
            buttons?.resetFocusMemory()
            content.list.selectedPosition = 0
        }

        fun cancelPendingRowInsertions() {
            if (pendingRowSpecs != null) rowsDropped = true
            rowStaggerRunnable?.let { content.list.removeCallbacks(it) }
            rowStaggerRunnable = null
            pendingRowSpecs = null
        }

        fun checkPlayFocused() {
            onButtonFocused()
        }

        private fun onButtonFocused() {
            val play = buttons?.playButton ?: kidButtons?.firstFocusView
            if (!measuredPlay && isTopScreen && play?.isFocused == true && play.isAttachedToWindow && viewModel.currentSession) {
                measuredPlay = true
                PerfTrace.stage("play_focused")
                NavTiming.mark("play focused", trip, once = true)
            }
        }

        fun bind(
            movie: BaseItem,
            state: MovieState,
            preferences: UserPreferences,
        ) {
            val old = this.state
            val accent = pageStyle.accentFor(movie)
            val styleChanged = !fast || lastStyle != pageStyle || this.movie?.type != movie.type
            val movieChanged = styleChanged || this.movie !== movie
            val tracksChanged = old?.chosenStreams != state.chosenStreams
            val verifiedChanged = old?.verified != state.verified
            val justVerified = old?.verified != true && state.verified
            this.movie = movie
            this.state = state
            if (styleChanged) {
                content.viewport.provideNeonAccent(accent)
                boundRows.clear()
            }
            if (movieChanged || tracksChanged || verifiedChanged || lastPreferences != preferences) {
                header.bind(
                    movie = movie,
                    chosenStreams = state.chosenStreams,
                    preferences = preferences,
                    verified = state.verified,
                ) { showOverviewDialog(ItemDetailsDialogInfo(movie), isAdmin) }
            }
            lastStyle = pageStyle
            lastPreferences = preferences
            if (movieChanged || tracksChanged || old == null || old.canDelete != state.canDelete || old.trailers != state.trailers) {
                bindButtons(movie, state)
            }
            if (deferRows) {
                if (old == null) content.list.listAdapter.submit(listOf(DetailRowSpec("header", { headerBlock })))
            } else if (rowsDropped || styleChanged || old == null || old.people !== state.people || old.chapters !== state.chapters ||
                old.extras !== state.extras || old.similar !== state.similar || old.discovered !== state.discovered
            ) {
                bindRows(movie, state, accent, staggerFirst = justVerified)
            }
        }

        private fun bindButtons(
            movie: BaseItem,
            state: MovieState,
        ) {
            buttons?.bind(
                PlayButtonsState(
                    title = movie.title ?: "",
                    resumePosition =
                        movie.data.userData
                            ?.playbackPositionTicks
                            ?.ticks ?: Duration.ZERO,
                    watched = movie.data.userData?.played ?: false,
                    favorite = movie.data.userData?.isFavorite ?: false,
                    canDelete = state.canDelete,
                    trailers = state.trailers,
                    mediaSources = movie.data.mediaSources.orEmpty(),
                    chosenStreams = state.chosenStreams,
                ),
            )
            kidButtons?.let {
                val play = KidTitlePage.moviePlay(movie.data)
                it.bind(play, KidTitlePage.movieActions(play), movie.data.userData?.isFavorite ?: false)
            }
        }

        /** Submit only the latest optional rows once Play has had its first layout. */
        fun showRows() {
            deferRows = false
            if (!isTopScreen || !viewModel.currentSession) {
                lastStyle = null
                return
            }
            val movie = movie ?: return
            val current = state ?: return
            bindRows(movie, current, pageStyle.accentFor(movie), staggerFirst = true)
        }

        // DetailListAdapter calls every row's binder on any insertion. These views are owned by this page and
        // keep their adapters, selected cards and artwork until their own data or the page style changes.
        private fun row(
            key: String,
            data: List<*>,
            create: (Context) -> View,
            bind: () -> Unit,
        ) = DetailRowSpec(key, create) {
            if (!fast || boundRows[key] != data) {
                bind()
                boundRows[key] = data
            }
        }

        private fun bindRows(
            movie: BaseItem,
            state: MovieState,
            accent: Int,
            staggerFirst: Boolean = false,
        ) {
            val rows = mutableListOf(DetailRowSpec("header", { headerBlock }))
            // Kids get only More like this (owner 2026-10-23)
            if (!kid) {
                if (state.people.isNotEmpty()) {
                    rows += row("people", state.people, { peopleRow }) { bindPeople(state.people, accent) }
                }
                if (state.chapters.isNotEmpty()) {
                    rows +=
                        row("chapters", state.chapters, { chapterRow }) {
                            chapterRow.showChapters(
                                state.chapters,
                                pageStyle,
                                onClick = { viewModel.play(it.position.inWholeMilliseconds) },
                                onLongClick = {},
                                titleAccent = accent,
                                style = detailChapterRowStyle(requireContext()),
                                accent = accent,
                            )
                        }
                }
                if (state.extras.isNotEmpty()) {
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
            }
            if (state.similar.isNotEmpty()) {
                rows +=
                    row("similar", state.similar, { similarRow }) {
                        similarBinder.update(pageStyle, similarImageHeightDp(movie))
                        similarRow.setup(getString(R.string.more_like_this), accent, pageStyle, detailItemRowStyle(requireContext()))
                        similarRow.setCards(similarAdapter, state.similar)
                    }
            }
            if (!kid && state.discovered.isNotEmpty()) {
                discoverBinder?.let { binder ->
                    rows +=
                        row("discover", state.discovered, { discoverRow }) {
                            binder.bind(discoverRow, pageStyle, accent, state.discovered)
                        }
                }
            }
            submitRows(rows, staggerFirst)
            rowsDropped = false
        }

        /**
         * Stagger multi-row insertions across animation frames so the `details_verified` frame never stalls >33 ms
         * building cast, chapters, extras and similar rows all at once.
         */
        private fun submitRows(
            rows: List<DetailRowSpec>,
            staggerFirst: Boolean,
        ) {
            if (!fast) {
                content.list.listAdapter.submit(rows)
                return
            }
            val currentCount = content.list.listAdapter.itemCount
            if (rows.size <= 1) {
                cancelPendingRowInsertions()
                if (currentCount != 1) content.list.listAdapter.submit(rows)
                return
            }
            val addingMultiple = rows.size > currentCount + 1
            val shouldStagger = addingMultiple || (staggerFirst && rows.size > currentCount)
            if (!shouldStagger) {
                cancelPendingRowInsertions()
                content.list.listAdapter.submit(rows)
                return
            }
            rowStaggerRunnable?.let { content.list.removeCallbacks(it) }
            pendingRowSpecs = rows
            val step =
                object : Runnable {
                    override fun run() {
                        val target = pendingRowSpecs ?: return
                        if (page !== this@MoviePage || !isTopScreen || !viewModel.currentSession) {
                            cancelPendingRowInsertions()
                            return
                        }
                        val shown =
                            content.list.listAdapter.itemCount
                                .coerceAtLeast(1)
                        val nextCount = (shown + 1).coerceAtMost(target.size)
                        content.list.listAdapter.submit(target.take(nextCount))
                        if (nextCount < target.size) {
                            content.list.postOnAnimation(this)
                        } else {
                            pendingRowSpecs = null
                            rowStaggerRunnable = null
                        }
                    }
                }
            rowStaggerRunnable = step
            content.list.postOnAnimation(step)
        }

        private fun bindPeople(
            people: List<Person>,
            accent: Int,
        ) {
            peopleRow.showPeople(
                people,
                pageStyle,
                onClick = { person ->
                    val dest = Destination.MediaItem(person)
                    if (!kid) dest.stampOpening(viewModel.sessionEpoch, viewModel.ownerId)
                    viewModel.navigateTo(dest)
                },
                onLongClick = { _, person ->
                    showContextMenu(
                        ContextMenu.ForPerson(
                            fromLongClick = true,
                            person = person,
                            actions =
                                PersonContextActions(navigateTo = viewModel::navigateTo, onClickFavorite = {
                                    id,
                                    f,
                                    ->
                                    viewModel.setFavorite(id, f)
                                }),
                        ),
                        kid,
                        null,
                        null,
                    )
                },
                titleAccent = accent,
                style = detailPersonRowStyle(requireContext()),
                accent = accent,
            )
        }

        private fun showMore(m: BaseItem) {
            val s = viewModel.state.value
            showContextMenu(
                ContextMenu.ForBaseItem(
                    fromLongClick = false,
                    item = m,
                    chosenStreams = s.chosenStreams,
                    showGoTo = false,
                    showStreamChoices = true,
                    canDelete = s.canDelete,
                    canRemoveContinueWatching = false,
                    canRemoveNextUp = false,
                    actions = contextActions,
                ),
                kid,
                viewModel.streamChoiceService::chooseSource,
                userDto?.configuration?.subtitleLanguagePreference,
            )
        }

        private fun showSimilarMenu(item: BaseItem) {
            showContextMenu(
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
                kid,
                viewModel.streamChoiceService::chooseSource,
                userDto?.configuration?.subtitleLanguagePreference,
            )
        }
    }
}

/**
 * `MovieDetailsHeader`: the title or logo (75 % wide), then in a column 60 % wide the quick details, genres, stream
 * chips, tagline, overview (3 lines) and director, with the WeaselTV theme's 20 % larger text. The kid page shows the
 * year, runtime and rating badge, the genres and up to 8 lines of the description instead.
 */
class MovieHeaderView(
    context: Context,
    private val kid: Boolean,
) : FractionColumn(context, 1f, 4f) {
    private val scale = HeaderDimens.detailInfoTextScale()
    private val titleColumn = FractionColumn(context, .75f)
    private val title = TitleOrLogoView(context)
    private val info = FractionColumn(context, .60f, 4f)
    private val quickDetails: QuickDetailsView? =
        if (kid) null else QuickDetailsView(context).apply { setTextStyle(scaledRole(TextRole.TITLE_SMALL, scale)) }
    private val genres = GenreTextView(context).apply { setTextAppearanceStyle(scaledRole(TextRole.BODY_MEDIUM, scale)) }
    private val streams: StreamDetailsView? = if (kid) null else StreamDetailsView(context, 12f * scale)
    private val tagline: android.widget.TextView? = if (kid) null else taglineView(context, scale)
    private val overview =
        OverviewTextView(context).apply {
            maxLines = if (kid) KidTitlePage.overviewLines(compact = false) else 3
            if (kid) compactMaxLines = KidTitlePage.overviewLines(compact = true)
            setTextStyle(scaledRole(TextRole.BODY_MEDIUM, scale))
        }
    private val director: android.widget.TextView? = if (kid) null else detailText(context, scaledRole(TextRole.BODY_MEDIUM, scale))
    private val kidLine: KidMetadataLineView? = if (kid) KidMetadataLineView(context, scaledRole(TextRole.TITLE_SMALL, scale)) else null

    private var bound = false
    private var boundMovie: BaseItem? = null
    private var boundPreferences: UserPreferences? = null
    private var boundTitle: String? = null
    private var boundLogoUrl: String? = null
    private var boundShowLogos: Boolean? = null
    private var boundGenres: List<String>? = null
    private var boundQuickDetails: Any? = null
    private var boundRuntime: Duration? = null
    private var boundStreams: ChosenStreams? = null
    private var boundMediaSourceCount: Int = -1
    private var boundVerified: Boolean? = null
    private var boundTagline: String? = null
    private var boundOverview: String? = null
    private var boundDirector: String? = null

    init {
        setPadding(0, context.dp(HeaderDimens.detailTopPadding()), 0, context.dp(8f))
        titleColumn.addPadded(title)
        addView(titleColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (kid) {
            kidLine?.let { info.addPadded(it, topDp = 4f) }
            info.addPadded(genres)
            info.addView(overview, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        } else {
            quickDetails?.let { info.addPadded(it) }
            info.addPadded(genres)
            streams?.let { info.addPadded(it, topDp = 4f, bottomDp = 16f) }
            tagline?.let { info.addPadded(it) }
            info.addView(overview, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            director?.let { info.addPadded(it) }
        }
        addView(info, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    /** The header is compact (`LocalCompactDetailHeader`) */
    var compact: Boolean = false
        set(value) {
            field = value
            title.compactHeader = value
            overview.compact = value
            genres.compact = value
        }

    fun bind(
        movie: BaseItem,
        chosenStreams: ChosenStreams?,
        preferences: UserPreferences,
        verified: Boolean = true,
        overviewOnClick: () -> Unit,
    ) {
        val dto = movie.data
        val sourceCount = dto.mediaSourceCount ?: 0
        overview.onClick = overviewOnClick
        if (bound && boundMovie === movie && boundPreferences == preferences) {
            if (!kid && (chosenStreams != boundStreams || sourceCount != boundMediaSourceCount || verified != boundVerified)) {
                boundStreams = chosenStreams
                boundMediaSourceCount = sourceCount
                boundVerified = verified
                streams?.bind(chosenStreams, sourceCount, pending = !verified)
            }
            return
        }
        val showLogos = preferences.appPreferences.interfacePreferences.showLogos
        val headerTitle = movie.headerTitle
        val logoUrl = if (showLogos) logoUrlFor(movie, CardImages.imageUrlService(context)) else null
        if (!bound || headerTitle != boundTitle || logoUrl != boundLogoUrl || showLogos != boundShowLogos) {
            boundTitle = headerTitle
            boundLogoUrl = logoUrl
            boundShowLogos = showLogos
            title.bind(headerTitle, logoUrl, showLogos)
        }
        val genreList = dto.genres.orEmpty()
        if (!bound || genreList != boundGenres) {
            boundGenres = genreList
            genres.visibility = if (genreList.isNotEmpty()) View.VISIBLE else View.GONE
            genres.setGenres(genreList)
        }
        if (kid) {
            kidLine?.bind(
                listOfNotNull(dto.productionYear?.toString(), kidRuntime(context, dto.runTimeTicks)),
                dto.officialRating,
            )
            val text = dto.overview?.takeIf { it.isNotBlank() }
            if (!bound || text != boundOverview) {
                boundOverview = text
                overview.visibility = if (text != null) View.VISIBLE else View.GONE
                overview.setText(text)
            }
            bound = true
            boundMovie = movie
            boundPreferences = preferences
            return
        }
        val qd = movie.ui.quickDetailsText
        val runtime = movie.timeRemainingOrRuntime
        if (!bound || qd != boundQuickDetails || runtime != boundRuntime || preferences != boundPreferences) {
            boundQuickDetails = qd
            boundRuntime = runtime
            quickDetails?.bind(
                qd,
                runtime,
                enabledToggles = enabledDisplayToggles(preferences.appPreferences),
            )
        }
        if (!bound || chosenStreams != boundStreams || sourceCount != boundMediaSourceCount || verified != boundVerified) {
            boundStreams = chosenStreams
            boundMediaSourceCount = sourceCount
            boundVerified = verified
            streams?.bind(chosenStreams, sourceCount, pending = !verified)
        }
        val taglineText = dto.taglines?.firstOrNull()
        if (!bound || taglineText != boundTagline) {
            boundTagline = taglineText
            tagline?.let {
                it.visibility = if (taglineText != null) View.VISIBLE else View.GONE
                it.text = taglineText
            }
        }
        if (!bound || dto.overview != boundOverview) {
            boundOverview = dto.overview
            overview.visibility = if (dto.overview != null) View.VISIBLE else View.GONE
            overview.setText(dto.overview)
        }
        val directors = directorNames(dto.people)
        if (!bound || directors != boundDirector) {
            boundDirector = directors
            director?.let {
                it.visibility = if (directors != null) View.VISIBLE else View.GONE
                it.text = directors?.let { names -> context.getString(R.string.directed_by, names) }
            }
        }
        bound = true
        boundMovie = movie
        boundPreferences = preferences
    }
}

/** Apply a text style to a [GenreTextView] (`GenreText(textStyle = …)`) */
internal fun GenreTextView.setTextAppearanceStyle(style: ControlTextStyle) = applyTextStyle(style)
