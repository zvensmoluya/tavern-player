package io.github.zvensmoluya.tavernplayer.conversation

import java.math.BigDecimal
import java.util.regex.Pattern
import kotlinx.serialization.json.*

private const val MAX_TOOL_DEPTH = 32
private val numberSyntax = Regex("""-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")

/** Limit nesting before the parser or JSON writer can recurse through model output. */
internal fun parseToolObject(source: String): JsonObject? {
    var depth = 0
    var quoted = false
    var escaped = false
    for (ch in source) {
        when {
            escaped -> escaped = false
            quoted && ch == '\\' -> escaped = true
            ch == '"' -> quoted = !quoted
            quoted -> Unit
            ch == '{' || ch == '[' -> if (++depth > MAX_TOOL_DEPTH) return null
            ch == '}' || ch == ']' -> if (--depth < 0) return null
        }
    }
    return try {
        Json.parseToJsonElement(source) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** Walk first so a deeply nested result never reaches a recursive JSON writer. */
internal fun boundedToolJson(value: JsonElement, limit: Int): Boolean {
    var remaining = limit
    fun visit(node: JsonElement, depth: Int): Boolean {
        if (depth > MAX_TOOL_DEPTH || --remaining < 0) return false
        return when (node) {
            is JsonObject -> node.all { (key, child) ->
                remaining -= key.length
                visit(child, depth + 1)
            }
            is JsonArray -> node.all { visit(it, depth + 1) }
            is JsonPrimitive -> {
                remaining -= node.content.length - 1
                remaining >= 0 && (node.isString || node is JsonNull || node.booleanOrNull != null ||
                    node.decimal() != null)
            }
        }
    }
    return visit(value, 0) && value.toString().length <= limit
}

private fun JsonElement.decimal(): BigDecimal? {
    if (this !is JsonPrimitive || isString || content.length > 128 || !numberSyntax.matches(content)) return null
    return content.toBigDecimalOrNull()?.takeIf { it.scale() in -512..512 && it.toDouble().isFinite() }
}

internal fun supportedToolParameters(schema: JsonObject): Boolean = validate(schema, null)

internal fun matchesToolParameters(schema: JsonObject, args: JsonObject): Boolean = validate(schema, args)

private fun validate(schema: JsonObject, args: JsonObject?): Boolean {
    if (!boundedToolJson(schema, 256 * 1024)) return false
    val result = FutureRegexExecutionStrategy.execute(250L) {
        val rootType = schema["type"]
        if (rootType != null && rootType != JsonPrimitive("object") &&
            !(rootType is JsonArray && JsonPrimitive("object") in rootType)
        ) return@execute false
        val validator = ToolParameterValidator()
        validator.accepts(schema, null) && (args == null || validator.accepts(schema, args))
    }
    return result is RegexExecutionResult.Success && result.value
}

private val types = setOf("object", "array", "number", "integer", "string", "boolean", "null")

private fun JsonElement.stringValue() = jsonPrimitive.also { require(it.isString) }.content
private fun JsonElement.booleanValue() = jsonPrimitive.also { require(!it.isString) }.boolean

// JSON Schema compares numbers by value, including inside arrays and objects.
private fun comparable(value: JsonElement): Any = when (value) {
    is JsonPrimitive -> value.decimal()?.stripTrailingZeros() ?: value
    is JsonArray -> value.map(::comparable)
    is JsonObject -> value.mapValues { comparable(it.value) }
}

private class ToolParameterValidator {
    private val patterns = mutableMapOf<String, Pattern>()
    private var work = 65_536

    // A Kotlin null checks the declaration itself. JSON null remains a concrete value.
    fun accepts(node: JsonElement, value: JsonElement?): Boolean {
        require(--work >= 0 && !Thread.currentThread().isInterrupted)
        if (node is JsonPrimitive) return node.booleanValue() || value == null
        val schema = node.jsonObject
        val properties = schema["properties"]?.jsonObject.orEmpty()
        return schema.all { (key, rule) ->
            require(--work >= 0)
            when (key) {
                "title", "description", "default", "examples", "example", "deprecated", "readOnly", "writeOnly",
                "format", "\$schema", "\$comment", "\$id" -> true
                "type" -> {
                    val allowed = if (rule is JsonArray) rule.map { it.stringValue() } else listOf(rule.stringValue())
                    allowed.isNotEmpty() && allowed.all { it in types } && when (value) {
                        null -> true
                        is JsonObject -> "object" in allowed
                        is JsonArray -> "array" in allowed
                        is JsonNull -> "null" in allowed
                        is JsonPrimitive -> when {
                            value.isString -> "string" in allowed
                            value.booleanOrNull != null -> "boolean" in allowed
                            else -> "number" in allowed ||
                                ("integer" in allowed && requireNotNull(value.decimal()).stripTrailingZeros().scale() <= 0)
                        }
                    }
                }
                "required" -> rule.jsonArray.all {
                    val field = it.stringValue()
                    value !is JsonObject || field in value
                }
                "properties" -> when (value) {
                    null -> properties.values.all { accepts(it, null) }
                    is JsonObject -> value.all { (name, item) -> properties[name]?.let { accepts(it, item) } ?: true }
                    else -> true
                }
                "additionalProperties" -> when (value) {
                    null -> accepts(rule, null)
                    is JsonObject -> value.all { (name, item) -> name in properties || accepts(rule, item) }
                    else -> true
                }
                "items" -> when (value) {
                    null -> accepts(rule, null)
                    is JsonArray -> value.all { accepts(rule, it) }
                    else -> true
                }
                "uniqueItems" -> !rule.booleanValue() || value !is JsonArray ||
                    value.map(::comparable).toSet().size == value.size
                "enum" -> {
                    val choices = rule.jsonArray
                    work -= choices.size
                    require(work >= 0)
                    choices.isNotEmpty() && (value == null || choices.map(::comparable).contains(comparable(value)))
                }
                "const" -> value == null || comparable(value) == comparable(rule)
                "allOf", "anyOf", "oneOf" -> {
                    val branches = rule.jsonArray
                    branches.isNotEmpty() && when {
                        value == null || key == "allOf" -> branches.all { accepts(it, value) }
                        key == "anyOf" -> branches.any { accepts(it, value) }
                        else -> branches.count { accepts(it, value) } == 1
                    }
                }
                "not" -> accepts(rule, value) == (value == null)
                "minLength", "maxLength", "minItems", "maxItems", "minProperties", "maxProperties" -> {
                    val bound = requireNotNull(rule.decimal()).intValueExact()
                    val size = when {
                        key.endsWith("Length") && value is JsonPrimitive && value.isString ->
                            value.content.codePointCount(0, value.content.length)
                        key.endsWith("Items") && value is JsonArray -> value.size
                        key.endsWith("Properties") && value is JsonObject -> value.size
                        else -> null
                    }
                    bound >= 0 && (size == null || if (key.startsWith("min")) size >= bound else size <= bound)
                }
                "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf" -> {
                    val bound = requireNotNull(rule.decimal())
                    if (key == "multipleOf") require(bound.signum() > 0)
                    val actual = value?.decimal()
                    actual == null || when (key) {
                        "minimum" -> actual >= bound
                        "maximum" -> actual <= bound
                        "exclusiveMinimum" -> actual > bound
                        "exclusiveMaximum" -> actual < bound
                        else -> actual.remainder(bound).signum() == 0
                    }
                }
                "pattern" -> {
                    val source = rule.stringValue()
                    require(source.length <= 1024)
                    val pattern = patterns.getOrPut(source) { Pattern.compile(source) }
                    value !is JsonPrimitive || !value.isString || pattern.matcher(CheckedText(value.content)).find()
                }
                // Never advertise validation that would be silently skipped when the model calls.
                else -> false
            }
        }
    }

    private class CheckedText(private val text: String) : CharSequence by text {
        override fun get(index: Int): Char {
            require(!Thread.currentThread().isInterrupted)
            return text[index]
        }

        override fun toString() = text
    }
}
