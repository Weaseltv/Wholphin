package com.github.damontecres.wholphin.ui.components

import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.services.CollectionGroups
import com.github.damontecres.wholphin.util.BlockingList
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.UserItemDataDto
import java.util.UUID

/** One immutable display order, shared by ALL and the shortcuts. Status updates never regroup. */
internal class CollectionIndex private constructor(
    val cards: BlockingList<BaseItem>,
    private val groups: Map<String, IntRange>,
) {
    val titles = groups.keys.toList()

    private val shortcuts by lazy {
        // A normal shortcut is a slice of All. A collection with a second group tag
        // belongs in both shortcuts, while its first tag still sets its position in All.
        val overlapping = mutableSetOf<String>()
        for (card in cards) {
            val tags = card.data.tags ?: continue
            if (tags.size < 2) continue
            var first = true
            for (tag in tags) {
                if (!tag.startsWith(CollectionGroups.TAG_PREFIX) || tag.length == CollectionGroups.TAG_PREFIX.length) continue
                if (!first) overlapping += tag.removePrefix(CollectionGroups.TAG_PREFIX)
                first = false
            }
        }
        groups.mapValues { (title, range) ->
            if (title in overlapping) {
                val tag = CollectionGroups.tag(title)
                BlockingList.of(cards.filter { tag in it.data.tags.orEmpty() })
            } else {
                BlockingList.of(cards.subList(range.first, range.last + 1))
            }
        }
    }

    fun shown(group: String?): BlockingList<BaseItem> = if (group == null) cards else shortcuts[group] ?: BlockingList.of(emptyList())

    /** Status-only copies share the group ranges and card order of the query they came from. */
    fun sameQuery(other: CollectionIndex): Boolean = this === other || groups === other.groups

    fun withMarks(marks: Map<UUID, UserItemDataDto?>): CollectionIndex = withStatus(marks, emptyMap())

    /**
     * Apply status by ID without regrouping. A null [deletable] leaves the first query's
     * permissions alone. Otherwise only explicit grants count, even after a favorite edit.
     */
    fun withStatus(
        marks: Map<UUID, UserItemDataDto?>,
        counts: Map<UUID, Int>,
        deletable: Set<UUID>? = null,
    ): CollectionIndex {
        var changed: MutableList<BaseItem>? = null
        cards.forEachIndexed { index, card ->
            val mark = marks[card.id] ?: card.data.userData
            val count = counts[card.id] ?: card.data.childCount
            val canDelete =
                when {
                    deletable == null -> card.data.canDelete
                    card.id in deletable -> true
                    else -> null
                }
            if (mark != card.data.userData || count != card.data.childCount || canDelete != card.data.canDelete) {
                val copy = changed ?: cards.toMutableList().also { changed = it }
                copy[index] = card.copy(data = card.data.copy(userData = mark, childCount = count, canDelete = canDelete))
            }
        }
        return changed?.let { CollectionIndex(BlockingList.of(it), groups) } ?: this
    }

    companion object {
        fun build(
            buckets: Map<String?, List<BaseItemDto>>,
            useSeries: Boolean,
            previous: CollectionIndex?,
            deferredDelete: Boolean = false,
        ): CollectionIndex {
            val known = previous?.cards?.associateBy { it.id }
            val cards = ArrayList<BaseItem>()
            val groups = linkedMapOf<String, IntRange>()
            for ((title, items) in buckets) {
                val start = cards.size
                for (dto in items) {
                    val old = known?.get(dto.id)
                    // The alphabet uses the display name. Jellyfin has already applied its sort name.
                    // Marks and title counts come from the later status pass; until then a known card keeps its own.
                    val marks = dto.userData ?: old?.data?.userData
                    val count = dto.childCount ?: old?.data?.childCount
                    // Only a projection that deliberately omitted the field can retain its last
                    // value. A full response without a grant must clear an earlier grant.
                    val canDelete = dto.canDelete ?: if (deferredDelete) old?.data?.canDelete else null
                    val data =
                        if (dto.sortName == null && dto.userData == marks && dto.childCount == count && dto.canDelete == canDelete) {
                            dto
                        } else {
                            dto.copy(sortName = null, userData = marks, childCount = count, canDelete = canDelete)
                        }
                    cards += if (old != null && old.data == data) old else BaseItem(data, useSeries)
                }
                if (title != null) groups[title] = start until cards.size
            }
            if (previous != null && cards.size == previous.cards.size && cards.indices.all { cards[it] === previous.cards[it] }) {
                return previous
            }
            return CollectionIndex(BlockingList.of(cards), groups)
        }
    }
}

internal fun collectionPosition(
    items: List<BaseItem?>,
    id: UUID?,
    previous: Int,
): Int {
    if (items.isEmpty()) return 0
    if (id != null && items.getOrNull(previous)?.id != id) {
        val moved = items.indexOfFirst { it?.id == id }
        if (moved >= 0) return moved
    }
    return previous.coerceIn(items.indices)
}
