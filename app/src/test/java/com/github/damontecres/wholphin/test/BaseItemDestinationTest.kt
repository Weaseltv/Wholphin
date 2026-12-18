package com.github.damontecres.wholphin.test

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.Person
import com.github.damontecres.wholphin.ui.nav.Destination
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.PersonKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.UUID

class BaseItemDestinationTest {
    /** Songs have no page: one that reaches the app opens as itself, which shows the "unsupported" text */
    @Test
    fun audio_returnsSelfAsMediaItem() {
        val songId = UUID.randomUUID()
        val item = BaseItem(song(id = songId, albumId = UUID.randomUUID()), false)

        val dest = item.destination() as Destination.MediaItem

        assertEquals(songId, dest.itemId)
        assertEquals(BaseItemKind.AUDIO, dest.type)
        assertNull(dest.openingCard)
    }

    @Test
    fun movie_usesStandardDestinationWithTransientOpeningCard() {
        val movieId = UUID.randomUUID()
        val item = BaseItem(movie(id = movieId), false)

        val dest = item.destination() as Destination.MediaItem
        val userId = UUID.randomUUID()
        dest.stampOpening(epoch = 7L, userId = userId)

        assertEquals(movieId, dest.itemId)
        assertEquals(BaseItemKind.MOVIE, dest.type)
        assertSame(item, dest.openingCard)
        assertEquals(7L, dest.openingEpoch)
        assertEquals(userId, dest.openingUserId)
        // Transient fields never break Destination.MediaItem value equality
        assertEquals(Destination.MediaItem(movieId, BaseItemKind.MOVIE), dest)
    }

    @Test
    fun personAndSeriesOverviewCarryTransientHintsWithoutAffectingEquality() {
        val person = Person(UUID.randomUUID(), "Jane", "Actor", PersonKind.ACTOR, null, false)
        val personDest = Destination.MediaItem(person)
        assertSame(person, personDest.openingPerson)
        assertEquals(Destination.MediaItem(person.id, BaseItemKind.PERSON), personDest)

        val seriesId = UUID.randomUUID()
        val overview = Destination.SeriesOverview(seriesId, BaseItemKind.SERIES)
        val hintItem = BaseItem(movie(id = seriesId), false)
        overview.openingSeries = hintItem
        overview.stampOpening(epoch = 3L, userId = null)
        assertSame(hintItem, overview.openingSeries)
        assertEquals(Destination.SeriesOverview(seriesId, BaseItemKind.SERIES), overview)
    }
}
