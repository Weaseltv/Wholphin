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
 * is in, or if it couldn't be had, a Season card shows its [seasonLabel] alone and a Series card nothing. Null for any
 * other card, which keeps its usual badge (an Episode card's "S2E8"). Given a season's [BaseItem.seasonTitle], it is
 * the line under a Season card's poster instead: "Season 4 · 26 New".
 */
internal fun recentlyAddedBadge(
    type: BaseItemKind,
    seasonLabel: String?,
    newCount: Int?,
): String? {
    val new = newCount?.takeIf { it > 0 }?.let { "$it New" }
    return when (type) {
        BaseItemKind.SEASON -> listOfNotNull(seasonLabel, new).joinToString(" · ").ifEmpty { null }
        BaseItemKind.SERIES -> new
        else -> null
    }
}
