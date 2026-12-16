package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowViewOptions
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.services.SavedHome.SavedRow
import com.github.damontecres.wholphin.ui.main.settings.Library
import com.github.damontecres.wholphin.ui.util.StringProvider
import com.github.damontecres.wholphin.ui.util.StringStringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import io.mockk.mockk
import kotlinx.serialization.Contextual
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.util.UUID

/**
 * Paired desktop JVM samples, starting at in-memory bytes and ending at rows ready to show.
 * Excludes disk, app startup, layout and network. Report samples without asserting a speedup.
 */
class SavedHomeDecodeExperimentTest {
    private val json = Json { ignoreUnknownKeys = true }

    // Reproduce the previous preview's full JSON scan here only.
    @Serializable
    private class Previous(
        val serverId: String,
        val userId: String,
        val profileRowId: Int,
        val layout: String,
        val savedAt: Long,
        val libraries: List<Library>,
        val rows: List<@Contextual SavedRow>,
    )

    @Serializable
    private class ItemStub

    @Serializable
    private class RowStub(
        val title: StringProvider,
        val items: List<ItemStub>,
    )

    private class Scanner : KSerializer<SavedRow> by SavedRow.serializer() {
        private var populated = 0

        override fun deserialize(decoder: Decoder): SavedRow {
            if (populated < SavedHome.OPENING_ROWS) {
                val row = SavedRow.serializer().deserialize(decoder)
                if (!row.pending && row.items.isNotEmpty()) populated++
                return row
            }
            val row = RowStub.serializer().deserialize(decoder)
            require(row.items.size <= SavedHome.MAX_ITEMS_PER_ROW)
            return SavedRow(row.title, emptyList(), HomeRowViewOptions(), null, false, pending = true)
        }
    }

    private fun row(index: Int) =
        SavedRow(
            title = StringStringProvider("Row $index"),
            items =
                List(25) { column ->
                    val id = UUID(1L, (index * 25 + column).toLong())
                    val date = LocalDateTime.of(2025, index + 1, column + 1, 11, 35)
                    SavedHome.SavedItem(
                        BaseItem(
                            BaseItemDto(
                                id = id,
                                type = BaseItemKind.MOVIE,
                                name = "Title $index $column",
                                overview = "Synthetic movie overview. ".repeat(12),
                                imageTags = mapOf(ImageType.PRIMARY to id.toString(), ImageType.LOGO to "a".repeat(32)),
                                backdropImageTags = listOf("b".repeat(32), "c".repeat(32)),
                                dateCreated = date,
                                premiereDate = date.minusYears(3),
                                productionYear = date.year - 3,
                                officialRating = "PG-13",
                                userData =
                                    UserItemDataDto(
                                        itemId = id,
                                        key = id.toString(),
                                        playbackPositionTicks = column * 1_000_000L,
                                        lastPlayedDate = date.plusDays(5),
                                        playCount = column % 3,
                                        played = column % 3 != 0,
                                        isFavorite = column % 4 == 0,
                                    ),
                            ),
                        ),
                        libraryId = if (index % 3 == 0) UUID(0L, 42L).toString() else null,
                    )
                },
            viewOptions = HomeRowViewOptions(),
            rowType = null,
            showViewMore = true,
        )

    private class Sample(
        val opening: Long,
        val tail: Long,
    ) {
        val total get() = opening + tail
    }

    @Test
    fun compare_saved_home_decode() {
        val user = JellyfinUser(rowId = 3, id = UUID(0L, 2L), name = "Test", serverId = UUID(0L, 1L), accessToken = "test")
        val snapshot =
            SavedHome.Saved(
                serverId = user.serverId.toString(),
                userId = user.id.toString(),
                profileRowId = user.rowId,
                layout = "a".repeat(64),
                savedAt = 1_000_000L,
                libraries = emptyList(),
                rows = List(8, ::row),
            )
        val store = SavedHome(mockk(), mockk()).also { it.clock = { snapshot.savedAt } }
        val expected = snapshot.rows.map { it.toRow() }
        val legacy = json.encodeToString(snapshot).encodeToByteArray()
        val partitioned = SavedHome.encode(snapshot)

        fun full(): Long {
            val start = System.nanoTime()
            val complete = json.decodeFromString<SavedHome.Saved>(legacy.decodeToString()).rows.map { it.toRow() }
            val elapsed = System.nanoTime() - start
            assertEquals(expected, complete)
            return elapsed
        }

        fun before(): Sample {
            val start = System.nanoTime()
            val text = legacy.decodeToString()
            val parser =
                Json(json) {
                    serializersModule = SerializersModule { contextual(SavedRow::class, Scanner()) }
                }
            val first = parser.decodeFromString<Previous>(text).rows.map { it.toRow() }
            val split = System.nanoTime()
            val complete = json.decodeFromString<SavedHome.Saved>(text).rows.map { it.toRow() }
            val end = System.nanoTime()
            assertEquals(expected.size, first.size)
            assertEquals(expected.take(SavedHome.OPENING_ROWS), first.take(SavedHome.OPENING_ROWS))
            assertTrue(first.drop(SavedHome.OPENING_ROWS).all { it is HomeRowLoadingState.Pending })
            assertEquals(expected, complete)
            return Sample(split - start, end - split)
        }

        fun after(): Sample {
            val start = System.nanoTime()
            val preview = SavedHome.decode(partitioned, preview = true)
            val first = requireNotNull(store.matchingRows(preview, user, snapshot.layout, expected.size))
            val split = System.nanoTime()
            val complete = store.remainingRows(preview, user, snapshot.layout, expected.size)
            val end = System.nanoTime()
            assertEquals(expected.size, first.size)
            assertEquals(expected.take(SavedHome.OPENING_ROWS), first.take(SavedHome.OPENING_ROWS))
            assertTrue(first.drop(SavedHome.OPENING_ROWS).all { it is HomeRowLoadingState.Pending })
            assertEquals(expected, complete)
            return Sample(split - start, end - split)
        }

        repeat(4) {
            full()
            before()
            after()
        }
        println("home_decode_bytes legacy=${legacy.size} partitioned=${partitioned.size}")
        repeat(12) { iteration ->
            val legacyFull = full()
            val oldFirst = iteration % 2 == 0
            val a = if (oldFirst) before() else after()
            val b = if (oldFirst) after() else before()
            val old = if (oldFirst) a else b
            val new = if (oldFirst) b else a
            println(
                "home_decode_ns pair=$iteration old_first=$oldFirst full=$legacyFull " +
                    "before_open=${old.opening} before_remaining=${old.tail} before_total=${old.total} " +
                    "after_open=${new.opening} after_tail=${new.tail} after_total=${new.total}",
            )
        }
    }
}
