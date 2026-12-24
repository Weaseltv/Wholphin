package com.github.damontecres.wholphin.ui.discover

import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.SeerrAvailability
import com.github.damontecres.wholphin.data.model.SeerrItemType
import com.github.damontecres.wholphin.data.model.TitleKey
import com.github.damontecres.wholphin.data.model.monitoredTitle
import com.github.damontecres.wholphin.services.ProgressEpisodes
import com.github.damontecres.wholphin.services.RequestProgressRecord
import com.github.damontecres.wholphin.services.TitleProgress
import com.github.damontecres.wholphin.ui.nav.Destination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.util.UUID

class TitleStatusTest {
    private val movie = TitleProgress("movie", 1342114, true, "waiting", "no_release_found_yet")

    @Test
    fun noReleaseExplainsBlockedRequest() {
        val status = movie.status()!!
        assertEquals("No release yet", status.badge)
        assertEquals("Already requested · No release yet", status.blockedButton(SeerrAvailability.PROCESSING))
        assertEquals("No release found yet. It will be added automatically when one appears.", status.detail)
        assertEquals("Already on the way. ${status.detail}", status.explanation(true))
    }

    private val today = LocalDate.of(2026, 12, 24)
    private val upcoming = movie.copy(detail = "not_released_yet")
    private val series =
        TitleProgress(
            type = "tv",
            tmdbId = 290825,
            tracked = true,
            stage = "waiting",
            detail = "not_released_yet",
            releaseDate = "2027-01-06",
            episodes = ProgressEpisodes(total = 0, imported = 0),
        )

    /** The badge, the details page and the blocked button say the same; the button also says why it is blocked */
    private fun assertSays(
        text: String,
        title: TitleProgress,
    ) {
        val status = title.status(today)!!
        assertEquals(TitleStatus(text, text, "Already requested · $text"), status)
        assertEquals("Already requested · $text", status.blockedButton(SeerrAvailability.PROCESSING))
        assertEquals("Already on the way. $text", status.explanation(true))
        assertEquals(text, status.explanation(false))
    }

    @Test
    fun aMovieSaysWhenItComesOut() {
        assertSays("Not out until Dec 15, 2027", upcoming.copy(releaseDate = "2027-12-15"))
        assertSays("Not out until Dec 25", upcoming.copy(releaseDate = "2026-12-25"))
        assertSays("Not out yet", upcoming)
        assertSays("Not out yet", upcoming.copy(releaseDate = "invalid"))
    }

    @Test
    fun aMovieWhoseDateHasComeHasNoReleaseYet() {
        for (date in listOf("2020-06-15", "2026-12-24")) {
            assertEquals(movie.status(today), upcoming.copy(releaseDate = date).status(today))
        }
    }

    @Test
    fun aShowPremieresUntilItsFirstEpisodeIsOut() {
        assertSays("Premieres Jan 6, 2027", series)
        assertSays("Premieres Jan 6, 2027", series.copy(episodes = null))
        assertSays("Premieres Dec 24", series.copy(releaseDate = "2026-12-24"))
        assertSays("Not out yet", series.copy(releaseDate = null))
        assertSays("Not out yet", series.copy(releaseDate = "2026-12-23"))
        val searching = series.copy(stage = "searching", detail = null, episodes = ProgressEpisodes(total = 1, imported = 0))
        assertEquals("Searching for a release · 0 of 1 episodes", searching.status(today)!!.detail)
    }

    @Test
    fun aShowWithEpisodesOutSaysWhenTheNextOneComes() {
        val status = series.copy(episodes = ProgressEpisodes(total = 2, imported = 2)).status(today)!!
        assertEquals("Next episode Jan 6, 2027 · 2 of 2 episodes", status.badge)
        assertEquals(status.badge, status.detail)
        assertEquals("Already requested · Next episode Jan 6, 2027", status.button)
    }

    @Test
    fun aLongRunningShowIsNotAPremiere() {
        // The service has reported 813 of 88 for The Simpsons: a count that can't be shown, but the show isn't new
        assertSays("Next episode Jan 6, 2027", series.copy(episodes = ProgressEpisodes(total = 88, imported = 813)))
        assertSays("Next episode Jan 6, 2027", series.copy(episodes = ProgressEpisodes(total = 0, imported = 5)))
    }

    @Test
    fun aShowInTheLibraryWithoutANextDateIsNotCalledUnreleased() {
        val airing = series.copy(releaseDate = null, episodes = ProgressEpisodes(total = 10, imported = 10))
        val status = airing.status(today)!!
        assertEquals("Next episode not dated yet · 10 of 10 episodes", status.badge)
        assertEquals("Already requested · Next episode not dated", status.button)
        assertEquals("Not out yet", airing.copy(episodes = ProgressEpisodes(total = 0, imported = 0)).status(today)!!.badge)
    }

    @Test
    fun aStaleDateSaysSo() {
        val status = upcoming.copy(releaseDate = "2027-12-15", stale = true).status(today)!!
        assertEquals("Not out until Dec 15, 2027 · Last known status", status.badge)
        assertEquals("Already on the way. ${status.badge}", status.explanation(true))
        assertEquals("Already requested · Not out until Dec 15, 2027", status.button)
    }

    @Test
    fun sharedStagesNeverAddPercentages() {
        val stages =
            mapOf(
                "waiting" to "Waiting for a download",
                "searching" to "Searching for a release",
                "queued" to "Queued for download",
                "downloading" to "Downloading",
                "checking" to "Checking download",
                "unpacking" to "Unpacking",
                "importing" to "Importing",
                "adding_to_library" to "Adding to your library",
                "confirming_availability" to "Finishing up",
                "ready" to "Finishing up",
                "paused" to "Download paused",
            )
        for ((stage, text) in stages) {
            val result = movie.copy(stage = stage, detail = null).status()
            assertEquals(TitleStatus(text, text, text), result)
        }
    }

    @Test
    fun staleSeriesKeepsPlaybackAndSeasonActions() {
        val series = movie.copy(type = "tv", stage = "downloading", episodes = ProgressEpisodes(10, 4), stale = true)
        val status = series.status()!!
        assertEquals("Downloading · 4 of 10 episodes · Last known status", status.badge)
        assertEquals(status.badge, status.explanation(false))
        assertNull(status.blockedButton(SeerrAvailability.PARTIALLY_AVAILABLE))
        assertEquals("Downloading · Last known status", series.copy(type = "movie").status()!!.detail)
    }

    @Test
    fun unsupportedOrUntrackedUsesOriginalSeerrUI() {
        assertNull(movie.copy(tracked = false).status())
        for (stage in listOf(null, "approved", "declined", "pending_approval", "failed", "unknown")) {
            assertNull(movie.copy(stage = stage).status())
        }
    }

    @Test
    fun onlyProcessingAndPartialSeriesQualify() {
        for (state in SeerrAvailability.entries) {
            assertEquals(state.status == 3, monitoredTitle("movie", 1, state) != null)
            assertEquals(state.status in 3..4, monitoredTitle("tv", 1, state) != null)
            assertNull(monitoredTitle("person", 1, state))
        }
        assertNull(monitoredTitle("movie", null, SeerrAvailability.PROCESSING))
    }

    @Test
    fun partialShowKeepsLibraryNavigationWithProgressWhileAvailableShowsSkipIt() {
        val id = UUID.randomUUID()
        val show =
            DiscoverItem(
                id = 123,
                type = SeerrItemType.TV,
                title = null,
                subtitle = null,
                overview = null,
                availability = SeerrAvailability.PARTIALLY_AVAILABLE,
                releaseDate = null,
                posterUrl = null,
                backDropUrl = null,
                logoUrl = null,
                jellyfinItemId = id,
            )
        val destination = show.destination as Destination.MediaItem
        assertEquals(id, destination.itemId)
        assertEquals(TitleKey("tv", 123), destination.monitoredTitle)
        val available = show.copy(availability = SeerrAvailability.AVAILABLE)
        assertNull((available.destination as Destination.MediaItem).monitoredTitle)
    }

    @Test
    fun ownLiveRecordWinsByTypeAndId() {
        val own =
            RequestProgressRecord(
                requestId = 7,
                mediaType = "movie",
                tmdbId = movie.tmdbId,
                is4k = true,
                availability = "none",
                stage = "downloading",
                stageProgress = 0.42,
                observedAt = "2026-12-14T00:00:00Z",
                updatedAt = "2026-12-14T00:00:00Z",
            )
        val tv = TitleKey("tv", movie.tmdbId)
        assertEquals(setOf(tv), setOf(movie.key, tv).withoutOwnProgress(listOf(own)))
        assertEquals("Downloading 42%", own.label)
    }
}
