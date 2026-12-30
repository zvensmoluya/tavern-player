package io.github.zvensmoluya.tavernplayer.content

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// PromptCompiler resolves these slots by identifier, even when the imported marker flag is absent.
private val structuralIds = defaultPromptDefinitions().filter { it.marker }.mapTo(mutableSetOf()) { it.identifier }

val PresetPromptDefinition.isStructural: Boolean
    get() = marker || identifier in structuralIds

val PresetPromptDefinition.canRemove: Boolean
    get() = !isStructural && !isSPresetMetadata

// An ID-based edit cannot distinguish two rules that share the same ID.
fun PresetAsset.editableRegexes(): List<RegexDefinition> {
    val counts = regexScripts.groupingBy { it.id }.eachCount()
    return regexScripts.filter { counts[it.id] == 1 }
}

/** Preview and confirm the same immutable edit. Nothing is written until the player saves the draft. */
class PresetRemovalPlan internal constructor(
    internal val before: PresetAsset,
    internal val after: PresetAsset,
    val promptIds: Set<String>,
    val regexIds: Set<String>,
    val warnings: List<String>,
) {
    val count = before.prompts.size - after.prompts.size + before.regexScripts.size - after.regexScripts.size
    val isEmpty get() = count == 0
}

fun PresetAsset.planRemoval(
    promptIds: Set<String> = emptySet(),
    regexIds: Set<String> = emptySet(),
): PresetRemovalPlan {
    fun unchanged(vararg warnings: String) =
        PresetRemovalPlan(this, this, emptySet(), emptySet(), warnings.toList())

    val removed = prompts.filter { it.canRemove && it.identifier in promptIds }.mapTo(mutableSetOf()) { it.identifier }
    val rules = if (regexIds.isEmpty()) emptyList() else editableRegexes().filter { it.id in regexIds }
    if (removed.isEmpty() && rules.isEmpty()) return unchanged()
    val order = promptOrder.filterNot { it.identifier in removed }
    if (removed.isNotEmpty() && order.isEmpty()) return unchanged("请在预设顺序中至少保留一项，否则导出后无法重新导入。")

    val removedRules = rules.mapTo(mutableSetOf()) { it.id }
    val cleanup = PresetReferenceCleanup(removed, removedRules,
        clearRegexes = rules.isNotEmpty() && rules.size == regexScripts.size,
        originalRules = if (rules.isEmpty()) emptyList() else regexScripts,
    )
    val draft = copy(
        prompts = prompts.filterNot { it.identifier in removed },
        promptOrder = order,
        regexScripts = regexScripts.filterNot { it.id in removedRules },
    )
    // Leave the optimistic save revision and the immutable reset point untouched.
    val updated = PresetExporter.merge(draft, cleanup)
    cleanup.warnings += "不会改写其他提示词、宏和脚本中的引用，请检查它们是否仍然有效。"
    return PresetRemovalPlan(this, updated, removed, removedRules, cleanup.warnings.toList())
}

fun PresetAsset.remove(plan: PresetRemovalPlan): PresetAsset {
    require(this == plan.before) { "预设已修改，请重新选择要删除的内容。" }
    return plan.after
}

/** Touch only recognized bindings. Script bodies and opaque extensions are never searched or rewritten. */
internal class PresetReferenceCleanup(
    private val prompts: Set<String> = emptySet(),
    private val regexes: Set<String> = emptySet(),
    private val clearRegexes: Boolean = false,
    originalRules: List<RegexDefinition> = emptyList(),
) {
    val warnings = mutableSetOf<String>()
    private val removingRules get() = clearRegexes || regexes.isNotEmpty()
    private val generatedIds = originalRules.filter { it.raw.text("id") == null }.groupBy({ it.raw }, { it.id })

    fun clean(root: MutableMap<String, JsonElement>, definitions: List<PresetPromptDefinition>): List<PresetPromptDefinition> {
        // An empty legacy field would silently recreate a deleted main, nsfw or jailbreak on import.
        PresetImporter.LEGACY_PROMPT_FIELDS.forEach { (key, id) -> if (id in prompts) root.remove(key) }
        (root["prompt_order"] as? JsonArray)?.let { buckets ->
            root["prompt_order"] = JsonArray(buckets.map { item ->
                val bucket = item as? JsonObject ?: return@map item
                bucket.array("order") { order ->
                    JsonArray(order.filterNot { it.text("identifier")?.trim() in prompts })
                }.obj("xiaobai_ext") { extra ->
                    extra.obj("regexBindings") { it.array("scripts", ::rules) }
                }
            })
        }
        (root["regex_scripts"] as? JsonArray)?.let { root["regex_scripts"] = rules(it) }
        (root["extensions"] as? JsonObject)?.let { extensions ->
            // The exporter writes the canonical extensions.regex_scripts from the edited list.
            root["extensions"] = extensions.obj("SPreset", ::config).obj("baibaiToolkit") { toolkit ->
                toolkit.obj("regexGroups") { groups ->
                    groups.obj("scripts") { scripts ->
                        JsonObject(scripts.filterKeys { !clearRegexes && it !in regexes })
                    }
                }
            }
        }
        return definitions.map { prompt ->
            if (!prompt.isSPresetMetadata || prompt.content.isBlank()) return@map prompt
            val old = try {
                Json.parseToJsonElement(prompt.content)
            } catch (_: IllegalArgumentException) {
                warnings += "部分旧版配置无法解析，已按原样保留。"
                return@map prompt
            }
            val next = when {
                prompt.identifier == LEGACY_SETTINGS && old is JsonObject -> config(old)
                prompt.identifier == LEGACY_REGEX && old is JsonArray -> rules(old)
                else -> old
            }
            if (next == old) return@map prompt
            val text = next.toString()
            prompt.copy(content = text, raw = JsonObject(prompt.raw + ("content" to JsonPrimitive(text))))
        }
    }

    private fun rules(array: JsonArray): JsonArray {
        if (!removingRules) return array
        val occurrences = mutableMapOf<JsonObject, Int>()
        return JsonArray(array.mapNotNull { rule ->
            if (rule !is JsonObject) return@mapNotNull rule
            if (clearRegexes) return@mapNotNull null
            val id = rule.text("id")
            if (id != null) return@mapNotNull rule.takeUnless { id in regexes }
            // Missing IDs are synthesized at import. Preserve those IDs in matching legacy copies
            // before a deletion shifts their indexes, without guessing from another list's position.
            val ids = generatedIds[rule] ?: return@mapNotNull rule
            val occurrence = occurrences[rule] ?: 0
            occurrences[rule] = occurrence + 1
            val assigned = ids.getOrNull(occurrence) ?: return@mapNotNull rule
            if (assigned in regexes) null else JsonObject(rule + ("id" to JsonPrimitive(assigned)))
        })
    }

    private fun config(settings: JsonObject): JsonObject = settings
        .obj("ToolBindings") { bindings ->
            if (bindings.keys.any { it in prompts }) warnings += "关联的工具绑定会一并删除。"
            JsonObject(bindings - prompts)
        }
        .obj("MessageInjections", ::injections)
        .obj("RegexBinding") { it.array("regexes", ::rules) }

    private fun injections(entries: JsonObject): JsonObject {
        val removed = entries.filterKeys { it in prompts }
        if (removed.isEmpty()) return entries
        warnings += "关联的结构化示范及配对的调用或结果会一并移除。"
        val kept = entries - prompts
        // Split examples may put parallel calls and their replies in different prompt definitions.
        // Keep the rest of each binding, including reasoning, signatures and unrelated pairs.
        fun orphaned(property: String): Set<String> {
            fun Map<String, JsonElement>.ids() = values.flatMap { entry ->
                ((entry as? JsonObject)?.get(property) as? JsonArray).orEmpty()
                    .mapNotNull { it.callId(property) }
            }.toSet()
            return removed.ids() - kept.ids()
        }
        val calls = orphaned("toolCalls")
        val results = orphaned("toolResults")
        return JsonObject(kept.mapValues { (_, entry) ->
            if (entry !is JsonObject) return@mapValues entry
            entry.array("toolCalls") { rows -> JsonArray(rows.filterNot { it.callId("toolCalls") in results }) }
                .array("toolResults") { rows -> JsonArray(rows.filterNot { it.callId("toolResults") in calls }) }
        })
    }

    private fun JsonElement.callId(property: String): String? {
        val id = if (property == "toolCalls") text("id") else text("toolCallId")?.ifEmpty { null } ?: text("tool_call_id")
        return id?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun JsonElement.text(key: String) = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull

    private inline fun JsonObject.obj(key: String, edit: (JsonObject) -> JsonObject): JsonObject {
        val value = this[key] as? JsonObject ?: return this
        return JsonObject(this + (key to edit(value)))
    }

    private inline fun JsonObject.array(key: String, edit: (JsonArray) -> JsonArray): JsonObject {
        val value = this[key] as? JsonArray ?: return this
        return JsonObject(this + (key to edit(value)))
    }
}
