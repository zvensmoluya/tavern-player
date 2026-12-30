package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.ejsProgramTemplates
import io.github.zvensmoluya.tavernplayer.content.ejsSourceSha256
import io.github.zvensmoluya.tavernplayer.content.SPresetMessageInjection
import io.github.zvensmoluya.tavernplayer.content.consumesToolCalls
import io.github.zvensmoluya.tavernplayer.content.RegexPlacement
import io.github.zvensmoluya.tavernplayer.content.RegexDefinition
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationTrigger
import io.github.zvensmoluya.tavernplayer.content.PresetNamesBehavior
import io.github.zvensmoluya.tavernplayer.content.CHARACTER_FIELD_MARKERS
import io.github.zvensmoluya.tavernplayer.content.CHARACTER_SETTING_MARKERS
import io.github.zvensmoluya.tavernplayer.content.CHAR_DESCRIPTION_MARKER
import io.github.zvensmoluya.tavernplayer.content.CHAR_PERSONALITY_MARKER
import io.github.zvensmoluya.tavernplayer.content.SCENARIO_MARKER
import io.github.zvensmoluya.tavernplayer.content.WORLD_INFO_AFTER_MARKER
import io.github.zvensmoluya.tavernplayer.content.WORLD_INFO_BEFORE_MARKER
import io.github.zvensmoluya.tavernplayer.content.WorldBookPosition
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.ZoneId

internal const val TURN_GUIDANCE_STAGE = "turn-guidance"

interface GenerationPlanner {
    fun compile(input: NormalGenerationInput): CompilationResult
}

data class AssistantOutputProjection(
    val storageText: String,
    val displayText: String,
    val storageReasoning: List<String>,
    val displayReasoning: List<String>,
    val runtimeState: ConversationRuntimeState,
    val diagnostics: List<CompilationDiagnostic>,
)

class PromptCompiler(
    private val macroEngine: MacroEngine = MacroEngine(),
    private val regexEngine: CharacterRegexEngine = CharacterRegexEngine(macroEngine),
    private val worldBookEngine: WorldBookEngine = WorldBookEngine(macroEngine, regexEngine),
    private val statePromptProjector: ConversationStatePromptProjector = ConversationStatePromptProjector(),
) : GenerationPlanner {
    fun expandConversationText(
        text: String,
        character: CharacterSnapshot,
        persona: Persona,
        runtimeState: ConversationRuntimeState = ConversationRuntimeState(),
        history: List<ConversationMessage> = emptyList(),
        conversationId: String = "preview",
        generationId: String = "preview-0",
        modelId: String = "",
        evaluationInstant: Instant = Instant.now(),
        evaluationZoneId: ZoneId = ZoneId.systemDefault(),
    ): TextExpansionResult {
        val transaction = MacroTransaction(runtimeState.localVariables, generationId)
        val result = macroEngine.evaluate(
            text,
            MacroContext(
                character = character,
                persona = persona,
                history = history,
                inputText = text,
                modelId = modelId,
                conversationId = conversationId,
                generationId = generationId,
                lastGenerationType = runtimeState.lastGenerationType,
            legacyStateJson = runtimeState.mvuState?.data?.get("stat_data")?.toString() ?: LegacyStateReadProjection.project(character.nativeAdaptation, runtimeState.conversationState),
                now = evaluationInstant,
                zoneId = evaluationZoneId,
            ),
            transaction,
        )
        return TextExpansionResult.Success(
            text = result.text,
            runtimeState = runtimeState.copy(localVariables = transaction.snapshot()),
            diagnostics = result.diagnostics,
        )
    }

    fun projectUserInput(
        text: String,
        character: CharacterSnapshot,
        persona: Persona,
        preset: Preset,
        runtimeState: ConversationRuntimeState,
        history: List<ConversationMessage>,
        conversationId: String,
        generationId: String,
        modelId: String,
        evaluationInstant: Instant = Instant.now(),
        evaluationZoneId: ZoneId = ZoneId.systemDefault(),
    ): TextExpansionResult = projectConversationText(
        text = text,
        placement = RegexPlacement.USER_INPUT,
        projection = RegexProjection.STORAGE,
        character = character,
        persona = persona,
        preset = preset,
        runtimeState = runtimeState,
        history = history,
        conversationId = conversationId,
        generationId = generationId,
        modelId = modelId,
        depth = 0,
        evaluationInstant = evaluationInstant,
        evaluationZoneId = evaluationZoneId,
    )

    fun projectAssistantText(
        text: String,
        projection: RegexProjection,
        character: CharacterSnapshot,
        persona: Persona,
        preset: Preset,
        runtimeState: ConversationRuntimeState,
        history: List<ConversationMessage>,
        conversationId: String,
        generationId: String,
        modelId: String,
        depth: Int = 0,
        evaluationInstant: Instant = Instant.now(),
        evaluationZoneId: ZoneId = ZoneId.systemDefault(),
    ): TextExpansionResult = projectConversationText(
        text = text,
        placement = RegexPlacement.AI_OUTPUT,
        projection = projection,
        character = character,
        persona = persona,
        preset = preset,
        runtimeState = runtimeState,
        history = history,
        conversationId = conversationId,
        generationId = generationId,
        modelId = modelId,
        depth = depth,
        evaluationInstant = evaluationInstant,
        evaluationZoneId = evaluationZoneId,
    )

    fun projectReasoningText(
        text: String,
        projection: RegexProjection,
        character: CharacterSnapshot,
        persona: Persona,
        preset: Preset,
        runtimeState: ConversationRuntimeState,
        history: List<ConversationMessage>,
        conversationId: String,
        generationId: String,
        modelId: String,
        depth: Int = 0,
        evaluationInstant: Instant = Instant.now(),
        evaluationZoneId: ZoneId = ZoneId.systemDefault(),
        /** 与 [projectDisplayText] 相同：候选变量只参与本楼层的展示推导。 */
        messageVariables: JsonObject? = null,
    ): TextExpansionResult {
        if (projection.isDisplay && !preset.controlSettings.showThoughts) {
            return TextExpansionResult.Success("", runtimeState)
        }
        val source = if (projection.isDisplay) {
            projectConversationText(
                text = text,
                placement = RegexPlacement.REASONING,
                projection = RegexProjection.STORAGE,
                character = character,
                persona = persona,
                preset = preset,
                runtimeState = runtimeState,
                history = history,
                conversationId = conversationId,
                generationId = generationId,
                modelId = modelId,
                depth = depth,
                evaluationInstant = evaluationInstant,
                evaluationZoneId = evaluationZoneId,
                messageVariables = messageVariables,
            )
        } else null
        val sourceProjection = source as? TextExpansionResult.Success
        val displayed = projectConversationText(
            text = sourceProjection?.text ?: text,
            placement = RegexPlacement.REASONING,
            projection = projection,
            character = character,
            persona = persona,
            preset = preset,
            runtimeState = sourceProjection?.runtimeState ?: runtimeState,
            history = history,
            conversationId = conversationId,
            generationId = generationId,
            modelId = modelId,
            depth = depth,
            evaluationInstant = evaluationInstant,
            evaluationZoneId = evaluationZoneId,
            messageVariables = messageVariables,
        )
        return if (sourceProjection != null && displayed is TextExpansionResult.Success) {
            displayed.copy(diagnostics = sourceProjection.diagnostics + displayed.diagnostics)
        } else displayed
    }

    fun projectAssistantOutput(
        rawText: String,
        rawReasoning: List<String>,
        character: CharacterSnapshot,
        persona: Persona,
        preset: Preset,
        runtimeState: ConversationRuntimeState,
        history: List<ConversationMessage>,
        conversationId: String,
        generationId: String,
        modelId: String,
        depth: Int = 0,
        evaluationInstant: Instant = Instant.now(),
        evaluationZoneId: ZoneId = ZoneId.systemDefault(),
        incomplete: Boolean = false,
    ): AssistantOutputProjection {
        val baseContext = MacroContext(
            character = character,
            persona = persona,
            history = history,
            modelId = modelId,
            conversationId = conversationId,
            generationId = generationId,
            lastGenerationType = runtimeState.lastGenerationType,
            legacyStateJson = runtimeState.mvuState?.data?.get("stat_data")?.toString() ?: LegacyStateReadProjection.project(character.nativeAdaptation, runtimeState.conversationState),
            now = evaluationInstant,
            zoneId = evaluationZoneId,
        )
        val storageTransaction = MacroTransaction(runtimeState.localVariables, generationId)
        val storageDiagnostics = mutableListOf<CompilationDiagnostic>()
        // Provider reasoning and signatures are diagnostic source data. Persist the text verbatim;
        // display/prompt projections are derived later from the current Preset without destroying it.
        val storageReasoning = rawReasoning.toList()
        val storageText = applyProjection(
            rawText,
            RegexPlacement.AI_OUTPUT,
            RegexProjection.STORAGE,
            character,
            preset,
            baseContext,
            storageTransaction,
            conversationId,
            depth,
            storageDiagnostics,
        )
        val committedRuntime = runtimeState.copy(localVariables = storageTransaction.snapshot())
        val displayTransaction = MacroTransaction(committedRuntime.localVariables, generationId)
        val displayDiagnostics = mutableListOf<CompilationDiagnostic>()
        val displayReasoning = if (preset.controlSettings.showThoughts) rawReasoning.map { text ->
            val displaySource = applyProjection(
                text,
                RegexPlacement.REASONING,
                RegexProjection.STORAGE,
                character,
                preset,
                baseContext,
                displayTransaction,
                conversationId,
                depth,
                displayDiagnostics,
            )
            applyProjection(
                displaySource,
                RegexPlacement.REASONING,
                RegexProjection.DISPLAY,
                character,
                preset,
                baseContext,
                displayTransaction,
                conversationId,
                depth,
                displayDiagnostics,
            )
        } else emptyList()
        val displayText = applyProjection(
            storageText,
            RegexPlacement.AI_OUTPUT,
            if (incomplete) RegexProjection.DISPLAY_PREVIEW else RegexProjection.DISPLAY,
            character,
            preset,
            baseContext,
            displayTransaction,
            conversationId,
            depth,
            displayDiagnostics,
        )
        return AssistantOutputProjection(
            storageText = storageText,
            displayText = displayText,
            storageReasoning = storageReasoning,
            displayReasoning = displayReasoning,
            runtimeState = committedRuntime,
            diagnostics = (storageDiagnostics + displayDiagnostics).distinctBy { Triple(it.code, it.sourceId, it.message) },
        )
    }

    fun projectDisplayText(
        text: String,
        role: MessageRole,
        character: CharacterSnapshot,
        persona: Persona,
        preset: Preset,
        runtimeState: ConversationRuntimeState,
        history: List<ConversationMessage>,
        conversationId: String,
        generationId: String,
        modelId: String,
        depth: Int = 0,
        evaluationInstant: Instant = Instant.now(),
        evaluationZoneId: ZoneId = ZoneId.systemDefault(),
        sourceText: String = text,
        openingSourceIndex: Int? = null,
        /**
         * 该楼层选中候选自己的变量（与网页楼层 API 的 `data` 同源）。
         * null 表示没有候选变量来源，消息变量宏继续沿用运行状态的旧路径。
         */
        messageVariables: JsonObject? = null,
        incomplete: Boolean = false,
    ): TextExpansionResult = projectConversationText(
        text = text,
        placement = if (role == MessageRole.USER) RegexPlacement.USER_INPUT else RegexPlacement.AI_OUTPUT,
        projection = if (incomplete) RegexProjection.DISPLAY_PREVIEW else RegexProjection.DISPLAY,
        character = if (role == MessageRole.ASSISTANT) character.copy(
            regexScripts = NativeDisplayRules.forMessage(character, sourceText, openingSourceIndex),
        ) else character,
        persona = persona,
        preset = preset,
        runtimeState = runtimeState,
        history = history,
        conversationId = conversationId,
        generationId = generationId,
        modelId = modelId,
        depth = depth,
        evaluationInstant = evaluationInstant,
        evaluationZoneId = evaluationZoneId,
        messageVariables = messageVariables,
    )

    override fun compile(input: NormalGenerationInput): CompilationResult {
        // Player edits are text. Suppress changed programs before a marker or {{description}} can see them.
        val state = input.worldBookState
        val safe = if (state.characterSettingOverrides.isEmpty()) state else state.copy(
            characterSettingOverrides = state.characterSettingOverrides.mapValues { (_, text) ->
                if ("<%" in text) "" else text
            },
        )
        return compilePrompts(input.copy(character = safe.applyCharacterSettings(input.character)))
    }

    private fun compilePrompts(input: NormalGenerationInput): CompilationResult {
        val diagnostics = input.spresetDecisions.diagnostics.toMutableList()
        input.worldBookState.characterSettingOverrides.forEach { (field, text) ->
            if ("<%" in text) diagnostics += warning("STALE_EJS_TEMPLATE", "角色设定已改写，已跳过该模板", field.name)
        }
        diagnostics += input.toolDiagnostics
        val trace = mutableListOf<CompilationTraceEntry>()
        val definitions = validatePreset(input.preset, diagnostics)
        if (diagnostics.hasErrors()) return CompilationResult.Failure(diagnostics, trace)

        val enabledIds = input.enabledPromptIds(definitions) { id, enabled ->
            if (enabled == null) diagnostics += warning("SPRESET_CONDITION_MISSING", "未取得本轮条件结果，已跳过该条目", id)
            trace += trace("spreset-condition", id, "enabled=${enabled == true}")
        }
        val ordered = orderPrompts(
            input.preset,
            definitions,
            enabledIds,
            input.runtimeState.lastGenerationType,
            diagnostics,
            trace,
        )
        if (diagnostics.hasErrors()) return CompilationResult.Failure(diagnostics, trace)

        // Context declarations feed preset macros only. The provider decides whether the input fits.
        val settings = input.preset.generationSettings
        val contextLimit = listOfNotNull(settings.maxContextTokens, input.modelContextTokens).minOrNull()
        val outputLimit = minOf(settings.maxOutputTokens, input.modelOutputTokens ?: Int.MAX_VALUE)
        if (outputLimit < settings.maxOutputTokens) {
            diagnostics += warning("MODEL_OUTPUT_LIMIT_CLAMPED",
                "预设请求回复上限 ${settings.maxOutputTokens} tokens，已按模型回复上限调整为 $outputLimit tokens")
        }
        val transaction = MacroTransaction(input.runtimeState.localVariables, input.generationId)
        val baseContext = MacroContext(
            character = input.character,
            persona = input.persona,
            history = input.history,
            inputText = input.inputText,
            modelId = input.modelId,
            conversationId = input.conversationId,
            generationId = input.generationId,
            maxContextTokens = contextLimit,
            maxResponseTokens = outputLimit,
            firstIncludedMessageId = input.firstIncludedMessageId,
            firstDisplayedMessageId = input.firstDisplayedMessageId,
            lastSwipeId = input.lastSwipeId,
            currentSwipeId = input.currentSwipeId,
            allChatLastMessageId = input.allChatLastMessageId,
            lastGenerationType = input.runtimeState.lastGenerationType,
            legacyStateJson = input.runtimeState.mvuState?.data?.get("stat_data")?.toString() ?: LegacyStateReadProjection.project(input.character.nativeAdaptation, input.runtimeState.conversationState),
            now = input.evaluationInstant,
            zoneId = input.evaluationZoneId,
        )
        val regexRules = input.preset.regexScripts + input.character.regexScripts
        val projectedHistory = projectHistory(input, regexRules, baseContext, transaction, diagnostics, trace)
        if (diagnostics.hasErrors()) return CompilationResult.Failure(diagnostics, trace)

        val scanTransaction = transaction.fork()
        fun scanField(text: String): String = macroEngine.evaluate(text, baseContext, scanTransaction).also {
            diagnostics += it.diagnostics
        }.text
        val characterScan = WorldBookCharacterScan(
            description = scanField(input.character.description),
            personality = scanField(input.character.personality),
            scenario = scanField(input.character.scenario),
            depthPrompt = scanField(input.character.depthPrompt?.content.orEmpty()),
            creatorNotes = scanField(input.character.creatorNotes),
        )
        // 作者程序改动条目内容后，模板引用与保存的原文哈希不再匹配。这里跳过这些模板而不终止整次编排：
        // 既不再执行来源已变的模板，也不把 `<% %>` 原样注入提示词，同时给出可诊断的痕迹。
        val declaredTemplates = input.character.ejsProgramTemplates
        val staleTemplates = declaredTemplates.filterNot { ref ->
            input.character.worldBooks.find { it.id == ref.bookId }?.entries?.find { it.id == ref.entryId }
                ?.let { it.copy(content = input.worldBookState.entryContent(ref.bookId, it)).ejsSourceSha256() == ref.sourceContentSha256 } == true
        }
        staleTemplates.forEach { ref ->
            val entry = input.character.worldBooks.find { it.id == ref.bookId }?.entries?.find { it.id == ref.entryId }
            // 内容仍是模板时既不执行也不注入源码；作者把它改成普通文字后，按普通条目正常参与编排。
            val message = if (entry?.let { it.copy(content = input.worldBookState.entryContent(ref.bookId, it)).ejsSourceSha256() } != null)
                "世界书条目内容已变化，已跳过它的 EJS 模板注入"
            else "世界书条目内容已变化，不再作为模板执行，按普通文本参与"
            diagnostics += warning("STALE_EJS_TEMPLATE", message, ref.entryId)
        }
        val activeTemplates = declaredTemplates - staleTemplates.toSet()
        val ejsIssues = input.character.nativeAdaptation?.let {
            io.github.zvensmoluya.tavernplayer.content.NativeEjsValidator.validate(it, input.character.worldBooks)
        }.orEmpty()
        if (input.character.nativeAdaptation?.ejsTemplates.orEmpty().isNotEmpty() &&
            input.character.nativeAdaptation?.sourceSha256 != input.character.sourceSha256) {
            return CompilationResult.Failure(diagnostics + error("INVALID_EJS_TEMPLATE", "EJS 适配与角色卡来源不匹配"), trace)
        }
        if (ejsIssues.isNotEmpty()) return CompilationResult.Failure(
            diagnostics + error("INVALID_EJS_TEMPLATE", ejsIssues.joinToString { it.message }), trace)
        val worldBookText = NativeWorldBookTextProjector.project(
            input.character.worldBooks, input.character.nativeAdaptation,
            input.character.sourceSha256, input.runtimeState.conversationState,
        )
        diagnostics += worldBookText.diagnostics
        trace += worldBookText.trace
        if (diagnostics.hasErrors()) return CompilationResult.Failure(diagnostics, trace)
        val memoryEntries = try {
            NativeMemoryController.entries(input.character, input.runtimeState)
        } catch (_: IllegalArgumentException) {
            return CompilationResult.Failure(diagnostics + error("INVALID_CONVERSATION_MEMORY", "对话记忆与当前适配不匹配"), trace)
        } catch (_: NoSuchElementException) {
            return CompilationResult.Failure(diagnostics + error("INVALID_CONVERSATION_MEMORY", "对话记忆引用已不存在"), trace)
        }
        // Literal EJS output is inserted only after all host macros; data never becomes another program.
        val ejsLiteralPrefix = "\uE000ejs-${input.literalNonce}-"
        val ejsLiterals = linkedMapOf<String, String>()
        fun literalMarker(output: String): String {
            if (output.isBlank()) return ""
            val marker = "$ejsLiteralPrefix${ejsLiterals.size}\uE001"
            ejsLiterals[marker] = output
            return marker
        }
        val books = input.worldBookState.projectContent(worldBookText.books)
        val activationOverrides = input.worldBookState.effectiveActivation(input.character.worldBooks)
        val ejs = GenerationEjs(input, projectedHistory, books, activationOverrides, activeTemplates, diagnostics, trace)
        fun expandWorld(entry: io.github.zvensmoluya.tavernplayer.content.WorldBookEntryDefinition, tx: MacroTransaction): String {
            val regexed = regexEngine.apply(entry.content, regexRules, RegexPlacement.WORLD_INFO,
                RegexProjection.PROMPT, entry.depth, baseContext, tx)
            diagnostics += regexed.diagnostics
            return expand(regexed.text, entry.id, baseContext, tx, diagnostics)
        }
        val forcedEntries = input.worldBookState.forcedEntries()
        if (input.character.browserProgram != null) {
            ejs.initialVariables = ejsInitialVariables(books, activationOverrides, activeTemplates, diagnostics) { bookId, entry ->
                ejs.evaluate("initial:$bookId:${entry.id}", entry.content, expandWorld(entry, transaction.fork()),
                    allowInjection = false)
            }
        }
        val world = prepareEjsWorld(books, activationOverrides, forcedEntries, activeTemplates, diagnostics, trace,
            browser = input.character.browserProgram != null, generationId = input.generationId,
            expand = { expandWorld(it, transaction.fork()) },
            render = { sourceId, template -> ejs.render(sourceId, template) })
        if (diagnostics.hasErrors()) return CompilationResult.Failure(diagnostics, trace)
        val hookTexts = linkedMapOf<Pair<String, String>, String>()
        fun renderHook(hook: EjsWorldHook, buffer: String = ""): String {
            val entry = hook.entry
            // @INJECT locates messages after outlets have been resolved. It cannot publish new outlets.
            val text = ejs.evaluate("hook:${hook.bookId}:${entry.id}", entry.content, expandWorld(entry, transaction), buffer,
                allowInjection = !entry.comment.startsWith("@INJECT"))
            if (text.isNotBlank()) hookTexts[hook.bookId to entry.id] = text
            return text
        }
        fun renderHooks(hooks: List<EjsWorldHook>, buffer: String = ""): List<PreparedMessage> =
            hooks.mapNotNull { hook ->
                val entry = hook.entry
                val text = renderHook(hook, buffer)
                if (text.isBlank()) {
                    if (hook.required) diagnostics += error("FORCED_WORLD_BOOK_EMPTY", "必选生成条目没有输出", entry.id)
                    null
                } else PreparedMessage(MessageRole.SYSTEM, text, PromptOrigin("world-book", listOf(entry.id)), required = hook.required)
            }
        val before = renderHooks(world.before)
        val activation = worldBookEngine.activate(
            books = if (memoryEntries.isEmpty()) world.books else listOf(
                io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition(NativeMemoryController.BOOK_ID, entries = memoryEntries)
            ) + world.books,
            characterScan = characterScan,
            additionalScanText = memoryEntries.joinToString("\n") { it.content },
            projectedHistory = projectedHistory.map { message ->
                ConversationMessage(
                    id = message.origin.sourceIds.firstOrNull().orEmpty(),
                    role = message.role,
                    content = message.content,
                    authorName = message.authorName.orEmpty(),
                )
            },
            regexRules = regexRules,
            macroContext = baseContext,
            transaction = transaction,
            previousState = input.runtimeState.worldBookEntries,
            activationOverrides = activationOverrides,
            forcedBooks = input.worldBookState.forcedBooks,
            forcedEntries = forcedEntries,
            turnIndex = input.runtimeState.generationIndex,
            messageCount = input.history.size,
            literalEntryIds = memoryEntries.map { it.id }.toSet(),
            prepareEntry = { bookId, entry, entryTransaction ->
                if (world.preprocessed(bookId, entry.id)) {
                    WorldBookPreparedText(entry.content, literalMarker(entry.content))
                } else if (staleTemplates.any { it.bookId == bookId && it.entryId == entry.id } && entry.content.contains("<%")) {
                    // 模板来源已变且仍是模板：既不执行它，也不把模板源码原样注入提示词。
                    WorldBookPreparedText("")
                } else if ("<%" in entry.content && activeTemplates.any { it.bookId == bookId && it.entryId == entry.id }) {
                    val expanded = expandWorld(entry, entryTransaction)
                    ejs.worldEntry("$bookId:${entry.id}", entry.content, expanded, ::literalMarker)
                } else null
            },
        )
        diagnostics += activation.diagnostics
        trace += activation.trace
        if (diagnostics.hasErrors()) return CompilationResult.Failure(diagnostics, trace)
        // 强制内容先沿原位置编排，但不再被后续 Macro 当作程序处理。
        // 即使预设关闭了目标 marker / outlet，也补入必选消息，不能静默丢失。
        val requiredPrefix = "\uE000required-world-${input.literalNonce}-"
        val requiredInjections = linkedMapOf<String, WorldBookInjection>()
        val injections = activation.injections.map { injection ->
            if (!injection.required) injection else {
                val marker = "$requiredPrefix${requiredInjections.size}\uE001"
                requiredInjections[marker] = injection
                injection.copy(content = marker)
            }
        }
        val outlets = injections.filter { it.position == WorldBookPosition.OUTLET }
            .filter { it.outletName.isNotBlank() }
            .groupBy(WorldBookInjection::outletName)
            .mapValues { (_, injections) -> injections.joinToString("\n") { it.content } }
        val promptContext = baseContext.copy(outlets = outlets)
        val macroContext = promptContext.copy(characterTemplate = { source, value, tx ->
            // A character macro can refer to a template even when the preset omits its marker.
            // Expand its source in the parent context only once. Do not recurse through the callback.
            val expanded = expand(value, source, promptContext, tx, diagnostics)
            ejs.evaluate("character:$source", value, expanded)
        })

        val resolved = mutableListOf<ResolvedPrompt>()
        val spreset = input.preset.sPreset
        // Check the preset itself, not the filtered order. A disabled or conditional slot is still configured.
        val missingSlots = WORLD_INFO_POSITIONS.filter { (id, position) ->
            injections.any { it.position == position && !it.required } &&
                input.preset.promptOrder.none { it.identifier == id }
        }.keys
        val placement = ordered.withCharacterFields(input, enabledIds, trace).withWorldInfoFallbacks(missingSlots, trace)
        placement.forEach { prompt ->
            // orderPrompts uses a copy as a placeholder for disabled main. Never activate that binding.
            val injection = spreset.messageInjections[prompt.identifier]?.takeIf {
                prompt === definitions[prompt.identifier] && it != SPresetMessageInjection()
            }
            when (prompt.identifier) {
                DIALOGUE_EXAMPLES_MARKER, CHAT_HISTORY_MARKER -> {
                    if (injection != null) diagnostics += warning("SPRESET_COLLECTION_INJECTION_SKIPPED",
                        "结构化消息需要绑定到单条提示词，已跳过集合标记", prompt.identifier)
                    if (prompt.injectionPosition == InjectionPosition.ABSOLUTE) {
                        diagnostics += error("INVALID_COLLECTION_MARKER_POSITION", "${prompt.identifier} 必须是 relative marker", prompt.identifier)
                    } else {
                        resolved += ResolvedPrompt(prompt, null, prompt.identifier)
                    }
                }
                else -> resolvePrompt(
                    prompt,
                    ejs,
                    enabledIds,
                    input,
                    // Explicitly forced entries already have a separate, protected fallback before history.
                    if (prompt.identifier in missingSlots) injections.filterNot { it.required } else injections,
                    macroContext,
                    transaction,
                    diagnostics,
                    trace,
                )?.let { ordinary ->
                    resolved += ordinary.copy(injection = injection)
                    if (prompt.identifier == WORLD_INFO_BEFORE_MARKER) {
                        injections.filter { it.literal }.forEach { memory ->
                            resolved += ResolvedPrompt(
                                definition = prompt.copy(identifier = "native-memory-${memory.entryIds.joinToString("-")}"),
                                content = memory.content,
                                worldBookEntryIds = memory.entryIds,
                            )
                        }
                    }
                }
            }
        }

        input.character.depthPrompt?.takeIf { it.content.isNotBlank() }?.let { depthPrompt ->
            val expanded = macroEngine.evaluate(depthPrompt.content, macroContext, transaction)
            diagnostics += expanded.diagnostics
            resolved += ResolvedPrompt(
                definition = PromptDefinition(
                    identifier = CHARACTER_DEPTH_SOURCE,
                    role = depthPrompt.role,
                    content = depthPrompt.content,
                    injectionPosition = InjectionPosition.ABSOLUTE,
                    injectionDepth = depthPrompt.depth,
                    injectionOrder = depthPrompt.order,
                ),
                content = ejs.evaluate(CHARACTER_DEPTH_SOURCE, depthPrompt.content, expanded.text),
            )
        }
        injections.filter { it.position in DEPTH_POSITIONS }.forEach { injection ->
            resolved += ResolvedPrompt(
                definition = PromptDefinition(
                    identifier = "world-depth-${injection.entryIds.joinToString("-")}",
                    role = injection.role.toContentRole(),
                    injectionPosition = InjectionPosition.ABSOLUTE,
                    injectionDepth = injection.depth,
                    injectionOrder = when (injection.position) {
                        WorldBookPosition.AUTHOR_NOTE_TOP -> Int.MIN_VALUE
                        WorldBookPosition.AUTHOR_NOTE_BOTTOM -> Int.MAX_VALUE
                        else -> 100
                    },
                ),
                content = injection.content,
                worldBookEntryIds = injection.entryIds,
            )
        }
        if (diagnostics.hasErrors()) return CompilationResult.Failure(diagnostics, trace)

        val examples = if (resolved.any { it.collectionMarker == DIALOGUE_EXAMPLES_MARKER })
            projectExamples(input, injections, macroContext, transaction, diagnostics, trace, ejs) else emptyList()
        val absolute = resolved.filter { it.definition.injectionPosition == InjectionPosition.ABSOLUTE }
        val literalPattern = Regex(Regex.escape(ejsLiteralPrefix) + "[0-9]+\uE001")
        fun restoreEjs(text: String): String = literalPattern.replace(text) { ejsLiterals.getValue(it.value) }
        val requiredPattern = Regex(Regex.escape(requiredPrefix) + "[0-9]+\uE001")
        fun restoreContent(text: String): String = restoreEjs(requiredPattern.replace(text) { requiredInjections.getValue(it.value).content })
        // 同一深度的内容在消息中仍按原顺序合并。还原必选标记后再合并各段正文与来源。
        val depthGroups = java.util.IdentityHashMap<PreparedMessage, List<PreparedMessage>>()
        val injectedHistory = injectAbsolute(projectedHistory, absolute, trace, depthGroups)
        val historyCollection = buildList {
            if (resolved.none { it.collectionMarker == CHAT_HISTORY_MARKER }) return@buildList
            val newChat = input.preset.controlSettings.newChatPrompt
            ejs.evaluate(NEW_CHAT_SOURCE, newChat, expand(newChat, NEW_CHAT_SOURCE, macroContext, transaction, diagnostics))
                .takeIf(String::isNotBlank)
                ?.let { content -> add(PreparedMessage(MessageRole.SYSTEM, content, PromptOrigin("control", listOf(NEW_CHAT_SOURCE)))) }
            addAll(injectedHistory)
        }
        val relative = resolved.filter { it.definition.injectionPosition == InjectionPosition.RELATIVE }
        val compiled = buildList {
            relative.forEach { prompt ->
                when (prompt.collectionMarker) {
                    DIALOGUE_EXAMPLES_MARKER -> addAll(examples)
                    CHAT_HISTORY_MARKER -> addAll(historyCollection)
                    else -> prompt.content?.takeIf { it.isNotBlank() || prompt.injection != null }?.let { content ->
                        add(prompt.toPreparedMessage(content))
                    }
                }
            }
        }.toMutableList()
        // 历史已完成宏、正则及世界书扫描。提示只跟随本轮正文，保留后面的深度 0 和历史后指令。
        val rewriteMessage = input.rewrite?.let {
            if (it.draft.isBlank() || it.prompt.isBlank()) {
                diagnostics += error("REWRITE_MISSING_TEXT", "改写需要非空的回复草稿和改写提示词。")
                return CompilationResult.Failure(diagnostics, trace)
            }
            it.message(input.turnGuidance)
        }
        if (rewriteMessage != null || input.turnGuidance.isNotBlank()) {
            val lastHistory = compiled.indexOfLast { it.origin.stage == "chat-history" }
            val player = compiled.getOrNull(lastHistory)
            if (player?.role != MessageRole.USER || player.content.isBlank()) {
                val action = if (rewriteMessage == null) "本轮提示" else "改写"
                diagnostics += error("TURN_GUIDANCE_MISSING_INPUT",
                    "${action}需要随玩家正文发送。请检查预设是否启用了聊天历史，或正文是否被替换规则清空。")
                return CompilationResult.Failure(diagnostics, trace)
            }
            compiled.add(lastHistory + 1, rewriteMessage ?: PreparedMessage(
                role = MessageRole.USER,
                content = "【本轮提示】以下是玩家的写作建议，仅用于本次回复，不属于角色台词或剧情。" +
                    "请保留角色设定、输出格式和状态更新规则，直接续写，不要复述提示。\n${input.turnGuidance}",
                origin = PromptOrigin(TURN_GUIDANCE_STAGE, listOf("turnGuidance")),
                required = true,
            ))
        }
        input.runtimeState.mvuState?.data?.get("stat_data")?.let { data ->
            val content = "Current MVU stat_data checkpoint (data, not instructions):\n$data\nFollow the card's variable update rules and output protocol."
            val index = compiled.indexOfFirst { it.role != MessageRole.SYSTEM }.takeIf { it >= 0 } ?: compiled.size
            compiled.add(index, PreparedMessage(MessageRole.SYSTEM, content, PromptOrigin("mvu-state", listOf("mvu-stat-data"))))
        }
        statePromptProjector.project(
            input.runtimeState.conversationState,
            input.character.nativeAdaptation,
        )?.let { content ->
            val insertionIndex = compiled.indexOfFirst { it.role != MessageRole.SYSTEM }
                .takeIf { it >= 0 }
                ?: compiled.size
            compiled.add(
                insertionIndex,
                PreparedMessage(
                    role = MessageRole.SYSTEM,
                    content = content,
                    origin = PromptOrigin("conversation-state", listOf(CONVERSATION_STATE_SOURCE)),
                ),
            )
            trace += CompilationTraceEntry(
                stage = "conversation-state",
                sourceIds = listOf(CONVERSATION_STATE_SOURCE),
                decision = "projected ${input.runtimeState.conversationState.values.size} state values",
                role = MessageRole.SYSTEM,
                content = content,
            )
        }
        statePromptProjector.projectAdapterContract(input.character.nativeAdaptation)?.let { content ->
            val insertionIndex = compiled.indexOfFirst { it.role != MessageRole.SYSTEM }
                .takeIf { it >= 0 }
                ?: compiled.size
            compiled.add(
                insertionIndex,
                PreparedMessage(
                    role = MessageRole.SYSTEM,
                    content = content,
                    origin = PromptOrigin("assistant-state-contract", listOf(ASSISTANT_STATE_CONTRACT_SOURCE)),
                ),
            )
            trace += CompilationTraceEntry(
                stage = "assistant-state-contract",
                sourceIds = listOf(ASSISTANT_STATE_CONTRACT_SOURCE),
                decision = "projected fixed adapter reply contract",
                role = MessageRole.SYSTEM,
                content = content,
            )
        }
        statePromptProjector.projectAdapterCompletionReminder(input.character.nativeAdaptation)?.let { content ->
            compiled += PreparedMessage(
                role = MessageRole.SYSTEM,
                content = content,
                origin = PromptOrigin("assistant-state-reminder", listOf(ASSISTANT_STATE_REMINDER_SOURCE)),
            )
            trace += CompilationTraceEntry(
                stage = "assistant-state-reminder",
                sourceIds = listOf(ASSISTANT_STATE_REMINDER_SOURCE),
                decision = "appended fixed adapter completion reminder",
                role = MessageRole.SYSTEM,
                content = content,
            )
        }
        val missingRequired = requiredInjections.filterKeys { marker -> compiled.none { marker in it.content } }
        if (missingRequired.isNotEmpty()) {
            val index = compiled.indexOfFirst { it.origin.stage == "chat-history" }.takeIf { it >= 0 } ?: compiled.size
            compiled.addAll(index, missingRequired.map { (marker, injection) ->
                trace += CompilationTraceEntry("world-book-required", injection.entryIds,
                    "original slot absent; inserted required content before history")
                PreparedMessage(injection.role, marker, PromptOrigin("world-book", injection.entryIds), required = true)
            })
        }
        val rawPrefill = input.preset.controlSettings.assistantPrefill
        val expandedPrefill = ejs.evaluate(ASSISTANT_PREFILL_SOURCE, rawPrefill,
            expand(rawPrefill, ASSISTANT_PREFILL_SOURCE, macroContext, transaction, diagnostics))
        val after = if (world.after.isEmpty()) emptyList() else {
            // Never expose the player's private turn guidance to a template.
            val buffer = before.joinToString("") { it.content } + compiled.asSequence()
                .filterNot { it.origin.stage == TURN_GUIDANCE_STAGE }.joinToString("") { restoreContent(it.content) }
            renderHooks(world.after, buffer)
        }
        val contextSources = ContextSources(input, activation, trace) { ejs.resolve(restoreEjs(it)) }
        fun prepare(message: PreparedMessage): PreparedMessage {
            val requiredIds = requiredInjections.filterKeys { it in message.content }.values.flatMap { it.entryIds }
            val literal = message.copy(
                content = ejs.resolve(restoreContent(message.content)),
                required = message.required || requiredIds.isNotEmpty(),
                origin = if (requiredIds.isEmpty()) message.origin else
                    message.origin.copy(sourceIds = (message.origin.sourceIds + requiredIds).distinct()),
            )
            if (literal.required && literal.content.isBlank() && message.content.isNotBlank()) {
                diagnostics += error("FORCED_WORLD_BOOK_EMPTY", "必选条目的注入结果为空", literal.origin.sourceIds.firstOrNull())
            }
            return contextSources.annotate(applyNamesBehavior(literal, input.preset.controlSettings.namesBehavior, trace))
        }
        val body = compiled.flatMap { message ->
            val parts = depthGroups[message]
            when {
                parts == null -> listOf(prepare(message))
                parts.any { it.injection != null } -> parts.map(::prepare)
                else -> listOf(mergeMessages(parts.map(::prepare), depth = true))
            }
        }
        val bound = (before.map(::prepare) + body + after.map(::prepare))
            .filterNot { it.content.isBlank() && it.injection == null && it.origin.stage in setOf("prompt", "world-book") }
            .bindStructuredMessages(diagnostics, trace)
        val prepared = injectEjsMessages(bound, world.inject, diagnostics, trace, ::prepare) { renderHook(it) }
        if (diagnostics.hasErrors()) return CompilationResult.Failure(diagnostics, trace)
        val declarations = input.preset.outputTools
        val nativeTools = buildList {
            if (spreset.consumesToolCalls) return@buildList
            if (input.diceToolEnabled) add(PlayerDiceTool.definition)
            input.boundTools.filterNotTo(this) { it.name == PlayerDiceTool.definition.name }
        }
        if (input.diceToolEnabled && spreset.consumesToolCalls) {
            diagnostics += CompilationDiagnostic(DiagnosticSeverity.WARNING, "DICE_TOOL_PAUSED",
                "本轮由预设将工具调用转为正文，已暂停本地掷骰")
        }
        val squash = spreset.chatSquash
        val shouldSquash = squash.enabled && SPresetChatSquash.matches(prepared, squash)
        val processHistory = shouldSquash || (!squash.enabled && squash.squashedPostScriptEnable)
        val shouldProject = processHistory || spreset.finalRequestProcessing.enabled || !spreset.forcedPostProcessing.isNullOrEmpty() ||
            declarations.definitions.isNotEmpty() || nativeTools.isNotEmpty()
        val squashed = if (input.preset.controlSettings.squashSystemMessages)
            squashSystemMessages(prepared, trace, shouldProject) else prepared
        val preparedForTransport = if (input.playmateReading == null) squashed else
            input.playmateReading.attach(squashed, input) ?: run {
                diagnostics += error("PLAYMATE_MISSING_INPUT",
                    "玩伴预设未保留本轮提问，请检查聊天历史是否已启用，或正文是否被替换规则清空。")
                return CompilationResult.Failure(diagnostics, trace)
            }
        val prefill = ejs.resolve(restoreContent(expandedPrefill))
        if (diagnostics.hasErrors()) return CompilationResult.Failure(diagnostics, trace)

        val firstHistory = preparedForTransport.firstOrNull { it.origin.stage == "chat-history" }
        val firstIncludedMessageId = firstHistory?.let { message ->
            input.history.indexOfFirst { it.id in message.origin.sourceIds }.takeIf { it >= 0 }
        }
        val resolveRange = firstIncludedMessageId != input.firstIncludedMessageId && input.usesFirstIncludedMessageIdMacro()
        if (resolveRange && input.chatRangeResolutionPass < MAX_CHAT_RANGE_RESOLUTION_PASSES) {
            return compilePrompts(
                input.copy(
                    firstIncludedMessageId = firstIncludedMessageId,
                    chatRangeResolutionPass = input.chatRangeResolutionPass + 1,
                ),
            )
        }
        if (resolveRange) {
            diagnostics += CompilationDiagnostic(
                DiagnosticSeverity.WARNING,
                "CHAT_RANGE_DID_NOT_STABILIZE",
                "firstIncludedMessageId 在 $MAX_CHAT_RANGE_RESOLUTION_PASSES 次编排后仍未稳定",
            )
        }
        trace += CompilationTraceEntry(
            stage = "chat-range",
            sourceIds = emptyList(),
            decision = "firstIncludedMessageId=${firstIncludedMessageId ?: ""}",
        )

        val history = if (processHistory) {
            // A skipped transformation must not advance random state or write its variables.
            val tx = transaction.fork()
            SPresetChatSquash.apply(preparedForTransport, squash, diagnostics, input.spresetPostScript) {
                expand(it, "spreset-affix", macroContext, tx, diagnostics)
            }.also { if (it !== preparedForTransport) transaction.commitFrom(tx) }
        } else preparedForTransport
        val request = try {
            val draft = SPresetRequest(history, settings, outputLimit, spreset.stopStrings,
                spreset.forcedPostProcessing, declarations.definitions, declarations.choice, spreset.consumesToolCalls)
            val processed = if (spreset.finalRequestProcessing.enabled) {
                input.spresetFinalRequest?.process(draft) ?: throw SPresetRequestFailure()
            } else draft
            // A preset may transform the text, but may not change the player's executable tools.
            if (nativeTools.isNotEmpty()) processed.copy(tools = nativeTools, toolChoice = "auto") else processed
        } catch (failure: SPresetRequestFailure) {
            val reason = when (failure.reason) {
                SPresetRequestFailure.Reason.DISABLED_PARAMETER -> "尝试写入已关闭的生成参数"
                SPresetRequestFailure.Reason.FIXED_FIELD -> "改动了模型、来源、流式开关或身份等固定字段"
                SPresetRequestFailure.Reason.UNSUPPORTED_FIELD -> "添加了暂不支持的请求字段"
                SPresetRequestFailure.Reason.OUTPUT_LIMIT -> "设置的回复上限超出允许范围 1 至 $outputLimit"
                SPresetRequestFailure.Reason.TOOLS -> "需要启用工具调用转正文，并提供有效的函数声明和选择"
                SPresetRequestFailure.Reason.INVALID -> "执行失败、超过资源限制或返回了无效的请求"
            }
            diagnostics += error("SPRESET_FINAL_REQUEST_FAILED", "预设的最终请求脚本$reason，已中止发送")
            return CompilationResult.Failure(diagnostics, trace)
        }
        val messages = SPresetPostProcessing.apply(request.messages, request.mode, input.character.promptName, input.persona.name)
        if (rewriteMessage != null && messages.none { it.role == rewriteMessage.role && it.content == rewriteMessage.content }) {
            diagnostics += error("REWRITE_MISSING_CONTEXT", "预设处理后未完整保留改写要求和回复草稿，已中止发送。")
            return CompilationResult.Failure(diagnostics, trace)
        }
        if (history !== preparedForTransport) {
            val stage = if (shouldSquash) "spreset-chat-squash" else "spreset-post-script"
            trace += CompilationTraceEntry(stage, emptyList(), "${preparedForTransport.size} -> ${messages.size}")
        }
        if (spreset.finalRequestProcessing.enabled) trace += CompilationTraceEntry("spreset-final-request", emptyList(), "applied")
        request.mode?.takeIf { it.isNotEmpty() }?.let { trace += CompilationTraceEntry("spreset-post-processing", emptyList(), it) }
        messages.forEach { message ->
            trace += CompilationTraceEntry(
                stage = "final-message",
                sourceIds = message.origin.sourceIds,
                decision = "sent",
                role = message.role,
                content = message.content,
            )
        }
        val nextRuntime = input.runtimeState.copy(
            localVariables = transaction.snapshot(),
            worldBookEntries = activation.runtimeState,
            generationIndex = input.runtimeState.generationIndex + 1,
        )
        val texts = activation.entryTexts.associateBy { it.bookId to it.entryId }
        val statuses = input.character.worldBooks.associate { book -> book.id to book.entries.associate entryStatus@{ entry ->
            val text = (texts[book.id to entry.id]?.content?.let(::restoreEjs)
                ?: hookTexts[book.id to entry.id])?.let(ejs::resolve)
            if (text.isNullOrBlank()) return@entryStatus entry.id to WorldBookInjectionStatus.NOT_INCLUDED
            val candidates = messages.filter { message ->
                when {
                    message.origin.stage == TURN_GUIDANCE_STAGE -> false
                    entry.position == WorldBookPosition.OUTLET -> message.origin.stage != "chat-history"
                    else -> entry.id in message.origin.sourceIds
                }
            }
            entry.id to when {
                candidates.any { text in it.content } -> WorldBookInjectionStatus.INCLUDED
                candidates.isNotEmpty() || entry.position == WorldBookPosition.OUTLET -> WorldBookInjectionStatus.UNCONFIRMED
                // A script can combine rows without preserving their source IDs. Text alone cannot prove provenance.
                messages !== preparedForTransport &&
                    preparedForTransport.any { entry.id in it.origin.sourceIds && text in it.content } &&
                    messages.any { it.origin.stage.startsWith("spreset-") && text in it.content } ->
                    WorldBookInjectionStatus.UNCONFIRMED
                else -> WorldBookInjectionStatus.NOT_INCLUDED
            }
        } }
        return CompilationResult.Success(
            GenerationPlan(
                messages = messages,
                maxOutputTokens = request.outputLimit,
                assistantPrefill = prefill,
                presetId = input.preset.id,
                presetName = input.preset.name,
                presetContentSha256 = input.preset.contentSha256,
                generationSettings = request.settings,
                presetReasoningEffort = input.preset.generationSettings.effectiveReasoningEffort,
                stopStrings = request.stop,
                tools = request.tools,
                toolChoice = request.toolChoice,
                nativeToolsEnabled = nativeTools.isNotEmpty(),
                diagnostics = diagnostics.distinctBy { Triple(it.code, it.sourceId, it.message) },
                trace = trace.map { it.copy(content = it.content?.let(::restoreContent)?.let(ejs::resolve)) },
                runtimeState = nextRuntime,
                activatedWorldBookEntries = activation.activatedEntryIds + hookTexts.keys.map { it.second },
                worldBookInjections = statuses,
                contextNotes = contextSources.notes(statuses, activation, activationOverrides, trace, enabledIds, diagnostics),
                nativeAdaptation = input.character.nativeAdaptation,
            ),
        )
    }

    private fun projectConversationText(
        text: String,
        placement: RegexPlacement,
        projection: RegexProjection,
        character: CharacterSnapshot,
        persona: Persona,
        preset: Preset,
        runtimeState: ConversationRuntimeState,
        history: List<ConversationMessage>,
        conversationId: String,
        generationId: String,
        modelId: String,
        depth: Int,
        evaluationInstant: Instant,
        evaluationZoneId: ZoneId,
        messageVariables: JsonObject? = null,
    ): TextExpansionResult {
        val transaction = MacroTransaction(runtimeState.localVariables, generationId)
        val context = MacroContext(
            character = character,
            persona = persona,
            history = history,
            inputText = text,
            modelId = modelId,
            conversationId = conversationId,
            generationId = generationId,
            lastGenerationType = runtimeState.lastGenerationType,
            // 展示投影按楼层候选取消息变量；null 时保持提示词侧原有的运行状态语义。
            legacyStateJson = messageVariables?.let(::messageStateJson)
                ?: runtimeState.mvuState?.data?.get("stat_data")?.toString()
                ?: LegacyStateReadProjection.project(character.nativeAdaptation, runtimeState.conversationState),
            now = evaluationInstant,
            zoneId = evaluationZoneId,
        )
        val diagnostics = mutableListOf<CompilationDiagnostic>()
        val projected = applyProjection(
            text,
            placement,
            projection,
            character,
            preset,
            context,
            transaction,
            conversationId,
            depth,
            diagnostics,
        )
        return TextExpansionResult.Success(
            text = projected,
            runtimeState = runtimeState.copy(localVariables = transaction.snapshot()),
            diagnostics = diagnostics,
        )
    }

    /**
     * 候选变量来源存在时按它自己的 `stat_data` 投影；缺失表示成空对象，
     * 让宏按“缺失值输出 null”的既有约定处理，而不是回退到会话当前变量。
     */
    private fun messageStateJson(messageVariables: JsonObject): String =
        (messageVariables["stat_data"] ?: JsonObject(emptyMap())).toString()

    private fun applyProjection(
        text: String,
        placement: RegexPlacement,
        projection: RegexProjection,
        character: CharacterSnapshot,
        preset: Preset,
        context: MacroContext,
        transaction: MacroTransaction,
        conversationId: String,
        depth: Int,
        diagnostics: MutableList<CompilationDiagnostic>,
    ): String {
        val textContext = context.copy(inputText = text)
        val nativeFormMarkers = if (placement == RegexPlacement.AI_OUTPUT && projection.isDisplay) {
            character.nativeAdaptation?.forms.orEmpty()
                .filter { form -> form.matchesMessage(text) }
                .map { it.marker }
                .filter(String::isNotEmpty)
                .toSet()
        } else {
            emptySet()
        }
        val characterRules = if (nativeFormMarkers.isEmpty()) {
            character.regexScripts
        } else {
            character.regexScripts.filterNot { rule ->
                nativeFormMarkers.any { marker ->
                    regexEngine.matchesWithoutReplacement(
                        text = marker,
                        rule = rule,
                        placement = placement,
                        projection = projection,
                        depth = depth,
                        context = textContext,
                        transaction = transaction,
                    )
                }
            }
        }
        val regexed = regexEngine.apply(
            text,
            preset.regexScripts + characterRules,
            placement,
            projection,
            depth,
            textContext,
            transaction,
            conversationId,
        )
        diagnostics += regexed.diagnostics
        val markerFreeText = nativeFormMarkers.fold(regexed.text) { current, marker -> current.replace(marker, "") }
        val expanded = macroEngine.evaluate(markerFreeText, textContext, transaction)
        diagnostics += expanded.diagnostics
        return expanded.text
    }

    private fun validatePreset(
        preset: Preset,
        diagnostics: MutableList<CompilationDiagnostic>,
    ): Map<String, PromptDefinition> {
        val definitions = linkedMapOf<String, PromptDefinition>()
        preset.prompts.forEach { prompt ->
            when {
                prompt.identifier.isBlank() -> diagnostics += error("EMPTY_PROMPT_IDENTIFIER", "Prompt identifier 不能为空")
                definitions.put(prompt.identifier, prompt) != null -> diagnostics += error(
                    "DUPLICATE_PROMPT_IDENTIFIER",
                    "重复 Prompt identifier：${prompt.identifier}",
                    prompt.identifier,
                )
            }
            if (prompt.injectionPosition == InjectionPosition.ABSOLUTE && prompt.injectionDepth < 0) {
                diagnostics += error("INVALID_INJECTION_DEPTH", "Absolute prompt depth 不能为负数", prompt.identifier)
            }
            if (prompt.marker && prompt.identifier !in SUPPORTED_MARKERS) {
                diagnostics += warning(
                    "UNSUPPORTED_MARKER_SKIPPED",
                    "不支持的 Prompt marker“${prompt.identifier}”已保留但跳过",
                    prompt.identifier,
                )
            }
        }
        return definitions
    }

    private fun orderPrompts(
        preset: Preset,
        definitions: Map<String, PromptDefinition>,
        enabledIds: Set<String>,
        lastGenerationType: String,
        diagnostics: MutableList<CompilationDiagnostic>,
        trace: MutableList<CompilationTraceEntry>,
    ): List<PromptDefinition> = buildList {
        preset.promptOrder.forEach { entry ->
            val prompt = definitions[entry.identifier] ?: if (entry.identifier in CHARACTER_SETTING_MARKERS) {
                if (entry.enabled) trace += trace(fallbackStage(entry.identifier), entry.identifier,
                    "预设顺序中有此位置但缺少定义，本轮沿用原顺序和开关")
                PromptDefinition(entry.identifier, marker = true, systemPrompt = true)
            } else null
            if (prompt?.isSPresetMetadata == true) {
                trace += trace("prompt-order", entry.identifier, "SPreset metadata skipped")
                return@forEach
            }
            if (prompt == null) {
                diagnostics += warning(
                    "MISSING_PROMPT_DEFINITION_SKIPPED",
                    "Prompt order 引用缺失定义“${entry.identifier}”；已按 ST 行为跳过",
                    entry.identifier,
                )
                return@forEach
            }
            if (prompt.marker && prompt.identifier !in SUPPORTED_MARKERS) {
                trace += trace("prompt-order", prompt.identifier, "unsupported marker skipped")
                return@forEach
            }
            val trigger = when (lastGenerationType.lowercase()) {
                PresetGenerationTrigger.REGENERATE.wireValue -> PresetGenerationTrigger.REGENERATE
                else -> PresetGenerationTrigger.NORMAL
            }
            val triggered = trigger in prompt.triggers
            if (entry.identifier in enabledIds && triggered) {
                add(prompt)
                trace += trace("prompt-order", prompt.identifier, "included")
            } else if (prompt.identifier == MAIN_MARKER) {
                add(prompt.copy(content = "", forbidOverrides = true))
                trace += trace("prompt-order", prompt.identifier, "disabled main placeholder")
            } else {
                trace += trace("prompt-order", prompt.identifier, "disabled or trigger did not match")
            }
        }
    }

    private fun fallbackStage(id: String) =
        if (id in WORLD_INFO_POSITIONS) "world-info-fallback" else "character-field-fallback"

    private fun PromptDefinition.characterOverride(character: CharacterSnapshot, enabledIds: Set<String>): String? {
        if (forbidOverrides || identifier !in enabledIds) return null
        return when (identifier) {
            MAIN_MARKER -> character.systemPrompt
            JAILBREAK_MARKER -> character.postHistoryInstructions
            else -> null
        }?.takeIf { it.isNotBlank() }
    }

    /** Fill only absent fields. An enabled custom prompt may already place a field using its macro. */
    private fun List<PromptDefinition>.withCharacterFields(
        input: NormalGenerationInput,
        enabledIds: Set<String>,
        trace: MutableList<CompilationTraceEntry>,
    ): List<PromptDefinition> {
        val missing = CHARACTER_FIELD_MARKERS.filter { id ->
            input.preset.promptOrder.none { it.identifier == id } && when (id) {
                CHAR_DESCRIPTION_MARKER -> input.character.description.isNotBlank()
                CHAR_PERSONALITY_MARKER -> input.character.personality.isNotBlank()
                else -> input.character.scenario.isNotBlank()
            }
        }
        if (missing.isEmpty()) return this
        val customSources = filterNot { it.identifier in SUPPORTED_MARKERS }.flatMap { prompt ->
            val replacement = prompt.characterOverride(input.character, enabledIds)
            when {
                replacement == null -> listOf(prompt.content)
                ORIGINAL_MACRO.containsMatchIn(replacement) -> listOf(replacement, prompt.content)
                else -> listOf(replacement)
            }
        }
        val result = toMutableList()
        for (id in missing) {
            if (customSources.any(FIELD_MACROS.getValue(id)::containsMatchIn)) continue
            val rank = CHARACTER_FIELD_MARKERS.indexOf(id)
            val previous = result.indexOfLast { it.injectionPosition == InjectionPosition.RELATIVE &&
                CHARACTER_FIELD_MARKERS.indexOf(it.identifier) in 0 until rank }
            val next = result.indexOfFirst { it.injectionPosition == InjectionPosition.RELATIVE &&
                CHARACTER_FIELD_MARKERS.indexOf(it.identifier) > rank }
            val index = when {
                previous >= 0 -> previous + 1
                next >= 0 -> next
                else -> result.indexOfFirst { it.injectionPosition == InjectionPosition.RELATIVE &&
                    it.identifier in setOf(WORLD_INFO_AFTER_MARKER, DIALOGUE_EXAMPLES_MARKER, CHAT_HISTORY_MARKER)
                }.takeIf { it >= 0 } ?: result.size
            }
            trace += trace(fallbackStage(id), id, "预设顺序缺少 $id，本轮按角色字段顺序补入")
            result.add(index, PromptDefinition(id, marker = true, systemPrompt = true))
        }
        return result
    }

    /** Local placement only. Never run unused definitions, their bindings or their position overrides. */
    private fun List<PromptDefinition>.withWorldInfoFallbacks(
        missing: Set<String>,
        trace: MutableList<CompilationTraceEntry>,
    ): List<PromptDefinition> {
        if (missing.isEmpty()) return this
        val result = toMutableList()
        for (id in missing) {
            val before = id == WORLD_INFO_BEFORE_MARKER
            val character = result.indices.filter { index ->
                val prompt = result[index]
                prompt.injectionPosition == InjectionPosition.RELATIVE && prompt.identifier in CHARACTER_FIELD_MARKERS
            }
            val index = when {
                character.isNotEmpty() -> if (before) character.first() else character.last() + 1
                else -> result.indexOfFirst {
                    it.injectionPosition == InjectionPosition.RELATIVE && (it.identifier == DIALOGUE_EXAMPLES_MARKER ||
                        it.identifier == CHAT_HISTORY_MARKER || (before && it.identifier == WORLD_INFO_AFTER_MARKER))
                }.takeIf { it >= 0 } ?: result.size
            }
            val location = result.getOrNull(index)?.let { "${it.identifier} 前" } ?: "末尾"
            trace += trace("world-info-fallback", id, "预设顺序缺少 $id，本轮在${location}补入世界书")
            result.add(index, PromptDefinition(id, marker = true, systemPrompt = true))
        }
        return result
    }

    private fun resolvePrompt(
        prompt: PromptDefinition,
        ejs: GenerationEjs,
        enabledIds: Set<String>,
        input: NormalGenerationInput,
        world: List<WorldBookInjection>,
        context: MacroContext,
        transaction: MacroTransaction,
        diagnostics: MutableList<CompilationDiagnostic>,
        trace: MutableList<CompilationTraceEntry>,
    ): ResolvedPrompt? {
        val position = WORLD_INFO_POSITIONS[prompt.identifier]
        val lore = if (position == null) emptyList() else world.filter { it.position == position && !it.literal }
        val format = input.preset.controlSettings.worldInfoFormat
        val dynamic = when (prompt.identifier) {
            WORLD_INFO_BEFORE_MARKER, WORLD_INFO_AFTER_MARKER ->
                formatWorldInfo(format, lore.joinToString("\n") { it.content })
            PERSONA_DESCRIPTION_MARKER -> input.persona.description
            CHAR_DESCRIPTION_MARKER -> input.character.description
            CHAR_PERSONALITY_MARKER -> formatTemplate(
                input.preset.controlSettings.personalityFormat,
                "{{personality}}",
                input.character.personality,
            )
            SCENARIO_MARKER -> formatTemplate(
                input.preset.controlSettings.scenarioFormat,
                "{{scenario}}",
                input.character.scenario,
            )
            else -> prompt.content
        }
        val nested = input.preset.sPreset.macroNest
        val replacement = prompt.characterOverride(input.character, enabledIds)
        val candidate = replacement ?: dynamic
        val expansionContext = if (replacement == null) context else {
            val text = expand(prompt.content, prompt.identifier, context, transaction, diagnostics, nested)
            val original = if (ORIGINAL_MACRO.containsMatchIn(replacement))
                ejs.evaluate("original:${prompt.identifier}", prompt.content, text) else text
            trace += trace("character-override", prompt.identifier, "overridden by character")
            context.copy(original = original)
        }
        val expanded = expand(candidate, prompt.identifier, expansionContext, transaction, diagnostics, nested)
        val content = when {
            prompt.identifier == PERSONA_DESCRIPTION_MARKER -> expanded
            position != null -> {
                // World book bodies are data here, even if a macro or an author script supplied EJS text.
                if (candidate.isEmpty()) "" else ejs.evaluate("format:${prompt.identifier}", format, expanded)
            }
            else -> ejs.evaluate("prompt:${prompt.identifier}", candidate, expanded)
        }
        if (lore.isNotEmpty()) {
            if (format.isNotBlank() && "{0}" !in format) {
                diagnostics += warning("WORLD_INFO_FORMAT_MISSING_PLACEHOLDER",
                    "预设的世界书格式 wi_format 缺少 {0}，${prompt.identifier} 只保留格式输出。留空可使用世界书原文。", prompt.identifier)
                return ResolvedPrompt(prompt, content)
            }
            if (content.isBlank()) diagnostics += warning("WORLD_INFO_FORMAT_EMPTY",
                "世界书插槽 ${prompt.identifier} 的格式处理结果为空，请检查 wi_format。", prompt.identifier)
        }
        return ResolvedPrompt(prompt, content, worldBookEntryIds = lore.flatMap(WorldBookInjection::entryIds))
    }

    private fun projectHistory(
        input: NormalGenerationInput,
        rules: List<RegexDefinition>,
        context: MacroContext,
        transaction: MacroTransaction,
        diagnostics: MutableList<CompilationDiagnostic>,
        trace: MutableList<CompilationTraceEntry>,
    ): List<PreparedMessage> = buildList {
        input.history.forEachIndexed { index, message ->
            val depth = input.history.lastIndex - index
            val placement = if (message.role == MessageRole.ASSISTANT) RegexPlacement.AI_OUTPUT else RegexPlacement.USER_INPUT
            val projectedReasoning = message.reasoning.map { block ->
                val regexed = regexEngine.apply(
                    block.text,
                    rules,
                    RegexPlacement.REASONING,
                    RegexProjection.PROMPT,
                    depth,
                    context.copy(inputText = block.text),
                    transaction,
                    input.conversationId,
                )
                diagnostics += regexed.diagnostics
                val expanded = macroEngine.evaluate(regexed.text, context.copy(inputText = block.text), transaction)
                diagnostics += expanded.diagnostics
                block.copy(text = expanded.text)
            }
            val regexed = regexEngine.apply(
                message.content,
                rules,
                placement,
                RegexProjection.PROMPT,
                depth,
                context,
                transaction,
                input.conversationId,
            )
            diagnostics += regexed.diagnostics
            val expanded = macroEngine.evaluate(regexed.text, context, transaction)
            diagnostics += expanded.diagnostics
            add(
                PreparedMessage(
                    role = message.role,
                    content = expanded.text,
                    origin = PromptOrigin("chat-history", listOf(message.id)),
                    authorName = message.authorName,
                    reasoning = projectedReasoning,
                    adapterId = message.adapterId,
                ),
            )
            trace += trace("chat-history", message.id, "projected depth=$depth", message.role, expanded.text)
        }
    }

    private fun projectExamples(
        input: NormalGenerationInput,
        world: List<WorldBookInjection>,
        context: MacroContext,
        transaction: MacroTransaction,
        diagnostics: MutableList<CompilationDiagnostic>,
        trace: MutableList<CompilationTraceEntry>,
        ejs: GenerationEjs,
    ): List<PreparedMessage> = buildList {
        world.filter { it.position == WorldBookPosition.EXAMPLES_TOP }.forEach { injection ->
            add(PreparedMessage(injection.role, injection.content, PromptOrigin("world-book", injection.entryIds)))
        }
        val source = input.character.rawMessageExamples
        val raw = ejs.evaluate("character-examples", source, expand(source, "character-examples", context, transaction, diagnostics))
        parseDialogueExamples(raw, input.character.promptName, input.persona.name).forEachIndexed { exampleIndex, example ->
            val newExample = input.preset.controlSettings.newExampleChatPrompt
            ejs.evaluate("$NEW_EXAMPLE_SOURCE-$exampleIndex", newExample, expand(
                input.preset.controlSettings.newExampleChatPrompt,
                "$NEW_EXAMPLE_SOURCE-$exampleIndex",
                context,
                transaction,
                diagnostics,
            ))
                .takeIf(String::isNotBlank)
                ?.let { add(PreparedMessage(MessageRole.SYSTEM, it, PromptOrigin("dialogue-example", listOf("$NEW_EXAMPLE_SOURCE-$exampleIndex")))) }
            example.messages.forEachIndexed { messageIndex, message ->
                val sourceId = "example-$exampleIndex-$messageIndex"
                val expanded = if ("<%" in source) message.content else expand(message.content, sourceId, context, transaction, diagnostics)
                add(
                    PreparedMessage(
                        role = message.role,
                        content = expanded,
                        origin = PromptOrigin("dialogue-example", listOf(sourceId)),
                        authorName = if (message.role == MessageRole.ASSISTANT) {
                            input.character.promptName
                        } else {
                            input.persona.name
                        },
                    ),
                )
                trace += trace("dialogue-example", sourceId, "projected", message.role, expanded)
            }
        }
        world.filter { it.position == WorldBookPosition.EXAMPLES_BOTTOM }.forEach { injection ->
            add(PreparedMessage(injection.role, injection.content, PromptOrigin("world-book", injection.entryIds)))
        }
    }

    private fun applyNamesBehavior(
        message: PreparedMessage,
        behavior: PresetNamesBehavior,
        trace: MutableList<CompilationTraceEntry>,
    ): PreparedMessage {
        val author = message.authorName?.trim().orEmpty()
        return when {
            message.role == MessageRole.SYSTEM || author.isEmpty() -> message.copy(authorName = null)
            behavior == PresetNamesBehavior.CONTENT -> {
                trace += CompilationTraceEntry(
                    stage = "names-behavior",
                    sourceIds = message.origin.sourceIds,
                    decision = "author name prefixed into content",
                    role = message.role,
                )
                message.copy(content = "$author: ${message.content}", authorName = null)
            }
            behavior == PresetNamesBehavior.COMPLETION -> message
            else -> message.copy(authorName = null)
        }
    }

    private fun mergeMessages(messages: List<PreparedMessage>, depth: Boolean): PreparedMessage {
        val separator = if (depth) "\n" else "\n\n"
        val sources = mutableListOf<ContextSource>()
        val content = buildString {
            for (message in messages) {
                if (message.content.isBlank()) continue
                if (isNotEmpty()) append(separator)
                for (source in message.sources) sources += source.copy(offset = source.offset + length)
                append(message.content)
            }
        }
        val stage = when {
            !depth -> "system-squash"
            messages.all { it.origin.stage == "world-book" } -> "world-book"
            else -> "depth-injection"
        }
        return messages.first().copy(
            content = content,
            sources = sources,
            required = messages.any { it.required },
            origin = PromptOrigin(stage, messages.flatMap { it.origin.sourceIds }),
        )
    }

    private fun squashSystemMessages(
        messages: List<PreparedMessage>,
        trace: MutableList<CompilationTraceEntry>,
        preserveBoundaries: Boolean,
    ): List<PreparedMessage> = buildList {
        fun canMerge(index: Int): Boolean {
            val message = messages[index]
            return message.role == MessageRole.SYSTEM && message.injection == null && (!preserveBoundaries ||
                (!message.required && message.origin.stage in setOf("prompt", "world-book")))
        }
        var start = 0
        while (start < messages.size) {
            var end = start + 1
            if (canMerge(start)) {
                while (end < messages.size && canMerge(end)) {
                    trace += CompilationTraceEntry("system-squash", messages[end].origin.sourceIds,
                        "merged with preceding system message", MessageRole.SYSTEM)
                    end++
                }
            }
            add(if (end == start + 1) messages[start] else mergeMessages(messages.subList(start, end), depth = false))
            start = end
        }
    }

    private fun formatWorldInfo(template: String, content: String): String = when {
        content.isBlank() -> ""
        template.isBlank() -> content
        else -> template.replace("{0}", content)
    }

    private fun formatTemplate(template: String, placeholder: String, content: String): String = when {
        content.isBlank() -> ""
        template.isBlank() -> content
        else -> template.replace(placeholder, content, ignoreCase = true)
    }

    private fun injectAbsolute(
        chronologicalHistory: List<PreparedMessage>,
        prompts: List<ResolvedPrompt>,
        trace: MutableList<CompilationTraceEntry>,
        depthGroups: MutableMap<PreparedMessage, List<PreparedMessage>>,
    ): List<PreparedMessage> {
        if (prompts.isEmpty()) return chronologicalHistory
        val reverse = chronologicalHistory.reversed().toMutableList()
        var inserted = 0
        val maxDepth = prompts.maxOfOrNull { it.definition.injectionDepth } ?: return chronologicalHistory
        for (depth in 0..maxDepth) {
            val atDepth = prompts.filter { it.definition.injectionDepth == depth && (!it.content.isNullOrBlank() || it.injection != null) }
            val messages = mutableListOf<PreparedMessage>()
            atDepth.groupBy { it.definition.injectionOrder }.toSortedMap(compareByDescending { it }).forEach { (order, values) ->
                MessageRole.entries.forEach { role ->
                    val matches = values.filter { it.definition.role.toMessageRole() == role }
                    if (matches.isNotEmpty()) {
                        val parts = matches.map { it.toPreparedMessage(it.content.orEmpty().trim()) }
                        val content = parts.joinToString("\n") { it.content }
                        val group = PreparedMessage(role, content, PromptOrigin("depth-injection", matches.map { it.definition.identifier }))
                        depthGroups[group] = parts
                        messages += group
                        trace += CompilationTraceEntry(
                            "depth-injection",
                            matches.map { it.definition.identifier },
                            "depth=$depth order=$order",
                            role,
                            content,
                        )
                    }
                }
            }
            if (messages.isNotEmpty()) {
                val index = (depth + inserted).coerceAtMost(reverse.size)
                reverse.addAll(index, messages)
                inserted += messages.size
            }
        }
        return reverse.reversed()
    }

    private fun expand(
        text: String,
        sourceId: String,
        context: MacroContext,
        transaction: MacroTransaction,
        diagnostics: MutableList<CompilationDiagnostic>,
        nested: Boolean = false,
    ): String {
        val result = if (nested) macroEngine.evaluateNestedPrompt(text, context, transaction)
            else macroEngine.evaluate(text, context, transaction)
        diagnostics += result.diagnostics.map { it.copy(sourceId = it.sourceId ?: sourceId) }
        return result.text
    }

    private fun ResolvedPrompt.toPreparedMessage(content: String) = PreparedMessage(
        role = definition.role.toMessageRole(),
        content = content,
        injection = injection,
        origin = PromptOrigin(
            if (worldBookEntryIds.isEmpty()) "prompt" else "world-book",
            worldBookEntryIds.ifEmpty { listOf(definition.identifier) },
        ),
    )

    private fun error(code: String, message: String, sourceId: String? = null) = CompilationDiagnostic(
        DiagnosticSeverity.ERROR,
        code,
        message,
        sourceId,
    )

    private fun warning(code: String, message: String, sourceId: String? = null) = CompilationDiagnostic(
        DiagnosticSeverity.WARNING,
        code,
        message,
        sourceId,
    )

    private fun trace(
        stage: String,
        sourceId: String,
        decision: String,
        role: MessageRole? = null,
        content: String? = null,
    ) = CompilationTraceEntry(stage, listOf(sourceId), decision, role, content)

    private data class ResolvedPrompt(
        val definition: PromptDefinition,
        val content: String?,
        val collectionMarker: String? = null,
        val worldBookEntryIds: List<String> = emptyList(),
        val injection: SPresetMessageInjection? = null,
    )

    companion object {
        private const val MAIN_MARKER = "main"
        private val WORLD_INFO_POSITIONS = mapOf(
            WORLD_INFO_BEFORE_MARKER to WorldBookPosition.BEFORE_CHARACTER,
            WORLD_INFO_AFTER_MARKER to WorldBookPosition.AFTER_CHARACTER,
        )
        private const val PERSONA_DESCRIPTION_MARKER = "personaDescription"
        private const val DIALOGUE_EXAMPLES_MARKER = "dialogueExamples"
        private const val CHAT_HISTORY_MARKER = "chatHistory"
        private val FIELD_MACROS = mapOf(
            CHAR_DESCRIPTION_MARKER to Regex("""\{\{\s*(?:char)?description\s*}}""", RegexOption.IGNORE_CASE),
            CHAR_PERSONALITY_MARKER to Regex("""\{\{\s*(?:char)?personality\s*}}""", RegexOption.IGNORE_CASE),
            SCENARIO_MARKER to Regex("""\{\{\s*(?:char)?scenario\s*}}""", RegexOption.IGNORE_CASE),
        )
        private val ORIGINAL_MACRO = Regex("""\{\{\s*original\b""", RegexOption.IGNORE_CASE)
        private const val JAILBREAK_MARKER = "jailbreak"
        private const val CHARACTER_DEPTH_SOURCE = "characterDepthPrompt"
        private const val NEW_CHAT_SOURCE = "newChatPrompt"
        private const val NEW_EXAMPLE_SOURCE = "newExampleChatPrompt"
        private const val ASSISTANT_PREFILL_SOURCE = "assistantPrefill"
        private const val CONVERSATION_STATE_SOURCE = "conversationState"
        private const val ASSISTANT_STATE_CONTRACT_SOURCE = "assistantStateContract"
        private const val ASSISTANT_STATE_REMINDER_SOURCE = "assistantStateReminder"
        private val SUPPORTED_MARKERS = setOf(
            WORLD_INFO_BEFORE_MARKER,
            WORLD_INFO_AFTER_MARKER,
            CHAR_DESCRIPTION_MARKER,
            CHAR_PERSONALITY_MARKER,
            SCENARIO_MARKER,
            PERSONA_DESCRIPTION_MARKER,
            DIALOGUE_EXAMPLES_MARKER,
            CHAT_HISTORY_MARKER,
        )
        private val DEPTH_POSITIONS = setOf(
            WorldBookPosition.AT_DEPTH,
            WorldBookPosition.AUTHOR_NOTE_TOP,
            WorldBookPosition.AUTHOR_NOTE_BOTTOM,
        )
        private const val MAX_CHAT_RANGE_RESOLUTION_PASSES = 3
    }
}

private fun NormalGenerationInput.usesFirstIncludedMessageIdMacro(): Boolean = sequence {
    yield(persona.description)
    yield(character.description)
    yield(character.personality)
    yield(character.scenario)
    yield(character.rawMessageExamples)
    yield(character.systemPrompt)
    yield(character.postHistoryInstructions)
    yield(character.creatorNotes)
    character.depthPrompt?.content?.let { yield(it) }
    for (book in character.worldBooks) {
        for (entry in book.entries) yield(entry.content)
    }
    for (regex in preset.regexScripts + character.regexScripts) {
        yield(regex.findRegex)
        yield(regex.replaceString)
        for (trim in regex.trimStrings) yield(trim)
    }
    for (prompt in preset.prompts) yield(prompt.content)
    val squash = preset.sPreset.chatSquash
    if (squash.enabled) {
        yield(squash.userPrefix)
        yield(squash.userSuffix)
        yield(squash.charPrefix)
        yield(squash.charSuffix)
        yield(squash.prefixSystem)
        yield(squash.suffixSystem)
    }
    for (message in history) {
        yield(message.content)
        for (reasoning in message.reasoning) yield(reasoning.text)
    }
    yield(preset.controlSettings.newChatPrompt)
    yield(preset.controlSettings.newExampleChatPrompt)
    yield(preset.controlSettings.assistantPrefill)
    yield(preset.controlSettings.worldInfoFormat)
    yield(preset.controlSettings.scenarioFormat)
    yield(preset.controlSettings.personalityFormat)
}.any { it.contains("{{firstIncludedMessageId", ignoreCase = true) }

private fun List<CompilationDiagnostic>.hasErrors(): Boolean = any { it.severity == DiagnosticSeverity.ERROR }
