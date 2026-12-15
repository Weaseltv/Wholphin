package com.github.damontecres.wholphin.ui.discover

import com.github.damontecres.wholphin.data.model.SeerrAvailability
import com.github.damontecres.wholphin.data.model.TitleKey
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
    val noRelease = stage == "waiting" && detail == "no_release_found_yet"
    val notOut = stage == "waiting" && detail == "not_released_yet"
    val label =
        when {
            noRelease -> "No release yet"
            notOut -> "Not out yet"
            else -> progressStageLabel(stage, detail) ?: return null
        }
    val date = if (notOut) releaseDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() } else null
    val suffix =
        buildString {
            if (date != null) append(" · Coming ${shortDate(date, today)}")
            val aired = episodes?.total ?: 0
            val imported = episodes?.imported
            if (type == "tv" && aired > 0 && imported != null && imported in 0..aired) {
                append(" · $imported of $aired episodes")
            }
            if (stale) append(" · Last known status")
        }
    val explanation =
        when {
            noRelease -> "No release found yet. It will be added automatically when one appears."
            detail == "download_failed_retrying" -> "$label · The previous download had a problem. Waiting for its replacement."
            else -> label
        }
    return TitleStatus(label + suffix, explanation + suffix, label)
}
