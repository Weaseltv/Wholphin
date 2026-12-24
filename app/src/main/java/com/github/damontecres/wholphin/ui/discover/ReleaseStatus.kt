package com.github.damontecres.wholphin.ui.discover

import com.github.damontecres.wholphin.services.NOT_RELEASED_YET
import com.github.damontecres.wholphin.services.NO_RELEASE_FOUND_YET
import com.github.damontecres.wholphin.services.RequestProgressRecord
import com.github.damontecres.wholphin.services.RequestStageKind
import com.github.damontecres.wholphin.services.RequestStatusItem
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** What a title that can't be downloaded yet says: [label] on badges, buttons and rows, [detail] under a row's status. */
internal data class ReleaseStatus(
    val label: String,
    val detail: String,
)

/** The title is out, but nothing to download has appeared */
internal val NO_RELEASE_YET =
    ReleaseStatus("No release yet", "No release found yet. It will be added automatically when one appears.")

private val NO_DATE_YET =
    ReleaseStatus("Not out yet", "No release date yet. It will be added automatically after it's released.")

internal val NEXT_EPISODE_NOT_DATED =
    ReleaseStatus("Next episode not dated yet", "It will be added automatically as episodes come out.")

/** The service's "YYYY-MM-DD" is a calendar day. Read as a UTC instant it would move to the day before in the US. */
internal fun releaseDay(date: String?): LocalDate? = date?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

internal fun movieRelease(
    date: LocalDate?,
    today: LocalDate,
): ReleaseStatus =
    when {
        date == null -> NO_DATE_YET

        date.isAfter(
            today,
        ) -> ReleaseStatus("Not out until ${shortDate(date, today)}", "It will be added automatically after it's released.")

        else -> NO_RELEASE_YET
    }

/**
 * A show waiting for its next episode on [date]. [season] is given when that episode starts a season; season 1 and
 * [premiere] without a season are the show's own premiere. A show with episodes [inLibrary] is never "Not out yet".
 */
internal fun showRelease(
    date: LocalDate?,
    today: LocalDate,
    premiere: Boolean,
    season: Int? = null,
    inLibrary: Boolean = false,
): ReleaseStatus {
    if (date == null || date.isBefore(today)) return if (inLibrary) NEXT_EPISODE_NOT_DATED else NO_DATE_YET
    val day = shortDate(date, today)
    val label =
        when {
            !premiere -> "Next episode $day"
            season != null && season > 1 -> "Season $season premieres $day"
            else -> "Premieres $day"
        }
    return ReleaseStatus(label, "It will be added automatically as episodes come out.")
}

/**
 * The release wording for a member's own request, or null when it isn't waiting for a release (or part of it can
 * already be watched).
 */
internal fun RequestStatusItem.releaseStatus(
    live: RequestProgressRecord?,
    clock: Instant,
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate = clock.atZone(zone).toLocalDate(),
): ReleaseStatus? {
    if (partlyWatchable(live)) return null
    if (live == null) return if (stage.kind == RequestStageKind.UNRELEASED) movieRelease(availabilityDate, today) else null
    if (live.stage != "waiting") return null
    return when (live.detail) {
        NO_RELEASE_FOUND_YET -> {
            NO_RELEASE_YET
        }

        NOT_RELEASED_YET -> {
            if (request.type == "tv") {
                val next = live.schedule?.next
                // Once that time has passed the episode is out, so it is no longer when the show comes
                val airs =
                    live.schedule
                        ?.nextAiring
                        ?.let { runCatching { Instant.parse(it) }.getOrNull() }
                        ?.takeUnless { it.isBefore(clock) }
                showRelease(
                    airs?.atZone(zone)?.toLocalDate(),
                    today,
                    // Season 0 holds specials, which don't premiere
                    premiere = next?.episode == 1 && next.season > 0,
                    season = next?.season,
                    inLibrary = (live.episodes?.imported ?: 0) > 0,
                )
            } else {
                movieRelease(releaseDay(live.releaseDate) ?: availabilityDate, today)
            }
        }

        else -> {
            null
        }
    }
}
