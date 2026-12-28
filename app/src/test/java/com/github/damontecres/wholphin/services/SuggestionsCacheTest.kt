package com.github.damontecres.wholphin.services

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID
import kotlin.io.path.createTempDirectory

class SuggestionsCacheTest {
    private val tempDir = createTempDirectory("suggestions-cache-test").toFile()

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun testCacheWithTempDir(): SuggestionsCache {
        val mockContext = mockk<Context>(relaxed = true)
        every { mockContext.cacheDir } returns tempDir
        return SuggestionsCache(mockContext)
    }

    @Test
    fun `an empty suggestion list is distinct from a cache miss even after restart`() =
        runTest {
            val cache = testCacheWithTempDir()
            val user = UUID.randomUUID()
            val library = UUID.randomUUID()
            assertNull(cache.get(user, library, BaseItemKind.MOVIE))
            cache.put(user, library, BaseItemKind.MOVIE, emptyList())
            assertEquals(emptyList<UUID>(), cache.get(user, library, BaseItemKind.MOVIE)?.ids)
            assertEquals(emptyList<UUID>(), testCacheWithTempDir().get(user, library, BaseItemKind.MOVIE)?.ids)
        }

    @Test
    fun `switching user, library or item type isolates ordered suggestions in memory and on disk`() =
        runTest {
            val user = UUID.randomUUID()
            val otherUser = UUID.randomUUID()
            val library = UUID.randomUUID()
            val otherLibrary = UUID.randomUUID()
            val movies = listOf(UUID.randomUUID(), UUID.randomUUID())
            val series = listOf(UUID.randomUUID())
            val elsewhere = listOf(UUID.randomUUID())
            val otherMovies = listOf(UUID.randomUUID())

            val cache = testCacheWithTempDir()
            cache.put(user, library, BaseItemKind.MOVIE, movies)
            cache.put(user, library, BaseItemKind.SERIES, series)
            cache.put(user, otherLibrary, BaseItemKind.MOVIE, elsewhere)
            cache.put(otherUser, library, BaseItemKind.MOVIE, otherMovies)

            for (reader in listOf(cache, testCacheWithTempDir())) {
                assertEquals(movies, reader.get(user, library, BaseItemKind.MOVIE)?.ids)
                assertEquals(series, reader.get(user, library, BaseItemKind.SERIES)?.ids)
                assertEquals(elsewhere, reader.get(user, otherLibrary, BaseItemKind.MOVIE)?.ids)
                assertEquals(otherMovies, reader.get(otherUser, library, BaseItemKind.MOVIE)?.ids)
                assertNull(reader.get(otherUser, library, BaseItemKind.SERIES))
            }
        }
}
