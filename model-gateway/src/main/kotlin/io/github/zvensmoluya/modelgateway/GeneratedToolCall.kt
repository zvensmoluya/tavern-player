package io.github.zvensmoluya.modelgateway

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class GeneratedToolCall(
    val id: String,
    val name: String,
    val arguments: String,
    val signature: String = "",
    /** Transient provider context, only for a single native tool continuation. */
    val replay: JsonArray? = null,
)

internal fun JsonElement?.toolArguments(): String? = when {
    this == null || this is JsonNull -> null
    this is JsonObject -> toString()
    this is JsonPrimitive && isString -> content
    else -> throw GatewayException.Protocol("Invalid function arguments")
}

/** One instance per collection. Defer the successful terminal event until transport EOF, so
 * even a late error cannot publish a partial batch. Ordinary text streams are not buffered. */
internal class ToolCallStream<E : Any>(private val batch: (List<GeneratedToolCall>, JsonObject) -> E) {
    private class Call {
        var id = ""
        var name = ""
        var signature = ""
        var itemId = ""
        val arguments = StringBuilder()
        var open = false
        var placeholder = false
    }

    private val calls = sortedMapOf<Long, Call>()
    private var terminal: Pair<E, JsonObject>? = null
    private var aborted = false
    private var chars = 0
    val pending get() = calls.isNotEmpty()
    val singleFunctionName get() = calls.values.singleOrNull()?.name
    var stopReason: String? = null
    var replay: ToolReplay? = null

    fun contains(index: Long?) = index != null && index in calls

    fun add(
        index: Long?,
        id: String? = null,
        name: String? = null,
        arguments: String? = null,
        delta: String? = null,
        signature: String? = null,
        itemId: String? = null,
        open: Boolean? = null,
        anonymous: Boolean = false,
    ) {
        if (aborted) return
        val known = if (id.isNullOrEmpty() && itemId.isNullOrEmpty()) null else calls.entries.firstOrNull {
            (!id.isNullOrEmpty() && it.value.id == id) || (!itemId.isNullOrEmpty() && it.value.itemId == itemId)
        }?.key
        val key = index ?: known ?: if (anonymous || !id.isNullOrEmpty()) calls.size.toLong() else invalid()
        if (key < 0 || (known != null && known != key)) invalid()
        val call = calls.getOrPut(key) {
            if (calls.size >= 128) invalid()
            Call()
        }
        fun merge(previous: String, value: String?): String {
            if (value.isNullOrEmpty() || value == previous) return previous
            if (previous.isNotEmpty()) invalid()
            chars += value.length
            return value
        }
        call.id = merge(call.id, if (anonymous && id.isNullOrEmpty()) "call_$key" else id)
        call.itemId = merge(call.itemId, itemId)
        call.name = merge(call.name, name)
        call.signature = merge(call.signature, signature)
        if (open != null) call.open = open
        // Full provider snapshots replace the assembled prefix, never append it again.
        if (arguments != null) {
            chars -= call.arguments.length
            call.arguments.setLength(0)
            call.arguments.append(arguments)
            chars += arguments.length
            call.placeholder = open == true && arguments == "{}"
        }
        if (!delta.isNullOrEmpty()) {
            // Anthropic and Interactions announce an empty object before the JSON deltas.
            if (call.placeholder) {
                chars -= call.arguments.length
                call.arguments.setLength(0)
                call.placeholder = false
            }
            call.arguments.append(delta)
            chars += delta.length
        }
        if (chars > 2 * 1024 * 1024) invalid()
    }

    fun close(index: Long?) {
        if (index != null) calls[index]?.open = false
    }

    fun abort() {
        aborted = true
        calls.clear()
        terminal = null
    }

    fun finish(event: E, raw: JsonObject, success: Boolean, required: Boolean = false): List<E> {
        if (!success) abort()
        if (!pending) {
            if (required && !aborted) invalid()
            return listOf(event)
        }
        if (terminal == null) terminal = event to raw
        return emptyList()
    }

    suspend fun publish(emit: suspend (E) -> Unit) {
        if (!aborted && !pending && stopReason == "tool_use") invalid()
        if (!pending) return
        val (event, raw) = terminal ?: invalid()
        val ids = mutableSetOf<String>()
        val completed = calls.values.map { call ->
            if (call.open || call.id.isBlank() || !ids.add(call.id) || call.name.isBlank()) invalid()
            val args = call.arguments.toString()
            val parsed = try { Json.parseToJsonElement(args) } catch (_: IllegalArgumentException) { invalid() }
            if (parsed !is JsonObject) invalid()
            GeneratedToolCall(call.id, call.name, args, call.signature, if (calls.size == 1) replay?.snapshot() else null)
        }
        emit(batch(completed, raw))
        emit(event)
    }

    private fun invalid(): Nothing = throw GatewayException.Protocol("Incomplete, conflicting or oversized tool calls")
}
