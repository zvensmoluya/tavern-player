package io.github.zvensmoluya.tavernplayer.conversation

private val fenceLine = Regex("(?m)^ {0,3}(`{3,}|~{3,})")
private val documentStart = Regex("""(?is)^\s*(?:<!--.*?-->\s*)*(?:<!doctype\s+html\b|<html\b|<head\b|<body\b)""")

private fun longestFence(text: String, marker: Char): Int = fenceLine.findAll(text)
    .map { it.groupValues[1] }.filter { it.first() == marker }.maxOfOrNull { it.length } ?: 0

private fun pageDelimiter(template: String): String? {
    val authored = template.trim()
    val firstLine = authored.substringBefore('\n').trimEnd()
    val delimiter = firstLine.takeWhile { it == '`' || it == '~' }
    if (delimiter.length < 3 || delimiter.any { it != delimiter.first() }) return null
    if (firstLine.removePrefix(delimiter).trim().lowercase() !in setOf("", "html", "text")) return null
    if (authored.substringAfterLast('\n').trim() != delimiter) return null
    val body = authored.substringAfter('\n').substringBeforeLast('\n')
    if (!documentStart.containsMatchIn(body)) return null
    // A template containing multiple independent pages already owns its boundaries.
    return delimiter.takeIf { longestFence(body, it.first()) < it.length }
}

private val textBoundary = Regex("""(?is)</?(?:body|main|article|section|div|p|span)\b[^<>]*>\s*""")
private val hiddenSlot = Regex("""(?i)\s(?:hidden\b|aria-hidden\s*=\s*["']?true)|(?:display\s*:\s*none|visibility\s*:\s*hidden)""")
private val nextTag = Regex("""\s*<""")

/** An unfinished reply cannot mount a page. Keep a standalone text slot in the
 * normal Markdown path, including later display filters. Leave ambiguous pages alone. */
internal fun previewPageTemplate(template: String, captureReference: Regex): String {
    if (pageDelimiter(template) == null) return template
    val slot = captureReference.findAll(template).singleOrNull() ?: return template
    val tag = template.lastIndexOf('<', slot.range.first)
    if (tag < 0) return template
    val boundary = template.substring(tag, slot.range.first)
    if (!textBoundary.matches(boundary) || hiddenSlot.containsMatchIn(boundary)) return template
    if (!nextTag.matchesAt(template, slot.range.last + 1)) return template
    val body = template.lastIndexOf("<body", tag, ignoreCase = true)
    if (body < 0) return template
    val prefix = template.substring(body, tag)
    if (prefix.lastIndexOf("<!--") > prefix.lastIndexOf("-->")) return template
    for (name in listOf("script", "style", "template", "textarea")) {
        if (prefix.lastIndexOf("<$name", ignoreCase = true) > prefix.lastIndexOf("</$name", ignoreCase = true)) return template
    }
    return "\n\n${slot.value}\n\n"
}

/** Keep fences inserted by captures or macros inside the authored Markdown document. */
internal fun protectDisplayPageFence(template: String, expanded: String): String {
    if (template == expanded) return expanded
    val delimiter = pageDelimiter(template) ?: return expanded

    val opening = expanded.indexOf(delimiter)
    val closing = expanded.lastIndexOf(delimiter)
    if (opening < 0 || closing <= opening + delimiter.length) return expanded
    val longest = longestFence(expanded.substring(opening + delimiter.length, closing), delimiter.first())
    if (longest < delimiter.length) return expanded
    val wider = delimiter.first().toString().repeat(longest + 1)
    return expanded.replaceRange(closing, closing + delimiter.length, wider)
        .replaceRange(opening, opening + delimiter.length, wider)
}
