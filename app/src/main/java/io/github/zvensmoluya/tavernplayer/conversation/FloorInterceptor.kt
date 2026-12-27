package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.tavernplayer.content.*
import kotlinx.serialization.json.*

/** One family of embedded helper scripts. The WebView supplies panel settings only.
 * Run the imported program's request API in an isolated, bounded engine with no host bindings. */
internal class FloorInterceptor private constructor(
    private val source: BrowserScriptSource,
    private val settings: JsonObject,
    private val library: String,
) {
    companion object {
        private const val READ = "read_everything_here"
        private const val WRITE = "output_everything_here"
        private const val STAGE = "floor-interceptor"

        private val markers = listOf("__unicodeFloorInterceptor__", "prepareRequest", "getStatus", "toolTransport", READ, WRITE)

        fun detect(program: BrowserProgram): BrowserScriptSource? = program.sources.singleOrNull { script ->
            script.enabled && script.id !in program.blockedSourceIds && markers.all { it in script.content }
        }

        fun capture(script: BrowserScriptSource, args: JsonObject): FloorInterceptor? {
            val settings = args["settings"] as? JsonObject ?: return null
            if (settings["toolTransport"] != JsonPrimitive(true)) return null
            val library = (args["library"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            return FloorInterceptor(script, settings, library)
        }

        // A read call is an example in the input only. Never render its arguments as a reply.
        val output = SPresetScriptSettings(enabled = true, consumeToolCalls = true,
            toolCallFormatter = SPresetScriptSettings(enabled = true, script = """
                ({calls}) => {
                    const call = calls[0];
                    if (calls.length !== 1 || call.name !== '$WRITE' ||
                        typeof call.arguments.content !== 'string') throw new TypeError();
                    return call.arguments.content;
                }
            """.trimIndent()))

        fun applied(plan: GenerationPlan) = plan.messages.lastOrNull()?.origin?.stage == STAGE
    }

    fun matches(program: BrowserScriptSource?) = program?.id == source.id && program.sha256 == source.sha256

    suspend fun prepare(plan: GenerationPlan, protocol: ModelProtocol, model: String, provider: String): GenerationPlan {
        if (protocol != ModelProtocol.OPENAI_RESPONSES || plan.nativeToolsEnabled || plan.tools.isNotEmpty() ||
            plan.messages.any { it.injection != null } || plan.assistantPrefill.isNotEmpty()
        ) return plan.copy(diagnostics = plan.diagnostics + CompilationDiagnostic(DiagnosticSeverity.WARNING,
            "FLOOR_INTERCEPTOR_SKIPPED", "预设面板的工具输出仅适用于无其他工具、结构化示范或预填充的 Responses 请求"))

        val input = buildJsonObject {
            put("settings", settings)
            put("library", library)
            putJsonObject("request") {
                put("model", model)
                put("chat_completion_source", provider)
                put("stream", true)
                put("messages", SPresetMessages.encode(plan.messages))
            }
        }
        // Only bootstrap the exported API. The panel and fetch wrapper stay in the browser.
        val script = """
            (input) => {
                const noop = () => {};
                const window = {addEventListener:noop, appendInexistentScriptButtons:noop,
                    getButtonEvent:noop, eventOn:noop};
                window.parent = window;
                const document = window.document = {defaultView:window};
                window.localStorage = {getItem: key => {
                    if (key.startsWith('unicode-floor-interceptor:settings:')) return JSON.stringify(input.settings);
                    if (key.startsWith('unicode-floor-interceptor:text-library:')) return input.library;
                    return null;
                }};
                const setTimeout = callback => callback();
                (() => {
                    ${source.content}
                })();
                const prepared = window.__unicodeFloorInterceptor__.prepareRequest(JSON.stringify(input.request));
                return prepared.request;
            }
        """
        val body = SPresetJs.run(script, input, "return fn(input);").jsonObject
        return mapSingleExchange(plan, body)
    }

    // Accept only the synthetic full-prompt exchange. Connection, limits, reasoning and
    // all other provider controls remain those of the original Responses plan.
    private fun mapSingleExchange(plan: GenerationPlan, body: JsonObject): GenerationPlan {
        val tools = PresetTools.parse(body)
        require(tools.definitions.map { it.name }.toSet() == setOf(READ, WRITE))
        require(tools.choice in setOf(WRITE, "auto", "required"))
        val rows = body.getValue("messages").jsonArray.map { it.jsonObject }
        require(rows.size in 3..64)
        val call = rows[rows.lastIndex - 1]
        val result = rows.last()
        require(call.string("role") == "assistant" && result.string("role") == "tool")
        val item = call.getValue("tool_calls").jsonArray.single().jsonObject
        val id = item.string("id")
        val fn = item.getValue("function").jsonObject
        require(id.length in 1..256 && result.string("tool_call_id") == id && fn.string("name") == READ)
        val args = Json.parseToJsonElement(fn.string("arguments")).jsonObject
        require(args.string("section") == "full_prompt")
        val payload = result.string("content")
        val nested = Json.parseToJsonElement(payload).jsonObject.getValue("messages").jsonArray
        require(nested.size == plan.messages.size)
        plan.messages.forEachIndexed { index, original ->
            val row = nested[index].jsonObject
            require(row.string("role") == original.role.name.lowercase())
            val content = row.string("content")
            if (original.isSPresetProtected) require(original.content in content)
        }
        val origin = PromptOrigin(STAGE, listOf(source.id))
        val messages = rows.dropLast(2).map { row ->
            val role = MessageRole.valueOf(row.string("role").uppercase())
            require("tool_calls" !in row)
            PreparedMessage(role, row.string("content"), origin)
        } + PreparedMessage(MessageRole.ASSISTANT, "", origin, injection = SPresetMessageInjection(
            toolCalls = listOf(PresetToolCall(id, READ, args)),
            toolResults = listOf(PresetToolResult(id, READ, JsonPrimitive(payload))),
        ))
        return plan.copy(messages = messages, tools = tools.definitions, toolChoice = tools.choice,
            trace = plan.trace + CompilationTraceEntry(STAGE, listOf(source.id), "Responses · 预设面板工具输出"))
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.also { require(it.isString) }.content
}
