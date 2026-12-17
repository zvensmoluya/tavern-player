package io.github.zvensmoluya.tavernplayer.conversation

/** Per-generation prompt order overrides. Never persist these in the active preset. */
data class SPresetEntryDecisions(
    val enabled: Map<String, Boolean> = emptyMap(),
    val diagnostics: List<CompilationDiagnostic> = emptyList(),
)
