package com.github.damontecres.wholphin.ui.components

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.data.model.alphabetSortName
import com.github.damontecres.wholphin.data.model.createStudioDestination
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.services.NavDrawerService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.ui.SlimItemFields
import com.github.damontecres.wholphin.ui.detail.CardGridItem
import com.github.damontecres.wholphin.ui.detail.loadedLetterPosition
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.GetStudiosRequestHandler
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.request.GetStudiosRequest
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.hours

/*
 * The Studios tab's ViewModel and data, moved out of StudioCardGrid.kt for the no-Compose UI (2026-11-22). Unchanged except that Studio is no longer a Compose @Stable class.
 */

@HiltViewModel(assistedFactory = StudioViewModel.Factory::class)
class StudioViewModel
    @AssistedInject
    constructor(
        private val api: ApiClient,
        private val imageUrlService: ImageUrlService,
        private val serverRepository: ServerRepository,
        private val navDrawerService: NavDrawerService,
        private val kidContentGuard: KidContentGuard,
        val navigationManager: NavigationManager,
        @Assisted private val itemId: UUID,
        @Assisted private val includeItemTypes: List<BaseItemKind>?,
    ) : ViewModel() {
        @AssistedFactory
        interface Factory {
            fun create(
                itemId: UUID,
                includeItemTypes: List<BaseItemKind>?,
            ): StudioViewModel
        }

        private val _state = MutableStateFlow(StudioGridState())
        val state: StateFlow<StudioGridState> = _state

        /** The card width the tab was last loaded for; see [init] */
        private var loadedFor: Int? = null

        /**
         * Load the tab.
         *
         * Speed plan 18f (2026-11): a tab's content leaves the screen when another tab is chosen, and coming back to it
         * ran this again: the loading picture and every request once more. What is already loaded (or loading) for
         * this card width is now kept. A failed load still loads again.
         */
        fun init(cardWidthPx: Int) {
            val item = state.value.item
            if (loadedFor == cardWidthPx && (item is DataLoadingState.Success || item is DataLoadingState.Loading)) return
            loadedFor = cardWidthPx

            val epoch = serverRepository.sessionEpoch.value
            val user = serverRepository.currentUser
            val server = serverRepository.currentServer
            val cacheKey =
                if (user != null && server != null &&
                    !isKidOrUnknown(user) &&
                    user.policyState == PolicyState.ADULT &&
                    user.maxParentalRating == null &&
                    server.id == user.serverId &&
                    serverRepository.currentUserDto?.id == user.id
                ) {
                    StudioTabCacheKey(epoch, server.id, user.id, itemId, includeItemTypes, cardWidthPx)
                } else {
                    null
                }
            if (cacheKey != null) {
                val cached = studioTabCache[cacheKey]
                if (cached != null && System.currentTimeMillis() - cached.savedAtMs < STUDIO_TAB_CACHE_TTL_MS) {
                    _state.value = StudioGridState(DataLoadingState.Success(cached.item), cached.studios)
                    return
                }
            }

            _state.update { it.copy(item = DataLoadingState.Loading) }
            viewModelScope.launchIO {
                try {
                    val kidSession = isKidOrUnknown(user) || kidContentGuard.currentPolicy() != null
                    val cachedLibrary =
                        navDrawerService.state.value.allLibraries
                            .firstOrNull { it.itemId == itemId }
                            ?.let { lib ->
                                BaseItem(
                                    BaseItemDto(
                                        id = lib.itemId,
                                        name = lib.name,
                                        type = lib.type,
                                        collectionType = lib.collectionType,
                                    ),
                                    false,
                                )
                            }
                    val (resolvedItem, studios) =
                        coroutineScope {
                            val itemDeferred =
                                if (cachedLibrary == null) {
                                    async {
                                        api.userLibraryApi.getItem(itemId = itemId).content.let {
                                            BaseItem(it, false)
                                        }
                                    }
                                } else {
                                    null
                                }
                            val request =
                                GetStudiosRequest(
                                    userId = user?.id,
                                    parentId = itemId,
                                    fields = SlimItemFields,
                                    includeItemTypes = includeItemTypes,
                                )
                            val loadedStudios =
                                GetStudiosRequestHandler
                                    .execute(api, request)
                                    .content.items
                                    .map {
                                        val imageUrl =
                                            imageUrlService.getItemImageUrl(
                                                itemId = it.id,
                                                imageType = ImageType.THUMB,
                                                fillWidth = cardWidthPx,
                                            )
                                        Studio(
                                            id = it.id,
                                            name = it.name ?: "",
                                            imageUrl = imageUrl,
                                            sortName = it.alphabetSortName,
                                        )
                                    }
                            val finalItem = cachedLibrary ?: itemDeferred!!.await()
                            finalItem to loadedStudios
                        }
                    if (epoch != serverRepository.sessionEpoch.value) return@launchIO
                    _state.update {
                        it.copy(
                            item = DataLoadingState.Success(resolvedItem),
                            studios = studios,
                        )
                    }
                    if (cacheKey != null && !kidSession && epoch == serverRepository.sessionEpoch.value) {
                        if (studioTabCache.size >= MAX_STUDIO_CACHE_ENTRIES) {
                            studioTabCache.keys.firstOrNull()?.let(studioTabCache::remove)
                        }
                        studioTabCache[cacheKey] = CachedStudioTab(resolvedItem, studios, System.currentTimeMillis())
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Timber.e(ex, "Error fetching studios")
                    _state.update { it.copy(item = DataLoadingState.Error(ex)) }
                }
            }
        }

        fun positionOfLetter(letter: Char): Int = state.value.studios.loadedLetterPosition(letter)
    }

data class Studio(
    val id: UUID,
    val name: String,
    val imageUrl: String?,
    override val sortName: String = name,
) : CardGridItem {
    override val gridId: String get() = id.toString()
    override val playable: Boolean = false
}

data class StudioGridState(
    val item: DataLoadingState<BaseItem> = DataLoadingState.Pending,
    val studios: List<Studio> = emptyList(),
)

private data class StudioTabCacheKey(
    val epoch: Long,
    val serverId: UUID,
    val userId: UUID,
    val parentId: UUID,
    val includeItemTypes: List<BaseItemKind>?,
    val cardWidthPx: Int,
)

private class CachedStudioTab(
    val item: BaseItem,
    val studios: List<Studio>,
    val savedAtMs: Long,
)

private val studioTabCache = ConcurrentHashMap<StudioTabCacheKey, CachedStudioTab>()
private val STUDIO_TAB_CACHE_TTL_MS = 2.hours.inWholeMilliseconds
private const val MAX_STUDIO_CACHE_ENTRIES = 8
