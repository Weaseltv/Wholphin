package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.LibraryDisplayInfoDao
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.LibraryDisplayInfo
import com.github.damontecres.wholphin.util.WholphinDispatchers
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryDisplayInfoCacheTest {
    private val originalIo = WholphinDispatchers.IO
    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val dao = mockk<LibraryDisplayInfoDao>(relaxed = true)
    private lateinit var cache: LibraryDisplayInfoCache

    private val user = JellyfinUser(rowId = 7, id = UUID.randomUUID(), name = "Alex", serverId = UUID.randomUUID(), accessToken = "tok")
    private val infoA = LibraryDisplayInfo(user.rowId, "movies", ItemSortBy.SORT_NAME, SortOrder.ASCENDING, GetItemsFilter(), null)
    private val infoB = infoA.copy(sort = ItemSortBy.DATE_CREATED, direction = SortOrder.DESCENDING)

    @Before
    fun setUp() {
        WholphinDispatchers.IO = dispatcher
        cache = LibraryDisplayInfoCache(dao, scope)
    }

    @After
    fun tearDown() {
        WholphinDispatchers.IO = originalIo
    }

    @Test
    fun getItemPopulatesCacheAndAvoidsRepeatDaoReads() =
        scope.runTest {
            every { dao.getItem(user.rowId, "movies") } returns infoA

            assertNull(cache.getCached(user.rowId, "movies"))
            assertEquals(infoA, cache.getItem(user, "movies"))
            assertEquals(infoA, cache.getCached(user.rowId, "movies"))
            assertEquals(infoA, cache.getItem(user, "movies"))

            verify(exactly = 1) { dao.getItem(user.rowId, "movies") }
        }

    @Test
    fun saveItemDebouncedUpdatesMemorySynchronouslyAndCoalescesRoomWrites() =
        scope.runTest {
            cache.saveItemDebounced(infoA)
            assertEquals(infoA, cache.getCached(user.rowId, "movies"))

            advanceTimeBy(150)
            runCurrent()
            verify(exactly = 0) { dao.saveItem(any()) }

            cache.saveItemDebounced(infoB)
            assertEquals(infoB, cache.getCached(user.rowId, "movies"))

            advanceTimeBy(250)
            runCurrent()
            verify(exactly = 0) { dao.saveItem(any()) }

            advanceTimeBy(100)
            runCurrent()
            verify(exactly = 1) { dao.saveItem(infoB) }
        }

    @Test
    fun flushPersistsPendingWritesImmediatelyAndClearEvictsAll() =
        scope.runTest {
            cache.saveItemDebounced(infoA)
            cache.flush()
            verify(exactly = 1) { dao.saveItem(infoA) }

            cache.clear()
            assertNull(cache.getCached(user.rowId, "movies"))
        }
}
