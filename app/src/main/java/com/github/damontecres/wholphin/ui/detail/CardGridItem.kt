package com.github.damontecres.wholphin.ui.detail

/**
 * An item shown in a card grid: its stable id, whether the remote's play key plays it, and the name its first letter
 * is taken from for the letter jump bar. Compose-free (no-Compose UI, 2026-11-22): used by both the old `CardGrid` and
 * the View `CardGridView`.
 */
interface CardGridItem {
    val gridId: String
    val playable: Boolean
    val sortName: String
}

/** Genres and studios already have every visible card in order. Never scan a network pager this way. */
internal fun List<CardGridItem>.loadedLetterPosition(letter: Char): Int {
    if (isEmpty()) return -1
    if (letter == '#') return 0
    val target = letter.uppercaseChar()
    var following = -1
    forEachIndexed { index, item ->
        val initial = item.sortName.firstOrNull()?.uppercaseChar() ?: return@forEachIndexed
        if (initial == target) return index
        if (following < 0 && initial in 'A'..'Z' && initial > target) following = index
    }
    return if (following >= 0) following else lastIndex
}
