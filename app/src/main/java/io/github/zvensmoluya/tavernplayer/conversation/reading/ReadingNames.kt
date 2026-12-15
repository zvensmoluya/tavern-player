package io.github.zvensmoluya.tavernplayer.conversation.reading

internal fun ReadingBook.playerNames(persona: String): List<String> =
    (listOf(persona) + entries.filter { it.player }.map { it.speaker })
        .map { it.trim() }.filter { it.isNotEmpty() }.distinct()

// Match on the full book before taking an excerpt. The selected messages may have no player turn.
internal fun ReadingBook.withPlayerName(persona: String, alias: String, otherNames: String = ""): ReadingBook {
    val names = if (alias.isBlank()) emptyList() else (playerNames(persona) + otherNames.split(',', '，', '、').map { it.trim() })
        .filter { it.isNotEmpty() }.distinct().sortedByDescending { it.length }
    val pattern = Regex((listOf("""\{\{\s*(char(?:name)?|bot)\s*\}\}""", """\{\{\s*user(?:name)?\s*\}\}""") +
        names.map(Regex::escape)).joinToString("|"),
        RegexOption.IGNORE_CASE)
    val player = alias.ifBlank { persona }
    val role = pattern.replace(character) { if (it.groups[1] != null) it.value else player }
    fun replacement(match: MatchResult) = if (match.groups[1] != null) role else player
    fun replace(text: String) = pattern.replace(text, ::replacement)
    return copy(
        title = replace(title),
        character = role,
        entries = entries.map { entry ->
            entry.copy(
                speaker = if (entry.player && alias.isNotBlank()) alias else replace(entry.speaker),
                paragraphs = entry.paragraphs.map { runs -> runs.replaceNames(pattern, ::replacement) },
            )
        },
    )
}

// A name can cross emphasis boundaries. Use the first character's style for the replacement.
private fun List<ReadingRun>.replaceNames(pattern: Regex, replacement: (MatchResult) -> String): List<ReadingRun> {
    if (isEmpty()) return this
    val text = if (size == 1) first().text else joinToString("") { it.text }
    var match = pattern.find(text) ?: return this
    val result = mutableListOf<ReadingRun>()
    var index = 0
    var start = 0
    var cursor = 0
    fun advance(to: Int, keep: Boolean) {
        while (cursor < to) {
            val run = this[index]
            val end = start + run.text.length
            val next = minOf(end, to)
            if (keep && next > cursor) result += run.copy(text = text.substring(cursor, next))
            cursor = next
            if (cursor == end) {
                start = end
                index++
            }
        }
    }
    while (true) {
        advance(match.range.first, keep = true)
        result += this[index].copy(text = replacement(match))
        advance(match.range.last + 1, keep = false)
        match = match.next() ?: break
    }
    advance(text.length, keep = true)
    return result
}
