package com.github.damontecres.wholphin.ui.search

import com.github.damontecres.wholphin.ui.detail.CardGridItem
import org.jellyfin.sdk.model.api.BaseItemKind

/** Primary search filters stay visible; optional Collections/Requests remain in View options. */
val PrimarySearchTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES, BaseItemKind.EPISODE, BaseItemKind.PERSON)

/** A broad, single-character lookup waits a little longer. Submit and voice bypass this delay. */
internal fun searchDelayMs(query: String): Long = if (query.trim().length < 2) 450L else 275L

/**
 * Main Search only: a [isWholeEdit] change waits this long, then only for local ranks already under way,
 * never past [searchDelayMs]. Long enough for the rest of a programmatic edit, such as a clear before a write.
 */
internal const val WHOLE_EDIT_DELAY_MS = 100L

/**
 * Whether [next] replaced [previous] in a way no single key press can: two or more characters arrived in one
 * change outside an IME composition, and the text does not end at a word break. A paste or a whole-text
 * replacement from a remote or an accessibility service. Typing a key, even over a selection, deleting and
 * one-letter corrections insert at most one character and keep the ordinary typing pause.
 */
internal fun isWholeEdit(
    previous: String,
    next: String,
    composing: Boolean = false,
): Boolean {
    if (composing || next.trim().length < 2 || next.last().isWhitespace()) return false
    val prefix = previous.commonPrefixWith(next).length
    val suffix = previous.substring(prefix).commonSuffixWith(next.substring(prefix)).length
    return next.codePointCount(prefix, next.length - suffix) >= 2
}

/** Resolve the selected card before replacing an adapter's list, including same-size reorders. */
internal fun searchSelection(
    before: List<CardGridItem?>,
    after: List<CardGridItem?>,
    position: Int,
): Int? {
    val selected = before.getOrNull(position)?.gridId ?: return null
    return after.indexOfFirst { it?.gridId == selected }.takeIf { it >= 0 }
}
