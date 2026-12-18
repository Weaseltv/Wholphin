package com.github.damontecres.wholphin.util

import org.jellyfin.sdk.model.api.BaseItemKind
import java.text.Normalizer
import java.util.UUID

/**
 * Fuzzy title search (owner, 2026-10-16). Jellyfin's search is a substring match on names with
 * punctuation turned into spaces, so "MASH" misses M*A*S*H ("m a s h") and "mob land" misses
 * MobLand. Search also matches the query against an index of the member's titles, compared as
 * [searchKey]s, and shows those matches first. The phone app follows the same rules, so the two
 * apps find the same titles in the same order: change them together.
 */
object FuzzySearch {
    /** The types the title index holds, among those Search shows. */
    val TYPES = setOf(BaseItemKind.MOVIE, BaseItemKind.SERIES, BaseItemKind.BOX_SET)

    /** The most exact, prefix and substring matches per type. */
    const val MAX_MATCHES = 50

    /** The most typo matches per type. */
    const val MAX_TYPOS = 10

    /** Shorter queries skip the index: one character matches nearly everything. */
    private const val MIN_QUERY = 2

    /** Shorter queries get no typo matches: "mash" would find Christmas and Flash. */
    private const val MIN_TYPO_QUERY = 5

    private val marks = Regex("\\p{M}+")
    private val word = Regex("[\\p{L}\\p{N}]+")

    private const val AMPERSAND_MASK =
        (1L shl ('a'.code - 'a'.code)) or
            (1L shl ('n'.code - 'a'.code)) or
            (1L shl ('d'.code - 'a'.code))

    private fun isAscii(text: String): Boolean {
        for (i in 0 until text.length) {
            if (text[i].code >= 128) return false
        }
        return true
    }

    private fun charBit(c: Char): Long =
        when {
            c in 'a'..'z' -> 1L shl (c.code - 'a'.code)
            c in '0'..'9' -> 1L shl (26 + c.code - '0'.code)
            else -> 1L shl (36 + (c.code and 15))
        }

    private fun computeCharMask(key: String): Long {
        var mask = 0L
        for (i in 0 until key.length) {
            mask = mask or charBit(key[i])
        }
        return mask
    }

    /** A title in the index, with its [key] and where each of its words starts in the key. */
    data class Entry(
        val id: UUID,
        val name: String,
        val type: BaseItemKind,
        val year: Int?,
    ) {
        val key: String
        val wordStarts: IntArray
        internal val charMask: Long

        init {
            if (isAscii(name)) {
                // Rebuilding thousands of saved entries on first open otherwise normalizes every
                // name and allocates regex matches, word lists and boxed offsets. ASCII is already
                // NFKD. As in words(), '&' expands before splitting, so A&B stays a single word.
                val text = StringBuilder(name.length)
                val starts = IntArray((name.length + 1) / 2) // at most one word per two characters, rounded up
                var count = 0
                var inWord = false
                var mask = 0L
                for (i in 0 until name.length) {
                    val c = name[i]
                    when {
                        c in 'a'..'z' -> {
                            if (!inWord) starts[count++] = text.length
                            text.append(c)
                            mask = mask or (1L shl (c.code - 'a'.code))
                            inWord = true
                        }

                        c in 'A'..'Z' -> {
                            if (!inWord) starts[count++] = text.length
                            val lc = (c.code + 32).toChar()
                            text.append(lc)
                            mask = mask or (1L shl (lc.code - 'a'.code))
                            inWord = true
                        }

                        c in '0'..'9' -> {
                            if (!inWord) starts[count++] = text.length
                            text.append(c)
                            mask = mask or (1L shl (26 + c.code - '0'.code))
                            inWord = true
                        }

                        c == '&' -> {
                            if (!inWord) starts[count++] = text.length
                            text.append("and")
                            mask = mask or AMPERSAND_MASK
                            inWord = true
                        }

                        else -> {
                            inWord = false
                        }
                    }
                }
                key = text.toString()
                wordStarts = starts.copyOf(count)
                charMask = mask
            } else {
                val words = words(name)
                key = words.joinToString("")
                wordStarts = words.runningFold(0) { start, part -> start + part.length }.dropLast(1).toIntArray()
                charMask = computeCharMask(key)
            }
        }
    }

    /** The index's matches for a query: exact, prefix and substring [matches], and [typos], each best first. */
    data class Ranked<T>(
        val matches: List<T>,
        val typos: List<T>,
        val hasExactTitle: Boolean = false,
        val hasMidWordExtension: Boolean = false,
    ) {
        val all: List<T> get() = matches + typos

        fun <R : Any> mapNotNull(transform: (T) -> R?) =
            Ranked(
                matches = matches.mapNotNull(transform),
                typos = typos.mapNotNull(transform),
                hasExactTitle = hasExactTitle,
                hasMidWordExtension = hasMidWordExtension,
            )
    }

    /**
     * [text] reduced to its letters and digits: "M*A*S*H", "M.A.S.H." and "mash" are all "mash",
     * "Mob Land" is "mobland", "Amélie" is "amelie" and "Law & Order" is "lawandorder". Unicode
     * aware, so titles in other scripts still match.
     */
    fun searchKey(text: String): String {
        if (isAscii(text)) {
            val sb = StringBuilder(text.length)
            for (i in 0 until text.length) {
                val c = text[i]
                when {
                    c in 'a'..'z' || c in '0'..'9' -> sb.append(c)
                    c in 'A'..'Z' -> sb.append((c.code + 32).toChar())
                    c == '&' -> sb.append("and")
                }
            }
            return sb.toString()
        }
        return words(text).joinToString("")
    }

    /** [text]'s words: runs of letters and digits, without accents or case, and with "&" as "and". */
    private fun words(text: String): List<String> =
        word
            .findAll(
                Normalizer
                    .normalize(text, Normalizer.Form.NFKD)
                    .replace(marks, "")
                    .lowercase()
                    .replace("&", "and"),
            ).map { it.value }
            .toList()

    /**
     * The [entries] that match [query]. A title whose key equals the query's ranks first, then one
     * that starts with it, then one that contains it; ties go to the shorter key, then the name. At
     * most [MAX_MATCHES] of each type. For queries of 5+ characters, titles with a word that starts
     * with the query give or take a typo or two are [Ranked.typos]: fewest edits first, then as above,
     * at most [MAX_TYPOS] of each type. Remaining ties keep [entries]' order.
     */
    fun rank(
        entries: List<Entry>,
        query: String,
        checkActive: (() -> Unit)? = null,
    ): Ranked<Entry> {
        val q = searchKey(query)
        val qLen = q.length
        if (qLen < MIN_QUERY) return Ranked(emptyList(), emptyList())
        val maxEdits =
            when {
                qLen < MIN_TYPO_QUERY -> 0
                qLen <= 8 -> 1
                else -> 2
            }
        val qMask = computeCharMask(q)
        val q0 = q[0]
        val q1 = q[1]
        val qStart2Mask = if (maxEdits == 2) charBit(q0) or charBit(q1) or charBit(q[2]) else 0L
        val matches = mutableListOf<Match>()
        val typos = mutableListOf<Match>()
        var hasExactTitle = false
        var hasMidWordExtension = false
        for (i in 0 until entries.size) {
            if (i and 63 == 0) checkActive?.invoke()
            val entry = entries[i]
            val missing = qMask and entry.charMask.inv()
            if (missing == 0L) {
                val key = entry.key
                val idx = key.indexOf(q)
                if (idx == 0) {
                    if (key.length == qLen) {
                        hasExactTitle = true
                        matches += Match(entry, 0)
                    } else {
                        if (!hasMidWordExtension && !containsInt(entry.wordStarts, qLen)) {
                            hasMidWordExtension = true
                        }
                        matches += Match(entry, 1)
                    }
                    continue
                } else if (idx > 0) {
                    matches += Match(entry, 2)
                    continue
                }
            }
            if (maxEdits == 0) continue
            if (maxEdits == 1) {
                // At least 2 distinct query characters absent from key -> impossible in 1 edit.
                if (missing and (missing - 1L) != 0L) continue
                if (entry.key.length < qLen - 1) continue
                if (matchesOneEditWord(q, q0, q1, entry)) {
                    typos += Match(entry, 1)
                }
            } else {
                // At least 3 distinct query characters absent from key -> impossible in 2 edits.
                val m1 = missing and (missing - 1L)
                if (m1 and (m1 - 1L) != 0L) continue
                if (entry.key.length < qLen - 2) continue
                twoEditWordDistance(q, qStart2Mask, entry)?.let { typos += Match(entry, it) }
            }
        }
        checkActive?.invoke()
        return Ranked(
            matches = best(matches, MAX_MATCHES),
            typos = best(typos, MAX_TYPOS),
            hasExactTitle = hasExactTitle,
            hasMidWordExtension = hasMidWordExtension,
        )
    }

    private fun containsInt(
        array: IntArray,
        value: Int,
    ): Boolean {
        for (v in array) {
            if (v == value) return true
            if (v > value) return false
        }
        return false
    }

    /**
     * A section's results: the [index]'s matches first, in their ranked order, then the [server]'s own
     * results (it can match on fields the index doesn't hold), then the index's typo matches, so a
     * guess never buries a real match. Each item once.
     */
    fun <T> merge(
        index: Ranked<T>,
        server: List<T>,
        id: (T) -> Any?,
    ): List<T> = (index.matches + server + index.typos).distinctBy(id)

    /** A match and its tier (exact, prefix, substring) or number of edits (typos). */
    private class Match(
        val entry: Entry,
        val rank: Int,
    )

    private fun best(
        matches: List<Match>,
        perType: Int,
    ): List<Entry> {
        val counts = mutableMapOf<BaseItemKind, Int>()
        return matches
            .sortedWith(compareBy<Match>({ it.rank }, { it.entry.key.length }, { it.entry.name }))
            .filter {
                val count = (counts[it.entry.type] ?: 0) + 1
                counts[it.entry.type] = count
                count <= perType
            }.map { it.entry }
    }

    /**
     * The fewest edits that turn [q] into the start of [key] from one of its [wordStarts], or null
     * when that's more than [maxEdits].
     */
    internal fun typoDistance(
        q: String,
        key: String,
        wordStarts: IntArray,
        maxEdits: Int,
    ): Int? {
        var best: Int? = null
        val minRem = q.length - maxEdits
        for (start in wordStarts) {
            if (key.length - start < minRem) break
            val d = prefixDistance(q, key, start, maxEdits) ?: continue
            if (best == null || d < best) best = d
            if (best == 0) return 0
        }
        return best
    }

    /**
     * The fewest edits that turn [q] into some prefix of [key] from [start] (edit distance with a free
     * end), or null when that's more than [maxEdits].
     */
    internal fun prefixDistance(
        q: String,
        key: String,
        start: Int,
        maxEdits: Int,
    ): Int? =
        when (maxEdits) {
            0 -> {
                if (key.length - start >= q.length && regionEqual(q, 0, key, start, q.length)) 0 else null
            }

            1 -> {
                prefixDist1(q, 0, key, start)
            }

            2 -> {
                prefixDist2(q, 0, key, start)
            }

            else -> {
                // A prefix more than maxEdits longer than q is never close enough
                val length = minOf(key.length - start, q.length + maxEdits)
                if (length < q.length - maxEdits) {
                    null
                } else {
                    prefixDistanceDp(q, key, start, maxEdits, length, IntArray(length + 1), IntArray(length + 1))
                }
            }
        }

    private fun matchesOneEditWord(
        q: String,
        q0: Char,
        q1: Char,
        entry: Entry,
    ): Boolean {
        val key = entry.key
        val keyLen = key.length
        val minRem = q.length - 1
        for (start in entry.wordStarts) {
            if (keyLen - start < minRem) break
            // Necessary condition for <= 1 edit when q.length >= 5 and rem >= 4:
            // at least one of q[0..1] must match key[start..start+1].
            val c0 = key[start]
            val c1 = key[start + 1]
            if (c0 != q0 && c0 != q1 && c1 != q0 && c1 != q1) continue
            if (prefixDist1(q, 0, key, start) != null) return true
        }
        return false
    }

    private fun twoEditWordDistance(
        q: String,
        qStart2Mask: Long,
        entry: Entry,
    ): Int? {
        val key = entry.key
        val keyLen = key.length
        val minRem = q.length - 2
        var best: Int? = null
        for (start in entry.wordStarts) {
            if (keyLen - start < minRem) break
            // Necessary condition for <= 2 edits when q.length >= 9 and rem >= 7:
            // at least one of q[0..2] must appear in key[start..start+2].
            val startMask = charBit(key[start]) or charBit(key[start + 1]) or charBit(key[start + 2])
            if (startMask and qStart2Mask == 0L) continue
            val d = prefixDist2(q, 0, key, start) ?: continue
            // rank already checked for an exact substring, so one edit is optimal.
            if (d <= 1) return d
            best = d
        }
        return best
    }

    private fun regionEqual(
        q: String,
        qOff: Int,
        key: String,
        kOff: Int,
        len: Int,
    ): Boolean {
        for (i in 0 until len) {
            if (q[qOff + i] != key[kOff + i]) return false
        }
        return true
    }

    /** Exact zero-allocation prefix edit distance for maxEdits = 1 using the LCP identity. */
    private fun prefixDist1(
        q: String,
        qOff: Int,
        key: String,
        kOff: Int,
    ): Int? {
        val qRem = q.length - qOff
        val kRem = key.length - kOff
        if (kRem < qRem - 1) return null
        var i = 0
        val lim = if (qRem < kRem) qRem else kRem
        while (i < lim && q[qOff + i] == key[kOff + i]) i++
        if (i == qRem) return 0
        val tailQ = qRem - i
        val tailK = kRem - i
        // Delete q[qOff + i]
        if (regionEqual(q, qOff + i + 1, key, kOff + i, tailQ - 1)) return 1
        // Substitute q[qOff + i]
        if (tailK >= tailQ && regionEqual(q, qOff + i + 1, key, kOff + i + 1, tailQ - 1)) return 1
        // Insert key[kOff + i]
        if (tailK > tailQ && regionEqual(q, qOff + i, key, kOff + i + 1, tailQ)) return 1
        return null
    }

    /** Exact zero-allocation prefix edit distance for maxEdits = 2 using the LCP identity. */
    private fun prefixDist2(
        q: String,
        qOff: Int,
        key: String,
        kOff: Int,
    ): Int? {
        val qRem = q.length - qOff
        val kRem = key.length - kOff
        if (kRem < qRem - 2) return null
        var i = 0
        val lim = if (qRem < kRem) qRem else kRem
        while (i < lim && q[qOff + i] == key[kOff + i]) i++
        if (i == qRem) return 0
        val qNext = qOff + i
        val kNext = kOff + i
        val tailQ = qRem - i
        val tailK = kRem - i
        if (tailK == 0) return if (tailQ <= 2) tailQ else null
        var best = 3
        prefixDist1(q, qNext + 1, key, kNext)?.let { d ->
            if (d == 0) return 1
            best = 2
        }
        prefixDist1(q, qNext + 1, key, kNext + 1)?.let { d ->
            if (d == 0) return 1
            best = 2
        }
        prefixDist1(q, qNext, key, kNext + 1)?.let { d ->
            if (d == 0) return 1
            best = 2
        }
        return if (best <= 2) best else null
    }

    private fun prefixDistanceDp(
        q: String,
        key: String,
        start: Int,
        maxEdits: Int,
        length: Int,
        first: IntArray,
        second: IntArray,
    ): Int? {
        var previous = first
        var current = second
        for (j in 0..length) previous[j] = j
        for (i in 1..q.length) {
            current[0] = i
            var rowMin = i
            for (j in 1..length) {
                val substitute = previous[j - 1] + if (q[i - 1] == key[start + j - 1]) 0 else 1
                current[j] = minOf(substitute, previous[j] + 1, current[j - 1] + 1)
                if (current[j] < rowMin) rowMin = current[j]
            }
            // A row's best never improves further down, so give up early
            if (rowMin > maxEdits) return null
            val swap = previous
            previous = current
            current = swap
        }
        var best = previous[0]
        for (j in 1..length) best = minOf(best, previous[j])
        return best.takeIf { it <= maxEdits }
    }
}
