package com.github.damontecres.wholphin.ui.detail

import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.ui.components.Genre
import com.github.damontecres.wholphin.ui.components.Studio
import com.github.damontecres.wholphin.ui.successQueryResult
import com.github.damontecres.wholphin.util.GetItemsRequestHandler
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.Response
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.operations.ItemsApi
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

class AlphabetJumpTest {
    @Test
    fun `fully loaded genres and studios use visible order and sort names including absent letters`() {
        val cards =
            listOf(
                Genre(UUID.randomUUID(), "80s", null),
                Studio(UUID.randomUUID(), "The Agency", null, sortName = "agency"),
                Genre(UUID.randomUUID(), "Crime", null),
                Studio(UUID.randomUUID(), "Documentaries", null),
            )
        assertEquals(-1, emptyList<CardGridItem>().loadedLetterPosition('Y'))
        assertEquals(0, cards.loadedLetterPosition('#'))
        assertEquals(1, cards.loadedLetterPosition('A'))
        assertEquals(2, cards.loadedLetterPosition('b'))
        assertEquals(2, cards.loadedLetterPosition('C'))
        assertEquals(3, cards.loadedLetterPosition('Z'))
    }

    @Test
    fun `a favorite letter lookup preserves the viewer and filter and asks for one row`() =
        runTest {
            val api = mockk<ApiClient>()
            val items = mockk<ItemsApi>()
            every { api.itemsApi } returns items
            val slot = slot<GetItemsRequest>()
            coEvery { items.getItems(capture(slot)) } returns successQueryResult(totalRecordCount = 718)
            val page =
                GetItemsRequest(
                    userId = UUID.randomUUID(),
                    parentId = UUID.randomUUID(),
                    includeItemTypes = listOf(BaseItemKind.MOVIE),
                    isFavorite = true,
                    fields = listOf(ItemFields.OVERVIEW),
                    startIndex = 60,
                    limit = 30,
                )
            assertEquals(0, GetItemsRequestHandler.countBeforeLetter(api, page, '#'))
            assertEquals(718, GetItemsRequestHandler.countBeforeLetter(api, page, 'k'))
            coVerify(exactly = 1) { items.getItems(any<GetItemsRequest>()) }
            val sent = slot.captured
            assertEquals("K", sent.nameLessThan)
            assertEquals(0, sent.startIndex)
            assertEquals(1, sent.limit)
            assertEquals(true, sent.enableTotalRecordCount)
            assertEquals(false, sent.enableImages)
            assertEquals(false, sent.enableUserData)
            assertNull(sent.fields)
            assertEquals(page.userId, sent.userId)
            assertEquals(page.parentId, sent.parentId)
            assertEquals(page.includeItemTypes, sent.includeItemTypes)
            assertEquals(true, sent.isFavorite)
        }

    @Test
    fun `hiding the one sample does not change the server offset`() =
        runTest {
            val api = mockk<ApiClient>()
            val items = mockk<ItemsApi>()
            every { api.itemsApi } returns items
            val headers =
                mapOf(
                    KidContentGuard.HEADER_FILTERED to listOf("1"),
                    KidContentGuard.HEADER_REMOVED to listOf("1"),
                )
            coEvery { items.getItems(any<GetItemsRequest>()) } returns
                Response(BaseItemDtoQueryResult(emptyList(), 17, 0), 200, headers)
            val expected = if (BuildConfig.KID_PROFILES_ENABLED) 18 else 17
            assertEquals(expected, GetItemsRequestHandler.countBeforeLetter(api, GetItemsRequest(), 'R'))
        }
}
