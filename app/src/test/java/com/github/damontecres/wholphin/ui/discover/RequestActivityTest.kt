package com.github.damontecres.wholphin.ui.discover

import com.github.damontecres.wholphin.api.seerr.model.MediaRequest
import com.github.damontecres.wholphin.api.seerr.model.SeasonRequest
import com.github.damontecres.wholphin.services.ProgressEpisodes
import com.github.damontecres.wholphin.services.ProgressSchedule
import com.github.damontecres.wholphin.services.ProgressScheduleEpisode
import com.github.damontecres.wholphin.services.ProgressScheduleSeason
import com.github.damontecres.wholphin.services.RequestProgressRecord
import com.github.damontecres.wholphin.services.RequestStage
import com.github.damontecres.wholphin.services.RequestStageKind
import com.github.damontecres.wholphin.services.RequestStatusItem
import com.github.damontecres.wholphin.services.deriveRequestStage
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class RequestActivityTest {
    private val clock = Instant.parse("2026-12-16T12:30:00Z")

    private fun row(
        id: Int,
        createdAt: String?,
        kind: RequestStageKind = RequestStageKind.READY,
        live: RequestProgressRecord? = null,
    ): ActivityRow {
        val request = MediaRequest(id = id, status = 2, type = "movie", createdAt = createdAt)
        return activityRow(RequestStatusItem(request, RequestStage(kind, "Checking")), live, false, clock, formatTime = {
            error("Unexpected air time")
        })
    }

    @Test
    fun onlyReadyRowsSortByInstantAndTiesKeepTheirInputOrder() {
        val rows =
            listOf(
                row(1, "2026-12-14T20:00:00Z"),
                row(2, null, RequestStageKind.DOWNLOADING),
                row(3, "2026-12-15T01:00:00+05:00"),
                row(4, "2026-12-14T21:00:00Z"),
                row(5, "2026-12-16T10:00:00Z", RequestStageKind.DOWNLOADING),
                row(6, null, RequestStageKind.UNRELEASED),
            )
        assertEquals(listOf(2, 5, 6, 4, 1, 3), orderedActivityRows(rows).map { it.row.request.id })
    }

    @Test
    fun missingAndInvalidDatesKeepTheirFallbackTextAndOrdering() {
        val rows = listOf(row(1, "invalid"), row(2, null), row(3, "2026-12-16T01:00:00Z"))
        for (row in rows.take(2)) {
            assertNull(row.requestedAt)
            assertEquals(ActivityProgress.Note("Requested recently", false), row.progress)
        }
        assertEquals(listOf(3, 1, 2), orderedActivityRows(rows).map { it.row.request.id })
    }

    @Test
    fun liveReadyUsesTheOriginalRequestDateForBothLabelAndOrdering() {
        val live =
            RequestProgressRecord(
                requestId = 2,
                mediaType = "movie",
                tmdbId = 42,
                is4k = false,
                availability = "full",
                stage = "ready",
                observedAt = clock.toString(),
                updatedAt = clock.toString(),
            )
        val instant = Instant.parse("2025-12-14T20:00:00Z")
        val ready = row(2, instant.toString(), RequestStageKind.CHECKING, live)
        val zone = ZoneId.systemDefault()
        val date = shortDate(instant.atZone(zone).toLocalDate(), clock.atZone(zone).toLocalDate())
        assertEquals(ActivityProgress.Note("Requested $date", false), ready.progress)
        assertEquals(instant, ready.requestedAt)
        val rows = listOf(ready, row(1, "2026-01-01T10:00:00Z"))
        assertEquals(listOf(1, 2), orderedActivityRows(rows).map { it.row.request.id })
    }

    @Test
    fun computeActivityRowsUsesPreParsedTimestampsAndMatchesOrderedActivityRows() {
        val items =
            listOf(
                RequestStatusItem(
                    MediaRequest(id = 1, status = 2, type = "movie", createdAt = "2026-12-14T20:00:00Z"),
                    RequestStage(RequestStageKind.READY, "Ready to watch"),
                ),
                RequestStatusItem(
                    MediaRequest(id = 2, status = 2, type = "movie", createdAt = null),
                    RequestStage(RequestStageKind.DOWNLOADING, "Downloading"),
                ),
                RequestStatusItem(
                    MediaRequest(id = 3, status = 2, type = "movie", createdAt = "2026-12-15T20:00:00Z"),
                    RequestStage(RequestStageKind.READY, "Ready to watch"),
                ),
            )
        val batch = computeActivityRows(items, null, clock, { error("Unexpected air time") })
        assertEquals(listOf(2, 3, 1), batch.map { it.row.request.id })
        assertEquals(items[2].requestedAt, batch[1].requestedAt)
        assertEquals(items[0].requestedAt, batch[2].requestedAt)
    }

    // ---- waiting for a release ----

    private val eastern = ZoneId.of("America/New_York")
    private val christmasEve = Instant.parse("2026-12-24T17:00:00Z")
    private val movieWhy = "It will be added automatically after it's released."
    private val showWhy = "It will be added automatically as episodes come out."
    private val noDateWhy = "No release date yet. It will be added automatically after it's released."
    private val noReleaseWhy = "No release found yet. It will be added automatically when one appears."

    private fun waiting(
        type: String = "movie",
        detail: String? = "not_released_yet",
        releaseDate: String? = null,
        schedule: ProgressSchedule? = null,
        availability: String = "none",
        episodes: ProgressEpisodes? = null,
    ) = RequestProgressRecord(
        requestId = 1,
        mediaType = type,
        tmdbId = 42,
        is4k = false,
        availability = availability,
        stage = "waiting",
        detail = detail,
        episodes = episodes,
        schedule = schedule,
        releaseDate = releaseDate,
        observedAt = christmasEve.toString(),
        updatedAt = christmasEve.toString(),
    )

    private fun next(
        airs: String,
        season: Int,
        episode: Int,
    ) = ProgressSchedule(airs, ProgressScheduleEpisode(season, episode))

    private fun waitingRow(
        live: RequestProgressRecord?,
        availabilityDate: LocalDate? = null,
        kind: RequestStageKind = RequestStageKind.WAITING_LIBRARY,
        stale: Boolean = false,
        clock: Instant = christmasEve,
        zone: ZoneId = eastern,
    ): ActivityRow {
        val type = live?.mediaType ?: "movie"
        val request =
            MediaRequest(id = 1, status = 2, type = type, seasons = listOf(SeasonRequest(seasonNumber = 1)).takeIf { type == "tv" })
        val item = RequestStatusItem(request, RequestStage(kind, "Request accepted"), availabilityDate = availabilityDate)
        return activityRow(item, live, stale, clock, { "8:00 PM" }, zone)
    }

    private fun assertWaits(
        status: String,
        detail: String,
        row: ActivityRow,
    ) {
        assertEquals(status, row.status)
        assertEquals(detail, row.detail)
        assertEquals(ActivitySection.WAITING, row.section)
        assertEquals(ActivityProgress.None, row.progress)
        assertFalse(row.watchable)
    }

    @Test
    fun aMovieThatIsNotOutSaysWhenItComesOut() {
        assertWaits("Not out until Dec 15, 2027", movieWhy, waitingRow(waiting(releaseDate = "2027-12-15")))
        assertWaits("Not out until Feb 19, 2027", movieWhy, waitingRow(waiting(releaseDate = "2027-02-19")))
        // The service's date wins over Seerr's, which fills in when the service has none or an unreadable one
        val seerr = LocalDate.of(2027, 9, 24)
        assertWaits("Not out until Feb 19, 2027", movieWhy, waitingRow(waiting(releaseDate = "2027-02-19"), seerr))
        assertWaits("Not out until Sep 24, 2027", movieWhy, waitingRow(waiting(), seerr))
        assertWaits("Not out until Sep 24, 2027", movieWhy, waitingRow(waiting(releaseDate = "soon"), seerr))
    }

    @Test
    fun theYearShowsOnlyWhenItIsNotThisYear() {
        assertWaits("Not out until Dec 25", movieWhy, waitingRow(waiting(releaseDate = "2026-12-25")))
        assertWaits("Not out until Jan 1, 2027", movieWhy, waitingRow(waiting(releaseDate = "2027-01-01")))
    }

    @Test
    fun aMovieWhoseDateHasComeHasNoReleaseYet() {
        for (date in listOf("2020-06-15", "2026-12-23", "2026-12-24")) {
            assertWaits("No release yet", noReleaseWhy, waitingRow(waiting(releaseDate = date)))
            assertWaits("No release yet", noReleaseWhy, waitingRow(waiting(), LocalDate.parse(date)))
        }
    }

    @Test
    fun aMovieDateIsTheSameDayInEveryTimeZone() {
        for (zone in listOf("America/Los_Angeles", "America/New_York", "UTC", "Asia/Tokyo")) {
            val row = waitingRow(waiting(releaseDate = "2027-01-06"), zone = ZoneId.of(zone))
            assertEquals(zone, "Not out until Jan 6, 2027", row.status)
        }
        // Still Dec 24 in New York while it is already Dec 25 in UTC
        val evening = Instant.parse("2026-12-25T02:00:00Z")
        assertWaits("Not out until Dec 25", movieWhy, waitingRow(waiting(releaseDate = "2026-12-25"), clock = evening))
    }

    @Test
    fun aShowSaysWhatComesNextOnTheLocalDay() {
        // 9 PM on Jan 6 in New York is already Jan 7 in UTC
        val airs = "2027-01-07T02:00:00Z"
        assertWaits("Premieres Jan 6, 2027", showWhy, waitingRow(waiting("tv", schedule = next(airs, 1, 1))))
        assertWaits("Season 3 premieres Jan 6, 2027", showWhy, waitingRow(waiting("tv", schedule = next(airs, 3, 1))))
        assertWaits("Next episode Jan 6, 2027", showWhy, waitingRow(waiting("tv", schedule = next(airs, 1, 4))))
        assertWaits("Next episode Jan 6, 2027", showWhy, waitingRow(waiting("tv", schedule = next(airs, 0, 1))))
        assertWaits("Next episode Jan 6, 2027", showWhy, waitingRow(waiting("tv", schedule = ProgressSchedule(airs))))
        val utc = waitingRow(waiting("tv", schedule = next(airs, 1, 1)), zone = ZoneId.of("UTC"))
        assertEquals("Premieres Jan 7, 2027", utc.status)
        // New Year's Day in UTC, still this year in New York
        val newYear = waitingRow(waiting("tv", schedule = next("2027-01-01T01:00:00Z", 1, 1)))
        assertEquals("Premieres Dec 31", newYear.status)
    }

    @Test
    fun aShowAiringLaterTodayStillCountsAndAPassedTimeDoesNot() {
        assertWaits("Premieres Dec 24", showWhy, waitingRow(waiting("tv", schedule = next("2026-12-24T17:30:00Z", 1, 1))))
        assertWaits("Not out yet", noDateWhy, waitingRow(waiting("tv", schedule = next("2026-12-24T16:30:00Z", 1, 1))))
    }

    @Test
    fun withoutADateNothingIsPromised() {
        assertWaits("Not out yet", noDateWhy, waitingRow(waiting()))
        assertWaits("Not out yet", noDateWhy, waitingRow(waiting("tv")))
        assertWaits("Not out yet", noDateWhy, waitingRow(waiting("tv", schedule = ProgressSchedule())))
        assertWaits("Not out yet", noDateWhy, waitingRow(waiting("tv", schedule = next("soon", 1, 1))))
    }

    @Test
    fun aShowInTheLibraryWithoutANextDateIsNotCalledUnreleased() {
        val all = ProgressEpisodes(total = 10, imported = 10)
        assertWaits("Next episode not dated yet", showWhy, waitingRow(waiting("tv", episodes = all)))
        assertWaits("Not out yet", noDateWhy, waitingRow(waiting("tv", episodes = ProgressEpisodes(total = 0, imported = 0))))
        val partial = waitingRow(waiting("tv", availability = "partial", episodes = all, schedule = ProgressSchedule()))
        assertEquals("Some episodes ready", partial.status)
        assertEquals("Next episode not dated yet. Added automatically.", partial.detail)
        // Episodes are still missing, or the next one has a date: the row keeps its wording
        for (row in listOf(
            waiting("tv", availability = "partial", episodes = ProgressEpisodes(total = 10, imported = 8)),
            waiting("tv", availability = "partial", episodes = all, schedule = ProgressSchedule("2026-12-24T16:30:00Z")),
        )) {
            assertEquals("The rest is not out yet. Added automatically.", waitingRow(row).detail)
        }
    }

    @Test
    fun aTitleThatIsOutNeverLooksUnreleased() {
        val live = waiting(detail = "no_release_found_yet", releaseDate = "2027-12-15")
        assertWaits("No release yet", noReleaseWhy, waitingRow(live, LocalDate.of(2027, 12, 15)))
        assertWaits("No release yet", noReleaseWhy, waitingRow(live.copy(mediaType = "tv")))
        assertEquals("Waiting for a download", waitingRow(waiting(detail = null)).status)
    }

    @Test
    fun withoutLiveProgressAMovieSaysTheSame() {
        val kind = RequestStageKind.UNRELEASED
        assertWaits("Not out until Dec 15, 2027", movieWhy, waitingRow(null, LocalDate.of(2027, 12, 15), kind))
        assertWaits("Not out yet", noDateWhy, waitingRow(null, null, kind))
        assertWaits("No release yet", noReleaseWhy, waitingRow(null, LocalDate.of(2020, 6, 15), kind))
    }

    @Test
    fun staleRowsKeepTheirSuffix() {
        val suffix = " · Last known status"
        assertWaits("Not out until Dec 15, 2027", movieWhy + suffix, waitingRow(waiting(releaseDate = "2027-12-15"), stale = true))
        val show = waiting("tv", schedule = next("2027-01-13T17:00:00Z", 1, 1))
        assertWaits("Premieres Jan 13, 2027", showWhy + suffix, waitingRow(show, stale = true))
        assertWaits("Not out yet", noDateWhy + suffix, waitingRow(waiting(), stale = true))
    }

    @Test
    fun partlyWatchableShowsKeepTheirRows() {
        val schedule =
            ProgressSchedule(
                "2026-12-28T01:00:00Z",
                ProgressScheduleEpisode(1, 3),
                listOf(ProgressScheduleSeason(1, aired = 2, total = 8, imported = 2)),
            )
        val airing =
            waitingRow(waiting("tv", schedule = schedule, availability = "partial", episodes = ProgressEpisodes(total = 2, imported = 2)))
        assertEquals("Season 1 airing", airing.status)
        assertEquals("Next episode Sun, Dec 27 · 8:00 PM", airing.detail)
        assertEquals("Some episodes ready", waitingRow(waiting("tv", availability = "partial")).status)
    }

    @Test
    fun theRequestsOwnLabelHasAReadableDate() {
        val movie = MediaRequest(id = 1, status = 2, type = "movie")
        val date = LocalDate.now().plusYears(1)
        val label = deriveRequestStage(movie, date).label
        assertEquals("Not out until ${shortDate(date, LocalDate.now())}", label)
    }

    @Test
    fun aRecordReadsWithAndWithoutItsReleaseDate() {
        val json = Json { ignoreUnknownKeys = true }

        fun read(extra: String) =
            json.decodeFromString<RequestProgressRecord>(
                """{"requestId":1,"mediaType":"movie","tmdbId":42,"is4k":false,"availability":"none","stage":"waiting",
                "detail":"not_released_yet","observedAt":"$christmasEve","updatedAt":"$christmasEve"$extra}""",
            )
        assertEquals("2027-12-15", read(""","releaseDate":"2027-12-15"""").releaseDate)
        assertNull(read(""","releaseDate":null""").releaseDate)
        assertNull(read("").releaseDate)
    }
}
