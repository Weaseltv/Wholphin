package com.github.damontecres.wholphin.ui.discover

import android.content.Context
import android.text.format.DateFormat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.services.CancelResult
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.RequestProgressRecord
import com.github.damontecres.wholphin.services.RequestProgressState
import com.github.damontecres.wholphin.services.RequestStatusItem
import com.github.damontecres.wholphin.services.RequestStatusRepository
import com.github.damontecres.wholphin.services.RequestsState
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.BaseItemKind
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject

/** Rendered projection of the Requests Activity queue computed off the Main thread. */
internal data class RequestsQueueUiState(
    val scope: String? = null,
    val rows: List<ActivityRow> = emptyList(),
    val connected: Boolean = false,
    val syncComplete: Boolean = false,
    val hasSyncedOnce: Boolean = false,
    val error: String? = null,
)

/** The Requests ACTIVITY queue's actions and off-Main projection (moved out of SeerrRequestsPage.kt, no Compose state) */
@HiltViewModel
class SeerrRequestsViewModel
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        val requests: RequestStatusRepository,
        val navigation: NavigationManager,
    ) : ViewModel() {
        private data class RelevantProgress(
            val seerrUserId: Int?,
            val transportStale: Boolean,
            val records: Map<Int, RequestProgressRecord>,
        )

        private data class QueueProjectionInput(
            val scope: String?,
            val items: List<RequestStatusItem>,
            val connected: Boolean,
            val syncComplete: Boolean,
            val hasSyncedOnce: Boolean,
            val error: String?,
            val progress: RelevantProgress?,
            val clock: Instant,
        )

        private val _actionError = MutableStateFlow<String?>(null)

        /** The last action's failure message, shown above the queue */
        val actionError: StateFlow<String?> = _actionError.asStateFlow()

        private val clockFlow = MutableStateFlow(Instant.now())

        @Volatile
        private var cachedTimeFormat: Triple<Boolean, Locale, DateTimeFormatter>? = null

        private fun formatAiringTime(instant: Instant): String {
            val is24Hour = runCatching { DateFormat.is24HourFormat(context) }.getOrDefault(false)
            val locale = Locale.getDefault()
            val cached = cachedTimeFormat
            val formatter =
                if (cached != null && cached.first == is24Hour && cached.second == locale) {
                    cached.third
                } else {
                    DateTimeFormatter.ofPattern(if (is24Hour) "HH:mm" else "h:mm a", locale).also {
                        cachedTimeFormat = Triple(is24Hour, locale, it)
                    }
                }
            return instant.atZone(ZoneId.systemDefault()).format(formatter)
        }

        private fun toInput(
            state: RequestsState,
            progress: RequestProgressState,
            error: String?,
            clock: Instant,
        ): QueueProjectionInput {
            val items = state.items.ifEmpty { state.preview }
            val accepted = progress.takeIf { state.connected && requests.acceptsProgress(it) }
            val relevantProgress =
                accepted?.takeIf { items.any { row -> !row.stage.terminal } }?.let {
                    RelevantProgress(it.seerrUserId, it.transportStale, it.records)
                }
            return QueueProjectionInput(
                scope = state.scope,
                items = items,
                connected = state.connected,
                syncComplete = state.syncComplete,
                hasSyncedOnce = state.lastUpdated != null,
                error = error ?: state.error,
                progress = relevantProgress,
                clock = clock,
            )
        }

        private fun project(input: QueueProjectionInput): RequestsQueueUiState {
            val progressState =
                input.progress?.let {
                    RequestProgressState(
                        seerrUserId = it.seerrUserId,
                        transportStale = it.transportStale,
                        records = it.records,
                    )
                }
            return RequestsQueueUiState(
                scope = input.scope,
                rows = computeActivityRows(input.items, progressState, input.clock, ::formatAiringTime),
                connected = input.connected,
                syncComplete = input.syncComplete,
                hasSyncedOnce = input.hasSyncedOnce,
                error = input.error,
            )
        }

        /**
         * Off-Main projection of the rendered queue, ignoring unrelated repository fields
         * (`loading`, `notifications`, `lastUpdated`, `submission`, and irrelevant `progress` churn).
         */
        internal val queueState: Flow<RequestsQueueUiState> =
            combine(requests.state, requests.progress.state, actionError, clockFlow, ::toInput)
                .distinctUntilChanged()
                .map(::project)
                .distinctUntilChanged()
                .flowOn(WholphinDispatchers.Default)

        /** Synchronous snapshot for Frame-1 seeding before the flow collector runs. */
        internal fun currentQueueSnapshot(): RequestsQueueUiState =
            project(
                toInput(
                    state = requests.state.value,
                    progress = requests.progress.state.value,
                    error = _actionError.value,
                    clock = Instant.now(),
                ),
            )

        /** Advances the minute clock for ETA and next-airing labels. */
        internal fun tick() {
            clockFlow.value = Instant.now()
        }

        /** The page is opened again from the menu: the last visit's failure no longer applies */
        internal fun clearActionError() {
            _actionError.value = null
        }

        /** Long-press → Cancel request on an Active or Waiting row (owner 2026-11-03) */
        fun cancel(requestId: Int) {
            viewModelScope.launch {
                _actionError.value = null
                _actionError.value =
                    when (requests.cancel(requestId)) {
                        CancelResult.CANCELLED, CancelResult.GONE -> null
                        CancelResult.FINISHED -> "This title is already ready to watch."
                        CancelResult.FAILED -> "Couldn't cancel this request. Please try again."
                    }
            }
        }

        fun open(
            requestId: Int,
            expectedScope: String?,
        ) {
            val state = requests.state.value
            if (state.scope != expectedScope) return
            val item = state.items.firstOrNull { it.request.id == requestId } ?: return
            val progress =
                requests.progress.state.value
                    .takeIf { state.connected && requests.acceptsProgress(it) }
            if (item.stage.ready || item.partlyWatchable(item.liveProgress(progress))) {
                viewModelScope.launch {
                    try {
                        val id = item.jellyfinId ?: requests.libraryItemId(requestId, expectedScope)
                        if (requests.state.value.scope != expectedScope) return@launch
                        if (id !=
                            null
                        ) {
                            navigation.navigateTo(
                                Destination.MediaItem(
                                    id,
                                    if (item.request.type ==
                                        "tv"
                                    ) {
                                        BaseItemKind.SERIES
                                    } else {
                                        BaseItemKind.MOVIE
                                    },
                                ),
                            )
                        } else {
                            _actionError.value = "Couldn't open this title right now. Please try again."
                        }
                    } catch (ex: kotlinx.coroutines.CancellationException) {
                        throw ex
                    } catch (_: Exception) {
                        if (requests.state.value.scope ==
                            expectedScope
                        ) {
                            _actionError.value = "Couldn't open this title right now. Please try again."
                        }
                    }
                }
            } else {
                val metadata =
                    item.item ?: item.request.media?.tmdbId?.let { tmdb ->
                        com.github.damontecres.wholphin.data.model.DiscoverItem(
                            id = tmdb,
                            type =
                                com.github.damontecres.wholphin.data.model.SeerrItemType
                                    .fromString(item.request.type),
                            title = item.title,
                            subtitle = null,
                            overview = null,
                            availability = com.github.damontecres.wholphin.data.model.SeerrAvailability.UNKNOWN,
                            releaseDate = null,
                            posterUrl = null,
                            backDropUrl = null,
                            logoUrl = null,
                            jellyfinItemId = null,
                        )
                    }
                if (metadata != null) {
                    navigation.navigateTo(Destination.DiscoveredItem(metadata))
                } else {
                    _actionError.value = "Title details are unavailable. Please try again."
                }
            }
        }
    }
