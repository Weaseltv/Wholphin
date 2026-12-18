@file:UseSerializers(UUIDSerializer::class)

package com.github.damontecres.wholphin.ui.nav

import com.github.damontecres.wholphin.data.filter.DiscoverFilter
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.CollectionFolderFilter
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.HomeRowConfig
import com.github.damontecres.wholphin.data.model.Person
import com.github.damontecres.wholphin.data.model.TitleKey
import com.github.damontecres.wholphin.preferences.PlayerBackend
import com.github.damontecres.wholphin.ui.components.ViewOptions
import com.github.damontecres.wholphin.ui.data.SortAndDirection
import com.github.damontecres.wholphin.ui.detail.series.SeasonEpisodeIds
import com.github.damontecres.wholphin.ui.preferences.PreferenceScreenOption
import com.github.damontecres.wholphin.ui.util.StringProvider
import com.github.damontecres.wholphin.util.DiscoverRequestType
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.RequestHandler
import com.github.damontecres.wholphin.util.SEERR_PAGE_SIZE
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.serializer.UUIDSerializer
import java.util.UUID

/**
 * Represents a page in the app
 *
 * @param fullScreen whether the page should be full page aka not include the nav drawer
 */
@Serializable
sealed class Destination(
    val fullScreen: Boolean = false,
) {
    @Serializable
    data class Home(
        val id: Long = 0L,
    ) : Destination()

    @Serializable
    data object HomeSettings : Destination(true)

    @Serializable
    data class Settings(
        val screen: PreferenceScreenOption,
    ) : Destination(true)

    @Serializable
    data class SubtitleSettings(
        val hdr: Boolean,
    ) : Destination(true)

    @Serializable
    data class Search(
        val query: String = "",
    ) : Destination()

    data object UserAppPreferences : Destination(true)

    /** WeaselPlex: the signed-in profile's picture (kid-profiles plan 4.6). */
    @Serializable
    data object ProfilePicture : Destination(true)

    @Serializable
    data class SeriesOverview(
        val itemId: UUID,
        val type: BaseItemKind,
        val seasonEpisode: SeasonEpisodeIds? = null,
    ) : Destination() {
        // Same-process hints from the card that was just clicked. Never serialize into a restored session.
        @kotlinx.serialization.Transient
        var openingCard: BaseItem? = null

        @kotlinx.serialization.Transient
        var openingSeries: BaseItem? = null

        @kotlinx.serialization.Transient
        var openingEpoch: Long = -1L

        @kotlinx.serialization.Transient
        var openingUserId: UUID? = null

        fun stampOpening(
            epoch: Long,
            userId: UUID?,
        ): SeriesOverview =
            apply {
                openingEpoch = epoch
                openingUserId = userId
            }

        override fun toString(): String = "SeriesOverview(itemId=$itemId, type=$type, seasonEpisode=$seasonEpisode)"
    }

    @Serializable
    data class MediaItem(
        val itemId: UUID,
        val type: BaseItemKind,
        val collectionType: CollectionType? = null,
        /** Present only on eligible Seerr results that link straight to library details. */
        val monitoredTitle: TitleKey? = null,
    ) : Destination() {
        // Same-process hints from the card or person that was just clicked. Never serialize into a restored session.
        @kotlinx.serialization.Transient
        var openingCard: BaseItem? = null

        @kotlinx.serialization.Transient
        var openingPerson: Person? = null

        @kotlinx.serialization.Transient
        var openingEpoch: Long = -1L

        @kotlinx.serialization.Transient
        var openingUserId: UUID? = null

        fun stampOpening(
            epoch: Long,
            userId: UUID?,
        ): MediaItem =
            apply {
                openingEpoch = epoch
                openingUserId = userId
            }

        constructor(item: BaseItem) : this(item.id, item.type, item.data.collectionType) {
            if (item.type in OPENING_CARD_KINDS) openingCard = item
        }

        constructor(person: Person) : this(person.id, BaseItemKind.PERSON) {
            openingPerson = person
        }

        companion object {
            private val OPENING_CARD_KINDS =
                setOf(
                    BaseItemKind.BOX_SET,
                    BaseItemKind.MOVIE,
                    BaseItemKind.VIDEO,
                    BaseItemKind.MUSIC_VIDEO,
                    BaseItemKind.SERIES,
                    BaseItemKind.EPISODE,
                    BaseItemKind.PLAYLIST,
                )
        }
    }

    /**
     * Play a single item (and whatever contextual queue follows it, eg the rest of a season)
     *
     * @param mediaSourceId a specific media source (version) to play, or null for the default choice
     * @param audioStreamIndex a specific audio stream index to use, or null for the default choice
     * @param subtitleStreamIndex a specific subtitle stream index to use, -1 for none, or null for the default choice
     * @param itemIds an explicit, ordered queue of items to play instead of a contextual one (eg from a remote "Play On"
     * request); when non-empty, [itemId] is the item at [startIndex]
     * @param startIndex the index in [itemIds] to start playing from
     */
    @Serializable
    data class Playback(
        val itemId: UUID,
        val positionMs: Long,
        val forceTranscoding: Boolean = false,
        val backend: PlayerBackend? = null,
        val shuffle: Boolean = false,
        val mediaSourceId: String? = null,
        val audioStreamIndex: Int? = null,
        val subtitleStreamIndex: Int? = null,
        val itemIds: List<UUID> = emptyList(),
        val startIndex: Int = 0,
    ) : Destination(true) {
        constructor(item: BaseItem) : this(item.id, item.resumeMs)

        override fun toString(): String =
            "Playback(itemId=$itemId, positionMs=$positionMs, forceTranscoding=$forceTranscoding, backend=$backend, " +
                "shuffle=$shuffle, mediaSourceId=$mediaSourceId, audioStreamIndex=$audioStreamIndex, " +
                "subtitleStreamIndex=$subtitleStreamIndex, queueSize=${itemIds.size}, startIndex=$startIndex)"
    }

    /**
     * @param startItemId the item at [startIndex] the user picked: playback starts at it even when [startIndex], a
     * position in a list the kid content rules filtered, is ahead of its position on the server
     */
    @Serializable
    data class PlaybackList(
        val itemId: UUID,
        val filter: GetItemsFilter = GetItemsFilter(),
        val startIndex: Int? = null,
        val shuffle: Boolean = false,
        val recursive: Boolean = false,
        val sortAndDirection: SortAndDirection? = null,
        val startItemId: UUID? = null,
    ) : Destination(true) {
        override fun toString(): String = "PlaybackList(itemId=$itemId)"
    }

    @Serializable
    data class FilteredCollection(
        val itemId: UUID,
        val parentType: BaseItemKind,
        val filter: CollectionFolderFilter,
        val recursive: Boolean,
        val collectionType: CollectionType,
    ) : Destination(false)

    @Serializable
    data class ItemGrid<T>(
        val title: StringProvider,
        @Contextual val request: T,
        val requestHandler: RequestHandler<T>,
        val initialPosition: Int = 0,
        val viewOptions: ViewOptions = ViewOptions(),
    ) : Destination(false)

    @Serializable
    data class MoreHomeRow(
        val title: StringProvider,
        val config: HomeRowConfig,
        val initialPosition: Int,
    ) : Destination(false) {
        // Same-process handoff only. Never serialize a row or restore it from another profile.
        @kotlinx.serialization.Transient
        var openingRow: Pair<Long, HomeRowLoadingState.Success>? = null
    }

    @Serializable
    data class Slideshow(
        val parentId: UUID,
        val index: Int,
        val filter: CollectionFolderFilter,
        val sortAndDirection: SortAndDirection,
        val recursive: Boolean,
        val startSlideshow: Boolean,
    ) : Destination(true)

    @Serializable
    data object Favorites : Destination(false)

    @Serializable
    data class Discover(
        val initialTab: Int? = null,
        val focusRequestId: Int? = null,
    ) : Destination(false)

    @Serializable
    data class DiscoveredItem(
        val item: DiscoverItem,
        // Index to scroll to on the person page grid
        val startIndex: Int = 0,
    ) : Destination(false)

    @Serializable
    data class DiscoverMoreResult(
        val type: DiscoverRequestType,
        val startIndex: Int = SEERR_PAGE_SIZE,
        val initialFilter: DiscoverFilter = DiscoverFilter(),
        val titleOverride: StringProvider? = null,
    ) : Destination(false)

    /**
     * @param installNow WeaselFin: start downloading as soon as the page opens. Set by the
     * "Update" button in the update popup; Settings opens the page without it.
     */
    @Serializable
    data class UpdateApp(
        val installNow: Boolean = false,
    ) : Destination(true)

    @Serializable
    data object License : Destination(true)

    @Serializable
    data object Debug : Destination(true)
}
