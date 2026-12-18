package com.github.damontecres.wholphin.leanback.detail

import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import androidx.fragment.app.viewModels
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.ChosenStreams
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.provideNeonAccent
import com.github.damontecres.wholphin.leanback.widget.card.CardImages
import com.github.damontecres.wholphin.leanback.widget.text.FittedDetailHeaderLayout
import com.github.damontecres.wholphin.leanback.widget.text.HeaderDimens
import com.github.damontecres.wholphin.leanback.widget.text.OverviewTextView
import com.github.damontecres.wholphin.leanback.widget.text.QuickDetailsView
import com.github.damontecres.wholphin.leanback.widget.text.TitleOrLogoView
import com.github.damontecres.wholphin.leanback.widget.text.enabledDisplayToggles
import com.github.damontecres.wholphin.leanback.widget.text.logoUrlFor
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.NavTiming
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.ui.components.ContextMenu
import com.github.damontecres.wholphin.ui.components.ContextMenuActions
import com.github.damontecres.wholphin.ui.data.ItemDetailsDialogInfo
import com.github.damontecres.wholphin.ui.detail.KidAction
import com.github.damontecres.wholphin.ui.detail.KidTitlePage
import com.github.damontecres.wholphin.ui.detail.episode.EpisodeState
import com.github.damontecres.wholphin.ui.detail.episode.EpisodeViewModel
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.util.DataLoadingState
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.withCreationCallback
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.extensions.ticks
import org.jellyfin.sdk.model.serializer.toUUID
import kotlin.time.Duration

/** Fixed adult Episode action bar (8 + 40 + 8 + 16 = 72dp) + 32dp viewport gutter -> synchronous alpha=1f lock. */
private const val EPISODE_ACTION_BAR_RESERVE_DP = 104f

/**
 * The episode page (EpisodeDetails.kt): the series name, episode name, quick details, stream chips, tagline, overview
 * and director, fitted above a 280dp first-row allowance (the page has no rows), and the play buttons. The kid design
 * shows the series' logo, the episode's short metadata line and description, and the kid buttons, with no More menu.
 *
 * Focus starts on Play; the page reloads when it comes back.
 */
@AndroidEntryPoint
class EpisodeDetailsFragment : DetailPageFragment() {
    private val viewModel: EpisodeViewModel by viewModels(
        extrasProducer = {
            defaultViewModelCreationExtras.withCreationCallback<EpisodeViewModel.Factory> {
                it.create(requireDestination<Destination.MediaItem>().itemId)
            }
        },
    )

    private var page: EpisodePage? = null
    private val fast = PerfFeatures.navigation
    private var userDto: UserDto? = null
    private var themeStarted = false
    private var trip: NavTiming.Trip? = null

    private val isAdmin: Boolean get() = userDto?.policy?.isAdministrator == true

    private val contextActions by lazy {
        ContextMenuActions(
            navigateTo = viewModel::navigateTo,
            onClickWatch = { id, watched -> viewModel.setWatched(id, watched) },
            onClickFavorite = { id, favorite -> viewModel.setFavorite(id, favorite) },
            onClickAddPlaylist = { showPlaylistDialog(it) },
            onSendMediaInfo = viewModel.serverReportService::sendMediaReportFor,
            onDeleteItem = viewModel::deleteItem,
            onShowOverview = { showOverviewDialog(ItemDetailsDialogInfo(it), isAdmin) },
            onChooseVersion = { item, source -> viewModel.savePlayVersion(item, source.id!!.toUUID()) },
            onChooseTracks = { result ->
                viewModel.saveTrackSelection(result.item, result.itemPlayback, result.trackIndex, result.streamType)
            },
            onClearChosenStreams = { viewModel.clearChosenStreams(it) },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.kidPage
    }

    override fun hasInitialContent(): Boolean =
        viewModel.currentSession && viewModel.state.value.episode is DataLoadingState.Success

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        page = null
        trip = NavTiming.current()
        viewModel.serverRepository.currentUserDtoFlow.collectWhileStarted { userDto = it }
        viewModel.state.renderWhileVisible { render(it) }
        viewModel.canDelete.renderWhileVisible { render(viewModel.state.value) }
    }

    override fun onDestroyView() {
        page = null
        super.onDestroyView()
    }

    override fun onPageActive() {
        viewModel.onResume()
        maybeStartTheme(viewModel.state.value)
    }

    override fun onPageInactive() {
        viewModel.cancelPlay()
        if (themeStarted) {
            themeStarted = false
            viewModel.release()
        }
    }

    private fun maybeStartTheme(state: EpisodeState) {
        if (!isPageActive || themeStarted || !state.verified) return
        val ep = (state.episode as? DataLoadingState.Success)?.data ?: return
        themeStarted = true
        ep.data.seriesId?.let { viewModel.maybePlayThemeSong(it) }
    }

    override fun onPageStyleChanged(style: PageStyle) {
        render(viewModel.state.value)
    }

    override fun onScreenFocus(restoring: Boolean) {
        if (!viewModel.currentSession) return
        if (!restoring) page?.firstFocus()?.let { if (it.isAttachedToWindow && it.requestFocus()) return }
        super.onScreenFocus(restoring)
    }

    private fun render(state: EpisodeState) {
        if (!viewModel.currentSession) {
            showLoading()
            return
        }
        when (val st = state.episode) {
            is DataLoadingState.Error -> {
                showError(st)
            }

            DataLoadingState.Loading, DataLoadingState.Pending -> {
                showLoading()
            }

            is DataLoadingState.Success -> {
                var created: EpisodePage? = null
                val first =
                    showContent {
                        EpisodePage(requireContext(), viewModel.kidPage, pageStyle.accentFor(st.data))
                            .also {
                                created = it
                                page = it
                            }.content.viewport
                    }
                page?.bind(st.data, state, preferences)
                if (state.verified) NavTiming.mark("details verified", trip, once = true)
                maybeStartTheme(state)
                if (first) {
                    created?.let { c -> c.content.afterLayout { c.firstFocus()?.let(::requestInitialFocus) } }
                }
            }
        }
    }

    private inner class EpisodePage(
        context: Context,
        val kid: Boolean,
        accentAtStart: Int,
    ) {
        val content = DetailPageContent(context, spacingDp = 16f, bottomPaddingDp = 8f)
        private var ep: BaseItem? = null
        private var lastState: EpisodeState? = null
        private var lastCanDelete: Boolean? = null
        private var lastStyle: PageStyle? = null
        private var lastPreferences: UserPreferences? = null
        private var headerSubmitted = false
        private val header = EpisodeHeaderView(context, kid)

        // This page has no row under its buttons, so none is ever measured. Fixed action bar + 280dp row -> synchronous alpha=1f lock
        private val fitted =
            FittedDetailHeaderLayout(
                context,
                reservedHeightDp = if (kid) null else EPISODE_ACTION_BAR_RESERVE_DP,
                firstRowHeightDp = 280f,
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
                            val restart = position == Duration.ZERO && (ep?.playbackPosition ?: Duration.ZERO) > Duration.ZERO
                            viewModel.play(if (restart) 0L else null)
                        },
                        watchOnClick = { ep?.let { viewModel.setWatched(it.id, !it.played) } },
                        favoriteOnClick = { ep?.let { viewModel.setFavorite(it.id, !it.favorite) } },
                        moreOnClick = { viewModel.whenVerified { if (page === this && isPageActive) showMore(it) } },
                        trailerOnClick = {},
                        onConfirmDelete = { viewModel.whenVerified { viewModel.deleteItem(it) } },
                        onChooseVersion = { source -> ep?.let { contextActions.onChooseVersion.invoke(it, source) } },
                    ),
                    collapseMore = false,
                    bottomPaddingDp = 16f,
                )
            }
        private val kidButtons: KidTitleButtonsView? =
            if (kid) {
                KidTitleButtonsView(
                    context,
                    accent = accentAtStart,
                    onPlay = { viewModel.play() },
                    onAction = { action ->
                        val e = ep ?: return@KidTitleButtonsView
                        when (action) {
                            KidAction.START_OVER -> {
                                viewModel.play(0L)
                            }

                            KidAction.WATCHLIST -> {
                                viewModel.setFavorite(e.id, !e.favorite)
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
                addView(fitted, LinearLayout.LayoutParams(MATCH, WRAP))
                buttons?.let { addView(it, it.bledLayoutParams()) }
                kidButtons?.let { addView(it, LinearLayout.LayoutParams(MATCH, WRAP)) }
            }

        fun firstFocus(): View? = buttons?.restoreTarget ?: kidButtons?.firstFocusView

        private fun showMore(e: BaseItem) {
            showContextMenu(
                ContextMenu.ForBaseItem(
                    fromLongClick = false,
                    item = e,
                    chosenStreams = viewModel.state.value.chosenStreams,
                    showGoTo = false,
                    showStreamChoices = true,
                    canDelete = viewModel.canDelete.value,
                    canRemoveContinueWatching = false,
                    canRemoveNextUp = false,
                    actions = contextActions,
                ),
                kid,
                viewModel.streamChoiceService::chooseSource,
                userDto?.configuration?.subtitleLanguagePreference,
            )
        }

        fun bind(
            ep: BaseItem,
            state: EpisodeState,
            preferences: UserPreferences,
        ) {
            val old = lastState
            val canDelete = viewModel.canDelete.value
            val styleChanged = !fast || lastStyle != pageStyle || this.ep?.type != ep.type
            val epChanged = styleChanged || this.ep !== ep
            val tracksChanged = old?.chosenStreams != state.chosenStreams
            val verifiedChanged = old?.verified != state.verified
            val ratingChanged = old?.seriesRating != state.seriesRating
            this.ep = ep
            lastState = state
            if (styleChanged) content.viewport.provideNeonAccent(pageStyle.accentFor(ep))
            if (epChanged || tracksChanged || verifiedChanged || ratingChanged || lastPreferences != preferences) {
                header.bind(
                    ep = ep,
                    chosenStreams = state.chosenStreams,
                    preferences = preferences,
                    seriesRating = state.seriesRating,
                    verified = state.verified,
                ) { showOverviewDialog(ItemDetailsDialogInfo(ep), isAdmin) }
            }
            if (epChanged || tracksChanged || lastCanDelete != canDelete) {
                buttons?.bind(
                    PlayButtonsState(
                        title = ep.title ?: "",
                        resumePosition =
                            ep.data.userData
                                ?.playbackPositionTicks
                                ?.ticks ?: Duration.ZERO,
                        watched = ep.data.userData?.played ?: false,
                        favorite = ep.data.userData?.isFavorite ?: false,
                        canDelete = canDelete,
                        trailers = null,
                        mediaSources = ep.data.mediaSources.orEmpty(),
                        chosenStreams = state.chosenStreams,
                    ),
                )
                kidButtons?.let {
                    val play = KidTitlePage.episodePlay(ep.data)
                    it.bind(play, KidTitlePage.movieActions(play), ep.data.userData?.isFavorite ?: false)
                }
            }
            lastCanDelete = canDelete
            lastStyle = pageStyle
            lastPreferences = preferences
            if (!headerSubmitted) {
                headerSubmitted = true
                content.list.listAdapter.submit(listOf(DetailRowSpec("header", { headerBlock })))
            }
        }
    }
}

/**
 * `EpisodeDetailsHeader`: the series name (the series' logo or name on the kid page) and the episode name, 75 % wide,
 * then in a column 60 % wide the quick details, stream chips, tagline, overview (3 lines) and director; 8dp apart.
 */
class EpisodeHeaderView(
    context: Context,
    private val kid: Boolean,
) : FractionColumn(context, 1f, 8f) {
    private val seriesName: android.widget.TextView? = if (kid) null else seriesNameView(context)
    private val logo: TitleOrLogoView? = if (kid) TitleOrLogoView(context) else null
    private val episodeNameText = episodeNameView(context)
    private val info: FractionColumn? = if (kid) null else FractionColumn(context, .6f, 4f)
    private val quickDetails: QuickDetailsView? = if (kid) null else QuickDetailsView(context)
    private val streams: StreamDetailsView? = if (kid) null else StreamDetailsView(context)
    private val tagline: android.widget.TextView? = if (kid) null else taglineView(context)
    private val overview: OverviewTextView? = if (kid) null else OverviewTextView(context).apply { maxLines = 3 }
    private val director: android.widget.TextView? = if (kid) null else detailText(context, scaledRole(TextRole.BODY_MEDIUM, 1f))
    private val kidInfo: KidEpisodeInfoView? = if (kid) KidEpisodeInfoView(context) else null

    init {
        setPadding(0, context.dp(HeaderDimens.detailTopPadding()), 0, context.dp(8f))
        addView(
            FractionColumn(context, .75f).apply {
                val topView = if (kid) logo else seriesName
                topView?.let { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
            },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        addView(
            FractionColumn(
                context,
                .75f,
            ).apply { addView(episodeNameText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        if (kid) {
            kidInfo?.let {
                it.fraction = .6f
                addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            }
        } else {
            info?.let { col ->
                quickDetails?.let { col.addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
                streams?.let { col.addPadded(it, startDp = 0f, bottomDp = 8f) }
                tagline?.let { col.addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
                overview?.let { col.addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
                director?.let { col.addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
                addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            }
        }
    }

    var compact: Boolean = false
        set(value) {
            field = value
            logo?.compactHeader = value
            overview?.compact = value
            kidInfo?.compact = value
        }

    fun bind(
        ep: BaseItem,
        chosenStreams: ChosenStreams?,
        preferences: UserPreferences,
        seriesRating: String?,
        verified: Boolean = true,
        overviewOnClick: () -> Unit,
    ) {
        val dto = ep.data
        if (kid) {
            // The series' logo (falling back to its name), as on the season/episode page
            logo?.bind(
                dto.seriesName,
                logoUrlFor(ep, CardImages.imageUrlService(context)),
                preferences.appPreferences.interfacePreferences.showLogos,
            )
        } else {
            seriesName?.text = dto.seriesName ?: ""
        }
        episodeNameText.text = episodeName(dto)
        if (kid) {
            kidInfo?.bind(dto, seriesRating)
            return
        }
        quickDetails?.bind(
            ep.ui.quickDetailsText,
            ep.timeRemainingOrRuntime,
            enabledToggles = enabledDisplayToggles(preferences.appPreferences),
        )
        streams?.bind(chosenStreams, dto.mediaSourceCount ?: 0, pending = !verified)
        val taglineText = dto.taglines?.firstOrNull()
        tagline?.let {
            it.visibility = if (taglineText != null) View.VISIBLE else View.GONE
            it.text = taglineText
        }
        overview?.let {
            it.visibility = if (dto.overview != null) View.VISIBLE else View.GONE
            it.setText(dto.overview)
            it.onClick = overviewOnClick
        }
        val directors = directorNames(dto.people)
        director?.let {
            it.visibility = if (directors != null) View.VISIBLE else View.GONE
            it.text = directors?.let { names -> context.getString(R.string.directed_by, names) }
        }
    }
}
