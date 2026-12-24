package com.github.damontecres.wholphin.ui.discover

import com.github.damontecres.wholphin.data.model.SeerrAvailability
import com.github.damontecres.wholphin.data.model.TitleKey
import com.github.damontecres.wholphin.services.NOT_RELEASED_YET
import com.github.damontecres.wholphin.services.NO_RELEASE_FOUND_YET
import com.github.damontecres.wholphin.services.RequestProgressRecord
import com.github.damontecres.wholphin.services.TitleProgress
import com.github.damontecres.wholphin.services.progressStageLabel
import java.time.LocalDate

internal fun Set<TitleKey>.withoutOwnProgress(records: Collection<RequestProgressRecord>): Set<TitleKey> =
    this - records.map { TitleKey(it.mediaType, it.tmdbId) }.toSet()

internal data class TitleStatus(
    val badge: String,
    val detail: String,
    val button: String,
) {
    /** A partial series keeps its existing Go to and season actions. */
    fun blockedButton(availability: SeerrAvailability) = button.takeIf { availability == SeerrAvailability.PROCESSING }

    fun explanation(processing: Boolean) = if (processing) "Already on the way. $detail" else detail
}

internal fun TitleProgress.status(today: LocalDate = LocalDate.now()): TitleStatus? {
    if (!tracked || stage == null || stage == "pending_approval" || stage == "approved") return null
    val aired = episodes?.total ?: 0
    val release =
        when {
            stage != "waiting" -> {
                null
            }

            detail == NO_RELEASE_FOUND_YET -> {
                NO_RELEASE_YET
            }

            detail != NOT_RELEASED_YET -> {
                null
            }

            type == "tv" -> {
                // Episodes already in the library mean the show isn't new, even when none count as out
                val inLibrary = (episodes?.imported ?: 0) > 0
                showRelease(releaseDay(releaseDate), today, premiere = aired == 0 && !inLibrary, inLibrary = inLibrary)
            }

            else -> {
                movieRelease(releaseDay(releaseDate), today)
            }
        }
    val label = release?.label ?: progressStageLabel(stage, detail) ?: return null
    val suffix =
        buildString {
            val imported = episodes?.imported
            if (type == "tv" && aired > 0 && imported != null && imported in 0..aired) {
                append(" · $imported of $aired episodes")
            }
            if (stale) append(" · Last known status")
        }
    val explanation =
        when {
            release == NO_RELEASE_YET -> release.detail
            detail == "download_failed_retrying" -> "$label · The previous download had a problem. Waiting for its replacement."
            else -> label
        }
    // A gray "Not out until …" alone looks broken: say why this title can't be requested (owner, 2026-12-24)
    val button =
        when (release) {
            null -> label

            // " yet" would squeeze the buttons beside it
            NEXT_EPISODE_NOT_DATED -> "Already requested · Next episode not dated"

            else -> "Already requested · $label"
        }
    return TitleStatus(label + suffix, explanation + suffix, button)
}
