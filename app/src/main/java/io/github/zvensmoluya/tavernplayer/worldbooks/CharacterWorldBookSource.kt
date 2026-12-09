package io.github.zvensmoluya.tavernplayer.worldbooks

import io.github.zvensmoluya.tavernplayer.content.*
import kotlinx.serialization.json.*

internal fun WorldBookEntryDefinition.displayTitle(index: Int): String = comment.ifBlank { name }.ifBlank { "内容 ${index + 1}" }

/** Keep the embedded Character Book's original fields for standalone export. */
internal fun CharacterAsset.worldBookSource(book: WorldBookDefinition): JsonObject {
    val data = if (cardGeneration == CharacterCardGeneration.V1) rawCard else rawCard["data"] as? JsonObject
    val embedded = data?.get("character_book") as? JsonObject
    if (embedded != null && worldBooks.singleOrNull()?.id == book.id) {
        val entries = (embedded["entries"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        if (entries.size == book.entries.size) {
            val ids = entries.mapIndexed { index, entry -> (entry["id"] as? JsonPrimitive)?.contentOrNull ?: index.toString() }
            // Standalone books require unique entry IDs. Some character cards reuse them.
            val exportable = if (ids.distinct().size == ids.size) entries else entries.mapIndexed { index, entry ->
                JsonObject(entry + ("id" to JsonPrimitive(index)))
            }
            return JsonObject(embedded + ("entries" to JsonArray(exportable)))
        }
    }
    return buildJsonObject {
        put("description", book.description)
        book.scanDepth?.let { put("scan_depth", it) }
        book.tokenBudget?.let { put("token_budget", it) }
        book.recursiveScanning?.let { put("recursive_scanning", it) }
        put("extensions", book.extensions)
        putJsonArray("entries") {
            book.entries.forEachIndexed { index, e -> add(buildJsonObject {
                put("id", index)
                put("name", e.name)
                put("comment", e.comment)
                put("content", e.content)
                put("enabled", e.enabled)
                put("keys", JsonArray(e.keys.map(::JsonPrimitive)))
                put("secondary_keys", JsonArray(e.secondaryKeys.map(::JsonPrimitive)))
                put("constant", e.constant)
                put("selective", e.selective)
                put("insertion_order", e.insertionOrder)
                e.priority?.let { put("priority", it) }
                put("use_regex", e.useRegex)
                e.caseSensitive?.let { put("case_sensitive", it) }
                putJsonObject("extensions") {
                    e.extensions.forEach { (k, v) -> put(k, v) }
                    put("position", e.position.ordinal)
                    put("role", e.role.name.lowercase())
                    put("depth", e.depth)
                    put("outlet_name", e.outletName)
                    put("selectiveLogic", when (e.effectiveSecondaryLogic) {
                        WorldBookSecondaryLogic.AND_ANY -> 0
                        WorldBookSecondaryLogic.NOT_ALL -> 1
                        WorldBookSecondaryLogic.NOT_ANY -> 2
                        WorldBookSecondaryLogic.AND_ALL -> 3
                    })
                    put("probability", e.probability)
                    put("useProbability", e.useProbability)
                    put("group", e.group)
                    put("group_override", e.groupOverride)
                    put("group_weight", e.groupWeight)
                    put("use_group_scoring", e.useGroupScoring)
                    put("exclude_recursion", e.excludeRecursion)
                    put("prevent_recursion", e.preventRecursion)
                    if ("delay_until_recursion" !in e.extensions) put("delay_until_recursion", e.delayUntilRecursion)
                    e.scanDepth?.let { put("scan_depth", it) }
                    e.matchWholeWords?.let { put("match_whole_words", it) }
                    put("sticky", e.sticky)
                    put("cooldown", e.cooldown)
                    put("delay", e.delay)
                }
            }) }
        }
    }
}
