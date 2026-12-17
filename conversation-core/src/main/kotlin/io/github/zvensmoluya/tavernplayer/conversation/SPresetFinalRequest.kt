package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.PresetGenerationSettings
import io.github.zvensmoluya.tavernplayer.content.PresetToolDefinition

/** The request after history projection, before ST post-processing and provider mapping. */
data class SPresetRequest(
    val messages: List<PreparedMessage>,
    val settings: PresetGenerationSettings,
    val outputLimit: Int,
    val stop: List<String>,
    val mode: String?,
    val tools: List<PresetToolDefinition> = emptyList(),
    val toolChoice: String? = null,
    val consumeToolCalls: Boolean = false,
)

class SPresetRequestFailure(val reason: Reason = Reason.INVALID) : IllegalArgumentException("Invalid SPreset request") {
    enum class Reason { INVALID, DISABLED_PARAMETER, FIXED_FIELD, UNSUPPORTED_FIELD, OUTPUT_LIMIT, TOOLS }
}

fun interface SPresetFinalRequest {
    /** Invalid or unsupported modifications abort sending, never silently send the old request. */
    fun process(request: SPresetRequest): SPresetRequest
}
