package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.*
import kotlinx.serialization.json.*
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import org.yaml.snakeyaml.nodes.Tag

private const val MAX_INITIAL_CHARS = 262_144
private const val MAX_INITIAL_ENTRIES = 128
private const val MAX_INITIAL_DEPTH = 32

/** An immutable default layer rebuilt for this generation. An initializer never writes a candidate. */
internal fun ejsInitialVariables(
    books: List<WorldBookDefinition>,
    activation: WorldBookActivationOverrides,
    activeTemplates: Collection<NativeWorldBookReference>,
    diagnostics: MutableList<CompilationDiagnostic>,
    render: (bookId: String, entry: WorldBookEntryDefinition) -> String,
): JsonObject {
    val registered = activeTemplates.associate { (it.bookId to it.entryId) to it.sourceContentSha256 }
    var initial = JsonObject(emptyMap())
    var charsLeft = MAX_INITIAL_CHARS
    var entriesLeft = MAX_INITIAL_ENTRIES
    for (book in books) {
        if (!activation.isBookEnabled(book.id)) continue
        for (entry in book.entries) {
            if (!activation.isEntryEnabled(book.id, entry.id, entry.enabled)) continue
            val header = entry.content.parseEjsWorldDirectives()
            if (!header.isInitializer(entry.comment)) continue
            fun warn(code: String, message: String) {
                diagnostics += CompilationDiagnostic(DiagnosticSeverity.WARNING, code, message, entry.id)
            }
            val hash = entry.ejsSourceSha256()
            if (hash == null || registered[book.id to entry.id] != hash) {
                warn("EJS_UNREGISTERED_SOURCE", "初始变量条目与登记来源不符，已跳过")
                continue
            }
            if (--entriesLeft < 0) {
                warn("EJS_INITIAL_LIMIT", "初始变量条目过多，已跳过剩余条目")
                return initial
            }
            // Keep evaluation outside the parser's exception boundary so suspension and cancellation propagate.
            val text = render(book.id, entry.copy(content = header.body))
            charsLeft -= text.length
            if (charsLeft < 0) {
                warn("EJS_INITIAL_LIMIT", "初始变量内容过长，已跳过剩余条目")
                return initial
            }
            val values = try {
                parseInitialVariables(text)
            } catch (_: RuntimeException) {
                warn("EJS_INVALID_INITIAL_VARIABLES", "初始变量需要有效的 JSON 或 YAML 对象，已跳过")
                continue
            }
            initial = mergeInitial(initial, values)
        }
    }
    return initial
}

// Compose nodes only. Never construct JVM objects from tags, expand aliases or accept merge keys.
private fun parseInitialVariables(text: String): JsonObject {
    val options = LoaderOptions().apply {
        nestingDepthLimit = MAX_INITIAL_DEPTH
        maxAliasesForCollections = 0
        codePointLimit = MAX_INITIAL_CHARS
    }
    val root = Yaml(options).compose(text.reader())
    require(root is MappingNode)
    return root.asInitialValue().jsonObject
}

private fun Node.asInitialValue(): JsonElement {
    require(anchor == null)
    return when (this) {
        is MappingNode -> {
            require(tag == Tag.MAP)
            val fields = mutableMapOf<String, JsonElement>()
            for (item in value) {
                val key = item.keyNode
                require(key is ScalarNode && key.anchor == null && key.tag == Tag.STR)
                val name = key.value
                require(name !in fields && name != "__proto__" && name != "constructor" && name != "prototype")
                fields[name] = item.valueNode.asInitialValue()
            }
            JsonObject(fields)
        }
        is SequenceNode -> {
            require(tag == Tag.SEQ)
            JsonArray(value.map { it.asInitialValue() })
        }
        is ScalarNode -> when (tag) {
            Tag.NULL -> JsonNull
            Tag.STR, Tag.TIMESTAMP -> JsonPrimitive(value)
            Tag.BOOL -> when (value.lowercase()) {
                "true" -> JsonPrimitive(true)
                "false" -> JsonPrimitive(false)
                else -> JsonPrimitive(value)
            }
            Tag.INT -> JsonPrimitive(value.toLong())
            Tag.FLOAT -> JsonPrimitive(value.toDouble().also { require(it.isFinite()) })
            else -> error("Unsupported scalar")
        }
        else -> error("Unsupported node")
    }
}

// Match mergeWith(initialVariables, source): objects merge recursively, arrays replace in full.
private fun mergeInitial(base: JsonObject, added: JsonObject): JsonObject {
    val fields = base.toMutableMap()
    for ((key, value) in added) {
        val existing = fields[key]
        fields[key] = if (existing is JsonObject && value is JsonObject) mergeInitial(existing, value) else value
    }
    return JsonObject(fields)
}
