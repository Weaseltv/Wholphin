package com.github.damontecres.wholphin.data.model

import org.jellyfin.sdk.model.api.BaseItemKind

/**
 * A Recently Added TV Shows card's extras (owner 2026-12-08), loaded after the row by
 * [com.github.damontecres.wholphin.services.RecentlyAddedShows]. A card in that row always has them, empty while they
 * load or when they couldn't be had:
 *
 * - [newCount]: how many episodes a Season or Series card's latest batch brought.
 * - [seriesOverview]: the show's overview, for a Season or Episode card whose own overview is empty.
 */
data class RecentlyAddedExtras(
    val newCount: Int? = null,
    val seriesOverview: String? = null,
)

/**
 * A Recently Added TV Shows card's badge: "S4 · 26 New" on a Season card, "79 New" on a Series card. Until the count
 * is in, or if it couldn't be had, a Season card shows its season number alone and a Series card nothing. Null for
 * any other card, which keeps its usual badge (an Episode card's "S2E8").
 */
internal fun recentlyAddedBadge(
    type: BaseItemKind,
    seasonNumber: Int?,
    newCount: Int?,
): String? {
    val new = newCount?.takeIf { it > 0 }?.let { "$it New" }
    return when (type) {
        BaseItemKind.SEASON -> listOfNotNull(seasonNumber?.let { "S$it" }, new).joinToString(" · ").ifEmpty { null }
        BaseItemKind.SERIES -> new
        else -> null
    }
}

/**
 * The Home banner's title: a Recently Added TV Shows Season card names its show too ("Mia and Me · Season 4"); any
 * other card keeps its title.
 */
val BaseItem.homeBannerTitle: String?
    get() =
        if (recentlyAdded != null && type == BaseItemKind.SEASON) {
            listOf(data.seriesName, name).filterNot { it.isNullOrBlank() }.joinToString(" · ").ifEmpty { null }
        } else {
            title
        }

/**
 * The Home banner's description: the card's own overview, then (a Recently Added TV Shows Season or Episode card) its
 * show's.
 */
val BaseItem.homeBannerOverview: String?
    get() = data.overview?.takeIf { it.isNotBlank() } ?: recentlyAdded?.seriesOverview?.takeIf { it.isNotBlank() }
