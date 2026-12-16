package com.github.damontecres.wholphin.services

import org.jellyfin.sdk.model.api.BaseItemDto

/**
 * The Collections page's group shortcuts. Every collection on the server carries one
 * "WeaselPlex Group: <group>" tag; other WeaselPlex tags are internal and ignored.
 */
object CollectionGroups {
    const val TAG_PREFIX = "WeaselPlex Group: "

    /** The owner's order (revised 2026-10-14). Groups that aren't listed follow it, by name. */
    private val order =
        listOf(
            "New & Trending",
            "Moods & Picks",
            "TV Binges",
            "Top Episodes",
            "Based On",
            "Charts & Awards",
            "Sports",
            "Studios",
            "TV Networks",
            "Actors & Directors",
            "Franchises & Universes",
            "Streaming Services",
        )

    private val groupOrder = compareBy<String>({ order.indexOf(it).takeIf { index -> index >= 0 } ?: order.size }, { it })

    internal val firstGroup: String get() = order.first()

    /** The groups that [collections] belong to, in the owner's order. Groups with no collections are left out. */
    fun groups(collections: List<BaseItemDto>): List<String> =
        collections
            .mapNotNull(::group)
            .distinct()
            .sortedWith(groupOrder)

    /** Keep the server's sort within each bucket. Only the distinct group names need sorting. */
    internal fun buckets(
        collections: List<BaseItemDto>,
        optimized: Boolean = true,
    ): Map<String?, List<BaseItemDto>> =
        if (optimized) {
            collections.groupBy(::group).toSortedMap(nullsLast(groupOrder))
        } else {
            collections.sortedWith(compareBy(nullsLast(groupOrder)) { group(it) }).groupBy(::group)
        }

    /** Untagged collections go last, after the approved groups and alphabetized extra groups. */
    fun inGroupOrder(collections: List<BaseItemDto>): List<BaseItemDto> = buckets(collections).values.flatten()

    private fun group(collection: BaseItemDto): String? =
        collection.tags
            ?.firstOrNull { it.startsWith(TAG_PREFIX) && it.length > TAG_PREFIX.length }
            ?.removePrefix(TAG_PREFIX)

    fun tag(group: String) = TAG_PREFIX + group
}
