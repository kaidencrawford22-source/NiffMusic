package com.music.bitchord.data.settings

import com.music.bitchord.data.model.MoodGenre
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Canonical persistence key for an Explore [MoodGenre] category.
 *
 * Uses `browseId` and `params` together because YouTube Music routes many
 * mood/genre pages through the same `FEmusic_moods_and_genres_category`
 * `browseId` differentiated only by `params`.
 */
fun MoodGenre.exploreCategoryKey(): String = "$browseId|${params.orEmpty()}"

/**
 * Pure persistence, partitioning, and drag-reorder helpers for pinned
 * categories in the Explore tab.
 */
object ExploreCategoryPins {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    private val listSerializer = ListSerializer(String.serializer())

    fun encode(keys: List<String>): String =
        json.encodeToString(listSerializer, keys.filter { it.isNotBlank() }.distinct())

    /** Returns an empty list for missing or corrupted storage values. */
    fun decode(stored: String?): List<String> {
        if (stored.isNullOrBlank()) return emptyList()
        return runCatching {
            json.decodeFromString(listSerializer, stored)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }.getOrDefault(emptyList())
    }

    /**
     * Toggles [key] in [pinnedKeys], preserving existing pin order when adding
     * (appended to the end of the pinned strip) or removing.
     */
    fun toggle(pinnedKeys: List<String>, key: String): List<String> {
        if (key.isBlank()) return pinnedKeys
        return if (key in pinnedKeys) {
            pinnedKeys.filterNot { it == key }
        } else {
            pinnedKeys + key
        }
    }

    /**
     * Applies a user drag reorder of the currently visible pinned keys while
     * keeping any temporarily absent keys (for example, if a server response
     * briefly omitted a category) intact at the end.
     */
    fun reorder(pinnedKeys: List<String>, reorderedVisibleKeys: List<String>): List<String> {
        val visible = reorderedVisibleKeys.filter { it.isNotBlank() }.distinct()
        val visibleSet = visible.toHashSet()
        val preserved = pinnedKeys.filterNot { it in visibleSet }
        return visible + preserved
    }

    /**
     * Splits live Explore categories into `(pinned, unpinned)`.
     *
     * - Duplicate server entries are removed by [exploreCategoryKey].
     * - `pinned` follows the user's exact saved [pinnedKeys] order; keys that
     *   no longer appear in [items] are skipped without leaving gaps.
     * - `unpinned` keeps the server's original order.
     */
    fun partition(
        items: List<MoodGenre>,
        pinnedKeys: List<String>,
    ): Pair<List<MoodGenre>, List<MoodGenre>> {
        val unique = items.distinctBy { it.exploreCategoryKey() }
        if (pinnedKeys.isEmpty()) return emptyList<MoodGenre>() to unique

        val byKey = unique.associateBy { it.exploreCategoryKey() }
        val pinned = pinnedKeys.mapNotNull { byKey[it] }
        if (pinned.isEmpty()) return emptyList<MoodGenre>() to unique

        val pinnedSet = pinned.mapTo(HashSet()) { it.exploreCategoryKey() }
        val unpinned = unique.filterNot { it.exploreCategoryKey() in pinnedSet }
        return pinned to unpinned
    }
}
