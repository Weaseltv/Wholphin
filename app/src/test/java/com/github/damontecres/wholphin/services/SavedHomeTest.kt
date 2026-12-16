package com.github.damontecres.wholphin.services

import android.content.Context
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeRowConfig
import com.github.damontecres.wholphin.data.model.HomeRowViewOptions
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.preferences.HomePagePreferences
import com.github.damontecres.wholphin.test.TestHomeRowSamples
import com.github.damontecres.wholphin.ui.main.settings.Library
import com.github.damontecres.wholphin.ui.util.ResStringProvider
import com.github.damontecres.wholphin.ui.util.StringStringProvider
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.zip.CRC32

/** An adult's Home saved on the TV (speed plan step 17): one profile incarnation, server and layout each, never a kid's */
class SavedHomeTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val guard = mockk<KidContentGuard>()
    private val context by lazy { mockk<Context> { every { cacheDir } returns folder.root } }
    private val store by lazy { SavedHome(context, guard).also { it.clock = { now } } }
    private var now = 10 * 24 * 60 * 60 * 1000L
    private val server = UUID.randomUUID()
    private val adult = JellyfinUser(rowId = 3, id = UUID.randomUUID(), name = "Ana", serverId = server, accessToken = "t")
    private val snapshotFile get() = File(folder.root, "saved-home/${server}_${adult.id}.json")
    private val library = Library(UUID.randomUUID(), "Movies", BaseItemKind.COLLECTION_FOLDER, CollectionType.MOVIES)
    private val movie =
        BaseItem(
            BaseItemDto(
                id = UUID.randomUUID(),
                type = BaseItemKind.MOVIE,
                name = "Heat",
                overview = "A crew and a detective.",
                userData =
                    UserItemDataDto(
                        playbackPositionTicks = 42,
                        playCount = 1,
                        isFavorite = true,
                        played = false,
                        key = "k",
                        itemId = UUID.randomUUID(),
                    ),
            ),
            libraryId = library.itemId,
        )

    /** One loaded row per kind of Home row the app can save, so every row type is known to survive the round trip */
    private fun loadedRows(): List<HomeRowLoadingState> =
        TestHomeRowSamples.SAMPLES.mapIndexed { index, config ->
            HomeRowLoadingState.Success(
                title = if (index % 2 == 0) StringStringProvider("Row $index") else ResStringProvider(R.string.unknown),
                items = listOf(movie, null),
                viewOptions = HomeRowViewOptions(),
                rowType = config,
                showViewMore = index % 2 == 0,
            )
        }

    private fun saved(
        user: JellyfinUser = adult,
        layout: String = "layout-a",
        savedAt: Long = now,
    ) = SavedHome.Saved(
        serverId = user.serverId.toString(),
        userId = user.id.toString(),
        profileRowId = user.rowId,
        layout = layout,
        savedAt = savedAt,
        libraries = listOf(library),
        rows = store.rowsToSave(loadedRows())!!,
    )

    @Test
    fun `Preparing serializers needs neither a profile nor access to the saved Home`() {
        store.prepareSerializers()
        verify(exactly = 0) { context.cacheDir }
        coVerify(exactly = 0) { guard.currentPolicy() }
    }

    @Test
    fun `A saved Home reads back as the rows it was saved from`() {
        val rows = loadedRows()
        store.write(saved()) { true }
        val read = store.read(adult, "layout-a")!!
        assertEquals(listOf(library), read.libraries)
        val shown = read.rows.map { it.toRow() }
        assertEquals(rows.size, shown.size)
        rows.zip(shown).forEach { (before, after) ->
            before as HomeRowLoadingState.Success
            after as HomeRowLoadingState.Success
            assertEquals(before.title, after.title)
            assertEquals(before.rowType, after.rowType)
            assertEquals(before.viewOptions, after.viewOptions)
            assertEquals(before.showViewMore, after.showViewMore)
            // Cards not yet loaded aren't kept; the ones that were come back whole, library included
            assertEquals(listOf(movie), after.items)
            assertEquals(library.itemId, after.items.single()?.libraryId)
        }
    }

    @Test
    fun `A saved Home reads back only for its own server, profile, saved row and layout`() {
        store.write(saved()) { true }
        assertTrue(store.read(adult, "layout-a") != null)
        assertNull(store.read(adult.copy(id = UUID.randomUUID()), "layout-a"))
        assertNull(store.read(adult.copy(serverId = UUID.randomUUID()), "layout-a"))
        // A profile removed and added again with the same ids has a new saved row
        assertNull(store.read(adult.copy(rowId = 4), "layout-a"))
        // Other rows, other Home settings or another app version
        assertNull(store.read(adult, "layout-b"))
    }

    @Test
    fun `A decoded candidate must still match when layout and preferences settle`() {
        store.write(saved()) { true }
        val candidate = store.readCandidate(adult)!!
        val count = candidate.rows.size
        assertEquals(count, store.matchingRows(candidate, adult, "layout-a", count)?.size)
        assertNull(store.matchingRows(candidate, adult, "layout-b", count))
        assertNull(store.matchingRows(candidate, adult, "layout-a", count - 1))
        assertNull(store.matchingRows(candidate, adult.copy(serverId = UUID.randomUUID()), "layout-a", count))
        assertNull(store.matchingRows(candidate, adult.copy(id = UUID.randomUUID()), "layout-a", count))
        assertNull(store.matchingRows(candidate, adult.copy(rowId = 4), "layout-a", count))
        now += SavedHome.MAX_AGE.inWholeMilliseconds + 1
        assertNull(store.matchingRows(candidate, adult, "layout-a", count))
    }

    @Test
    fun `A preview skips empty and pending rows and restores the rest at the original indexes`() {
        val original = saved()
        val first = original.rows.first()
        val rows =
            listOf(
                first.copy(items = emptyList()),
                first.copy(items = emptyList(), pending = true),
                first,
                first.copy(title = StringStringProvider("Second")),
                first.copy(title = StringStringProvider("Third")),
                first.copy(title = StringStringProvider("Other")),
            )
        store.write(original.copy(rows = rows)) { true }
        val preview = requireNotNull(store.readCandidate(adult, preview = true))
        val shown = requireNotNull(store.matchingRows(preview, adult, original.layout, rows.size))
        assertEquals(6, shown.size)
        assertTrue((shown[0] as HomeRowLoadingState.Success).items.isEmpty())
        assertTrue(shown[1] is HomeRowLoadingState.Pending)
        assertEquals(listOf(movie), (shown[2] as HomeRowLoadingState.Success).items)
        assertEquals(
            movie.data.userData,
            (shown[2] as HomeRowLoadingState.Success)
                .items
                .single()
                ?.data
                ?.userData,
        )
        for (index in 3..5) assertEquals(HomeRowLoadingState.Pending(rows[index].title), shown[index])
        val complete = requireNotNull(store.remainingRows(preview, adult, original.layout, rows.size))
        assertEquals(rows.map { it.toRow() }, complete)
        assertSame(shown[2], complete[2])
        assertNull(store.remainingRows(preview, adult, original.layout, rows.size))
        assertEquals(rows.map { it.toRow() }, store.read(adult, original.layout)?.rows?.map { it.toRow() })
    }

    @Test
    fun `Down from Continue Watching can find the service strip while later rows still load`() {
        val original = saved()
        val first = original.rows.first()
        val service = BaseItem(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET))
        val rows =
            listOf(
                first.copy(rowType = HomeRowConfig.ContinueWatchingCombined()),
                first.copy(rowType = StreamingCollections.row, items = listOf(SavedHome.SavedItem(service))),
                first.copy(title = StringStringProvider("Movies")),
            )
        store.write(original.copy(rows = rows)) { true }
        val preview = requireNotNull(store.readCandidate(adult, preview = true))
        val shown = requireNotNull(store.matchingRows(preview, adult, original.layout, rows.size))
        assertEquals(rows.take(2).map { it.toRow() }, shown.take(2))
        assertEquals(HomeRowLoadingState.Pending(rows.last().title), shown.last())
        val complete = requireNotNull(store.remainingRows(preview, adult, original.layout, rows.size))
        assertSame(shown[1], complete[1])
        assertEquals(rows.map { it.toRow() }, complete)
    }

    @Test
    fun `An empty Continue Watching keeps services and the first title together in the opening`() {
        val original = saved()
        val first = original.rows.first()
        val service = BaseItem(BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.BOX_SET))
        val rows =
            listOf(
                first.copy(rowType = HomeRowConfig.ContinueWatchingCombined(), items = emptyList()),
                first.copy(rowType = StreamingCollections.row, items = listOf(SavedHome.SavedItem(service))),
                first.copy(title = StringStringProvider("Movies")),
                first.copy(title = StringStringProvider("Shows")),
            )
        store.write(original.copy(rows = rows)) { true }
        val preview = requireNotNull(store.readCandidate(adult, preview = true))
        val shown = requireNotNull(store.matchingRows(preview, adult, original.layout, rows.size))
        assertEquals(rows.take(3).map { it.toRow() }, shown.take(3))
        assertEquals(HomeRowLoadingState.Pending(rows.last().title), shown.last())
        val complete = requireNotNull(store.remainingRows(preview, adult, original.layout, rows.size))
        assertEquals(rows.map { it.toRow() }, complete)
        assertSame(shown[2], complete[2])
    }

    @Test
    fun `A previously saved three-row opening keeps all its titles and status`() {
        val original = saved()
        val tail = original.rows.drop(3)
        writeParts(original.copy(rows = original.rows.take(3)), tail, tail)
        val preview = requireNotNull(store.readCandidate(adult, preview = true))
        val shown = requireNotNull(store.matchingRows(preview, adult, original.layout, original.rows.size))
        assertEquals(original.rows.take(3).map { it.toRow() }, shown.take(3))
        assertTrue(shown.drop(3).all { it is HomeRowLoadingState.Pending })
        val complete = store.remainingRows(preview, adult, original.layout, original.rows.size)
        assertEquals(original.rows.map { it.toRow() }, complete)
    }

    @Test
    fun `Later rows stay bound to the same file layout profile and expiry as the opening`() {
        val original = saved()
        val count = original.rows.size
        store.write(original) { true }

        fun preview() = requireNotNull(store.readCandidate(adult, preview = true))
        assertNull(store.remainingRows(preview(), adult.copy(serverId = UUID.randomUUID()), original.layout, count))
        assertNull(store.remainingRows(preview(), adult.copy(id = UUID.randomUUID()), original.layout, count))
        assertNull(store.remainingRows(preview(), adult.copy(rowId = 42), original.layout, count))
        assertNull(store.remainingRows(preview(), adult, "other", count))
        assertNull(store.remainingRows(preview(), adult, original.layout, count - 1))
        val beforeWrite = preview()
        store.write(original) { true }
        assertNull(store.remainingRows(beforeWrite, adult, original.layout, count))
        val beforeDelete = preview()
        store.delete(server, adult.id)
        assertNull(store.remainingRows(beforeDelete, adult, original.layout, count))
        store.write(original) { true }
        val beforeExpiry = preview()
        now += SavedHome.MAX_AGE.inWholeMilliseconds + 1
        assertNull(store.remainingRows(beforeExpiry, adult, original.layout, count))
    }

    @Test
    fun `Legacy JSON opens once in full and the next save partitions it`() {
        val original = saved()
        snapshotFile.parentFile!!.mkdirs()
        snapshotFile.writeText(Json.encodeToString(original))
        val legacy = requireNotNull(store.readCandidate(adult, preview = true))
        assertNull(legacy.deferredRows)
        assertEquals(original.rows.map { it.toRow() }, legacy.rows.map { it.toRow() })
        store.write(original) { true }
        val updated = requireNotNull(store.readCandidate(adult, preview = true))
        assertTrue(updated.deferredRows != null)
        assertEquals(legacy, store.read(adult, original.layout))
        assertEquals(listOf(snapshotFile), snapshotFile.parentFile!!.listFiles()!!.toList())
    }

    @Test
    fun `A short Home needs no second pass`() {
        val original = saved()
        val short = original.copy(rows = original.rows.take(SavedHome.OPENING_ROWS))
        store.write(short) { true }
        val preview = requireNotNull(store.readCandidate(adult, preview = true))
        assertNull(preview.deferredRows)
        assertEquals(short.rows.map { it.toRow() }, preview.rows.map { it.toRow() })
    }

    @Test
    fun `A truncated file or a tail from another profile invalidates the opening`() {
        val original = saved()
        val other = saved(adult.copy(id = UUID.randomUUID()))
        val later = other.rows.last().copy(title = StringStringProvider("Different"))
        val bytes = SavedHome.encode(original)
        val foreign = SavedHome.encode(other.copy(rows = other.rows.dropLast(1) + later))
        val prefix = bytes.copyOf(ByteBuffer.wrap(bytes).getInt(8))
        val mixed = prefix + foreign.copyOfRange(ByteBuffer.wrap(foreign).getInt(8), foreign.size)
        snapshotFile.parentFile!!.mkdirs()
        for (invalid in listOf(bytes.copyOf(8), bytes.copyOf(bytes.size - 1), mixed)) {
            snapshotFile.writeBytes(invalid)
            assertNull(store.readCandidate(adult, preview = true))
            assertFalse(snapshotFile.exists())
        }
    }

    @Test
    fun `The opening bounds deferred counts and completion verifies them against the actual rows`() {
        val original = saved()
        val first = original.rows.first()
        val full = first.copy(items = List(SavedHome.MAX_ITEMS_PER_ROW) { first.items.single() })
        val rows = List(SavedHome.OPENING_ROWS) { first } + full
        store.write(original.copy(rows = rows)) { true }
        val bytes = snapshotFile.readBytes()
        val buffer = ByteBuffer.wrap(bytes)
        val header = bytes.decodeToString(12, buffer.getInt(8))

        // Simulate a writer with inconsistent metadata but an intact checksum.
        fun wrongCount(count: Int) {
            val edited = header.replaceFirst("\"size\":40", "\"size\":$count")
            assertNotEquals(header, edited)
            edited.encodeToByteArray().copyInto(bytes, 12)
            buffer.putInt(4, CRC32().apply { update(bytes, 8, bytes.size - 8) }.value.toInt())
            snapshotFile.writeBytes(bytes)
        }
        wrongCount(41)
        assertNull(store.readCandidate(adult, preview = true))
        wrongCount(39)
        val opening = requireNotNull(store.readCandidate(adult, preview = true))
        assertNull(store.remainingRows(opening, adult, original.layout, rows.size))
        assertFalse(snapshotFile.exists())
    }

    @Test
    fun `Legacy and new snapshots enforce file and row limits`() {
        val original = saved()
        val tooMany = original.copy(rows = List(SavedHome.MAX_ROWS + 1) { original.rows.first() })
        snapshotFile.parentFile!!.mkdirs()
        snapshotFile.writeText(Json.encodeToString(tooMany))
        assertNull(store.readCandidate(adult, preview = true))
        assertFalse(snapshotFile.exists())
        writeParts(tooMany, emptyList(), emptyList())
        assertNull(store.readCandidate(adult, preview = true))
        assertFalse(snapshotFile.exists())
        snapshotFile.writeBytes(ByteArray(SavedHome.MAX_FILE_BYTES + 1))
        assertNull(store.readCandidate(adult, preview = true))
        assertFalse(snapshotFile.exists())
    }

    // Build files that the production writer would reject. The checksum and offset must
    // be valid so these tests exercise the reader's independent checks on both parts.
    private fun writeParts(
        first: SavedHome.Saved,
        promised: List<SavedHome.SavedRow>,
        actual: List<SavedHome.SavedRow>,
    ) {
        val hints = promised.map { SavedHome.RowHint(it.title, it.items.size) }
        val header =
            buildJsonObject {
                put("opening", Json.encodeToJsonElement(first))
                put("deferred", Json.encodeToJsonElement(hints))
            }.toString().encodeToByteArray()
        val tail = if (actual.isEmpty()) byteArrayOf() else Json.encodeToString(actual).encodeToByteArray()
        val magic = ByteBuffer.wrap(SavedHome.encode(first.copy(rows = emptyList()))).int
        val offset = 12 + header.size
        val buffer = ByteBuffer.allocate(offset + tail.size)
        buffer
            .putInt(magic)
            .putInt(0)
            .putInt(offset)
            .put(header)
            .put(tail)
        val bytes = buffer.array()
        buffer.putInt(4, CRC32().apply { update(bytes, 8, bytes.size - 8) }.value.toInt())
        assertTrue(bytes.size < SavedHome.MAX_FILE_BYTES)
        snapshotFile.parentFile!!.mkdirs()
        snapshotFile.writeBytes(bytes)
        assertTrue(snapshotFile.exists())
    }

    @Test
    fun `The reader bounds first and deferred rows and requires a tail exactly when promised`() {
        val original = saved()
        val first = original.rows.first()
        val large = first.copy(items = List(SavedHome.MAX_ITEMS_PER_ROW + 1) { first.items.single() })
        val shown = List(SavedHome.OPENING_ROWS) { first }
        val extra = List(SavedHome.MAX_ROWS - shown.size + 1) { first }

        fun rejected(
            initial: List<SavedHome.SavedRow>,
            hints: List<SavedHome.SavedRow>,
            actual: List<SavedHome.SavedRow>,
        ) {
            writeParts(original.copy(rows = initial), hints, actual)
            assertNull(store.readCandidate(adult, preview = true))
            assertFalse(snapshotFile.exists())
        }
        rejected(listOf(large), emptyList(), emptyList())
        rejected(shown, listOf(large), listOf(large))
        rejected(shown, extra, extra)
        rejected(shown, listOf(first), emptyList())
        rejected(shown, emptyList(), listOf(first))
    }

    @Test
    fun `Tail count and titles must agree after a valid opening`() {
        val original = saved()
        val first = original.rows.first()
        val initial = original.copy(rows = listOf(first))
        val extra = listOf(first, first)
        val renamed = listOf(first.copy(title = StringStringProvider("Changed")))
        for (actual in listOf(extra, renamed)) {
            writeParts(initial, listOf(first), actual)
            val preview = requireNotNull(store.readCandidate(adult, preview = true))
            assertNull(store.remainingRows(preview, adult, original.layout, 2))
            assertFalse(snapshotFile.exists())
        }
        writeParts(initial, listOf(first), listOf(first))
        val preview = requireNotNull(store.readCandidate(adult, preview = true))
        assertEquals(extra.map { it.toRow() }, store.remainingRows(preview, adult, original.layout, 2))
    }

    @Test
    fun `a bad library id in an offscreen item removes just the damaged snapshot`() {
        val original = saved()
        val first = original.rows.first()
        val bad = first.copy(items = listOf(first.items.single().copy(libraryId = "broken")))
        val rows = List(SavedHome.OPENING_ROWS) { first } + bad
        store.write(original.copy(rows = rows)) { true }
        val opening = requireNotNull(store.readCandidate(adult, preview = true))
        assertEquals(SavedHome.OPENING_ROWS, opening.rows.count { !it.pending })
        assertNull(store.remainingRows(opening, adult, original.layout, rows.size))
        assertFalse(snapshotFile.exists())
    }

    @Test
    fun `Only a real populated row qualifies as saved Home content`() {
        val first = saved().rows.first()
        val empty = first.copy(items = emptyList())
        val pending = first.copy(pending = true)
        assertNull(store.matchingRows(saved().copy(rows = listOf(empty, pending)), adult, "layout-a", 2))
        val ready = store.matchingRows(saved().copy(rows = listOf(empty, first)), adult, "layout-a", 2)!!
        assertEquals(listOf(movie), (ready[1] as HomeRowLoadingState.Success).items)
    }

    @Test
    fun `A new stable version code invalidates otherwise identical saved rows`() {
        val settings = HomePageResolvedSettings(emptyList())
        val prefs = HomePagePreferences.getDefaultInstance()
        val current = SavedHome.layoutKey(settings, prefs)
        assertEquals(current, SavedHome.layoutKey(settings, prefs, null, BuildConfig.VERSION_CODE))
        assertNotEquals(current, SavedHome.layoutKey(settings, prefs, null, BuildConfig.VERSION_CODE + 1))
    }

    @Test
    fun `Purging while settings resolve rejects a candidate already returned by the read`() {
        store.write(saved()) { true }
        val candidate = requireNotNull(store.readCandidate(adult))
        SavedHome.purgeUser(context, server, adult.id)
        assertNull(store.matchingRows(candidate, adult, candidate.layout, candidate.rows.size))
    }

    @Test
    fun `The layout key follows the Home settings`() {
        val settings = HomePageResolvedSettings(emptyList())
        val few = HomePagePreferences.newBuilder().setMaxItemsPerRow(10).build()
        val many = HomePagePreferences.newBuilder().setMaxItemsPerRow(25).build()
        assertEquals(SavedHome.layoutKey(settings, few), SavedHome.layoutKey(settings, few))
        assertNotEquals(SavedHome.layoutKey(settings, few), SavedHome.layoutKey(settings, many))
    }

    @Test
    fun `A Home that isn't fully loaded isn't saved`() {
        val rows = loadedRows()
        assertNull(store.rowsToSave(emptyList()))
        assertNull(store.rowsToSave(rows + HomeRowLoadingState.Loading(StringStringProvider("Loading"))))
        assertNull(store.rowsToSave(rows + HomeRowLoadingState.Error(StringStringProvider("Failed"))))
    }

    @Test
    fun `A Home whose session moved on isn't written`() {
        store.write(saved()) { false }
        assertNull(store.read(adult, "layout-a"))
    }

    @Test
    fun `An old saved Home is a miss, and removed`() {
        store.write(saved()) { true }
        now += SavedHome.MAX_AGE.inWholeMilliseconds + 1
        assertNull(store.read(adult, "layout-a"))
        assertFalse(snapshotFile.exists())
    }

    @Test
    fun `A saved Home that can't be read is a miss, and removed`() {
        val file = File(folder.root, "saved-home/${server}_${adult.id}.json").apply { parentFile?.mkdirs() }
        file.writeText("{ not json")
        assertNull(store.read(adult, "layout-a"))
        assertFalse(file.exists())
    }

    @Test
    fun `Removing a profile or its server removes its saved Home`() {
        val other = adult.copy(rowId = 9, id = UUID.randomUUID())
        val elsewhere = adult.copy(rowId = 10, id = UUID.randomUUID(), serverId = UUID.randomUUID())
        listOf(adult, other, elsewhere).forEach { user -> store.write(saved(user)) { true } }
        SavedHome.purgeUser(context, adult.serverId, adult.id)
        assertNull(store.read(adult, "layout-a"))
        assertTrue(store.read(other, "layout-a") != null)
        SavedHome.purgeServer(context, server)
        assertNull(store.read(other, "layout-a"))
        assertTrue(store.read(elsewhere, "layout-a") != null)
        store.delete(elsewhere.serverId, elsewhere.id)
        assertNull(store.read(elsewhere, "layout-a"))
    }

    @Test
    fun `Only a session without kid content rules counts as an adult's`() =
        runTest {
            coEvery { guard.currentPolicy() } returns null
            assertTrue(store.adultSession())
            // A kid, or an unknown profile on a protected TV
            coEvery { guard.currentPolicy() } returns KidContentGuard.Policy("unknown", null)
            assertFalse(store.adultSession())
        }
}
