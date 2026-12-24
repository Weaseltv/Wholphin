package com.github.damontecres.wholphin.leanback.widget.card

import android.app.Application
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import androidx.recyclerview.widget.RecyclerView
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.preferences.AppThemeColors
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class CardGridInteractionTest {
    private val originalTheme = AppTheme.theme
    private val all =
        List(12) {
            BaseItem(BaseItemDto(id = UUID(0, it.toLong()), type = BaseItemKind.MOVIE, name = "Title $it"))
        }
    private val filtered = all.take(2) + all.drop(4)
    private val bound = mutableSetOf<Int>()
    private val clicks = mutableListOf<Pair<Int, BaseItem>>()
    private val callbacks = CardGridCallbacks<BaseItem>(onClick = { index, item -> clicks += index to item })
    private val style = PageStyle()
    private val presenter =
        cardPresenter<BaseItem, GridCardView>(::GridCardView) { card, item, position, width ->
            bound += position
            // Keep the real captions and focus surfaces without requesting artwork.
            card.bind(item, style, width, fillWidth = null)
        }
    private lateinit var toolbar: Button
    private lateinit var cards: CardGridView

    @Before
    fun setup() {
        AppTheme.update(AppThemeColors.WEASELTV)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Wholphin)
        toolbar = Button(activity).apply { text = "Filter" }
        cards = CardGridView(activity)
        activity.setContentView(
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(toolbar)
                // As in CollectionDetailsFragment, the grid fills the space below the controls.
                addView(cards, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            },
        )
        show(all)
    }

    @After
    fun cleanup() {
        AppTheme.update(originalTheme)
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))

    private fun show(items: List<BaseItem>) {
        bound.clear()
        cards.setCards(
            items,
            presenter,
            CardGridCallbacks(onClick = { index, item -> clicks += index to item }),
            retainPrefix = true,
            rebindTop = toolbar.isFocused,
        )
        settle()
    }

    /** The "n / total" footer while shown */
    private fun totals(): List<String> =
        cards.descendants
            .filterIsInstance<TextView>()
            .filter { it.isShown && TOTAL.matches(it.text) }
            .map { it.text.toString() }
            .toList()

    private fun adapterEvents(): MutableList<String> {
        val events = mutableListOf<String>()
        requireNotNull(cards.grid.adapter).registerAdapterDataObserver(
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

    private fun card(position: Int): GridCardView =
        requireNotNull(cards.grid.findViewHolderForAdapterPosition(position)) {
            "Missing card $position, grid=${cards.grid.width}x${cards.grid.height} " +
                "attached=${cards.grid.childCount} selected=${cards.grid.selectedPosition} bound=$bound"
        }.itemView as GridCardView

    private fun assertClickable(
        position: Int,
        expected: BaseItem,
    ) {
        val card = card(position)
        assertTrue(card.isAttachedToWindow && card.isShown)
        assertEquals(
            expected.name,
            card.caption.title.text
                .toString(),
        )
        assertEquals(expected.name, card.frame.contentDescription)
        assertSame(card.frame, cards.findFocus())
        assertEquals(position, cards.selectedIndex)
        assertEquals(position, cards.grid.selectedPosition)
        clicks.clear()
        assertTrue(card.frame.performClick())
        assertEquals(position, clicks.single().first)
        assertSame(expected, clicks.single().second)
    }

    @Test
    fun narrowingAndRestoringFromToolbarKeepTheSelectedCardAndRefreshTheNextTitle() {
        val selected = card(1)
        for (items in listOf(filtered, all)) {
            assertTrue(selected.frame.requestFocus())
            assertTrue(toolbar.requestFocus())
            settle()
            show(items)

            assertTrue(toolbar.isFocused)
            assertSame(selected, card(1))
            assertTrue(selected.isAttachedToWindow)
            assertFalse(bound.any { it < 2 })
            assertTrue(cards.grid.requestFocus())
            assertClickable(1, all[1])
            assertTrue(card(2).frame.requestFocus())
            assertClickable(2, items[2])
        }
    }

    @Test
    fun toolbarChangesFromMoviesToShowsToAllBindTheRightTitlesAndClicksAtTheTop() {
        val shows =
            List(16) {
                BaseItem(BaseItemDto(id = UUID(1, it.toLong()), type = BaseItemKind.SERIES, name = "Show $it"))
            }
        val movies =
            all +
                List(25) {
                    BaseItem(BaseItemDto(id = UUID(2, it.toLong()), type = BaseItemKind.MOVIE, name = "Film $it"))
                }
        val titles = movies + shows
        show(titles)
        var resets = 0
        requireNotNull(cards.grid.adapter).registerAdapterDataObserver(
            object : RecyclerView.AdapterDataObserver() {
                override fun onChanged() {
                    resets++
                }
            },
        )
        for (items in listOf(movies, shows, titles)) {
            assertTrue(card(0).frame.requestFocus())
            assertTrue(toolbar.requestFocus())
            settle()
            show(items)
            assertTrue(toolbar.isFocused)
            assertEquals(0, resets)
            assertEquals(
                items[0].name,
                card(0)
                    .caption.title.text
                    .toString(),
            )
            assertEquals(
                items[1].name,
                card(1)
                    .caption.title.text
                    .toString(),
            )
            assertTrue(cards.descendants.filterIsInstance<TextView>().any { it.text == "1 / ${items.size}" })
            assertTrue(cards.grid.requestFocus(View.FOCUS_DOWN))
            assertClickable(0, items[0])
            assertTrue(card(1).frame.requestFocus())
            assertClickable(1, items[1])
        }
        // Move into rows that were outside the previous 16-item list.
        for (index in listOf(7, 13, 19, 25)) {
            assertTrue(cards.previewGridKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
            settle()
            assertClickable(index, titles[index])
        }
    }

    @Test
    fun statusOnlyUpdateOverMaxChangedRebindsAttachedWithoutResetting() {
        val initial =
            List(120) {
                BaseItem(BaseItemDto(id = UUID(5, it.toLong()), type = BaseItemKind.MOVIE, name = "Movie $it"))
            }
        show(initial)
        assertTrue(card(2).frame.requestFocus())
        settle()
        var resets = 0
        requireNotNull(cards.grid.adapter).registerAdapterDataObserver(
            object : RecyclerView.AdapterDataObserver() {
                override fun onChanged() {
                    resets++
                }
            },
        )
        val updated =
            initial.mapIndexed { index, item ->
                item.copy(data = item.data.copy(name = "Watched $index"))
            }
        show(updated)
        assertEquals(0, resets)
        assertClickable(2, updated[2])
        assertEquals(
            "Watched 0",
            card(0)
                .caption.title.text
                .toString(),
        )
    }

    @Test
    fun equalSizeFiltersCanReplaceEveryTitleFromTheToolbarWithoutResetting() {
        val movies =
            List(96) {
                BaseItem(BaseItemDto(id = UUID(0, it.toLong()), type = BaseItemKind.MOVIE, name = "Film $it"))
            }
        val shows =
            List(96) {
                BaseItem(BaseItemDto(id = UUID(1, it.toLong()), type = BaseItemKind.SERIES, name = "Series $it"))
            }
        show(movies)
        assertTrue(card(0).frame.requestFocus())
        assertTrue(toolbar.requestFocus())
        settle()
        var reset = false
        requireNotNull(cards.grid.adapter).registerAdapterDataObserver(
            object : RecyclerView.AdapterDataObserver() {
                override fun onChanged() {
                    reset = true
                }
            },
        )
        show(shows)
        assertFalse(reset)
        assertTrue(toolbar.isFocused)
        assertTrue(cards.grid.requestFocus(View.FOCUS_DOWN))
        assertClickable(0, shows[0])
        assertEquals(
            "Series 1",
            card(1)
                .caption.title.text
                .toString(),
        )
    }

    @Test
    fun sizeChangeWhileFocusedFollowsTheSelectedTitleToItsNewPosition() {
        assertTrue(card(2).frame.requestFocus())
        settle()
        show(all.drop(1))
        assertClickable(1, all[2])
    }

    @Test
    fun replacingTheFirstTitleFromTheToolbarMakesTheNewFirstCardClickable() {
        assertTrue(card(0).frame.requestFocus())
        assertTrue(toolbar.requestFocus())
        settle()
        show(all.drop(1))
        assertTrue(toolbar.isFocused)
        assertTrue(cards.grid.requestFocus())
        assertClickable(0, all[1])
    }

    @Test
    fun aPartialStartHidesTheTotalAndLettersThenItsRestOnlyInsertsTheNewCards() {
        val letters = CardGridConfig(showLetterButtons = true)
        cards.setCards(all.take(6), presenter, callbacks, config = letters, partial = true)
        settle()
        val selected = card(2)
        assertTrue(selected.frame.requestFocus())
        settle()
        assertTrue(totals().isEmpty())
        assertEquals(View.GONE, cards.alphabet.visibility)
        val letter = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_T)
        assertFalse(cards.dispatchKeyEvent(letter))
        // DOWN stops at the end of what is shown
        assertTrue(cards.previewGridKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
        settle()
        assertClickable(2, all[2])

        val events = adapterEvents()
        cards.setCards(all, presenter, callbacks, config = letters)
        settle()
        assertEquals(listOf("insert 6 6"), events)
        assertSame(selected, card(2))
        assertClickable(2, all[2])
        assertEquals(listOf("3 / 12"), totals())
        assertEquals(View.VISIBLE, cards.alphabet.visibility)
        assertTrue(cards.dispatchKeyEvent(letter))
        assertTrue(cards.previewGridKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
        settle()
        assertClickable(8, all[8])
    }

    @Test
    fun theRestWithARedrawnCardKeepsTheOthersAndFocus() {
        cards.setCards(all.take(6), presenter, callbacks, partial = true)
        settle()
        val selected = card(2)
        assertTrue(selected.frame.requestFocus())
        settle()
        val events = adapterEvents()
        val updated = all[0].copy(data = all[0].data.copy(name = "Updated"))
        cards.setCards(listOf(updated) + all.drop(1), presenter, callbacks)
        settle()
        assertEquals(listOf("insert 6 6", "change 0 1"), events)
        assertSame(selected, card(2))
        assertClickable(2, all[2])
        assertEquals("Updated", card(0).frame.contentDescription)
    }

    @Test
    fun aStatusUpdateBeforeThePendingAppendUsesTheNewestCardsAfterScrolling() {
        cards.setCards(all.take(6), presenter, callbacks, partial = true)
        settle()
        val adapter = requireNotNull(cards.grid.adapter)
        val events = adapterEvents()
        cards.grid.smoothScrollBy(0, 40)
        cards.setCards(all, presenter, callbacks)
        val updated = all[0].copy(data = all[0].data.copy(name = "Updated"))
        cards.setCards(listOf(updated) + all.drop(1), presenter, callbacks)
        assertTrue(events.isEmpty())
        assertEquals(6, adapter.itemCount)
        assertTrue(totals().isEmpty())
        cards.grid.stopScroll()
        settle()
        assertEquals(12, adapter.itemCount)
        assertEquals(listOf("1 / 12"), totals())
        assertTrue(card(0).frame.requestFocus())
        assertClickable(0, updated)
    }

    @Test
    fun theRestArrivingMidScrollWaitsForTheScrollToSettle() {
        cards.setCards(all.take(6), presenter, callbacks, partial = true)
        settle()
        val adapter = requireNotNull(cards.grid.adapter)
        val events = adapterEvents()
        cards.grid.smoothScrollBy(0, 40)
        assertEquals(RecyclerView.SCROLL_STATE_SETTLING, cards.grid.scrollState)
        cards.setCards(all, presenter, callbacks)
        assertTrue(events.isEmpty())
        assertEquals(6, adapter.itemCount)
        // Not a total of the six cards in the grid either
        assertTrue(totals().isEmpty())

        cards.grid.stopScroll()
        assertEquals(listOf("insert 6 6"), events)
        assertEquals(12, adapter.itemCount)
        assertEquals(listOf("1 / 12"), totals())
        settle()
        assertTrue(card(0).frame.requestFocus())
        assertTrue(cards.previewGridKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
        settle()
        assertClickable(6, all[6])
    }

    private companion object {
        val TOTAL = Regex("""\S+ / \d+""")
    }
}
