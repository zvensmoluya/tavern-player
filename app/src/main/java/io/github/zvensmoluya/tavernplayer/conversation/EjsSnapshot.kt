package io.github.zvensmoluya.tavernplayer.conversation

import kotlinx.serialization.json.JsonObject

/**
 * Only the saved, visible part of this request can supply message variables. In particular,
 * regenerating omits the reply being replaced and quiet generation can restrict history.
 * Keep references to immutable checkpoints so a large MVU object isn't copied for each turn.
 */
internal fun ConversationRecord.ejsSnapshot(
    savedHistory: List<ConversationMessage>,
    checkpoint: ConversationRuntimeState?,
    generateType: String,
): EjsVariableSnapshot {
    var previousHead: ConversationRuntimeState? = null
    var latest: JsonObject? = null
    var independent = false
    val messages = buildMap {
        var index = 0
        for (turn in turns) {
            if (index == savedHistory.size) break
            val variant = turn.selected
            if (variant.browserHidden || variant.message.id != savedHistory[index].id) continue
            index++
            val head = variant.nativeHead()
            if (head != null) previousHead = head

            // Newly appended plain messages inherit the last visible value. Explicit {} clears
            // it. Older saves may contain message data without the explicit ownership flag.
            val mvu = head?.mvuState?.data
            if (variant.browserOwnVariables || mvu != null || variant.browserVariables.isNotEmpty()) {
                independent = variant.browserOwnVariables || mvu == null
                latest = if (independent) variant.browserVariables else mvu
            }
            if (latest != null || turn.selectedVariantIndex != 0) {
                put(variant.message.id, EjsMessageState(latest, turn.selectedVariantIndex))
            }
        }
    }
    // Script-created replies may have no before-state. Never reuse the discarded reply's head.
    val state = checkpoint ?: previousHead ?: ConversationRuntimeState()
    val local = state.browserChatVariables
    val mvu = state.mvuState?.data
    val message = latest.takeIf { independent || mvu == null }
    val layers = listOfNotNull(local, message, mvu).filter { it.isNotEmpty() }
    val variables = when (layers.size) {
        0 -> local
        1 -> layers.single()
        else -> JsonObject(buildMap { layers.forEach { putAll(it) } })
    }
    return EjsVariableSnapshot(variables, local, messages, generateType)
}
