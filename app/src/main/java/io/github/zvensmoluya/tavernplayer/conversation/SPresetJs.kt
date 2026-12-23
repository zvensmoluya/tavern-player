package io.github.zvensmoluya.tavernplayer.conversation

import com.dokar.quickjs.QuickJs
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.tavernplayer.connections.ConnectionTemplates
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.connections.isOpenRouter
import java.net.URI
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

/** One isolated engine per invocation, or per output stream. No host bindings. */
internal object SPresetJs {
    const val MAX_INPUT = 2 * 1024 * 1024
    const val TIMEOUT = 250L

    fun create(dispatcher: CoroutineDispatcher): QuickJs = QuickJs.create(dispatcher).apply {
        memoryLimit = 32L * 1024 * 1024
        maxStackSize = 1024L * 1024
        evaluationTimeoutMillis = TIMEOUT
    }

    fun functionExpression(script: String): String {
        require(script.length <= MAX_INPUT)
        val code = script.trim().trimEnd(';').trimEnd()
        require(code.isNotEmpty())
        return """
            (() => {
                const noop = () => {};
                const logger = {log:noop,debug:noop,info:noop,warn:noop,error:noop};
                const f = Function('console', '"use strict"; return (\n' + ${JsonPrimitive(code)} + '\n);')(logger);
                if (typeof f !== 'function') throw new TypeError();
                return f;
            })()
        """.trimIndent()
    }

    suspend fun run(script: String, input: JsonElement, body: String): JsonElement {
        val wire = input.toString()
        require(wire.length + script.length <= MAX_INPUT)
        val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "spreset-quickjs") }.asCoroutineDispatcher()
        return dispatcher.use {
            withContext(dispatcher) {
                val js = create(dispatcher)
                try {
                    val result = withTimeoutOrNull(TIMEOUT) {
                        js.evaluate<String>(
                            """
                            await (async () => {
                                const input = JSON.parse(${JsonPrimitive(wire)});
                                const fn = ${functionExpression(script)};
                                const result = await (async () => { $body })();
                                const json = JSON.stringify(result);
                                if (!json || json.length > $MAX_INPUT) throw new TypeError();
                                return json;
                            })()
                            """.trimIndent(), filename = "spreset.js",
                        )
                    }
                    require(result != null && result.length <= MAX_INPUT)
                    Json.parseToJsonElement(result)
                } finally {
                    js.close()
                }
            }
        }
    }
}

internal suspend fun NormalGenerationInput.withPresetScripts(connection: StoredConnection, type: String): NormalGenerationInput {
    val settings = preset.sPreset
    val squash = settings.chatSquash
    val source = connection.spresetSource()
    return copy(
        spresetDecisions = QuickJsSPresetConditions().evaluate(this, source, type),
        spresetPostScript = if (squash.squashedPostScriptEnable) QuickJsSPresetPostScript(squash.squashedPostScript) else null,
        spresetFinalRequest = settings.finalRequestProcessing.takeIf { it.enabled }?.let {
            QuickJsSPresetFinalRequest(it.script, source, modelId, type, character.promptName, persona.name)
        },
    )
}

internal fun StoredConnection.spresetSource(): String = when (protocol) {
    ModelProtocol.ANTHROPIC_MESSAGES -> "claude"
    ModelProtocol.GEMINI_INTERACTIONS, ModelProtocol.GEMINI_GENERATE_CONTENT ->
        if (templateId == ConnectionTemplates.vertexExpress.id) "vertexai" else "makersuite"
    ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES -> {
        val host = runCatching { URI(streamEndpoint).host?.lowercase() }.getOrNull()
        when {
            isOpenRouter || host == "openrouter.ai" -> "openrouter"
            host == "api.deepseek.com" -> "deepseek"
            host == "api.openai.com" -> "openai"
            else -> "custom"
        }
    }
}

internal fun spresetProvider(source: String, model: String): JsonObject = buildJsonObject {
    val (adapter, label) = when (source) {
        "makersuite", "vertexai" -> "gemini" to "Gemini 原生"
        "claude" -> "claude" to "Claude 原生"
        "openrouter" -> "openrouter" to "OpenRouter"
        "deepseek" -> "deepseek" to "DeepSeek"
        else -> "openai" to source
    }
    put("source", source)
    put("model", model)
    put("adapter", adapter)
    put("label", if (model.isEmpty()) label else "$label · $model")
}
