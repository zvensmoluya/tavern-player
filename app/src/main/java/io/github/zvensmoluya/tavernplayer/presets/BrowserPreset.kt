package io.github.zvensmoluya.tavernplayer.presets

import io.github.zvensmoluya.tavernplayer.content.*
import io.github.zvensmoluya.tavernplayer.conversation.BrowserRegex
import kotlinx.serialization.json.*

/** Only the helper contract crosses the bridge. Never pass through the imported connection or script source. */
internal fun PresetAsset.browserItem(): JsonObject = buildJsonObject {
    put("name", name)
    put("builtIn", builtIn)
    putJsonObject("preset") {
        put("settings", browserSettings())
        val definitions = prompts.associateBy { it.identifier }
        val used = promptOrder.mapTo(mutableSetOf()) { it.identifier }
        putJsonArray("prompts") {
            for (entry in promptOrder) definitions[entry.identifier]?.let { add(it.browserPrompt(entry.enabled)) }
        }
        putJsonArray("prompts_unused") {
            for (prompt in prompts) if (prompt.identifier !in used) {
                add(prompt.browserPrompt((prompt.raw["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true))
            }
        }
        putJsonObject("extensions") {
            put("regex_scripts", JsonArray(regexScripts.map(BrowserRegex::encode)))
            val helper = source.helper()
            putJsonObject("tavern_helper") {
                put("variables", helper["variables"] as? JsonObject ?: JsonObject(emptyMap()))
                put("scripts", scriptsView(helper["scripts"] as? JsonArray))
            }
        }
    }
}

private fun JsonObject.helper(): JsonObject = when (val raw = (get("extensions") as? JsonObject)?.get("tavern_helper")) {
    is JsonObject -> raw
    is JsonArray -> JsonObject(raw.mapNotNull {
        val pair = it as? JsonArray ?: return@mapNotNull null
        val key = (pair.firstOrNull() as? JsonPrimitive)?.content ?: return@mapNotNull null
        key to (pair.getOrNull(1) ?: return@mapNotNull null)
    }.toMap())
    else -> JsonObject(emptyMap())
}

private fun scriptsView(nodes: JsonArray?, depth: Int = 0): JsonArray = buildJsonArray {
    if (depth >= 16) return@buildJsonArray
    for (raw in nodes.orEmpty()) {
        val node = raw as? JsonObject ?: continue
        addJsonObject {
            for (key in listOf("id", "name", "type")) (node[key] as? JsonPrimitive)?.let { put(key, it) }
            put("enabled", (node["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true)
            (node["scripts"] as? JsonArray)?.let { put("scripts", scriptsView(it, depth + 1)) }
        }
    }
}

private fun mergeScripts(old: JsonArray, updates: JsonArray, depth: Int = 0): JsonArray {
    require(depth < 16 && updates.size == old.size) { "仅支持切换已有预设脚本" }
    return JsonArray(old.mapIndexed { index, raw ->
        val node = raw.jsonObject
        val update = updates[index].jsonObject
        require(update.keys.all { it in setOf("id", "name", "type", "enabled", "scripts") } &&
            listOf("id", "name", "type").all { update[it] == node[it] }) { "预设脚本身份已变化或修改了不支持的字段" }
        val result = node.toMutableMap()
        val enabled = update.getValue("enabled").jsonPrimitive.boolean
        if (enabled != (node["enabled"]?.jsonPrimitive?.booleanOrNull ?: true)) result["enabled"] = JsonPrimitive(enabled)
        if ("scripts" in node || "scripts" in update) {
            result["scripts"] = mergeScripts(node.getValue("scripts").jsonArray, update.getValue("scripts").jsonArray, depth + 1)
        }
        JsonObject(result)
    })
}

private fun JsonObject.withHelper(patch: JsonObject): JsonObject {
    val extensions = get("extensions")?.jsonObject ?: JsonObject(emptyMap())
    val original = extensions["tavern_helper"]
    val fields = helper().toMutableMap()
    patch["variables"]?.let { fields["variables"] = it.jsonObject }
    patch["scripts"]?.let {
        fields["scripts"] = mergeScripts(fields["scripts"]?.jsonArray ?: JsonArray(emptyList()), it.jsonArray)
    }
    val helper = if (original is JsonArray) JsonArray(fields.map { (key, value) ->
        JsonArray(listOf(JsonPrimitive(key), value))
    }) else JsonObject(fields)
    return JsonObject(this + ("extensions" to JsonObject(extensions + ("tavern_helper" to helper))))
}

private fun PresetPromptDefinition.browserPrompt(enabled: Boolean) = buildJsonObject {
    put("id", identifier)
    put("name", name)
    put("enabled", enabled)
    put("role", role.name.lowercase())
    if (!marker) put("content", content)
    if (marker || !systemPrompt) putJsonObject("position") {
        if (injectionPosition == PresetInjectionPosition.ABSOLUTE) {
            put("type", "in_chat")
            put("depth", injectionDepth)
            put("order", injectionOrder)
        } else put("type", "relative")
    }
    raw["extra"]?.let { put("extra", it) }
}

private val markers = setOf("worldInfoBefore", "personaDescription", "charDescription", "charPersonality",
    "scenario", "worldInfoAfter", "dialogueExamples", "chatHistory")
private val systemIds = setOf("main", "nsfw", "jailbreak", "enhanceDefinitions")

internal fun JsonObject.text(key: String): String =
    getValue(key).jsonPrimitive.also { require(it.isString) { "预设字段 $key 必须为字符串" } }.content

private fun PresetAsset.withPrompts(used: JsonArray, unused: JsonArray): PresetAsset {
    require(used.isNotEmpty()) { "预设需要有效的提示词顺序" }
    val definitions = prompts.associateBy { it.identifier }
    val orders = promptOrder.associateBy { it.identifier }
    val updated = linkedMapOf<String, PresetPromptDefinition>()
    val newOrder = mutableListOf<PresetPromptOrderEntry>()
    (used + unused).forEachIndexed { index, raw ->
        val item = raw.jsonObject
        val id = item.text("id")
        require(id.isNotBlank() && id !in updated) { "提示词身份为空或重复" }
        val old = definitions[id] ?: PresetPromptDefinition(id, marker = id in markers, systemPrompt = id in systemIds || id in markers)
        val enabled = item.getValue("enabled").jsonPrimitive.boolean
        val fields = old.raw.toMutableMap()
        if (index < used.size) newOrder += (orders[id] ?: PresetPromptOrderEntry(id)).copy(enabled = enabled)
        else if (enabled != (fields["enabled"]?.jsonPrimitive?.booleanOrNull ?: true)) fields["enabled"] = JsonPrimitive(enabled)
        if ("extra" in item) fields["extra"] = item.getValue("extra") else fields.remove("extra")
        val position = item["position"]?.jsonObject
        val mode = when (position?.text("type")) {
            "relative" -> PresetInjectionPosition.RELATIVE
            "in_chat" -> PresetInjectionPosition.ABSOLUTE
            null -> old.injectionPosition
            else -> error("未知提示词位置")
        }
        updated[id] = old.copy(
            name = item.text("name"),
            role = ContentRole.valueOf(item.text("role").uppercase()),
            content = if (old.marker) old.content else item.text("content"),
            injectionPosition = mode,
            injectionDepth = position?.get("depth")?.jsonPrimitive?.int ?: old.injectionDepth,
            injectionOrder = position?.get("order")?.jsonPrimitive?.int ?: old.injectionOrder,
            raw = JsonObject(fields),
        )
    }
    // Order-only lore switches are invisible to the helper. A round trip must not turn "off" into "missing".
    promptOrder.forEachIndexed { index, entry ->
        if (entry.identifier !in definitions && entry.identifier !in updated &&
            (entry.identifier == WORLD_INFO_BEFORE_MARKER || entry.identifier == WORLD_INFO_AFTER_MARKER)
        ) newOrder.add(index.coerceAtMost(newOrder.size), entry)
    }
    // The definition pool and the active order are independent in ST.
    val pool = prompts.mapNotNull { updated.remove(it.identifier) } + updated.values
    return copy(prompts = pool, promptOrder = newOrder)
}

private val flags = mapOf("should_stream" to "stream_openai", "request_images" to "request_images",
    "enable_function_calling" to "function_calling", "enable_web_search" to "enable_web_search",
    "allow_sending_videos" to "video_inlining", "wrap_user_messages_in_quotes" to "wrap_in_quotes")

private fun PresetAsset.browserSettings() = buildJsonObject {
    with(generationSettings) {
        put("max_context", maxContextTokens ?: 2000000)
        put("max_completion_tokens", maxOutputTokens)
        put("temperature", temperature ?: 1.0)
        put("frequency_penalty", frequencyPenalty ?: 0.0)
        put("presence_penalty", presencePenalty ?: 0.0)
        put("repetition_penalty", repetitionPenalty ?: 1.0)
        put("top_p", topP ?: 1.0)
        put("min_p", minP ?: 0.0)
        put("top_k", topK ?: 0)
        put("top_a", topA ?: 0.0)
        put("seed", seed ?: -1)
        put("reasoning_effort", effectiveReasoningEffort.wireValue)
    }
    put("squash_system_messages", controlSettings.squashSystemMessages)
    put("character_name_prefix", controlSettings.namesBehavior.name.lowercase())
    put("request_thoughts", controlSettings.showThoughts)
    put("reply_count", (source["n"] as? JsonPrimitive)?.intOrNull ?: 1)
    flags.forEach { (key, field) -> put(key, (source[field] as? JsonPrimitive)?.booleanOrNull ?: false) }
    put("allow_sending_images", if ((source["image_inlining"] as? JsonPrimitive)?.booleanOrNull == true)
        (source["inline_image_quality"] as? JsonPrimitive)?.contentOrNull ?: "auto" else "disabled")
}

private fun PresetAsset.withSettings(patch: JsonObject): PresetAsset {
    require(browserSettings().keys.containsAll(patch.keys)) { "未知的预设参数" }
    val fields = source.toMutableMap()
    flags.forEach { (key, field) -> patch[key]?.let { fields[field] = JsonPrimitive(it.jsonPrimitive.boolean) } }
    patch["reply_count"]?.let { fields["n"] = JsonPrimitive(it.jsonPrimitive.int.also { n -> require(n > 0) }) }
    patch["allow_sending_images"]?.jsonPrimitive?.content?.let {
        require(it in setOf("disabled", "auto", "low", "high"))
        fields["image_inlining"] = JsonPrimitive(it != "disabled")
        if (it != "disabled") fields["inline_image_quality"] = JsonPrimitive(it)
    }
    fun number(key: String) = patch[key]?.jsonPrimitive?.double?.also { require(it.isFinite()) }
    val generation = with(generationSettings) {
        copy(
            maxContextTokens = patch["max_context"]?.jsonPrimitive?.int?.also { require(it > 0) } ?: maxContextTokens,
            maxOutputTokens = patch["max_completion_tokens"]?.jsonPrimitive?.int?.also { require(it > 0) } ?: maxOutputTokens,
            temperature = number("temperature") ?: temperature,
            frequencyPenalty = number("frequency_penalty") ?: frequencyPenalty,
            presencePenalty = number("presence_penalty") ?: presencePenalty,
            repetitionPenalty = number("repetition_penalty") ?: repetitionPenalty,
            topP = number("top_p") ?: topP, minP = number("min_p") ?: minP, topA = number("top_a") ?: topA,
            topK = patch["top_k"]?.jsonPrimitive?.int ?: topK,
            seed = if ("seed" in patch) patch.getValue("seed").jsonPrimitive.int.takeUnless { it == -1 } else seed,
            reasoningEffort = patch["reasoning_effort"]?.let { PresetReasoningEffort.valueOf(it.jsonPrimitive.content.uppercase()) } ?: reasoningEffort,
            disabledParameters = disabledParameters.filterNot {
                (if (it == PresetGenerationParameter.OUTPUT_LIMIT) "max_completion_tokens" else it.sourceKey) in patch
            }.toSet(),
        )
    }
    val controls = with(controlSettings) {
        copy(
            namesBehavior = patch["character_name_prefix"]?.let { PresetNamesBehavior.valueOf(it.jsonPrimitive.content.uppercase()) } ?: namesBehavior,
            showThoughts = patch["request_thoughts"]?.jsonPrimitive?.boolean ?: showThoughts,
            squashSystemMessages = patch["squash_system_messages"]?.jsonPrimitive?.boolean ?: squashSystemMessages,
        )
    }
    return copy(generationSettings = generation, controlSettings = controls, source = JsonObject(fields))
}

internal fun PresetAsset.applyBrowserPatch(patch: JsonObject): PresetAsset {
    require(patch.keys.all { it in setOf("settings", "prompts", "prompts_unused", "regex_scripts", "scripts", "variables") })
    var next = this
    patch["settings"]?.let { next = next.withSettings(it.jsonObject) }
    if ("prompts" in patch || "prompts_unused" in patch) {
        next = next.withPrompts(patch.getValue("prompts").jsonArray, patch.getValue("prompts_unused").jsonArray)
    }
    patch["regex_scripts"]?.let { next = next.copy(regexScripts = BrowserRegex.decode(it.jsonArray, regexScripts)) }
    if ("scripts" in patch || "variables" in patch) next = next.copy(source = next.source.withHelper(patch))
    return next
}
