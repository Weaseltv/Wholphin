package com.github.damontecres.wholphin.data.model

import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.WholphinApplication
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.ui.abbreviateNumber
import com.github.damontecres.wholphin.ui.detail.CardGridItem
import com.github.damontecres.wholphin.ui.detail.series.SeasonEpisodeIds
import com.github.damontecres.wholphin.ui.formatDateTime
import com.github.damontecres.wholphin.ui.formatDuration
import com.github.damontecres.wholphin.ui.formatEpisodeNumber
import com.github.damontecres.wholphin.ui.formatEpisodeNumberShort
import com.github.damontecres.wholphin.ui.formatSeasonNumber
import com.github.damontecres.wholphin.ui.getDateFormatter
import com.github.damontecres.wholphin.ui.joinNotBlank
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.playback.playable
import com.github.damontecres.wholphin.ui.roundMinutes
import com.github.damontecres.wholphin.ui.seasonEpisode
import com.github.damontecres.wholphin.ui.seasonEpisodePadded
import com.github.damontecres.wholphin.ui.seriesProductionYears
import com.github.damontecres.wholphin.ui.timeRemaining
import com.github.damontecres.wholphin.ui.toServerString
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.extensions.ticks
import java.util.Locale
import java.util.UUID
import kotlin.time.Duration

/**
 * Wrapper for [BaseItemDto] with shortcuts for various UI elements
 */
@Serializable
data class BaseItem(
    val data: BaseItemDto,
    val useSeriesForPrimary: Boolean = false,
    val imageUrlOverride: String? = null,
    val destinationOverride: Destination? = null,
    @Transient val libraryId: UUID? = null,
    /** A Recently Added TV Shows card's badge count and show overview (owner 2026-12-08); null on any other card */
    @Transient val recentlyAdded: RecentlyAddedExtras? = null,
) : CardGridItem {
    val id get() = data.id

    override val gridId get() = id.toString()

    override val playable: Boolean
        get() = type.playable

    override val sortName: String
        get() = data.alphabetSortName

    val type get() = data.type

    val name get() = data.name

    val title get() = if (type == BaseItemKind.EPISODE) data.seriesName else name

    /**
     * A season's short name, for its poster's corner badge, which has less room (owner 2026-12-09): S4, or its own
     * name (Specials) without a number above 0
     */
    val seasonLabel: String?
        get() =
            if (type == BaseItemKind.SEASON) {
                data.indexNumber?.takeIf { it > 0 }?.let { "S$it" } ?: name?.takeIf { it.isNotBlank() }
            } else {
                null
            }

    /** A season's name under its poster (owner 2026-12-09): Season 4, or its own name (Specials) without a number above 0 */
    val seasonTitle: String?
        get() =
            if (type == BaseItemKind.SEASON) {
                data.indexNumber?.takeIf { it > 0 }?.let(::formatSeasonNumber) ?: name?.takeIf { it.isNotBlank() }
            } else {
                null
            }

    /** Whether this is a season whose card and header name its show (owner 2026-12-09) */
    private val namesShow get() = type == BaseItemKind.SEASON && !data.seriesName.isNullOrBlank()

    /** The title under a card: a season's show (with [cardSubtitle] Season 4), anything else its [title] */
    val cardTitle: String? get() = if (namesShow) data.seriesName else title

    /**
     * The line under [cardTitle] (owner 2026-12-09): a season's [seasonTitle] alone, or with its latest batch in
     * Recently Added TV Shows and its View more page ("Season 4 · 26 New"); anything else its [subtitle]
     */
    val cardSubtitle: String?
        get() =
            when {
                !namesShow -> subtitle
                recentlyAdded != null -> recentlyAddedBadge(type, seasonTitle, recentlyAdded.newCount)
                else -> seasonTitle
            }

    /** The title of a banner or details header: "Show · Season 4" for a season, anything else its [title] */
    val headerTitle: String?
        get() = if (namesShow) listOf(data.seriesName, name).joinNotBlank(" · ") else title

    val subtitle: String? by lazy {
        when (type) {
            BaseItemKind.EPISODE -> listOf(data.seasonEpisode, name).joinNotBlank(" - ")
            BaseItemKind.SERIES -> data.seriesProductionYears
            else -> data.productionYear?.toString()
        }
    }

    val subtitleLong: String? by lazy {
        if (type == BaseItemKind.EPISODE) {
            buildList {
                add(data.seasonEpisodePadded)
                add(data.name)
                add(data.premiereDate?.let { formatDateTime(it) })
            }.joinNotBlank(" - ")
        } else {
            data.productionYear?.toString()
        }
    }

    val canDelete: Boolean get() = data.canDelete == true

    val aspectRatio: Float? get() = data.primaryImageAspectRatio?.toFloat()?.takeIf { it > 0 }

    val indexNumber get() = data.indexNumber

    val playbackPosition get() = data.userData?.playbackPositionTicks?.ticks ?: Duration.ZERO

    val resumeMs get() = playbackPosition.inWholeMilliseconds

    val played get() = data.userData?.played ?: false

    val favorite get() = data.userData?.isFavorite ?: false

    val timeRemainingOrRuntime: Duration?
        get() = data.timeRemaining ?: data.runTimeTicks?.ticks

    /**
     * Contains pre computed UI elements that would be expensive to create on the main thread
     */
    private fun episodeBadge(episode: Int): String =
        if (BuildConfig.FLAVOR == "weaselfin" && type == BaseItemKind.EPISODE && data.parentIndexNumber != null) {
            "S${data.parentIndexNumber}E${formatEpisodeNumber(episode, data.indexNumberEnd)}"
        } else {
            formatEpisodeNumberShort(episode, data.indexNumberEnd)
        }

    /**
     * The number on a card's count badge. A collection counts its titles, so a series with 200
     * episodes counts once; anything else counts its unwatched items (e.g. a series' episodes).
     */
    @Transient
    val countBadge: Int? =
        if (data.type == BaseItemKind.BOX_SET) data.childCount else data.userData?.unplayedItemCount

    // The badge is needed by every banner. Keep it ready without formatting the
    // header's dates and running time for thousands of offscreen movie and series cards.
    @Transient
    val episodeUnplayedCornerText: String? =
        if (recentlyAdded != null && (type == BaseItemKind.SEASON || type == BaseItemKind.SERIES)) {
            // Its latest batch, never the unwatched total nor the season number as an episode's
            recentlyAddedBadge(type, seasonLabel, recentlyAdded.newCount)
        } else if (type == BaseItemKind.SEASON) {
            // S4, never the season number as an episode's E4; the "N New" count is Recently Added's alone
            seasonLabel
        } else if (type == BaseItemKind.SERIES ||
            type == BaseItemKind.EPISODE ||
            type == BaseItemKind.BOX_SET
        ) {
            data.indexNumber?.let(::episodeBadge)
                ?: countBadge
                    ?.takeIf { it > 0 }
                    ?.let { abbreviateNumber(it) }
        } else {
            null
        }

    // Poster grids request details for the selected title. A collection's badge is
    // already available above. Each copy made by the status pass gets its own UI.
    val ui: BaseItemUi by
        if ((PerfFeatures.collections && type == BaseItemKind.BOX_SET) ||
            (PerfFeatures.streaming && (type == BaseItemKind.MOVIE || type == BaseItemKind.SERIES) && recentlyAdded == null)
        ) {
            lazy(LazyThreadSafetyMode.PUBLICATION) { buildUi() }
        } else {
            lazyOf(buildUi())
        }

    private fun buildUi() =
        BaseItemUi(
            episodeCornerText =
                data.indexNumber?.let(::episodeBadge)
                    ?: data.premiereDate?.let(::formatDateTime),
            episodeUnplayedCornerText = episodeUnplayedCornerText,
            quickDetailsText =
                QuickDetailsText(
                    parts = quickDetailParts(),
                    officialRating = data.officialRating,
                    communityRating = data.communityRating,
                    criticRating = data.criticRating,
                ),
        )

    /** The plain parts of the quick details line (year, runtime, time left...), shared by the Compose and View UIs */
    private fun quickDetailParts(): List<String> =
        buildList {
            if (type == BaseItemKind.EPISODE) {
                data.seasonEpisode?.let(::add)
                data.premiereDate?.let { add(getDateFormatter().format(it)) }
            } else if (type == BaseItemKind.SERIES) {
                data.seriesProductionYears?.let(::add)
            } else if (type == BaseItemKind.PHOTO) {
                if (data.productionYear != null) {
                    add(data.productionYear!!.toString())
                } else if (data.premiereDate != null) {
                    add(data.premiereDate!!.toLocalDate().toString())
                }
            } else if (type == BaseItemKind.BOX_SET) {
                data.productionYear?.let { add(it.toString()) }
                data.childCount?.let { add("$it items") }
            } else {
                data.productionYear?.let { add(it.toString()) }
            }
            data.runTimeTicks
                ?.ticks
                ?.roundMinutes
                ?.takeIf { it > Duration.ZERO }
                ?.let { add(WholphinApplication.instance.resources.formatDuration(it)) }
            data.timeRemaining
                ?.roundMinutes
                ?.let {
                    val resources = WholphinApplication.instance.resources
                    add(
                        resources.getString(
                            R.string.time_left,
                            resources.formatDuration(it),
                        ),
                    )
                }
        }

    private fun dateAsIndex(): Int? =
        data.premiereDate
            ?.let {
                it.year.toString() +
                    it.monthValue.toString().padStart(2, '0') +
                    it.dayOfMonth.toString().padStart(2, '0')
            }?.toIntOrNull()

    /**
     * Convert this [BaseItem] into a [Destination] to navigate to its page in the app
     */
    fun destination(index: Int? = null): Destination {
        if (destinationOverride != null) return destinationOverride
        if (data.extraType != null || type == BaseItemKind.TRAILER) {
            // Extras including trailers should always play directly
            return Destination.Playback(id, 0)
        }
        val result =
            // Redirect episodes & seasons to their series if possible
            when (type) {
                BaseItemKind.EPISODE -> {
                    val seasonId = data.seasonId
                    val seriesId = data.seriesId
                    if (seasonId != null && seriesId != null) {
                        Destination
                            .SeriesOverview(
                                seriesId,
                                BaseItemKind.SERIES,
                                SeasonEpisodeIds(seasonId, data.parentIndexNumber, id, indexNumber),
                            ).apply { openingCard = this@BaseItem }
                    } else {
                        Destination.MediaItem(this)
                    }
                }

                BaseItemKind.SEASON -> {
                    val seriesId = data.seriesId
                    if (seriesId != null) {
                        Destination
                            .SeriesOverview(
                                seriesId,
                                BaseItemKind.SERIES,
                                SeasonEpisodeIds(id, indexNumber, null, null),
                            ).apply { openingCard = this@BaseItem }
                    } else {
                        Destination.MediaItem(this)
                    }
                }

                else -> {
                    Destination.MediaItem(this)
                }
            }
        return result
    }

    companion object {
        @Deprecated("Use regular constructor instead")
        fun from(
            dto: BaseItemDto,
            api: ApiClient,
            useSeriesForPrimary: Boolean = false,
        ): BaseItem =
            BaseItem(
                dto,
                useSeriesForPrimary,
            )
    }
}

val BaseItemDto.aspectRatioFloat: Float? get() = width?.let { w -> height?.let { h -> w.toFloat() / h.toFloat() } }

/** The server strips leading articles (eg "The ") from [BaseItemDto.sortName]. */
val BaseItemDto.alphabetSortName: String get() = sortName ?: name ?: ""

data class BaseItemUi(
    val episodeCornerText: String?,
    val episodeUnplayedCornerText: String?,
    val quickDetailsText: QuickDetailsText,
)

/**
 * The quick details line without Compose (no-Compose UI): the View widget joins [parts] with " • " and appends the
 * official rating, the community rating with a star and the critic rating with a fresh/rotten icon, as
 * the old Compose quick details did with inline content.
 */
data class QuickDetailsText(
    val parts: List<String>,
    val officialRating: String? = null,
    val communityRating: Float? = null,
    val criticRating: Float? = null,
)

/**
 * Create the special [Destination.FilteredCollection] for the given genre information
 */
fun createGenreDestination(
    genreId: UUID,
    genreName: String,
    parentId: UUID,
    parentName: String?,
    includeItemTypes: List<BaseItemKind>?,
    collectionType: CollectionType,
) = Destination.FilteredCollection(
    itemId = parentId,
    parentType = BaseItemKind.GENRE,
    filter =
        CollectionFolderFilter(
            nameOverride =
                listOfNotNull(
                    genreName,
                    parentName,
                ).joinToString(" "),
            filter =
                GetItemsFilter(
                    genres = listOf(genreId),
                    includeItemTypes = includeItemTypes,
                ),
            useSavedLibraryDisplayInfo = true,
            libraryDisplayInfoIdOverride = "${parentId.toServerString()}_genres",
        ),
    recursive = true,
    collectionType = collectionType,
)

fun createStudioDestination(
    studioId: UUID,
    name: String,
    parentId: UUID,
    parentName: String?,
    includeItemTypes: List<BaseItemKind>?,
) = Destination.FilteredCollection(
    itemId = parentId,
    parentType = BaseItemKind.STUDIO,
    filter =
        CollectionFolderFilter(
            nameOverride =
                listOfNotNull(
                    name,
                    parentName,
                ).joinToString(" "),
            filter =
                GetItemsFilter(
                    studios = listOf(studioId),
                    includeItemTypes = includeItemTypes,
                ),
            useSavedLibraryDisplayInfo = true,
            libraryDisplayInfoIdOverride = "${parentId.toServerString()}_studios",
        ),
    recursive = true,
    collectionType = CollectionType.UNKNOWN,
)

val BaseItem.studioNames get() = data.studios?.mapNotNull { it.name }.orEmpty()
