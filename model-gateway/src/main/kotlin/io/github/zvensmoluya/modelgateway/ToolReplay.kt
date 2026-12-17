package io.github.zvensmoluya.modelgateway

import kotlinx.serialization.json.*

/**
 * Short-lived continuation data. Keep only provider text and opaque signatures, never
 * response objects, tool arguments or results. Oversize replies still stream as text,
 * but cannot trigger a tool with truncated replay data.
 */
internal class ToolReplay {
    private class Block(val type: String) {
        val fields = mutableMapOf<String, StringBuilder>()
    }

    private val blocks = sortedMapOf<Long, Block>()
    private var remaining = 1024 * 1024
    private var summaries = 0
    private var callSeen = false

    private fun append(index: Long, type: String, vararg values: Pair<String, String?>) {
        if (remaining < 0) return
        if (blocks.size >= 4096 && index !in blocks) {
            remaining = -1
            return
        }
        val block = blocks.getOrPut(index) { Block(type) }
        if (block.type != type) remaining = -1
        for ((key, value) in values) {
            if (value == null) continue
            remaining -= value.length
            if (remaining < 0) return
            block.fields.getOrPut(key) { StringBuilder() }.append(value)
        }
    }

    fun snapshot(): JsonArray? {
        if (remaining < 0) throw GatewayException.Protocol("Invalid or oversized tool replay")
        if (blocks.isEmpty()) return null
        return buildJsonArray {
            blocks.values.forEach { block ->
                if (block.type == "thinking" && block.fields["signature"].isNullOrEmpty()) {
                    throw GatewayException.Protocol("Missing thinking signature for tool replay")
                }
                if (block.type == "redacted_thinking" && block.fields["data"].isNullOrEmpty()) {
                    throw GatewayException.Protocol("Missing redacted thinking for tool replay")
                }
                addJsonObject {
                    put("type", block.type)
                    block.fields.forEach { (key, value) -> put(key, value.toString()) }
                }
            }
        }
    }

    fun router(details: JsonArray?) {
        details?.forEach { raw ->
            val item = raw as? JsonObject ?: return@forEach
            val type = item.string("type") ?: return@forEach
            val key = when (type) {
                "reasoning.text" -> "text"
                "reasoning.encrypted" -> "data"
                "reasoning.summary" -> "summary"
                else -> return@forEach
            }
            val index = item.long("index") ?: blocks.size.toLong()
            val existing = blocks[index]?.fields
            append(index, type, key to item.string(key), "signature" to item.string("signature"),
                "id" to item.string("id")?.takeIf { existing?.get("id") == null },
                "format" to item.string("format")?.takeIf { existing?.get("format") == null },
                "index" to index.toString().takeIf { existing?.get("index") == null })
        }
    }

    fun prefill(value: String) = append(-1, "prefix", "text" to value)

    fun anthropic(raw: JsonObject, index: Long?) {
        if (index == null) return
        val block = when (raw.string("type")) {
            "content_block_start" -> raw.obj("content_block")
            "content_block_delta" -> raw.obj("delta")
            else -> null
        } ?: return
        when (block.string("type")) {
            "thinking", "thinking_delta", "signature_delta" ->
                append(index, "thinking", "thinking" to block.string("thinking"), "signature" to block.string("signature"))
            "redacted_thinking" -> append(index, "redacted_thinking", "data" to block.string("data"))
        }
    }

    fun response(item: JsonObject?, index: Long?) {
        if (item?.string("type") != "reasoning") return
        val encrypted = item.string("encrypted_content")?.takeIf { it.isNotEmpty() } ?: return
        val position = index ?: blocks.size.toLong()
        // A completed output usually repeats the output_item.done snapshot.
        if (position in blocks) return
        append(position, "reasoning", "id" to item.string("id"), "encrypted_content" to encrypted)
        (item["summary"] as? JsonArray)?.forEachIndexed { i, part ->
            if (++summaries > 4096) remaining = -1
            if ((part as? JsonObject)?.string("type") == "summary_text") {
                append(position, "reasoning", "summary$i" to part.string("text"))
            }
        }
    }

    fun part(part: JsonObject, call: JsonObject?) {
        val index = blocks.size.toLong()
        if (call != null) {
            // Repeated named call snapshots are merged by ToolCallStream. Multiple
            // distinct calls never get a replay, even if the provider interleaves them.
            if (callSeen) return
            callSeen = true
            append(index, "call", "anonymous" to call.string("id").isNullOrEmpty().toString())
        } else if ("text" in part || "thoughtSignature" in part) {
            append(index, "part", "text" to part.string("text"), "thought" to part.string("thought"),
                "signature" to part.string("thoughtSignature"))
        }
    }

    fun interaction(step: JsonObject?, index: Long?, snapshot: Boolean) {
        if (step == null || index == null || remaining < 0) return
        when (step.string("type")) {
            "thought" -> {
                // A terminal step can omit material sent in deltas. Replace only
                // fields it actually supplies, without charging them twice.
                val fields = if (snapshot) blocks[index]?.fields else null
                if (!step.string("signature").isNullOrEmpty()) remaining += fields?.remove("signature")?.length ?: 0
                if (!step.string("text").isNullOrEmpty() || !(step["summary"] as? JsonArray).isNullOrEmpty()) {
                    remaining += fields?.remove("text")?.length ?: 0
                }
                append(index, "thought", "signature" to step.string("signature"), "text" to step.string("text"))
                (step["summary"] as? JsonArray)?.forEach {
                    append(index, "thought", "text" to (it as? JsonObject)?.string("text"))
                }
            }
            "thought_summary" -> append(index, "thought", "text" to step.string("text"))
            "thought_signature" -> append(index, "thought", "signature" to step.string("signature"))
        }
    }
}
