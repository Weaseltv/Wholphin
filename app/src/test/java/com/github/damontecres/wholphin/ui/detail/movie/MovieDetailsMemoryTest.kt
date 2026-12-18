package com.github.damontecres.wholphin.ui.detail.movie

import com.github.damontecres.wholphin.data.ChosenStreams
import com.github.damontecres.wholphin.data.TrackChoiceFreshness
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.PolicyState
import io.mockk.mockk
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.UserPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.UUID

class MovieDetailsMemoryTest {
    private var now = 1_000L
    private val memory = MovieDetailsMemory().also { it.nanoTime = { now } }
    private val itemId = UUID.randomUUID()
    private val user = JellyfinUser(7, UUID.randomUUID(), "adult", UUID.randomUUID(), "token", policyState = PolicyState.ADULT)
    private val key = MovieDetailsMemory.Key.of(user, epoch = 3L, itemId = itemId, policy = mockk<UserPolicy>())
    private val movie = BaseItem(BaseItemDto(id = itemId, type = BaseItemKind.MOVIE, name = "Elf"))

    private fun stamp(
        changes: Long = 5L,
        started: Long = now,
    ) = MovieDetailsMemory.Stamp(changes, started)

    private fun rows(
        of: BaseItem = movie,
        stamp: MovieDetailsMemory.Stamp = stamp(),
    ) = MovieDetailsMemory.Rows(of, emptyList(), emptyList(), emptyList(), emptyList(), listOf(of), emptyList(), stamp)

    @Test
    fun `a page is served only to the same server, profile, policy, ceiling, session and title`() {
        memory.verified(key, movie, stamp())
        assertSame(movie, memory.get(key, 5L)?.movie)
        listOf(
            key.copy(serverId = UUID.randomUUID()),
            key.copy(userId = UUID.randomUUID()),
            key.copy(rowId = 8),
            key.copy(policy = mockk<UserPolicy>()),
            key.copy(policyState = PolicyState.KID),
            key.copy(policyState = PolicyState.UNKNOWN),
            key.copy(maxParentalRating = 10),
            key.copy(epoch = 4L),
            key.copy(itemId = UUID.randomUUID()),
        ).forEach { assertNull(it.toString(), memory.get(it, 5L)) }
    }

    @Test
    fun `any change since the read began or 30 seconds make it stale and remove it`() {
        memory.verified(key, movie, stamp())
        assertNull(memory.get(key, 6L))
        assertNull("a stale page is removed", memory.get(key, 5L))

        memory.verified(key, movie, stamp())
        now += MovieDetailsMemory.REUSE_NANOS - 1
        assertNotNull(memory.get(key, 5L))
        now += 1
        assertNull(memory.get(key, 5L))
    }

    @Test
    fun `rows keep their own stamp and stay only with the identical movie`() {
        memory.verified(key, movie, stamp())
        memory.rowsLoaded(key, rows())
        assertEquals(listOf(movie), memory.get(key, 5L)?.rows?.similar)

        // A later read renews the movie, not its rows
        now += MovieDetailsMemory.REUSE_NANOS - 10
        memory.verified(key, movie, stamp())
        now += 20
        val renewed = memory.get(key, 5L)
        assertSame(movie, renewed?.movie)
        assertNull(renewed?.rows)

        // Another resume point drops rows loaded for the old item
        memory.rowsLoaded(key, rows())
        val progress =
            UserItemDataDto(playbackPositionTicks = 10L, playCount = 0, isFavorite = false, played = false, key = "k", itemId = itemId)
        val watched = BaseItem(movie.data.copy(userData = progress))
        memory.verified(key, watched, stamp())
        assertNull(memory.get(key, 5L)?.rows)
        memory.rowsLoaded(key, rows(of = movie))
        assertNull("rows for an older item are not kept", memory.get(key, 5L)?.rows)
        memory.rowsLoaded(key, rows(of = watched))
        assertEquals(listOf(watched), memory.get(key, 5L)?.rows?.similar)
    }

    @Test
    fun `an older read never replaces a newer one`() {
        memory.verified(key, movie, stamp(started = now))
        val older = BaseItem(movie.data.copy(name = "Older"))
        memory.verified(key, older, stamp(started = now - 1))
        assertSame(movie, memory.get(key, 5L)?.movie)
        memory.rowsLoaded(key, rows(stamp = stamp(started = now)))
        memory.rowsLoaded(key, rows(stamp = stamp(started = now - 1)).copy(similar = emptyList()))
        assertEquals(listOf(movie), memory.get(key, 5L)?.rows?.similar)
    }

    @Test
    fun `a new session drops every page of the old one and forget drops one page`() {
        memory.verified(key, movie, stamp())
        val other = key.copy(itemId = UUID.randomUUID())
        memory.verified(other, movie, stamp())
        memory.retainEpoch(3L)
        assertNotNull(memory.get(key, 5L))
        memory.forget(key)
        assertNull(memory.get(key, 5L))
        assertNotNull(memory.get(other, 5L))
        memory.retainEpoch(4L)
        assertNull(memory.get(other, 5L))
    }

    @Test
    fun `at most four pages are kept`() {
        val keys = List(MovieDetailsMemory.MAX_PAGES + 1) { key.copy(itemId = UUID.randomUUID()) }
        keys.forEach { memory.verified(it, movie, stamp()) }
        assertNull(memory.get(keys.first(), 5L))
        keys.drop(1).forEach { assertNotNull(memory.get(it, 5L)) }
    }

    @Test
    fun `cached chosenStreams stay only while TrackChoiceFreshness matches`() {
        val chosen = mockk<ChosenStreams>()
        val mark = TrackChoiceFreshness.mark()
        memory.verified(key, movie, stamp(), chosenStreams = chosen, trackChoiceMark = mark)
        assertSame(chosen, memory.get(key, 5L, mark)?.chosenStreams)
        TrackChoiceFreshness.changed()
        val after = memory.get(key, 5L)
        assertSame(movie, after?.movie)
        assertNull(after?.chosenStreams)
    }

    @Test
    fun `SeriesDetailsMemory, EpisodeDetailsMemory and PersonDetailsMemory isolate keys and expire after 60 seconds`() {
        val seriesMemory = SeriesDetailsMemory().also { it.nanoTime = { now } }
        val episodeMemory = EpisodeDetailsMemory().also { it.nanoTime = { now } }
        val personMemory = PersonDetailsMemory().also { it.nanoTime = { now } }

        val seriesItem = BaseItem(BaseItemDto(id = itemId, type = BaseItemKind.SERIES, name = "Show"))
        val episodeItem = BaseItem(BaseItemDto(id = itemId, type = BaseItemKind.EPISODE, name = "Ep 1"))
        val personItem = BaseItem(BaseItemDto(id = itemId, type = BaseItemKind.PERSON, name = "Actor"))
        val chosen = mockk<ChosenStreams>()
        val trackMark = TrackChoiceFreshness.mark()

        seriesMemory.verified(key, seriesItem, stamp())
        episodeMemory.verified(key, episodeItem, stamp(), chosenStreams = chosen, trackChoiceMark = trackMark)
        personMemory.verified(key, personItem, stamp())

        assertSame(seriesItem, seriesMemory.get(key, 5L)?.series)
        assertSame(episodeItem, episodeMemory.get(key, 5L, trackMark)?.episode)
        assertSame(chosen, episodeMemory.get(key, 5L, trackMark)?.chosenStreams)
        assertSame(personItem, personMemory.get(key, 5L)?.person)

        // Kid/other keys never see adult snapshots
        val kidKey = key.copy(policyState = PolicyState.KID)
        assertNull(seriesMemory.get(kidKey, 5L))
        assertNull(episodeMemory.get(kidKey, 5L, trackMark))
        assertNull(personMemory.get(kidKey, 5L))

        // Valid at 59s, expired at 60s
        now += SeriesDetailsMemory.REUSE_NANOS - 1
        assertNotNull(seriesMemory.get(key, 5L))
        assertNotNull(episodeMemory.get(key, 5L, trackMark))
        assertNotNull(personMemory.get(key, 5L))
        now += 1
        assertNull(seriesMemory.get(key, 5L))
        assertNull(episodeMemory.get(key, 5L, trackMark))
        assertNull(personMemory.get(key, 5L))

        // retainEpoch clears old sessions
        seriesMemory.verified(key, seriesItem, stamp())
        episodeMemory.verified(key, episodeItem, stamp())
        personMemory.verified(key, personItem, stamp())
        seriesMemory.retainEpoch(4L)
        episodeMemory.retainEpoch(4L)
        personMemory.retainEpoch(4L)
        assertNull(seriesMemory.get(key, 5L))
        assertNull(episodeMemory.get(key, 5L))
        assertNull(personMemory.get(key, 5L))
    }
}
