package com.github.damontecres.wholphin.services

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.imageApi
import org.jellyfin.sdk.api.operations.ImageApi
import org.jellyfin.sdk.model.api.ImageType
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.UUID

class ImageUrlServiceCacheTest {
    private var baseUrl = "http://server-a"
    private val imageApi = mockk<ImageApi>()
    private val api =
        mockk<ApiClient>(relaxed = true).also {
            every { it.baseUrl } answers { baseUrl }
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
            } answers { "$baseUrl/Items/${firstArg<UUID>()}/Images/${secondArg<ImageType>()}?tag=${arg<String?>(9)}" }
        }
    private val service = ImageUrlService(api)

    @Test
    fun repeatedCallsHitCacheAndServerSwitchClearsIt() {
        val id = UUID.randomUUID()
        val first = service.getItemImageUrl(id, ImageType.PRIMARY, fillWidth = 300, tag = "t1")
        val second = service.getItemImageUrl(id, ImageType.PRIMARY, fillWidth = 300, tag = "t1")
        assertEquals(first, second)
        verify(exactly = 1) {
            imageApi.getItemImageUrl(
                itemId = id,
                imageType = ImageType.PRIMARY,
                maxWidth = any(),
                maxHeight = any(),
                width = any(),
                height = any(),
                quality = any(),
                fillWidth = 300,
                fillHeight = any(),
                tag = "t1",
                format = any(),
                percentPlayed = any(),
                unplayedCount = any(),
                blur = any(),
                backgroundColor = any(),
                foregroundLayer = any(),
                imageIndex = any(),
            )
        }

        // Different tag misses cache
        val tagged = service.getItemImageUrl(id, ImageType.PRIMARY, fillWidth = 300, tag = "t2")
        assertEquals("http://server-a/Items/$id/Images/Primary?tag=t2", tagged)

        // Switching servers clears cache and rebuilds against new baseUrl
        baseUrl = "http://server-b"
        val switched = service.getItemImageUrl(id, ImageType.PRIMARY, fillWidth = 300, tag = "t1")
        assertEquals("http://server-b/Items/$id/Images/Primary?tag=t1", switched)
    }
}
