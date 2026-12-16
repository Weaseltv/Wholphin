package com.github.damontecres.wholphin.leanback.widget.card

import android.app.Application
import androidx.recyclerview.widget.RecyclerView
import com.github.damontecres.wholphin.ui.detail.CardGridItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class CardGridAdapterTest {
    private data class Title(
        override val gridId: String,
    ) : CardGridItem {
        override val playable = true
        override val sortName = gridId
    }

    private val all = List(30) { Title("Title $it") }
    private val filtered = all.take(8) + all.drop(12)
    private val adapter = CardGridAdapter(cardPresenter<Title, GridCardView>(::GridCardView) { _, _, _, _ -> })

    private fun observedChanges(): MutableList<String> {
        val events = mutableListOf<String>()
        adapter.registerAdapterDataObserver(
            object : RecyclerView.AdapterDataObserver() {
                override fun onChanged() {
                    events += "reset"
                }

                override fun onItemRangeChanged(
                    positionStart: Int,
                    itemCount: Int,
                ) {
                    events += "change $positionStart $itemCount"
                }

                override fun onItemRangeRemoved(
                    positionStart: Int,
                    itemCount: Int,
                ) {
                    events += "remove $positionStart $itemCount"
                }

                override fun onItemRangeInserted(
                    positionStart: Int,
                    itemCount: Int,
                ) {
                    events += "insert $positionStart $itemCount"
                }
            },
        )
        return events
    }

    @Test
    fun narrowingAndRestoringKeepThePrefixAndRefreshTheChangedPositions() {
        adapter.setItems(all)
        val events = observedChanges()
        assertTrue(adapter.replaceAfterPrefix(filtered, selected = 7))
        assertEquals(listOf("change 8 18", "remove 26 4"), events)
        assertEquals(26, adapter.itemCount)
        assertSame(all[12], adapter.itemAt(8))
        assertNull(adapter.itemAt(26))

        events.clear()
        assertTrue(adapter.replaceAfterPrefix(all, selected = 7))
        assertEquals(listOf("change 8 18", "insert 26 4"), events)
        assertEquals(30, adapter.itemCount)
        assertSame(all[8], adapter.itemAt(8))
        assertSame(all.last(), adapter.itemAt(29))
    }

    @Test
    fun aToolbarSelectionAtTheTopCanChangeEveryTitleWithoutResettingTheAdapter() {
        val movies = all.take(22)
        val shows = all.drop(22)
        adapter.setItems(movies)
        val events = observedChanges()
        assertFalse(adapter.replaceAfterPrefix(shows, selected = 0))
        assertFalse(adapter.replaceAfterPrefix(shows, selected = 1, rebindTop = true))
        assertFalse(adapter.replaceAfterPrefix(emptyList(), selected = 0, rebindTop = true))
        assertFalse(adapter.replaceAfterPrefix(listOf(null), selected = 0, rebindTop = true))
        assertTrue(events.isEmpty())
        assertTrue(adapter.replaceAfterPrefix(shows, selected = 0, rebindTop = true))
        assertEquals(listOf("change 0 8", "remove 8 14"), events)
        assertSame(shows[0], adapter.itemAt(0))
        assertNull(adapter.itemAt(8))
        events.clear()
        assertTrue(adapter.replaceAfterPrefix(all, selected = 0, rebindTop = true))
        assertEquals(listOf("change 0 8", "insert 8 22"), events)
        assertSame(all[0], adapter.itemAt(0))
        assertSame(all.last(), adapter.itemAt(29))
    }

    @Test
    fun theRestOfAPartialListInsertsOnlyAfterTheSameObjects() {
        val start = all.take(8)
        adapter.setItems(start)
        val events = observedChanges()
        assertFalse(adapter.append(all.take(8)))
        assertFalse(adapter.append(all.take(4)))
        // Equal copies or another order are a different list: the grid resets for those
        assertFalse(adapter.append(listOf(all[0].copy()) + all.drop(1)))
        assertFalse(adapter.append(all.drop(1)))
        assertTrue(events.isEmpty())
        assertSame(start, adapter.items)

        assertTrue(adapter.append(all))
        assertEquals(listOf("insert 8 22"), events)
        assertEquals(30, adapter.itemCount)
        assertSame(all[7], adapter.itemAt(7))
        assertSame(all[8], adapter.itemAt(8))
        assertSame(all.last(), adapter.itemAt(29))
    }

    @Test
    fun droppedOrMovedSelectionAndReplacedObjectsLeaveTheOriginalListForFocusRestoration() {
        adapter.setItems(all)
        assertFalse(adapter.replaceAfterPrefix(filtered, selected = 29))
        assertFalse(adapter.replaceAfterPrefix(filtered, selected = 14))
        val refreshed = filtered.toMutableList().apply { this[1] = this[1].copy() }
        assertFalse(adapter.replaceAfterPrefix(refreshed, selected = 7))
        assertSame(all, adapter.items)
    }
}
