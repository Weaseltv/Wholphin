package com.github.damontecres.wholphin.ui.discover

import com.github.damontecres.wholphin.api.seerr.model.MediaRequest
import com.github.damontecres.wholphin.services.RequestProgressRecord
import com.github.damontecres.wholphin.services.RequestStage
import com.github.damontecres.wholphin.services.RequestStageKind
import com.github.damontecres.wholphin.services.RequestStatusItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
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
}
