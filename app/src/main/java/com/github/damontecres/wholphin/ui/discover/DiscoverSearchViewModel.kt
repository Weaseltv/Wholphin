package com.github.damontecres.wholphin.ui.discover

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.api.seerr.SeerrApiClient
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
            startedWith = WeakReference(client)
            searchJob =
                viewModelScope.launch {
                    fun stillCurrent(): Boolean {
                        ensureActive()
                        if (seerrService.api === client) return true
                        startedWith = null
                        // Keep the field and Retry in sync. Never replay this edit on a different client.
                        seerrResults.value = SearchResult.Error(IllegalStateException("Requests session changed"))
                        return false
                    }

                    if (!immediate) {
                        val delayMs =
                            when {
                                whole -> WHOLE_EDIT_DELAY_MS
                                title.length >= 3 -> 200L
                                else -> 300L
                            }
                        delay(delayMs)
                    }
                    if (!stillCurrent()) return@launch
                    sent = true
                    Timber.v("Starting seerr search")
                    try {
                        val results =
                            withContext(WholphinDispatchers.IO) {
                                seerrService
                                    .search(client, title, 1)
                                    .filter { it.mediaType == "movie" || it.mediaType == "tv" }
                                    .distinctBy { it.mediaType to it.id }
                                    .map { seerrService.createDiscoverItem(it) }
                            }
                        if (!stillCurrent()) return@launch
                        Timber.v("Seerr search complete: %s results", results.size)
                        completedAt = nowMillis()
                        seerrResults.value = SearchResult.SuccessSeerr(results)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        if (!stillCurrent()) return@launch
                        Timber.e(ex, "Error during seerr search")
                        seerrResults.value = SearchResult.Error(ex)
                    }
                }
        }
    }
