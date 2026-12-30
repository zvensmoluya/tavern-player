package io.github.zvensmoluya.tavernplayer.conversation

internal const val MVU_UPDATE_REMINDER = "Follow the card's variable update rules and output protocol."

/** Check the actual rows after preset processing. A macro in a source file alone proves nothing. */
internal fun List<PreparedMessage>.withSingleMvuCheckpoint(
    activation: WorldBookActivationResult,
    trace: MutableList<CompilationTraceEntry>,
): List<PreparedMessage> {
    val checkpoint = indexOfFirst { it.origin.stage == "mvu-state" }
    if (checkpoint < 0) return this
    for (source in activation.entryTexts) {
        if (!source.carriesFullState || activation.entryTexts.count { it.entryId == source.entryId } != 1) continue
        val carrier = indexOfFirst { message ->
            message.origin.stage in STATE_SOURCE_STAGES &&
                source.entryId in message.origin.sourceIds && source.content in message.content
        }
        if (carrier < 0) continue
        trace += CompilationTraceEntry("mvu-state", listOf(source.bookId, source.entryId),
            "card supplied full checkpoint, retained update reminder")
        return toMutableList().apply {
            this[checkpoint] = this[checkpoint].copy(content = MVU_UPDATE_REMINDER)
            // The panel can add text but cannot discard the only complete checkpoint.
            this[carrier] = this[carrier].copy(required = true)
        }
    }
    return this
}

private val STATE_SOURCE_STAGES = setOf("world-book", "depth-injection", "system-squash", "spreset-post-processing")
