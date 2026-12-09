package com.github.damontecres.wholphin.data.model

import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

/** Recently Added TV Shows cards' badges and Home banner (owner 2026-12-08) */
class RecentlyAddedExtrasTest {
    private fun unplayed(count: Int) =
        UserItemDataDto(
            playbackPositionTicks = 0,
            playCount = 0,
            isFavorite = false,
            played = false,
            key = "key",
            itemId = UUID.randomUUID(),
            unplayedItemCount = count,
        )

    private val miaSeason4 =
        BaseItemDto(
            id = UUID.randomUUID(),
            type = BaseItemKind.SEASON,
            name = "Season 4",
            indexNumber = 4,
            seriesName = "Mia and Me",
            seriesId = UUID.randomUUID(),
            overview = "",
            productionYear = 2023,
            userData = unplayed(26),
        )

    private val firstFortyEight =
        BaseItemDto(
            id = UUID.randomUUID(),
            type = BaseItemKind.SERIES,
            name = "The First 48",
            overview = "Homicide detectives race the clock.",
            userData = unplayed(462),
        )

    private val wandaEpisode =
        BaseItemDto(
            id = UUID.randomUUID(),
            type = BaseItemKind.EPISODE,
            name = "Sunday",
            indexNumber = 8,
            parentIndexNumber = 2,
            seriesName = "Where's Wanda?",
            seriesId = UUID.randomUUID(),
            overview = "",
        )

    @Test
    fun seasonCardShowsItsSeasonAndTheLatestBatch() {
        assertEquals("S4", BaseItem(miaSeason4, recentlyAdded = RecentlyAddedExtras()).ui.episodeUnplayedCornerText)
        assertEquals("S4 · 26 New", BaseItem(miaSeason4, recentlyAdded = RecentlyAddedExtras(newCount = 26)).ui.episodeUnplayedCornerText)
        assertEquals("S40 · 2 New", recentlyAddedBadge(BaseItemKind.SEASON, 40, 2))
    }

    @Test
    fun seriesCardShowsTheLatestBatchNeverTheUnwatchedTotal() {
        assertNull(BaseItem(firstFortyEight, recentlyAdded = RecentlyAddedExtras()).ui.episodeUnplayedCornerText)
        assertEquals("79 New", BaseItem(firstFortyEight, recentlyAdded = RecentlyAddedExtras(newCount = 79)).ui.episodeUnplayedCornerText)
        // Elsewhere the show keeps its unwatched count
        assertEquals("462", BaseItem(firstFortyEight).ui.episodeUnplayedCornerText)
    }

    @Test
    fun episodeCardKeepsItsBadge() {
        val elsewhere = BaseItem(wandaEpisode).ui.episodeUnplayedCornerText
        assertEquals(elsewhere, BaseItem(wandaEpisode, recentlyAdded = RecentlyAddedExtras()).ui.episodeUnplayedCornerText)
        assertNull(recentlyAddedBadge(BaseItemKind.EPISODE, 2, 5))
    }

    @Test
    fun seasonBannerNamesTheShow() {
        assertEquals("Mia and Me · Season 4", BaseItem(miaSeason4, recentlyAdded = RecentlyAddedExtras()).homeBannerTitle)
        // Only in Recently Added TV Shows
        assertEquals("Season 4", BaseItem(miaSeason4).homeBannerTitle)
        assertEquals("Where's Wanda?", BaseItem(wandaEpisode, recentlyAdded = RecentlyAddedExtras()).homeBannerTitle)
        assertEquals("The First 48", BaseItem(firstFortyEight, recentlyAdded = RecentlyAddedExtras()).homeBannerTitle)
    }

    @Test
    fun bannerFallsBackToTheShowsOverview() {
        val show = "Mia travels to Centopia."
        assertEquals(show, BaseItem(miaSeason4, recentlyAdded = RecentlyAddedExtras(seriesOverview = show)).homeBannerOverview)
        assertEquals(show, BaseItem(wandaEpisode, recentlyAdded = RecentlyAddedExtras(seriesOverview = show)).homeBannerOverview)
        // Its own first
        val season = BaseItem(miaSeason4.copy(overview = "Mia returns."), recentlyAdded = RecentlyAddedExtras(seriesOverview = show))
        assertEquals("Mia returns.", season.homeBannerOverview)
        // Not loaded yet, or not in the row
        assertNull(BaseItem(miaSeason4, recentlyAdded = RecentlyAddedExtras()).homeBannerOverview)
        assertNull(BaseItem(miaSeason4).homeBannerOverview)
        assertEquals(
            "Homicide detectives race the clock.",
            BaseItem(firstFortyEight, recentlyAdded = RecentlyAddedExtras()).homeBannerOverview,
        )
    }

    @Test
    fun extrasChangeTheCardSoTheRowRedrawsIt() {
        assertNotEquals(
            BaseItem(miaSeason4, recentlyAdded = RecentlyAddedExtras()),
            BaseItem(miaSeason4, recentlyAdded = RecentlyAddedExtras(newCount = 26)),
        )
    }
}
