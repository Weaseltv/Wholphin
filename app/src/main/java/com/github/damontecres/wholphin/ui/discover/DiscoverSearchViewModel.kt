package com.github.damontecres.wholphin.ui.discover

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.api.seerr.SeerrApiClient
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.SeerrService
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.ui.components.VoiceInputManager
import com.github.damontecres.wholphin.ui.search.SearchResult
import com.github.damontecres.wholphin.ui.search.WHOLE_EDIT_DELAY_MS
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.lang.ref.WeakReference
import javax.inject.Inject

/**
 * Requests waits 16 ms for whole-text edits, 200 ms for >= 3-char typing, and 300 ms for 2-char typing.
 * A submitted search runs at once.
 */
@HiltViewModel
class DiscoverSearchViewModel
    @Inject
    constructor(
        val navigationManager: NavigationManager,
        private val seerrService: SeerrService,
        val voiceInputManager: VoiceInputManager,
        val userPreferencesService: UserPreferencesService,
        private val serverRepository: ServerRepository,
    ) : ViewModel() {
        val seerrResults = MutableStateFlow<SearchResult>(SearchResult.NoQuery)

        private var searchJob: Job? = null

        // Logout and reconnect replace the client. Leaving a page can also change request badges.
        private var startedWith: WeakReference<SeerrApiClient>? = null
        private var sent = false
        private var completedAt = 0L
        internal var nowMillis = { System.nanoTime() / 1_000_000L }
        var currentQuery: String = ""
            private set

        fun leavePage() {
            startedWith = null
        }

        fun search(
            query: String,
            immediate: Boolean = false,
            whole: Boolean = false,
        ) {
            val title = query.trim()
            if (title == currentQuery) {
                if (!immediate) return
                // Join an active lookup or keep this title's success, including an empty page.
                // A submission can still bypass the typing delay or retry a failure.
                val result = seerrResults.value
                if (startedWith?.get() === seerrService.api) {
                    if (result is SearchResult.SuccessSeerr && nowMillis() - completedAt in 0L until 30_000L) return
                    if (sent && result == SearchResult.Searching && searchJob?.isActive == true) return
                }
            }
            searchJob?.cancel()
            currentQuery = title
            startedWith = null
            sent = false
            if (title.isBlank() || (!immediate && title.length < 2)) {
                seerrResults.value = SearchResult.NoQuery
                return
            }
            seerrResults.value = SearchResult.Searching
            val client = seerrService.api
            val member = serverRepository.currentUser?.rowId
            startedWith = WeakReference(client)
            searchJob =
                viewModelScope.launch {
                    if (!immediate) {
                        val delayMs =
                            when {
                                whole -> WHOLE_EDIT_DELAY_MS
                                title.length >= 3 -> 200L
                                else -> 300L
                            }
                        delay(delayMs)
                    }
                    var session = client
                    var repeated = false
                    while (true) {
                        if (seerrService.api !== session) {
                            // The same profile signed in again: search once more on its new session, never on another's
                            val next = if (repeated || member == null) null else seerrService.awaitClient(member)
                            ensureActive()
                            if (next == null || serverRepository.currentUser?.rowId != member) {
                                // Keep the field and Retry in sync
                                startedWith = null
                                seerrResults.value = SearchResult.Error(RequestsSessionChanged())
                                return@launch
                            }
                            repeated = true
                            session = next
                            if (startedWith != null) startedWith = WeakReference(next)
                        }
                        sent = true
                        Timber.v("Starting seerr search")
                        val result =
                            try {
                                SearchResult.SuccessSeerr(
                                    withContext(WholphinDispatchers.IO) {
                                        seerrService
                                            .search(session, title, 1)
                                            .filter { it.mediaType == "movie" || it.mediaType == "tv" }
                                            .distinctBy { it.mediaType to it.id }
                                            .map { seerrService.createDiscoverItem(it) }
                                    },
                                )
                            } catch (ex: CancellationException) {
                                throw ex
                            } catch (ex: Exception) {
                                Timber.e(ex, "Error during seerr search")
                                SearchResult.Error(ex)
                            }
                        ensureActive()
                        if (seerrService.api !== session) continue
                        if (result is SearchResult.SuccessSeerr) {
                            Timber.v("Seerr search complete: %s results", result.items.size)
                            completedAt = nowMillis()
                        }
                        seerrResults.value = result
                        return@launch
                    }
                }
        }
    }

/** The Requests session went away during a search and the profile did not get a new one */
internal class RequestsSessionChanged : Exception()
