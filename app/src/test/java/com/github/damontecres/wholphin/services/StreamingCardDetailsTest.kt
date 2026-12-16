package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.ui.formatDateTime
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import java.time.LocalDateTime
import java.util.UUID
import kotlin.system.measureNanoTime

class StreamingCardDetailsTest {
    private fun title(index: Int): BaseItemDto {
        val date = LocalDateTime.of(2000 + index % 26, index % 12 + 1, index % 28 + 1, 12, 0)
        val id = UUID(1, index.toLong())
        return BaseItemDto(
            id = id,
            name = "Title $index",
            type = if (index < 1737) BaseItemKind.MOVIE else BaseItemKind.SERIES,
            productionYear = date.year,
            premiereDate = date,
            officialRating = "PG",
            userData =
                UserItemDataDto(
                    playbackPositionTicks = 0,
                    playCount = 0,
                    isFavorite = false,
                    played = false,
                    key = "synthetic",
                    itemId = id,
                    unplayedItemCount = 3,
                ),
        )
    }

    @Test
    fun openingAndOffscreenTitlesKeepBadgesAndDetailsAfterCopyAndSerialization() {
        val titles = (0..50).map(::title) + (1737..1780).map(::title)
        val cards = streamingCards(titles)
        assertEquals(titles.map { it.id }, cards.map { it.id })
        for ((index, card) in cards.withIndex()) {
            val data = titles[index]
            assertEquals(if (data.type == BaseItemKind.SERIES) "3" else null, card.episodeUnplayedCornerText)
            val before = Json.encodeToString(card)
            assertFalse("quickDetailsText" in before || "episodeUnplayedCornerText" in before)
            val details = card.ui
            assertEquals(formatDateTime(requireNotNull(data.premiereDate)), details.episodeCornerText)
            assertEquals(card.episodeUnplayedCornerText, details.episodeUnplayedCornerText)
            assertSame(details, card.ui)
            assertEquals(before, Json.encodeToString(card))
            assertEquals(details, Json.decodeFromString<BaseItem>(before).ui)
            val changed = card.copy(data = data.copy(officialRating = "G"))
            assertEquals("G", changed.ui.quickDetailsText.officialRating)
            assertEquals("PG", card.ui.quickDetailsText.officialRating)
        }
    }

    @Test
    fun comparePreparingEveryHeaderWithTheOpeningSet() {
        val titles = List(2296, ::title)

        fun sample(eager: Boolean): Long {
            lateinit var cards: List<BaseItem>
            val elapsed =
                measureNanoTime {
                    cards =
                        if (eager) {
                            titles.map { dto -> BaseItem(dto, true).also { it.ui } }
                        } else {
                            streamingCards(titles)
                        }
                }
            assertEquals(titles.size, cards.size)
            assertEquals(titles[1737].id, cards[1737].id)
            assertEquals("3", cards.last().episodeUnplayedCornerText)
            assertEquals(
                "PG",
                cards
                    .last()
                    .ui.quickDetailsText.officialRating,
            )
            return elapsed
        }
        repeat(18) { pair ->
            val eagerFirst = pair % 2 == 0
            val first = sample(eagerFirst)
            val second = sample(!eagerFirst)
            if (pair >= 8) {
                val eager = if (eagerFirst) first else second
                val opening = if (eagerFirst) second else first
                println("streaming_cards pair=${pair - 8} eager_ns=$eager opening_ns=$opening")
            }
        }
    }
}
