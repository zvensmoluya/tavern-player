package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.BrowserProgramReader
import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.presets.browserItem
import kotlinx.serialization.json.*

/** The grant covers the reviewed code, not a particular set of currently active prompt switches. */
internal fun PresetAsset.toolKey(): String {
    val bindings = sPreset.toolBindings.filterValues { it.enabled && it.valid }
    if (bindings.isEmpty()) return ""
    return BrowserProgramReader.sha256(buildJsonArray {
        add(id)
        bindings.forEach { (entry, binding) -> add(entry); add(binding.code) }
    }.toString())
}

/** Work on the captured conversation before the assistant placeholder. Only a completed
 * candidate publishes these changes, together with the text in one Room transaction. */
internal class PresetToolHost(
    private val input: NormalGenerationInput,
    original: ConversationRecord,
    private val compiler: PromptCompiler,
) {
    val actor = BrowserActor("preset-tool", scriptId = "preset-tool:" + input.preset.id)
    private val presetView = buildJsonObject {
        put("version", 0)
        put("activeId", input.preset.id)
        putJsonObject("items") { put(input.preset.id, input.preset.browserItem()) }
    }
    private var working = original.copy(runtimeState = input.runtimeState, draft = "", draftGuidance = "")
    private val player = original.turns.lastOrNull()?.selected?.id
    private var writable = false
    private var writes = false
    private var failed = false
    private var calls = 0
    private var remainingBytes = 4 * 1024 * 1024
    var proposal: ConversationRecord? = null
        private set

    fun snapshot(): JsonObject {
        val visible = BrowserConversation.snapshot(working)
        return buildJsonObject {
            visible.forEach { (key, value) -> if (key != "scriptVariables") put(key, value) }
            putJsonObject("scriptVariables") {
                val script = checkNotNull(actor.scriptId)
                working.runtimeState.browserScriptVariables[script]?.let { put(script, it) }
            }
            put("presetId", input.preset.id)
            put("presetLibrary", presetView)
            val c = working.promptCharacter
            putJsonObject("character") {
                put("name", c.promptName)
                put("description", c.description)
                put("personality", c.personality)
                put("scenario", c.scenario)
                put("first_mes", c.firstMessage)
            }
        }
    }

    fun begin(runtime: ConversationRuntimeState) {
        check(!failed && !writable)
        working = working.copy(runtimeState = runtime)
        writable = true
    }

    fun finish() {
        check(writable && !failed)
        writable = false
        if (writes) proposal = working
    }

    /** No browser actor, target, revision or native object can be supplied by a binding. */
    fun request(method: String, wire: String): String = try {
        require(!failed && ++calls <= 64 && wire.length <= 256 * 1024)
        remainingBytes -= wire.length
        require(remainingBytes >= 0)
        val args = requireNotNull(parseToolObject(wire))
        require(boundedToolJson(args, 256 * 1024))
        BrowserConversation.authorize(working, actor, BrowserConversation.revision(working))
        val receipt = buildJsonObject {
            when (method) {
                "worldbook.entries.read" -> put("value", BrowserConversation.readWorldBookEntries(working, args))
                "macros.substitute" -> {
                    val text = args.getValue("text").jsonPrimitive.content
                    require(text.length <= 32 * 1024)
                    val expanded = compiler.expandConversationText(text, working.promptCharacter, working.persona,
                        working.runtimeState, working.promptMessages(), input.conversationId, input.generationId,
                        input.modelId, input.evaluationInstant, input.evaluationZoneId) as TextExpansionResult.Success
                    if (writable && expanded.runtimeState != working.runtimeState) {
                        working = working.copy(runtimeState = expanded.runtimeState)
                        writes = true
                    }
                    put("value", expanded.text)
                }
                else -> {
                    require(writable && (method == "variables.replace" || method == "mvu.replace" ||
                        method.startsWith("worldbook.") || method.startsWith("messages.")))
                    val before = working
                    val changed = BrowserConversation.apply(before, actor, method, args)
                    // The open turn must retain its parent. Never splice the streaming candidate.
                    val latest = changed.turns.last()
                    require(latest.selected.id == player && latest.role == MessageRole.USER)
                    val runtime = if (method == "variables.replace" && args["type"] != JsonPrimitive("message")) {
                        changed.runtimeState
                    } else {
                        // Editing a previous message cannot reset prompt evaluation or timed entries.
                        before.runtimeState.copy(mvuState = changed.runtimeState.mvuState)
                    }
                    val turns = if (method == "variables.replace" && args["type"] != JsonPrimitive("message")) {
                        before.turns // browser chat/script changes belong to the new assistant candidate.
                    } else changed.turns
                    working = changed.copy(runtimeState = runtime, turns = turns)
                    writes = true
                    put("snapshot", snapshot())
                    put("value", JsonNull)
                }
            }
        }.toString()
        require(receipt.length <= MAX_SNAPSHOT)
        receipt
    } catch (_: Exception) {
        failed = true
        """{"error":"Unsupported or invalid preset tool operation"}"""
    }

    companion object { const val MAX_SNAPSHOT = 8 * 1024 * 1024 }
}
