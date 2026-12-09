package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.RecentlyAddedExtras
import io.mockk.every
import io.mockk.mockk
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.imageApi
import org.jellyfin.sdk.api.operations.ImageApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.UUID

/** A season's card shows its own poster, else its show's (owner 2026-12-09); Recently Added TV Shows keeps its own choice */
class SeasonPosterTest {
    private val imageApi = mockk<ImageApi>()
    private val api =
        mockk<ApiClient>(relaxed = true).also {
            every { it.baseUrl } returns "http://server"
            every { it.imageApi } returns imageApi
            every {
                imageApi.getItemImageUrl(
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                )
            } answers { "img/${firstArg<UUID>()}" }
        }
    private val service = ImageUrlService(api)

    private val show = UUID.randomUUID()
    private val season =
        BaseItemDto(
            id = UUID.randomUUID(),
            type = BaseItemKind.SEASON,
            name = "Season 4",
            seriesId = show,
            seriesPrimaryImageTag = "show",
            imageTags = mapOf(ImageType.PRIMARY to "season"),
        )

    private fun poster(
        item: BaseItem,
        useSeriesForPrimary: Boolean? = null,
    ) = service.getItemImageUrl(item, ImageType.PRIMARY, useSeriesForPrimary = useSeriesForPrimary)

    @Test
    fun aSeasonShowsItsOwnPosterEvenWhereTheRowAsksForTheShows() {
        assertEquals("img/${season.id}", poster(BaseItem(season)))
        assertEquals("img/${season.id}", poster(BaseItem(season, useSeriesForPrimary = true)))
        assertEquals("img/${season.id}", poster(BaseItem(season), useSeriesForPrimary = true))
    }

    @Test
    fun aSeasonWithoutAPosterShowsItsShows() {
        assertEquals("img/$show", poster(BaseItem(season.copy(imageTags = emptyMap()))))
    }

    @Test
    fun recentlyAddedTvShowsKeepsItsRowsChoice() {
        assertEquals("img/$show", poster(BaseItem(season, useSeriesForPrimary = true, recentlyAdded = RecentlyAddedExtras())))
        assertEquals("img/${season.id}", poster(BaseItem(season, recentlyAdded = RecentlyAddedExtras())))
    }

    @Test
    fun aSeasonsThumbKeepsTheRowsChoice() {
        // No Thumb of its own nor its show's: the show's backdrop, as before
        val wide = season.copy(parentBackdropItemId = show, parentBackdropImageTags = listOf("b"))
        assertEquals("img/$show", service.getItemImageUrl(BaseItem(wide, useSeriesForPrimary = true), ImageType.THUMB))
    }

    @Test
    fun anEpisodeStillTakesTheShowsPosterWhereTheRowAsks() {
        val episode = season.copy(id = UUID.randomUUID(), type = BaseItemKind.EPISODE)
        assertEquals("img/$show", poster(BaseItem(episode, useSeriesForPrimary = true)))
        assertEquals("img/${episode.id}", poster(BaseItem(episode)))
    }
}
