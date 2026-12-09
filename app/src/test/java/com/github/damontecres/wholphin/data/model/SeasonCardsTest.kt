package com.github.damontecres.wholphin.data.model

import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.UUID

/**
 * Season cards everywhere (owner 2026-12-09): a card names the show over "Season 4", its corner badge reads "S4", a
 * banner or details header reads "Show · Season 4", and the "N New" count belongs to Recently Added TV Shows alone.
 */
class SeasonCardsTest {
    private val season4 =
        BaseItemDto(
            id = UUID.randomUUID(),
            type = BaseItemKind.SEASON,
            name = "Season 4",
            indexNumber = 4,
            seriesName = "Mia and Me",
            seriesId = UUID.randomUUID(),
            productionYear = 2023,
            userData =
                UserItemDataDto(
                    playbackPositionTicks = 0,
                    playCount = 0,
                    isFavorite = false,
                    played = false,
                    key = "key",
                    itemId = UUID.randomUUID(),
                    unplayedItemCount = 26,
                ),
        )

    @Test
    fun aSeasonCardNamesItsShow() {
        val item = BaseItem(season4)
        assertEquals("Mia and Me", item.cardTitle)
        // Spelled out and without the year
        assertEquals("Season 4", item.cardSubtitle)
        assertEquals("Mia and Me · Season 4", item.headerTitle)
        // Its own title stays (the show's own page lists its seasons by name)
        assertEquals("Season 4", item.title)
    }

    @Test
    fun aSeasonsBadgeIsItsNumberNeverAnEpisodesNorANewCount() {
        // Was "E4", the season number read as an episode's
        assertEquals("S4", BaseItem(season4).ui.episodeUnplayedCornerText)
        // Only Recently Added TV Shows counts what's new
        assertEquals("S4 · 26 New", BaseItem(season4, recentlyAdded = RecentlyAddedExtras(newCount = 26)).ui.episodeUnplayedCornerText)
    }

    @Test
    fun recentlyAddedSpellsOutTheSeasonUnderThePosterAndKeepsS4InTheBadge() {
        val loading = BaseItem(season4, recentlyAdded = RecentlyAddedExtras())
        assertEquals("Mia and Me", loading.cardTitle)
        assertEquals("Season 4", loading.cardSubtitle)
        assertEquals("S4", loading.ui.episodeUnplayedCornerText)

        val counted = BaseItem(season4, recentlyAdded = RecentlyAddedExtras(newCount = 26))
        assertEquals("Season 4 · 26 New", counted.cardSubtitle)
        assertEquals("S4 · 26 New", counted.ui.episodeUnplayedCornerText)
    }

    @Test
    fun specialsAreNamedNotNumbered() {
        val specials = BaseItem(season4.copy(name = "Specials", indexNumber = 0, productionYear = null))
        assertEquals("Specials", specials.seasonLabel)
        assertEquals("Specials", specials.seasonTitle)
        assertEquals("Specials", specials.cardSubtitle)
        assertEquals("Specials", specials.ui.episodeUnplayedCornerText)
        assertEquals("Mia and Me · Specials", specials.headerTitle)
        val recent = BaseItem(specials.data, recentlyAdded = RecentlyAddedExtras(newCount = 3))
        assertEquals("Specials · 3 New", recent.ui.episodeUnplayedCornerText)
        assertEquals("Specials · 3 New", recent.cardSubtitle)
    }

    @Test
    fun aSeasonWithoutItsShowsNameKeepsItsOwn() {
        val item = BaseItem(season4.copy(seriesName = null))
        assertEquals("Season 4", item.cardTitle)
        assertEquals("2023", item.cardSubtitle)
        assertEquals("Season 4", item.headerTitle)
    }

    @Test
    fun otherCardsAreUnchanged() {
        val others =
            listOf(
                BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.SERIES, name = "The First 48", productionYear = 2004),
                BaseItemDto(
                    id = UUID.randomUUID(),
                    type = BaseItemKind.EPISODE,
                    name = "Sunday",
                    indexNumber = 8,
                    parentIndexNumber = 2,
                    seriesName = "Where's Wanda?",
                ),
                BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.MOVIE, name = "Heat", productionYear = 1995),
            ).map { BaseItem(it) }
        for (item in others) {
            assertEquals(item.title, item.cardTitle)
            assertEquals(item.subtitle, item.cardSubtitle)
            assertEquals(item.title, item.headerTitle)
            assertEquals(null, item.seasonLabel)
            assertEquals(null, item.seasonTitle)
        }
    }
}
