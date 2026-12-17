package io.github.zvensmoluya.tavernplayer.conversation

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import io.github.zvensmoluya.tavernplayer.content.PresetToolDefinition
import io.github.zvensmoluya.tavernplayer.content.PresetTools
import io.github.zvensmoluya.tavernplayer.content.consumesToolCalls
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** A generation owns its JS closures. Re-clipping, switching presets and reopening a
 * conversation cannot recreate an action or make an inactive binding callable. */
internal class QuickJsSPresetTools(private val loadBundle: () -> String) {
    private var dispatcher: ExecutorCoroutineDispatcher? = null
    private var engine: QuickJs? = null
    private var host: PresetToolHost? = null
    private val actions = mutableMapOf<String, Int>()
    val proposal get() = host?.proposal
    var stealthCompleted = false
        private set

    suspend fun prepare(
        input: NormalGenerationInput,
        record: ConversationRecord,
        compiler: PromptCompiler,
    ): NormalGenerationInput {
        val bindings = input.activeToolBindings()
        if (bindings.isEmpty()) {
            if (input.preset.sPreset.consumesToolCalls && record.presetToolsAuthorization.isNotEmpty() &&
                record.presetToolsAuthorization == input.preset.toolKey()) {
                return input.copy(toolDiagnostics = listOf(warning("PAUSED", "本轮由预设将工具调用转为正文，已暂停预设工具")))
            }
            return input
        }
        if (record.presetToolsAuthorization.isEmpty() || record.presetToolsAuthorization != input.preset.toolKey()) {
            return input.copy(toolDiagnostics = listOf(warning("DISABLED", "此对话未授权当前预设工具，可在聊天「更多」中开启")))
        }

        val worker = Executors.newSingleThreadExecutor { Thread(it, "spreset-tools") }.asCoroutineDispatcher()
        dispatcher = worker
        return withContext(worker) {
            val definitions = mutableListOf<PresetToolDefinition>()
            val diagnostics = mutableListOf<CompilationDiagnostic>()
            try {
                val context = PresetToolHost(input, record, compiler).also { host = it }
                val js = SPresetJs.create(worker).also { engine = it }
                js.memoryLimit = 64L * 1024 * 1024
                js.evaluationTimeoutMillis = 1_000L
                js.function<String>("__playerToolRequest") { args: Array<out Any?> ->
                    context.request(args[0] as String, args[1] as String)
                }
                js.evaluate<Any?>(loadBundle(), filename = "tool-host.js")
                val snapshot = context.snapshot().toString()
                require(snapshot.length <= PresetToolHost.MAX_SNAPSHOT)
                val actor = Json.encodeToString(BrowserActor.serializer(), context.actor)
                js.evaluate<Any?>("""
                    globalThis.__tools = (() => {
                        const host = PlayerToolHost.install(JSON.parse(${JsonPrimitive(snapshot)}), $actor);
                        const tools = new Map();
                        const log = Object.freeze({log(){},info(){},error(){},warn(){},debug(){}});
                        const encode = JSON.stringify, parse = JSON.parse;
                        return Object.freeze({
                            async define(index, code) {
                                const t = new Function("console", code)(log);
                                if (!t || typeof t.name !== 'string' || typeof t.description !== 'string' ||
                                    !t.parameters || typeof t.parameters !== 'object' || Array.isArray(t.parameters) ||
                                    typeof t.action !== 'function' ||
                                    (t.stealth !== undefined && typeof t.stealth !== 'boolean')) throw new TypeError();
                                const wire = encode({name:t.name, description:t.description, parameters:t.parameters});
                                if (wire.length > 262144) throw new RangeError();
                                await host.flush();
                                tools.set(index, { action:t.action, format:t.formatMessage,
                                    displayName:typeof t.displayName === "string" ? t.displayName.slice(0,128) : "",
                                    stealth:!!t.stealth });
                                return wire;
                            },
                            async run(index, args) {
                                const t = tools.get(index);
                                tools.clear();
                                let formatted = "";
                                if (typeof t.format === 'function') {
                                    const value = await t.format(parse(args));
                                    if (typeof value === 'string') formatted = value.slice(0,1024);
                                }
                                const result = await t.action(parse(args));
                                await host.flush();
                                const wire = encode({result:t.stealth || result === undefined ? null : result,
                                    formatted, displayName:t.displayName, stealth:t.stealth});
                                if (wire.length > 65536) throw new RangeError();
                                return wire;
                            }
                        });
                    })();
                    void 0;
                """.trimIndent(), filename = "tool-registry.js")

                val start = System.nanoTime()
                var length = if (input.diceToolEnabled) PresetTools(listOf(PlayerDiceTool.definition)).toWire().toString().length else 2
                for ((index, entry) in bindings.entries.withIndex()) {
                    ensureActive()
                    val elapsed = (System.nanoTime() - start) / 1_000_000
                    if (index >= 128 || definitions.size >= (if (input.diceToolEnabled) 127 else 128) || elapsed >= 2_000L) {
                        diagnostics += warning("LIMIT", "预设工具超过注册数量或时间限制，已忽略其余绑定")
                        break
                    }
                    js.evaluationTimeoutMillis = minOf(250L, 2_000L - elapsed)
                    val tool = try {
                        require(entry.value.code.length <= SPresetJs.MAX_INPUT)
                        val wire = withTimeoutOrNull(2_000L - elapsed) {
                            js.evaluate<String>("await __tools.define($index, ${JsonPrimitive(entry.value.code)})",
                                filename = "tool-definition.js")
                        } ?: error("Tool registration timed out")
                        require(wire.length <= 256 * 1024)
                        val definition = requireNotNull(parseToolObject(wire))
                        require(boundedToolJson(definition, 256 * 1024))
                        val body = buildJsonObject {
                            putJsonArray("tools") { addJsonObject { put("type", "function"); put("function", definition) } }
                        }
                        PresetTools.parse(body).definitions.single()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        diagnostics += warning("INVALID", "预设工具定义、名称或参数无效，或执行超过限制，已跳过", entry.key)
                        continue
                    }
                    val cost = PresetTools(listOf(tool)).toWire().getValue("tools").toString().length
                    when {
                        tool.name == PlayerDiceTool.definition.name || tool.name in actions ->
                            diagnostics += warning("CONFLICT", "工具名 ${tool.name} 重复或由播放器保留，已跳过", entry.key)
                        length + cost > 256 * 1024 ->
                            diagnostics += warning("LIMIT", "预设工具声明过大，已跳过", entry.key)
                        !supportedToolParameters(tool.parameters) ->
                            diagnostics += warning("SCHEMA", "工具 ${tool.name} 的参数规则无效或暂不支持，已跳过", entry.key)
                        else -> {
                            actions[tool.name] = index
                            definitions += tool
                            length += cost
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                actions.clear()
                definitions.clear()
                diagnostics += warning("UNAVAILABLE", "预设工具环境无法初始化或超过资源限制，本轮已暂停")
            }
            input.copy(boundTools = definitions, toolDiagnostics = diagnostics)
        }
    }

    suspend fun execute(name: String, args: JsonObject, runtime: ConversationRuntimeState): BoundToolOutput =
        withContext(checkNotNull(dispatcher)) {
            val index = actions.getValue(name)
            actions.clear()
            val context = checkNotNull(host)
            context.begin(runtime)
            val js = checkNotNull(engine)
            js.evaluationTimeoutMillis = 1_000L
            val wire = withTimeoutOrNull(2_000L) {
                js.evaluate<String>("await __tools.run($index, ${JsonPrimitive(args.toString())})", filename = "tool-action.js")
            }
            require(wire != null && wire.length <= 65536)
            val data = requireNotNull(parseToolObject(wire))
            ensureActive()
            val output = BoundToolOutput(data.getValue("result"), data.getValue("displayName").jsonPrimitive.content,
                data.getValue("formatted").jsonPrimitive.content, data.getValue("stealth").jsonPrimitive.boolean)
            context.finish()
            stealthCompleted = output.stealth
            output
        }

    suspend fun close() {
        val worker = dispatcher ?: return
        try { withContext(NonCancellable + worker) { engine?.close() } }
        finally { worker.close() }
    }

    private fun warning(reason: String, message: String, id: String? = null) =
        CompilationDiagnostic(DiagnosticSeverity.WARNING, "SPRESET_TOOL_$reason", message, id)
}
