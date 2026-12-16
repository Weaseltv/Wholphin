package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.model.BaseItem
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.util.UUID

/** Host JVM, one freshly written file. No cold-storage, device, network or UI latency claims. */
class StreamingSnapshotReadExperimentTest {
    private val json = Json { ignoreUnknownKeys = true }

    // Use the real private SavedSnapshot and its generated codec without changing production visibility.
    // Resolve reflection once. The timed section has one shared field access, never one per DTO.
    private val model = Class.forName(StreamingQuickListService::class.java.name + "\$SavedSnapshot")
    private val itemsField = model.getDeclaredField("items").apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private val codec: KSerializer<Any> =
        model.getDeclaredField("Companion").apply { isAccessible = true }.get(null).let { companion ->
            companion.javaClass
                .getDeclaredMethod("serializer")
                .apply { isAccessible = true }
                .invoke(companion) as KSerializer<Any>
        }

    private fun snapshot(items: List<BaseItemDto>): Any =
        model
            .getDeclaredConstructor(Long::class.java, List::class.java, String::class.java, Int::class.javaObjectType)
            .apply { isAccessible = true }
            .newInstance(1_796_000_000_000L, items, null, items.size)

    private fun title(i: Int): BaseItemDto {
        // Interleave exactly 559 series among 1,737 movies. Keep server order across both filters.
        val show = (i + 1) * 559 / 2296 != i * 559 / 2296
        val date = LocalDateTime.of(2026, 12, 1, 12, 0).minusDays(i.toLong())
        val id = UUID(0x75b31ca9d4de41faL, 100_000L + i)

        fun tag(salt: Long) = UUID(salt, id.leastSignificantBits).toString().replace("-", "")
        val poster = tag(11)
        val backdrop = tag(12)
        val played = i % 7 == 0
        val partial = !played && i % 5 == 0
        val name = if (i % 17 == 0) "El café de São Paulo • 東京 $i" else "The Last Lighthouse $i"
        return BaseItemDto(
            id = id,
            type = if (show) BaseItemKind.SERIES else BaseItemKind.MOVIE,
            name = name,
            sortName = name.removePrefix("The "),
            serverId = "a0dc9a48864f423382d89fff013bf213",
            overview =
                when (i % 31) {
                    0 -> {
                        null
                    }

                    1 -> {
                        ""
                    }

                    2 -> {
                        "A clue in \"the archives\".\nThe file marked C:\\cases\\$i contains an old photograph. 🎞"
                    }

                    else -> {
                        "A cartographer returns to the island to finish the atlas her family began in $i. " +
                            "When a lighthouse vanishes from the new map, an old friend asks her to cross the bay before dawn."
                    }
                },
            premiereDate = date.takeUnless { i % 29 == 0 },
            dateCreated = date.plusDays(30),
            productionYear = date.year,
            officialRating = if (show) "TV-14" else "PG-13",
            communityRating = (60 + i % 33) / 10f,
            criticRating = (50 + i % 50).toFloat().takeUnless { show },
            mediaSourceCount = if (show) null else 1 + i % 2,
            isFolder = show,
            canDelete = false,
            providerIds =
                when (i % 41) {
                    0 -> null
                    1 -> emptyMap()
                    2 -> mapOf("Imdb" to "tt${1010000 + i}")
                    else -> mapOf("Tmdb" to (11000 + i).toString(), "Imdb" to "tt${1010000 + i}", "Other" to "key/$i")
                },
            imageTags = if (i % 37 == 0) null else mapOf(ImageType.PRIMARY to poster, ImageType.LOGO to tag(13)),
            backdropImageTags = if (i % 37 == 0) emptyList() else listOf(backdrop),
            imageBlurHashes =
                if (i % 37 == 0) {
                    null
                } else {
                    mapOf(
                        ImageType.PRIMARY to mapOf(poster to "LEHV6nWB2yk8pyo0adR*.7kCMdnj"),
                        ImageType.BACKDROP to mapOf(backdrop to "LKO2?U%2Tw=w]~RBVZRi};RPxuwH"),
                    )
                },
            // Positive runTimeTicks would call Android Resources in BaseItem.buildUi on the plain JVM.
            userData =
                if (i % 43 == 0) {
                    null
                } else {
                    UserItemDataDto(
                        key = id.toString(),
                        itemId = id,
                        playbackPositionTicks = if (partial) 4_200_000_000L + i else 0L,
                        playedPercentage = if (partial) 13.5 else null,
                        playCount = if (played) 1 else 0,
                        played = played,
                        isFavorite = i % 11 == 0,
                        unplayedItemCount = if (show) (if (played) 0 else 1 + i % 83) else null,
                        lastPlayedDate = if (played || partial) date.plusDays(31) else null,
                    )
                },
        )
    }

    // A single bounded UTF-8 conversion. Size belongs to the opened file even across atomic rename.
    // Keep the existing reader for large files. A truncated or extended file fails the read.
    private fun readSized(file: File): String =
        file.inputStream().use { input ->
            val length = input.channel.size()
            if (length !in 1L..MAX_BYTES) return@use input.reader().readText()
            val bytes = ByteArray(length.toInt())
            DataInputStream(input).readFully(bytes)
            check(input.read() == -1)
            bytes.decodeToString()
        }

    private class Sample(
        val saved: Any,
        val cards: List<BaseItem>,
        val readUtf8: Long,
        val decode: Long,
        val wrap: Long,
    ) {
        fun raw(prefix: String) =
            "${prefix}_read_utf8_ns=$readUtf8 ${prefix}_json_ns=$decode ${prefix}_cards_ns=$wrap " +
                "${prefix}_total_ns=${readUtf8 + decode + wrap}"
    }

    private enum class Reader {
        TEXT,
        SIZED,
        STREAM,
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun sample(
        file: File,
        reader: Reader,
    ): Sample {
        val start = System.nanoTime()
        val text =
            when (reader) {
                Reader.TEXT -> file.readText()
                Reader.SIZED -> readSized(file)
                Reader.STREAM -> null
            }
        // The streaming decoder also reads the file. Its JSON stage includes all I/O.
        val loaded = if (text == null) start else System.nanoTime()
        val saved =
            if (text == null) {
                file.inputStream().buffered().use { json.decodeFromStream(codec, it) }
            } else {
                json.decodeFromString(codec, text)
            }
        val decoded = System.nanoTime()

        @Suppress("UNCHECKED_CAST")
        val cards = streamingCards(itemsField.get(saved) as List<BaseItemDto>)
        val ready = System.nanoTime()
        return Sample(saved, cards, loaded - start, decoded - loaded, ready - decoded)
    }

    private fun verify(
        expected: Any,
        items: List<BaseItemDto>,
        sample: Sample,
    ) {
        // Data class equality checks every snapshot and DTO field including provider maps and nulls.
        // Avoid dumping two multi-megabyte values on a failure.
        assertEquals(items.size, sample.cards.size)
        sample.cards.forEachIndexed { index, card ->
            val dto = items[index]
            assertEquals(dto, card.data)
            assertTrue(card.useSeriesForPrimary)
            val count = dto.userData?.unplayedItemCount
            assertEquals(count, card.countBadge)
            assertEquals(count?.takeIf { it > 0 }?.toString(), card.episodeUnplayedCornerText)
            assertEquals(dto.userData?.played == true, card.played)
            assertEquals(dto.userData?.isFavorite == true, card.favorite)
        }
        assertTrue("Snapshot metadata or ordered DTO list changed", expected == sample.saved)
    }

    @Test
    fun compareSnapshotReads() {
        assumeTrue("Opt in through scripts/test-navigation.sh", java.lang.Boolean.getBoolean("weaselplex.snapshotExperiment"))
        val items = List(2296, ::title)
        val expected = snapshot(items)
        val file = Files.createTempFile("streaming-snapshot-", ".json").toFile()
        try {
            file.writeText(json.encodeToString(codec, expected))
            val bytes = file.length()
            println("streaming_read_fixture items=${items.size} bytes=$bytes sized_limit=$MAX_BYTES streaming=${PerfFeatures.streaming}")
            check(bytes in 1L..MAX_BYTES) { "Fixture missed the sized path" }
            // Balance the execution positions. Retain the three lists only until validation.
            val orders =
                listOf(
                    listOf(Reader.TEXT, Reader.SIZED, Reader.STREAM),
                    listOf(Reader.SIZED, Reader.STREAM, Reader.TEXT),
                    listOf(Reader.STREAM, Reader.TEXT, Reader.SIZED),
                    listOf(Reader.STREAM, Reader.SIZED, Reader.TEXT),
                    listOf(Reader.TEXT, Reader.STREAM, Reader.SIZED),
                    listOf(Reader.SIZED, Reader.TEXT, Reader.STREAM),
                )
            repeat(18) { iteration ->
                val order = orders[iteration % orders.size]
                val samples = order.associateWith { sample(file, it) }
                samples.values.forEach { verify(expected, items, it) }
                if (iteration == 17) {
                    val cards = samples.getValue(Reader.TEXT).cards
                    for (i in cards.indices) {
                        assertEquals(cards[i].ui, samples.getValue(Reader.SIZED).cards[i].ui)
                        assertEquals(cards[i].ui, samples.getValue(Reader.STREAM).cards[i].ui)
                    }
                }
                val phase =
                    when (iteration) {
                        0 -> "first"
                        in 1..5 -> "warmup"
                        else -> "warm"
                    }
                println(
                    "streaming_read phase=$phase trial=$iteration order=${order.joinToString(",")} " +
                        Reader.entries.joinToString(" ") { samples.getValue(it).raw(it.name.lowercase()) },
                )
            }
        } finally {
            Files.deleteIfExists(file.toPath())
        }
    }

    private companion object {
        const val MAX_BYTES = 4L * 1024 * 1024
    }
}
