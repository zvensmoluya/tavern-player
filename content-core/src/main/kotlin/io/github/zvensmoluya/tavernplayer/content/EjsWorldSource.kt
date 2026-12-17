package io.github.zvensmoluya.tavernplayer.content

import kotlinx.serialization.json.Json

private val worldDecorators = setOf(
    "@@activate", "@@dont_activate", "@@message_formatting", "@@generate_before", "@@generate_after",
    "@@render_before", "@@render_after", "@@dont_preload", "@@initial_variables", "@@always_enabled",
    "@@only_preload", "@@preload", "@@iframe", "@@preprocessing", "@@if", "@@private",
)

data class EjsWorldDirectives(val body: String, val arguments: Map<String, String>) {
    fun isInitializer(comment: String): Boolean =
        "@@initial_variables" in arguments || comment.startsWith("[InitialVariables]")

    fun isSpecial(comment: String): Boolean =
        "[InitialVariables]" in comment || "@INJECT" in comment || "[GENERATE:" in comment || "[RENDER:" in comment ||
            "@@initial_variables" in arguments || "@@only_preload" in arguments ||
            "@@generate_before" in arguments || "@@generate_after" in arguments ||
            "@@render_before" in arguments || "@@render_after" in arguments
}

/** Match the contiguous header understood by ST-Prompt-Template's parseDecorators. */
fun String.parseEjsWorldDirectives(): EjsWorldDirectives {
    if (!startsWith("@@")) return EjsWorldDirectives(this, emptyMap())
    val arguments = mutableMapOf<String, String>()
    var start = 0
    var fallback = false
    while (startsWith("@@", start)) {
        val escaped = startsWith("@@@", start)
        if (escaped && !fallback) break
        val end = indexOf('\n', start).takeIf { it >= 0 } ?: length
        val line = substring(if (escaped) start + 1 else start, end).removeSuffix("\r")
        val name = line.substringBefore(' ')
        fallback = name !in worldDecorators
        if (!fallback && name !in arguments) arguments[name] = line.substringAfter(' ', "")
        if (end == length) {
            start = end
            break
        }
        start = end + 1
    }
    // A header composed solely of other extensions' directives is ordinary author text.
    return EjsWorldDirectives(if (arguments.isEmpty()) this else substring(start), arguments)
}

private fun WorldBookEntryDefinition.hasDynamicKeys(directives: EjsWorldDirectives): Boolean =
    ("@@preprocessing" in directives.arguments || "[Preprocessing]" in comment) &&
        (keys.any { "<%" in it } || secondaryKeys.any { "<%" in it })

/** Readers can identify edited programs without hashing or evaluating a draft. */
fun WorldBookEntryDefinition.hasEjsSource(text: String = content): Boolean {
    if ("<%" in text) return true
    val directives = text.parseEjsWorldDirectives()
    return "@@if" in directives.arguments || directives.isInitializer(comment) || hasDynamicKeys(directives)
}

/** Bind every executable field, including bare @@if expressions and templates in scan keys. */
fun WorldBookEntryDefinition.ejsSourceSha256(): String? {
    val directives = content.parseEjsWorldDirectives()
    if (hasDynamicKeys(directives)) {
        return BrowserProgramReader.sha256(Json.encodeToString(listOf(listOf(content), keys, secondaryKeys)))
    }
    // Keep the existing identity of ordinary body-only templates.
    return if ("<%" in content || "@@if" in directives.arguments || directives.isInitializer(comment))
        BrowserProgramReader.sha256(content) else null
}

fun WorldBookDefinition.ejsReferences(): List<NativeWorldBookReference> = entries.mapNotNull { entry ->
    entry.ejsSourceSha256()?.let { NativeWorldBookReference(id, entry.id, it) }
}
