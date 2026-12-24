package com.github.damontecres.wholphin.util

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** [RequestPager.refreshLoaded]: a kept page asks quietly for changes made elsewhere */
class RequestPagerRefreshTest {
    /** A server whose list changes between requests */
    private class ChangingPager(
        scope: TestScope,
        var server: List<String>,
    ) : RequestPager<String>(scope, 2) {
        var onFetch: suspend () -> Unit = {}

        override suspend fun fetchPage(
            pageNumber: Int,
            includeTotalCount: Boolean,
        ): QueryResult<String> {
            val page = server.drop(pageNumber * pageSize).take(pageSize)
            val total = server.size
            onFetch()
            return QueryResult(page, total)
        }

        suspend fun shown(): List<String?> = (0 until size).map { getBlocking(it) }
    }

    @Test
    fun `a quiet check only changes a list that differs`() =
        runTest {
            val pager = ChangingPager(this, listOf("a", "b", "c")).also { it.init(0) }
            assertEquals(listOf("a", "b", "c"), pager.shown())
            val before = pager.changes.value
            assertEquals(true, pager.refreshLoaded())
            assertEquals(before, pager.changes.value)

            pager.server = listOf("new", "a", "b", "c", "d")
            assertEquals(true, pager.refreshLoaded())
            assertEquals(listOf("new", "a", "b", "c", "d"), pager.shown())

            pager.server = listOf("d")
            assertEquals(true, pager.refreshLoaded())
            assertEquals(listOf("d"), pager.shown())
        }

    @Test
    fun `a quiet check asks again when a page loads meanwhile`() =
        runTest {
            val pager = ChangingPager(this, listOf("a", "b", "c", "d")).also { it.init(0) }
            var once = true
            pager.onFetch = {
                if (once) {
                    once = false
                    pager.getBlocking(2)
                }
            }
            pager.server = listOf("x", "a", "c", "d")
            assertEquals(true, pager.refreshLoaded())
            assertEquals(listOf("x", "a", "c", "d"), pager.shown())
        }
}
