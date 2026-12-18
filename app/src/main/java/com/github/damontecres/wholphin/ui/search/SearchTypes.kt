package com.github.damontecres.wholphin.ui.search

import com.github.damontecres.wholphin.ui.detail.CardGridItem
import org.jellyfin.sdk.model.api.BaseItemKind

/** Primary search filters stay visible; optional Collections/Requests remain in View options. */
val PrimarySearchTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES, BaseItemKind.EPISODE, BaseItemKind.PERSON)

/** A broad, single-character lookup waits a little longer. Submit and voice bypass this delay. */
internal fun searchDelayMs(query: String): Long = if (query.trim().length < 2) 450L else 275L

/**
 * Main Search and Requests: a [isWholeEdit] change waits one frame (16 ms) so programmatic replacements
 * coalesce cleanly, then only for local ranks already under way, never past [searchDelayMs].
 */
internal const val WHOLE_EDIT_DELAY_MS = 16L

/**
 * Window for detecting an input method or remote that clears the field right before writing the next key,
 * so clear-then-write still counts as ordinary typing instead of a whole-text replacement.
 */
internal const val CLEAR_WINDOW_MS = 100L

/** Exact title match (>= 3 chars) with no mid-word extension in the local title index. */
internal const val TYPING_EXACT_DELAY_MS = 25L

/** Exact title match (>= 3 chars) that is also a mid-word prefix of a longer indexed title. */
internal const val TYPING_EXACT_MID_WORD_DELAY_MS = 180L

/** Non-exact >= 3-char typing pause (mid-word prefix, typo, server-only, episode, person, or cold index). */
internal const val TYPING_NON_EXACT_DELAY_MS = 215L

/**
 * Index-aware adaptive debounce for letter-by-letter typing in Main Search:
 * - < 2 chars: 450 ms (unchanged)
 * - 2 chars: 275 ms (unchanged)
 * - >= 3 chars, exact title match with no mid-word extension (and no trailing space): 25 ms
 * - >= 3 chars, exact title match with a mid-word extension: 180 ms
 * - >= 3 chars, non-exact / trailing whitespace / cold index: 215 ms
 */
internal fun adaptiveSearchDelayMs(
    query: String,
    hasExactTitle: Boolean,
    hasMidWordExtension: Boolean,
): Long {
    val trimmed = query.trim()
    return when {
        trimmed.length < 2 -> 450L
        trimmed.length == 2 -> 275L
        query.last().isWhitespace() -> TYPING_NON_EXACT_DELAY_MS
        hasExactTitle && !hasMidWordExtension -> TYPING_EXACT_DELAY_MS
        hasExactTitle -> TYPING_EXACT_MID_WORD_DELAY_MS
        else -> TYPING_NON_EXACT_DELAY_MS
    }
}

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
