package com.github.damontecres.wholphin.util

import com.github.damontecres.wholphin.ui.DEFAULT_PAGE_SIZE
import com.google.common.cache.CacheBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.function.Predicate

/**
 * Handles paging for an API request. You must call [init] prior to use.
 *
 * Initially, items returned will be null, but requesting the items triggers API calls in the given [CoroutineScope].
 * Views observe [changes], which goes up whenever the size or a loaded page changes.
 *
 * Finally, items are cached allow for backward and forward scrolling.
 *
 * @param readAheadPages how many pages to load ahead, in the direction items are being read, before they are asked for.
 * For small pages, so fast scrolling doesn't run into empty cards.
 */
abstract class RequestPager<T>(
    protected val scope: CoroutineScope,
    val pageSize: Int = DEFAULT_PAGE_SIZE,
    cacheSize: Long = 8,
    private val readAheadPages: Int = 0,
) : AbstractList<T?>(),
    BlockingList<T?> {
    @Volatile private var totalCountState = -1

    @Volatile private var itemsState = ItemList<T>(0, pageSize, mapOf())
    private val _changes = MutableStateFlow(0)

    /**
     * Goes up every time the size or a loaded page changes: a View adapter collects it and refreshes.
     */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    protected var totalCount: Int
        get() = totalCountState
        set(value) {
            totalCountState = value
            _changes.update { it + 1 }
        }

    protected var items: ItemList<T>
        get() = itemsState
        set(value) {
            itemsState = value
            _changes.update { it + 1 }
        }
    protected val mutex = Mutex()

    @Volatile private var lastReadPage = -1

    /**
     * Kid content rules (contract section 10): set once a page came back filtered (shorter than the server's page).
     * Pages are still fetched by server page number, but each has its own length; positions are cumulative.
     */
    private var layout: PageLayout? = null
    protected val cachedPages =
        CacheBuilder
            .newBuilder()
            .maximumSize(cacheSize)
            .build<Int, MutableList<T>>()

    open suspend fun init(initialPosition: Int = 0): RequestPager<T> {
        if (totalCount < 0) {
            fetchPageBlocking(initialPosition, true)
        }
        return this
    }

    /** Read the already loaded page for a visible card without triggering an adjacent page fetch. */
    internal fun loadedPageAt(index: Int): List<T> = items.let { it.pages[it.pageOf(index)].orEmpty() }

    /** The position of the first already loaded item matching [predicate], without fetching anything; -1 if none does */
    internal fun loadedIndexOf(predicate: (T) -> Boolean): Int {
        val loaded = items
        for ((page, data) in loaded.pages) {
            val index = data.indexOfFirst(predicate)
            if (index >= 0) return loaded.startOf(page) + index
        }
        return -1
    }

    override operator fun get(index: Int): T? {
        if (index in 0..<totalCount) {
            val item = items[index]
            if (item == null) {
                fetchPage(index)
            }
            if (readAheadPages > 0) readAhead(index)
            return item
        } else {
            throw IndexOutOfBoundsException("$index of $totalCount")
        }
    }

    private fun readAhead(index: Int) {
        val list = items
        val page = list.pageOf(index)
        val last = lastReadPage
        if (page == last) return
        lastReadPage = page
        val step = if (page > last) 1 else -1
        val wanted =
            (1..readAheadPages)
                .map { page + it * step }
                .filter { it >= 0 && list.startOf(it) < totalCount && !cachedPages.asMap().containsKey(it) }
        if (wanted.isEmpty()) return
        scope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
            wanted.forEach { mutex.withLock { fetchPageNumberLocked(it, false) } }
        }
    }

    override suspend fun getBlocking(index: Int): T? {
        if (index in 0..<totalCount) {
            return when (val resolved = resolve(index)) {
                is Resolved.At -> resolved.item
                Resolved.Exhausted -> null
            }
        } else {
            throw IndexOutOfBoundsException("$index of $totalCount")
        }
    }

    /** Kid content rules: what a position holds once its page is loaded, or that the list ended before it */
    private sealed interface Resolved<out T> {
        data class At<T>(
            val item: T?,
        ) : Resolved<T>

        data object Exhausted : Resolved<Nothing>
    }

    /**
     * Loads pages until the one holding [index] is loaded. Kid content rules: a filtered page can come back shorter,
     * moving [index] into a later page; every fetch either loads that page or learns a page's real length, so this ends
     * after at most one fetch per server page (one fetch when pages are full). A position past the end of a list that
     * shrank meanwhile is [Resolved.Exhausted], never an unresolved null.
     */
    private suspend fun resolve(index: Int): Resolved<T> {
        var fetchesLeft = (layout?.pageCount ?: (totalCount / pageSize + 1)) + 2
        while (true) {
            if (index >= totalCount) return Resolved.Exhausted
            val item = items[index]
            if (item != null) return Resolved.At(item)
            // Loaded and still null: the page really has no item there (eg removed while scrolling)
            if (cachedPages.getIfPresent(items.pageOf(index)) != null) return Resolved.At(null)
            check(fetchesLeft-- > 0) { "Couldn't load position $index of $totalCount" }
            fetchPageBlocking(index, false)
        }
    }

    override suspend fun indexOfBlocking(predicate: Predicate<T?>): Int {
        init(0)
        // totalCount can shrink while filtered pages load, so it is read again on every step; each position is resolved
        // (its page loaded) before moving on
        var i = 0
        while (i < totalCount) {
            val resolved = resolve(i)
            if (resolved !is Resolved.At) break
            val currentItem = resolved.item
            if (currentItem != null && predicate.test(currentItem)) {
                return i
            }
            i++
        }
        return -1
    }

    override val size: Int
        get() = totalCount

    private fun fetchPage(position: Int): Job =
        scope.launch(ExceptionHandler() + WholphinDispatchers.IO) {
            fetchPageBlocking(position, false)
        }

    protected suspend fun fetchPageBlocking(
        position: Int,
        setTotalCount: Boolean,
    ) {
        mutex.withLock {
            fetchPageNumberLocked(items.pageOf(position), setTotalCount)
        }
    }

    /** Fetches the server page [pageNumber] (unless cached); the caller holds [mutex] */
    protected suspend fun fetchPageNumberLocked(
        pageNumber: Int,
        setTotalCount: Boolean,
    ) {
        if (cachedPages.getIfPresent(pageNumber) == null || setTotalCount) {
            if (DEBUG) Timber.v("fetchPage: $pageNumber")
            val result = fetchPage(pageNumber, setTotalCount)
            if (result.removed != null) {
                // Kid content rules: this page came back filtered, so pages have their own lengths from now on
                val pages = layout ?: PageLayout(pageSize).also { layout = it }
                if (result.totalCount != null && (setTotalCount || pages.serverTotal < 0)) {
                    pages.serverTotal = (result.totalCount + result.removed).coerceAtLeast(0)
                }
                pages.lengths[pageNumber] = result.items.size
                totalCount = pages.total()
            } else if (setTotalCount && result.totalCount != null) {
                totalCount = result.totalCount.coerceAtLeast(0)
            }
            cachedPages.put(pageNumber, result.items.toMutableList())
            items = ItemList(totalCount, pageSize, cachedPages.asMap(), layout?.offsets())
        }
    }

    /**
     * Asks the server again for the pages already loaded and, only if something differs, shows the new answer in place:
     * the same list, so a grid rebinds its cards without moving focus. Ordinary fixed-size pages only.
     *
     * @return whether the loaded pages now match the server
     */
    suspend fun refreshLoaded(): Boolean {
        repeat(REFRESH_ATTEMPTS) {
            if (layout != null || totalCount < 0) return false
            val before = _changes.value
            val loaded = cachedPages.asMap().keys.toSet()
            var total = totalCount
            val fresh = LinkedHashMap<Int, List<T>>()
            for (page in (loaded + 0).sorted()) {
                if (page > 0 && page * pageSize >= total) break
                val result = fetchPage(page, page == 0)
                if (result.removed != null) return false
                if (page == 0) total = result.totalCount?.coerceAtLeast(0) ?: return false
                fresh[page] = result.items
            }
            val done =
                mutex.withLock {
                    // A page loaded or a title changed here meanwhile: this answer may be older, so ask again
                    if (_changes.value != before || cachedPages.asMap().keys.toSet() != loaded) return@withLock false
                    if (total != totalCount || fresh.any { (page, data) -> page in loaded && cachedPages.getIfPresent(page) != data }) {
                        cachedPages.invalidateAll()
                        fresh.forEach { (page, data) -> cachedPages.put(page, data.toMutableList()) }
                        totalCount = total
                        items = ItemList(totalCount, pageSize, cachedPages.asMap(), null)
                    }
                    true
                }
            if (done) return true
        }
        return false
    }

    /** Copy loaded values around the last position. Only ordinary, fixed-size adult pages can be reused. */
    data class Window<T>(
        val total: Int,
        val pages: Map<Int, List<T>>,
    )

    fun window(position: Int): Window<T>? {
        if (layout != null || position !in 0 until totalCount) return null
        val page = position / pageSize
        val pages = cachedPages.asMap().filterKeys { it in (page - 1)..(page + 1) }.mapValues { it.value.toList() }
        return if (page in pages) Window(totalCount, pages) else null
    }

    fun restore(window: Window<T>) {
        check(totalCount < 0)
        window.pages.forEach { (index, data) -> cachedPages.put(index, data.toMutableList()) }
        totalCount = window.total
        items = ItemList(totalCount, pageSize, cachedPages.asMap(), null)
    }

    /**
     * Read the loaded pages again, each replacing the old one once it is here, so nothing shown goes blank. Without
     * [allPages], only the first of them.
     */
    suspend fun refresh(allPages: Boolean = false) {
        cachedPages.asMap().keys.toList().forEachIndexed { index, pageNum ->
            if (DEBUG) Timber.v("refresh: pageNum=%s", pageNum)
            mutex.withLock { fetchPageNumberLocked(pageNum, allPages || index == 0) }
        }
    }

    /**
     * Asks the server again for the loaded pages around [position], where the viewer is, and swaps them in only if
     * something changed, so an unchanged list isn't redrawn. Pages further away are dropped and load again when reached.
     * [position] is read again when the answer arrives: the viewer may have moved on, and what they see must stay.
     * Ordinary, fixed-size adult pages only.
     */
    suspend fun revalidate(position: () -> Int) {
        mutex.withLock {
            if (layout != null || totalCount < 0) return
            val near = loadedPagesAround(position())
            val fresh =
                coroutineScope {
                    near.mapIndexed { i, number -> async { number to fetchPage(number, i == 0) } }.awaitAll()
                }.toMutableList()
            if (fresh.any { (_, result) -> result.removed != null }) return
            val total =
                fresh
                    .first()
                    .second.totalCount
                    ?.coerceAtLeast(0) ?: totalCount
            val changed = total != totalCount || fresh.any { (number, result) -> cachedPages.getIfPresent(number) != result.items }
            if (changed) {
                for (number in loadedPagesAround(position()) - near.toSet()) {
                    if (number * pageSize < total) fresh += number to fetchPage(number, false)
                }
            }
            cachedPages.asMap().keys.retainAll(near.toSet() + loadedPagesAround(position()))
            if (changed) {
                fresh.forEach { (number, result) -> cachedPages.put(number, result.items.toMutableList()) }
                totalCount = total
                items = ItemList(totalCount, pageSize, cachedPages.asMap(), null)
            }
        }
    }

    /** The loaded pages within one of [position]'s, or that page itself if none is */
    private fun loadedPagesAround(position: Int): List<Int> {
        val page = position.coerceIn(0, (totalCount - 1).coerceAtLeast(0)) / pageSize
        return cachedPages
            .asMap()
            .keys
            .filter { it in (page - 1)..(page + 1) }
            .ifEmpty { listOf(page) }
    }

    protected abstract suspend fun fetchPage(
        pageNumber: Int,
        includeTotalCount: Boolean,
    ): QueryResult<T>

    companion object {
        internal const val DEBUG = false
        private const val REFRESH_ATTEMPTS = 3
    }

    /**
     * The server's page size and total, and the length of each page fetched so far once filtered; a page not fetched yet
     * counts as full until it is
     */
    private class PageLayout(
        val pageSize: Int,
    ) {
        var serverTotal: Int = -1
        val lengths = HashMap<Int, Int>()

        val pageCount: Int
            get() = if (serverTotal <= 0) (lengths.keys.maxOrNull()?.plus(1) ?: 0) else (serverTotal + pageSize - 1) / pageSize

        private fun lengthOf(page: Int): Int =
            lengths[page] ?: if (serverTotal < 0) pageSize else (serverTotal - page * pageSize).coerceIn(0, pageSize)

        fun total(): Int = (0 until pageCount).sumOf(::lengthOf)

        /** Where each page starts, plus the end of the last one */
        fun offsets(): IntArray {
            val count = pageCount
            val offsets = IntArray(count + 1)
            for (page in 0 until count) offsets[page + 1] = offsets[page] + lengthOf(page)
            return offsets
        }
    }

    class ItemList<T>(
        val size: Int,
        val pageSize: Int,
        val pages: Map<Int, List<T>>,
        /** Kid content rules: page start positions when pages have their own lengths, else null (all full) */
        private val offsets: IntArray? = null,
    ) {
        /** The server page holding [position] */
        fun pageOf(position: Int): Int {
            val offsets = offsets ?: return position / pageSize
            if (offsets.size < 2) return 0
            // The last page starting at or before position, skipping empty pages
            var low = 0
            var high = offsets.size - 2
            while (low < high) {
                val mid = (low + high + 1) / 2
                if (offsets[mid] <= position) low = mid else high = mid - 1
            }
            return low
        }

        fun withPages(pages: Map<Int, List<T>>): ItemList<T> = ItemList(size, pageSize, pages, offsets)

        /** The position of the first item of [page] */
        fun startOf(page: Int): Int = offsets?.let { if (page < it.size) it[page] else it.last() } ?: (page * pageSize)

        operator fun get(position: Int): T? {
            val page = pageOf(position)
            val data = pages[page]
            if (data != null) {
                val index = position - startOf(page)
                if (index in data.indices) {
                    return data[index]
                } else {
                    // This can happen when items are removed while scrolling
                    Timber.w(
                        "Index $index not in data: position=$position, data.size=${data.size}",
                    )
                    return null
                }
            } else {
                return null
            }
        }
    }
}

data class QueryResult<T>(
    val items: List<T>,
    val totalCount: Int?,
    /**
     * Kid content rules: how many entries the filter removed from this page (its [totalCount] is already lowered by as
     * many), or null if the page wasn't filtered
     */
    val removed: Int? = null,
)
