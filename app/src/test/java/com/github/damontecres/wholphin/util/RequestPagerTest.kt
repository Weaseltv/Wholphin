package com.github.damontecres.wholphin.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RequestPagerTest {
    /** A server list that can change, in pages of ten */
    private class FakePager(
        scope: CoroutineScope,
        var server: List<String>,
        readAheadPages: Int = 0,
        private val filtered: Boolean = false,
    ) : RequestPager<String>(scope, pageSize = 10, cacheSize = 19, readAheadPages = readAheadPages) {
        val fetched = mutableListOf<Int>()
        var onFetch: () -> Unit = {}

        override suspend fun fetchPage(
            pageNumber: Int,
            includeTotalCount: Boolean,
        ): QueryResult<String> {
            fetched.add(pageNumber)
            onFetch()
            val page = server.drop(pageNumber * pageSize).take(pageSize)
            // Like the server, which reports the page's length when it isn't asked to count
            return QueryResult(page, if (includeTotalCount) server.size else page.size, if (filtered) 0 else null)
        }
    }

    private fun titles(count: Int) = List(count) { "title $it" }

    private fun pagerTest(block: suspend TestScope.() -> Unit) =
        runTest {
            WholphinDispatchers.configure(StandardTestDispatcher(testScheduler))
            block()
        }

    @After
    fun tearDown() = WholphinDispatchers.reset()

    @Test
    fun `reading loads the next pages before they are reached`() =
        pagerTest {
            val pager = FakePager(this, titles(100), readAheadPages = 2).also { it.init() }
            assertEquals(listOf(0), pager.fetched)
            pager[0]
            pager[5]
            runCurrent()
            assertEquals(listOf(0, 1, 2), pager.fetched)
            assertEquals("title 10", pager[10])
            runCurrent()
            assertEquals(listOf(0, 1, 2, 3), pager.fetched)
        }

    @Test
    fun `reading backwards loads the pages before`() =
        pagerTest {
            val pager = FakePager(this, titles(100), readAheadPages = 2).also { it.init(95) }
            pager[95]
            runCurrent()
            assertEquals(listOf(9), pager.fetched)
            pager[85]
            runCurrent()
            assertEquals(setOf(9, 8, 7, 6), pager.fetched.toSet())
            assertEquals(4, pager.fetched.size)
        }

    @Test
    fun `without read ahead only the page asked for loads`() =
        pagerTest {
            val pager = FakePager(this, titles(100)).also { it.init() }
            pager[0]
            runCurrent()
            assertEquals(listOf(0), pager.fetched)
        }

    @Test
    fun `an unchanged list is checked without a redraw`() =
        pagerTest {
            val pager = FakePager(this, titles(100)).also { it.init() }
            val changes = pager.changes.value
            pager.revalidate { 3 }
            assertEquals(listOf(0, 0), pager.fetched)
            assertEquals(changes, pager.changes.value)
        }

    @Test
    fun `changed titles and a new total appear around the position and far pages load again`() =
        pagerTest {
            val pager = FakePager(this, titles(100)).also { it.init() }
            pager.getBlocking(12)
            pager.getBlocking(55)
            val changes = pager.changes.value
            pager.server = titles(101).toMutableList().also { it[12] = "title 12 watched" }
            pager.revalidate { 12 }
            assertTrue(pager.changes.value > changes)
            assertEquals(101, pager.size)
            assertEquals("title 1", pager[1])
            assertEquals("title 12 watched", pager[12])

            pager.fetched.clear()
            assertEquals("title 55", pager.getBlocking(55))
            assertEquals(listOf(5), pager.fetched)
        }

    @Test
    fun `the pages reached during the check stay loaded and up to date`() =
        pagerTest {
            val pager = FakePager(this, titles(100)).also { it.init() }
            pager.getBlocking(55)
            var position = 0
            pager.onFetch = { position = 55 }
            pager.revalidate { position }
            assertEquals("title 55", pager[55])

            position = 0
            pager.server = titles(100).toMutableList().also { it[55] = "title 55 watched" }
            pager.server = pager.server + "title 100"
            pager.revalidate { position }
            assertEquals(101, pager.size)
            assertEquals("title 55 watched", pager[55])
        }

    @Test
    fun `a filtered list is left alone`() =
        pagerTest {
            val pager = FakePager(this, titles(30), filtered = true).also { it.init() }
            pager.server = titles(30).map { "$it changed" }
            pager.revalidate { 0 }
            assertEquals(listOf(0), pager.fetched)
            assertEquals("title 0", pager[0])
        }
}
