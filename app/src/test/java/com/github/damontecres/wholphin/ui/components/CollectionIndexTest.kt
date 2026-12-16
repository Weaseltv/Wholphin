package com.github.damontecres.wholphin.ui.components

import com.github.damontecres.wholphin.services.CollectionGroups
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.UUID

class CollectionIndexTest {
    private fun collection(
        name: String,
        group: String?,
    ) = BaseItemDto(
        id = UUID.randomUUID(),
        type = BaseItemKind.BOX_SET,
        name = name,
        tags = listOfNotNull("Internal", group?.let(CollectionGroups::tag)),
        childCount = 42,
    )

    private val sport = collection("Z", "Sports")
    private val sport2 = collection("A", "Sports")
    private val chart = collection("Chart", "Charts & Awards")
    private val data = listOf(sport, chart, sport2)

    private fun build(
        items: List<BaseItemDto>,
        previous: CollectionIndex? = null,
    ) = CollectionIndex.build(CollectionGroups.buckets(items), false, previous)

    @Test
    fun approvedGroupsThenExtraGroupsThenUntaggedKeepServerSort() {
        val all = listOf(collection("Other", null), collection("New", "Zed")) + data + collection("Alpha", "Alpha")
        val index = build(all)
        assertEquals(listOf("Charts & Awards", "Sports", "Alpha", "Zed"), index.titles)
        assertEquals(listOf("Chart", "Z", "A", "Alpha", "New", "Other"), index.cards.map { it.name })
        assertEquals(CollectionGroups.buckets(all, false).values.flatten(), CollectionGroups.inGroupOrder(all))
        assertEquals(listOf("Z", "A"), index.shown("Sports").map { it.name })
        assertSame(index.shown("Sports"), index.shown("Sports"))
        assertEquals(
            42,
            index.cards
                .first()
                .data.childCount,
        )
        assertEquals(0, index.shown("Removed").size)
        assertEquals(emptyList<String>(), build(emptyList()).titles)
    }

    @Test
    fun secondaryTagsKeepMembershipWithoutDuplicatingCardsInAll() {
        val chartAndSport = chart.copy(tags = chart.tags.orEmpty() + List(2) { CollectionGroups.tag("Sports") })
        val index = build(listOf(sport, chartAndSport, sport2))
        assertEquals(listOf("Chart", "Z", "A"), index.cards.map { it.name })
        assertEquals(listOf("Chart"), index.shown("Charts & Awards").map { it.name })
        assertEquals(listOf("Chart", "Z", "A"), index.shown("Sports").map { it.name })
        assertSame(index.shown("Sports"), index.shown("Sports"))
    }

    @Test
    fun marksReplaceOnlyChangedCardsAndFollowIdsAcrossRefresh() {
        val before = build(data)
        val marks =
            mapOf(
                sport.id to
                    UserItemDataDto(
                        playbackPositionTicks = 0,
                        playCount = 0,
                        isFavorite = true,
                        played = false,
                        key = "key",
                        itemId = sport.id,
                    ),
            )
        val after = before.withMarks(marks)
        assertSame(before.cards.first(), after.cards.first())
        assertNotSame(before.cards[1], after.cards[1])
        assertSame(after, after.withMarks(marks))
        assertSame(after, build(data, after))
        val moved = build(listOf(sport2, sport), after)
        assertSame(after.cards[1], moved.shown("Sports").last())
        assertEquals(
            true,
            moved.cards
                .last()
                .data.userData
                ?.isFavorite,
        )
    }

    /** The first query has no title counts: the status pass brings them, and a refresh keeps the known ones. */
    @Test
    fun statusPassFillsCountsWithoutRegroupingAndRefreshKeepsThem() {
        val lean = data.map { it.copy(childCount = null) }
        val before = build(lean)
        assertEquals(listOf(null, null, null), before.cards.map { it.data.childCount })
        assertEquals(null, before.cards.first().countBadge)

        val after = before.withStatus(emptyMap(), mapOf(chart.id to 7, sport.id to 3))
        assertSame(before.cards.last(), after.cards.last())
        assertEquals(listOf(7, 3, null), after.cards.map { it.data.childCount })
        assertEquals(7, after.cards.first().countBadge)
        assertEquals(before.titles, after.titles)
        assertSame(after, after.withStatus(emptyMap(), mapOf(chart.id to 7)))
        assertEquals(true, before.sameQuery(after))

        // The next open's lean reply keeps the counts and cards it already shows
        assertSame(after, build(lean, after))
        // A count from the server replaces a known one; a missing count keeps it
        val recount = after.withStatus(emptyMap(), mapOf(sport.id to 4))
        assertEquals(listOf(7, 4, null), recount.cards.map { it.data.childCount })
        assertSame(after.cards.first(), recount.cards.first())

        // Marks and counts arrive together without touching other cards
        val mark =
            UserItemDataDto(
                playbackPositionTicks = 0,
                playCount = 1,
                isFavorite = false,
                played = true,
                key = "key",
                itemId = sport2.id,
            )
        val both = before.withStatus(mapOf(sport2.id to mark), mapOf(sport2.id to 9))
        assertEquals(
            true,
            both.cards
                .last()
                .data.userData
                ?.played,
        )
        assertEquals(
            9,
            both.cards
                .last()
                .data.childCount,
        )
        assertSame(before.cards.first(), both.cards.first())
    }

    @Test
    fun collectionDetailsBelongToEachStatusCopyAndMissingPermissionFailsClosed() {
        val before = build(listOf(sport.copy(childCount = null, canDelete = true)))
        val card = before.cards.single()
        assertEquals(emptyList<String>(), card.ui.quickDetailsText.parts)
        val after = before.withStatus(emptyMap(), mapOf(sport.id to 5), emptySet())
        assertEquals(false, after.cards.single().canDelete)
        assertEquals(5, after.cards.single().countBadge)
        assertEquals(
            listOf("5 items"),
            after.cards
                .single()
                .ui.quickDetailsText.parts,
        )
        assertEquals(emptyList<String>(), card.ui.quickDetailsText.parts)
    }

    @Test
    fun compareGroupingOnTheSameOrderedCatalogue() {
        val catalogue =
            List(2300) { i ->
                collection("Fixture $i", listOf("Sports", "Charts & Awards", null, "Studios", "Other", "Actors & Directors")[i % 6])
            }

        fun sample(optimized: Boolean): Long {
            val start = System.nanoTime()
            val grouped = CollectionGroups.buckets(catalogue, optimized)
            val elapsed = System.nanoTime() - start
            assertEquals(catalogue.size, grouped.values.sumOf { it.size })
            return elapsed
        }
        assertEquals(CollectionGroups.buckets(catalogue, false).values.flatten(), CollectionGroups.buckets(catalogue).values.flatten())
        repeat(4) {
            sample(false)
            sample(true)
        }
        repeat(10) { i ->
            val first = sample(i % 2 == 0)
            val second = sample(i % 2 != 0)
            val old = if (i % 2 == 0) second else first
            val new = if (i % 2 == 0) first else second
            println("collections_grouping pair=$i old_ns=$old new_ns=$new")
        }
    }

    @Test
    fun restoreByIdThenNearestOnRemoval() {
        val cards = build(data).cards
        assertEquals(2, collectionPosition(cards, sport2.id, 0))
        assertEquals(1, collectionPosition(cards, UUID.randomUUID(), 1))
        assertEquals(2, collectionPosition(cards, UUID.randomUUID(), 3))
        assertEquals(0, collectionPosition(emptyList(), sport.id, 3))
    }
}
