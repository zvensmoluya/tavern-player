package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.SPresetToolBinding
import io.github.zvensmoluya.tavernplayer.content.consumesToolCalls

/** Per-generation prompt order overrides. Never persist these in the active preset. */
data class SPresetEntryDecisions(
    val enabled: Map<String, Boolean> = emptyMap(),
    val diagnostics: List<CompilationDiagnostic> = emptyList(),
)

internal fun NormalGenerationInput.enabledPromptIds(
    definitions: Map<String, PromptDefinition>,
    onCondition: (String, Boolean?) -> Unit = { _, _ -> },
): Set<String> = preset.promptOrder.filter { entry ->
    if (definitions[entry.identifier]?.spresetConditionEnabled != true) return@filter entry.enabled
    val enabled = spresetDecisions.enabled[entry.identifier]
    onCondition(entry.identifier, enabled)
    enabled == true
}.mapTo(mutableSetOf()) { it.identifier }

/** Eligibility only. Authorization and code evaluation belong to the host. */
fun NormalGenerationInput.activeToolBindings(): Map<String, SPresetToolBinding> {
    val settings = preset.sPreset
    if (settings.consumesToolCalls || settings.toolBindings.isEmpty()) return emptyMap()
    val definitions = preset.prompts.associateBy { it.identifier }
    val enabled = enabledPromptIds(definitions)
    // Registration follows binding order, not prompt order.
    return settings.toolBindings.filter { (id, binding) ->
        binding.enabled && binding.valid && id in enabled && definitions[id]?.isSPresetMetadata == false
    }
}
