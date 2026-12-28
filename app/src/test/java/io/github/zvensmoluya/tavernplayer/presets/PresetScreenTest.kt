package io.github.zvensmoluya.tavernplayer.presets

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import io.github.zvensmoluya.tavernplayer.content.CompatibilityDiagnostic
import io.github.zvensmoluya.tavernplayer.content.CompatibilitySeverity
import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationParameter
import io.github.zvensmoluya.tavernplayer.content.PresetReasoningEffort
import io.github.zvensmoluya.tavernplayer.content.RegexDefinition
import io.github.zvensmoluya.tavernplayer.content.RegexPlacement
import io.github.zvensmoluya.tavernplayer.content.remove
import io.github.zvensmoluya.tavernplayer.ui.theme.TavernPlayerTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PresetScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `playmate preset chooser copies a main asset without activating the original`() {
        val root = temporary.newFolder("playmate")
        val main = PresetRepository(root, ioDispatcher = Dispatchers.Unconfined)
        val playmate = PresetRepository.playmate(root, Dispatchers.Unconfined)
        val original = main.captureActive()
        var closed = false
        compose.setContent {
            TavernPlayerTheme {
                PlaymatePresetRoute(playmate, main) { closed = true }
            }
        }
        compose.onNodeWithText("玩伴预设").assertIsDisplayed()
        compose.onNodeWithTag("copyFromMainPreset").assertDoesNotExist()
        compose.onNodeWithTag("addPreset").performClick()
        compose.onNodeWithTag("copyFromMainPreset").performClick()
        compose.onNodeWithTag("copy-preset-${original.id}").performClick()
        compose.onNodeWithText("调整").performClick()
        compose.onNodeWithTag("prompt-enabled-main").performClick()
        compose.onNodeWithTag("cancelPresetEdit").performClick()
        compose.onNodeWithText("保存并返回").performClick()
        compose.onNodeWithText("玩伴预设").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回").performClick()
        assertTrue(closed)
        assertEquals(original, main.captureActive())
        assertFalse(playmate.captureActive().promptOrder.single { it.identifier == "main" }.enabled)
    }

    @Test
    fun `search and batch change only selected switches in the local draft`() {
        val original = editablePreset()
        var draft by mutableStateOf(original)
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    state = PresetUiState(draft = draft, dirty = draft != original),
                    actions = PresetScreenActions(updateDraft = { draft = it(draft) }),
                )
            }
        }
        compose.onNodeWithTag("openPromptBatch").performClick()
        compose.onNodeWithTag("promptSearch").performTextReplacement("FICTIONAL")
        compose.onNodeWithTag("batch-prompt-main").performClick()
        compose.onNodeWithTag("batch-prompt-nsfw").assertDoesNotExist()
        compose.onNodeWithTag("promptSearch").performTextReplacement("Auxiliary")
        compose.onNodeWithTag("batch-details-nsfw").performClick()
        compose.onNodeWithTag("promptName-nsfw").assertIsDisplayed()
        compose.onNodeWithText("返回").performClick()
        compose.onNodeWithTag("batch-prompt-nsfw").performClick()
        compose.onNodeWithText("已选 2 项").assertExists()
        compose.onNodeWithText("停用").performClick()
        compose.onNodeWithText("返回").performClick()
        compose.onNodeWithTag("savePreset").assertIsEnabled()
        assertEquals(original.promptOrder.map {
            if (it.identifier in setOf("main", "nsfw")) it.copy(enabled = false) else it
        }, draft.promptOrder)
    }

    private fun previewRemoval(label: String) {
        when (label) {
            "删除所选" -> compose.onNodeWithTag("batchDelete").performClick()
            "删除单条" -> compose.onNodeWithTag("deleteSingleEntry").performClick()
            else -> {
                compose.onNodeWithTag("batchMore").performClick()
                compose.onNodeWithText(label).performClick()
            }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("confirmEntryRemoval").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun `single deletions from either detail page return to the unsaved editor`() {
        val original = editablePreset()
        var draft by mutableStateOf(original)
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    PresetUiState(draft = draft, dirty = draft != original),
                    PresetScreenActions(applyRemoval = { before, plan -> draft = before.remove(plan) }),
                )
            }
        }
        compose.onNodeWithTag("prompt-details-main").performClick()
        previewRemoval("删除单条")
        compose.onNodeWithTag("confirmEntryRemoval").performClick()
        compose.onNodeWithTag("savePreset").assertIsEnabled()
        assertFalse(draft.prompts.any { it.identifier == "main" })
        compose.onNodeWithTag("presetEditor").performScrollToNode(hasTestTag("regex-details-display"))
        compose.onNodeWithTag("regex-details-display").performClick()
        previewRemoval("删除单条")
        compose.onNodeWithTag("confirmEntryRemoval").performClick()
        compose.onNodeWithTag("savePreset").assertIsEnabled()
        assertTrue(draft.regexScripts.isEmpty())
    }

    @Test
    fun `conditional prompt can be removed with tool warning but cannot be switched`() {
        val base = editablePreset()
        val extensions = buildJsonObject {
            putJsonObject("SPreset") {
                putJsonObject("ToolBindings") { putJsonObject("main") {} }
            }
        }
        val original = base.copy(
            source = JsonObject(base.source + ("extensions" to extensions)),
            prompts = base.prompts.map {
                if (it.identifier == "main") it.copy(raw = buildJsonObject {
                    put("spreset_condition_enabled", true)
                }) else it
            },
        )
        var draft by mutableStateOf(original)
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    PresetUiState(draft = draft, dirty = draft != original),
                    PresetScreenActions(applyRemoval = { before, plan -> draft = before.remove(plan) }),
                )
            }
        }
        compose.onNodeWithTag("openPromptBatch").performClick()
        compose.onNodeWithTag("batch-prompt-main").performClick()
        compose.onNodeWithText("启用").assertIsNotEnabled()
        compose.onNodeWithText("停用").assertIsNotEnabled()
        previewRemoval("删除所选")
        compose.onNodeWithText("工具绑定", substring = true).assertExists()
        compose.onNodeWithText("取消").performClick()
        assertEquals(original, draft)
        previewRemoval("删除所选")
        compose.onNodeWithTag("confirmEntryRemoval").performClick()
        compose.onNodeWithTag("batch-prompt-main").assertDoesNotExist()
        assertFalse(draft.prompts.any { it.identifier == "main" })
        assertTrue(draft.promptOrder.any { it.identifier == "chatHistory" })
    }

    @Test
    fun `regex keep warns about hidden rules then supports undo or clean disabled`() {
        val base = editablePreset()
        val first = base.regexScripts.single()
        val original = base.copy(regexScripts = listOf(
            first,
            first.copy(id = "extra", name = "Extra", replaceString = "other"),
            first.copy(id = "inactive", name = "Inactive", replaceString = "none", disabled = true),
            first.copy(id = "repeated", name = "Preserved"),
            first.copy(id = "repeated", name = "Preserved too", disabled = true),
        ))
        var draft by mutableStateOf(original)
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    PresetUiState(
                        draft = draft, dirty = draft != original,
                        removalUndo = if (draft == original) null else PresetRemovalUndo(original, false, 2),
                    ),
                    PresetScreenActions(
                        applyRemoval = { before, plan -> draft = before.remove(plan) },
                        undoRemoval = { draft = original },
                    ),
                )
            }
        }
        compose.onNodeWithTag("openRegexBatch").performClick()
        compose.onNodeWithTag("regexSearch").performTextReplacement("bar")
        compose.onNodeWithTag("batch-regex-display").performClick()
        previewRemoval("仅保留所选")
        compose.onNodeWithText("2 项不在当前", substring = true).assertExists()
        compose.onNodeWithTag("confirmEntryRemoval").performClick()
        compose.onNodeWithTag("undoRemoval").assertIsEnabled()
        assertEquals(listOf("display", "repeated", "repeated"), draft.regexScripts.map { it.id })
        compose.onNodeWithTag("undoRemoval").performClick()
        assertEquals(original, draft)
        previewRemoval("清理已停用")
        compose.onNodeWithTag("confirmEntryRemoval").performClick()
        compose.onNodeWithText("返回").performClick()
        compose.onNodeWithTag("savePreset").assertIsEnabled()
        assertEquals(listOf("display", "extra", "repeated", "repeated"), draft.regexScripts.map { it.id })
        assertEquals(original.prompts, draft.prompts)
    }

    @Test
    fun `center pins active asset and separates search edit and activation`() {
        val custom = editablePreset()
        val others = List(20) { custom.copy(id = "other-$it", name = "Other $it") }
        var opened: String? = null
        var activated: String? = null
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    state = PresetUiState(
                        presets = listOf(BuiltInPresets.default) + others + custom,
                        activePresetId = custom.id,
                    ),
                    actions = PresetScreenActions(openEditor = { opened = it }, activate = { activated = it }),
                )
            }
        }

        compose.onNodeWithTag("preset-custom").assertIsDisplayed().performClick()
        compose.onNodeWithText("正在使用").assertIsDisplayed()
        compose.onNodeWithText("个快速项", substring = true).assertDoesNotExist()
        compose.onNodeWithText("安全映射", substring = true).assertDoesNotExist()
        assertEquals("custom", opened)
        compose.onNodeWithTag("presetList").performScrollToKey("other-19")
        compose.onNodeWithTag("preset-custom").assertIsDisplayed()
        compose.onNodeWithContentDescription("搜索预设").performClick()
        compose.onNodeWithTag("presetSearch").performTextReplacement("other 19")
        compose.onNodeWithTag("preset-other-18").assertDoesNotExist()
        compose.onNodeWithTag("preset-other-19").performClick()
        assertEquals("other-19", opened)
        assertEquals(null, activated)
        compose.onNodeWithTag("activate-other-19").performClick()
        assertEquals("other-19", activated)
    }

    @Test
    fun `inactive editor explains import issues only on request and confirms saving without switching`() {
        val warning = CompatibilityDiagnostic(CompatibilitySeverity.WARNING, "SAMPLE", "重复的提示词已跳过")
        val custom = editablePreset().copy(diagnostics = listOf(warning))
        var state by mutableStateOf(PresetUiState(listOf(BuiltInPresets.default, custom), BuiltInPresets.DEFAULT_ID))
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(state, PresetScreenActions(
                    openEditor = { state = state.copy(selectedPresetId = it, draft = custom, dirty = true) },
                ))
            }
        }

        compose.onNodeWithText("安全降级", substring = true).assertDoesNotExist()
        compose.onNodeWithText("导入说明").assertDoesNotExist()
        compose.onNodeWithTag("preset-custom").performClick()
        compose.onNodeWithText("未启用 · 未保存").assertIsDisplayed()
        compose.onNodeWithText(warning.message).assertDoesNotExist()
        compose.onNodeWithText("导入说明").performClick()
        compose.onNodeWithText(warning.message).assertIsDisplayed()
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithTag("cancelPresetEdit").performClick()
        compose.onNodeWithText("保存不会切换正在使用的预设。").assertIsDisplayed()
    }

    @Test
    fun `add menu offers file and shelf and only playmate can copy`() {
        var imported = false
        var scanned = false
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(PresetUiState(), PresetScreenActions(
                    importFile = { imported = true },
                    scanShelf = { scanned = true },
                ))
            }
        }
        compose.onNodeWithTag("addPreset").performClick()
        compose.onNodeWithTag("copyFromMainPreset").assertDoesNotExist()
        compose.onNodeWithTag("importPreset").performClick()
        assertTrue(imported)
        compose.onNodeWithTag("addPreset").performClick()
        compose.onNodeWithText("扫描 Tavern Shelf").performClick()
        assertTrue(scanned)
    }

    @Test
    fun `row menu targets the inactive preset and protects the built in one`() {
        val custom = editablePreset()
        var renamed: Pair<String, String>? = null
        var deleted: String? = null
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    PresetUiState(listOf(BuiltInPresets.default, custom), BuiltInPresets.DEFAULT_ID),
                    PresetScreenActions(rename = { id, name -> renamed = id to name }, delete = { deleted = it }),
                )
            }
        }
        compose.onNodeWithTag("more-custom").performClick()
        compose.onNodeWithText("重命名").performClick()
        compose.onNodeWithTag("saveAsPresetName").performTextReplacement("Edited")
        compose.onNodeWithText("保存").performClick()
        assertEquals("custom" to "Edited", renamed)
        compose.onNodeWithTag("more-custom").performClick()
        compose.onNodeWithText("删除").performClick()
        compose.onNodeWithText("删除后无法撤销。").assertIsDisplayed()
        compose.onNodeWithTag("confirmDeletePreset").performClick()
        assertEquals(custom.id, deleted)
        compose.onNodeWithTag("more-${BuiltInPresets.DEFAULT_ID}").performClick()
        compose.onNodeWithText("删除").assertDoesNotExist()
    }

    @Test
    fun `center shows pending activation and accepts another selection without editing`() {
        val custom = editablePreset()
        var activated: String? = null
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    state = PresetUiState(
                        presets = listOf(BuiltInPresets.default, custom),
                        activePresetId = custom.id,
                        busy = true,
                        pendingActivationId = BuiltInPresets.DEFAULT_ID,
                    ),
                    actions = PresetScreenActions(activate = { activated = it }),
                )
            }
        }
        compose.onNodeWithText("切换中…").assertIsDisplayed()
        compose.onNodeWithTag("addPreset").assertIsNotEnabled()
        compose.onNodeWithTag("preset-custom").assertIsNotEnabled()
        compose.onNodeWithTag("activate-custom").assertIsEnabled().performClick()
        assertEquals(custom.id, activated)
    }

    @Test
    fun `editor keeps changes local until explicit save and edits prompt and regex state`() {
        var state by mutableStateOf(
            PresetUiState(
                presets = listOf(editablePreset()),
                activePresetId = "custom",
                selectedPresetId = "custom",
                draft = editablePreset(),
                message = "已导入 Custom",
            ),
        )
        var saved: PresetAsset? = null
        var cancelled = false
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    state = state,
                    actions = PresetScreenActions(
                        cancelEditor = { cancelled = true },
                        updateDraft = { transform ->
                            state = state.copy(draft = state.draft?.let(transform), dirty = true)
                        },
                        setPromptEnabled = { id, enabled ->
                            val draft = state.draft!!
                            state = state.copy(
                                draft = draft.copy(
                                    promptOrder = draft.promptOrder.map {
                                        if (it.identifier == id) it.copy(enabled = enabled) else it
                                    },
                                ),
                                dirty = true,
                                message = null,
                            )
                        },
                        updateRegexEnabled = { id, enabled ->
                            val draft = state.draft!!
                            state = state.copy(
                                draft = draft.copy(
                                    regexScripts = draft.regexScripts.map {
                                        if (it.id == id) it.copy(disabled = !enabled) else it
                                    },
                                ),
                                dirty = true,
                            )
                        },
                        setGenerationParameterEnabled = { parameter, enabled ->
                            val draft = state.draft!!
                            state = state.copy(
                                draft = draft.copy(
                                    generationSettings = draft.generationSettings.withEnabled(parameter, enabled),
                                ),
                                dirty = true,
                            )
                        },
                        save = {
                            saved = state.draft
                            state = state.copy(dirty = false)
                        },
                    ),
                )
            }
        }

        compose.onNodeWithTag("savePreset").assertIsNotEnabled()
        compose.onNodeWithText("已导入 Custom").assertIsDisplayed()
        val firstSwitchY = topOf("prompt-enabled-main")
        compose.onNodeWithTag("prompt-enabled-main").performClick()
        assertEquals(firstSwitchY, topOf("prompt-enabled-main"), 0f)
        assertFalse(state.draft!!.promptOrder.single { it.identifier == "main" }.enabled)

        compose.onNodeWithTag("presetEditor").performScrollToNode(hasTestTag("openPresetAdvanced"))
        val advancedY = topOf("openPresetAdvanced")
        compose.onNodeWithTag("openPresetAdvanced").performClick()
        compose.onNodeWithTag("presetName").performTextReplacement("Edited")
        compose.onNodeWithTag("presetAdvancedSheet").performScrollToNode(hasTestTag("closePresetAdvanced"))
        compose.onNodeWithTag("closePresetAdvanced").performClick()
        assertEquals(advancedY, topOf("openPresetAdvanced"), 0f)
        compose.onNodeWithTag("savePreset").assertIsEnabled()

        compose.onNodeWithTag("presetEditor").performScrollToNode(hasTestTag("prompt-details-main"))
        compose.onNodeWithTag("prompt-details-main").performClick()
        compose.onNodeWithTag("showPromptAdvanced").performClick()
        compose.onNodeWithTag("promptDetail-main").performScrollToNode(hasTestTag("closePromptDetail"))
        compose.onNodeWithTag("closePromptDetail").performClick()

        compose.onNodeWithTag("presetEditor").performScrollToNode(hasTestTag("regex-enabled-display"))
        compose.onNodeWithTag("regex-enabled-display").performClick()
        assertTrue(state.draft?.regexScripts?.single()?.disabled == true)

        compose.onNodeWithTag("savePreset").performClick()
        assertEquals("Edited", saved?.name)
        assertTrue(saved?.regexScripts?.single()?.disabled == true)

        compose.onNodeWithTag("cancelPresetEdit").performClick()
        assertTrue(cancelled)
    }

    @Test
    fun `thinking is visible from quick settings and display stays independent of request effort`() {
        val original = editablePreset()
        var draft by mutableStateOf(original)
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    state = PresetUiState(draft = draft, dirty = draft != original),
                    actions = PresetScreenActions(updateDraft = { draft = it(draft) }),
                )
            }
        }

        compose.onNodeWithText("思考强度 · 跟随模型").assertIsDisplayed()
        compose.onNodeWithTag("openRequestParameters").performClick()
        compose.onNodeWithText("跟随模型").performClick()
        compose.onNodeWithText("关闭思考").performClick()
        assertEquals(PresetReasoningEffort.NONE, draft.generationSettings.effectiveReasoningEffort)
        compose.onNodeWithText("返回预设页后点「保存」").assertIsDisplayed()
        compose.onNodeWithContentDescription("显示思考过程").performClick()
        assertFalse(draft.controlSettings.showThoughts)
        assertEquals(PresetReasoningEffort.NONE, draft.generationSettings.effectiveReasoningEffort)
        compose.onNodeWithText("关闭思考").performClick()
        compose.onNodeWithText("跟随模型").performClick()
        assertEquals(PresetReasoningEffort.AUTO, draft.generationSettings.effectiveReasoningEffort)
        compose.onNodeWithText("跟随模型").performClick()
        compose.onNodeWithText("低").performClick()
        compose.onNodeWithText("返回").performClick()
        compose.onNodeWithText("思考强度 · 低").assertIsDisplayed()
        compose.onNodeWithTag("savePreset").assertIsEnabled()
    }

    @Test
    fun `request parameters are secondary controls that can be unplugged`() {
        var state by mutableStateOf(
            PresetUiState(
                presets = listOf(editablePreset()),
                activePresetId = "custom",
                selectedPresetId = "custom",
                draft = editablePreset(),
            ),
        )
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    state = state,
                    actions = PresetScreenActions(
                        setGenerationParameterEnabled = { parameter, enabled ->
                            val draft = state.draft!!
                            state = state.copy(
                                draft = draft.copy(
                                    generationSettings = draft.generationSettings.withEnabled(parameter, enabled),
                                ),
                                dirty = true,
                            )
                        },
                    ),
                )
            }
        }

        compose.onNodeWithTag("presetEditor").performScrollToNode(hasTestTag("openRequestParameters"))
        val entryY = topOf("openRequestParameters")
        compose.onNodeWithTag("openRequestParameters").performClick()
        compose.onNodeWithTag("requestParameterSheet")
            .performScrollToNode(hasTestTag("parameter-enabled-output_limit"))
        compose.onNodeWithTag("parameter-enabled-output_limit").performClick()

        assertFalse(state.draft!!.generationSettings.isEnabled(PresetGenerationParameter.OUTPUT_LIMIT))
        compose.onNodeWithText("已关闭 · 保留值 32768").assertIsDisplayed()
        compose.onNodeWithText("返回").performClick()
        assertEquals(entryY, topOf("openRequestParameters"), 0f)
    }

    @Test
    fun `long rule opens from its name and returns to the same list position`() {
        val base = editablePreset()
        val rule = base.regexScripts.single().copy(replaceString = "<p>output</p>".repeat(9000) + "TAIL")
        val preset = base.copy(regexScripts = listOf(rule))
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    PresetUiState(draft = preset),
                    PresetScreenActions(updateRegexEnabled = { _, _ -> error("Opening details toggled the rule") }),
                )
            }
        }

        compose.onNodeWithTag("presetEditor").performScrollToKey("regex-display")
        val entryY = topOf("regex-details-display")
        compose.onNodeWithText("Display", useUnmergedTree = true).performClick()
        compose.onNodeWithText("聊天显示时处理").assertIsDisplayed()
        compose.onNodeWithText("模型回复").assertIsDisplayed()
        compose.onNodeWithText("TAIL", substring = true).assertDoesNotExist()
        compose.onNodeWithText("查看替换内容").performClick()
        val detail = compose.onNodeWithTag("regexDetail")
        detail.performScrollToKey("done")
        compose.onNodeWithText("TAIL", substring = true).assertExists()
        compose.onNodeWithText("完成").assertIsDisplayed().performClick()
        assertEquals(entryY, topOf("regex-details-display"), 0f)
    }

    private fun topOf(tag: String): Float =
        compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top

    @Test
    fun `dirty editor confirms before returning`() {
        var cancelled = false
        var savedAndClosed = false
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    state = PresetUiState(
                        presets = listOf(editablePreset()),
                        activePresetId = "custom",
                        selectedPresetId = "custom",
                        draft = editablePreset(),
                        dirty = true,
                    ),
                    actions = PresetScreenActions(
                        cancelEditor = { cancelled = true },
                        saveAndClose = { savedAndClosed = true },
                    ),
                )
            }
        }

        compose.onNodeWithTag("cancelPresetEdit").performClick()
        compose.onNodeWithText("保存对预设的修改？").assertIsDisplayed()
        compose.onNodeWithText("继续编辑").performClick()
        assertFalse(cancelled)

        compose.onNodeWithTag("cancelPresetEdit").performClick()
        compose.onNodeWithText("保存并返回").performClick()
        assertTrue(savedAndClosed)
    }

    @Test
    fun `built in editor is directly editable and restorable`() {
        val builtIn = BuiltInPresets.default
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    state = PresetUiState(
                        presets = listOf(builtIn),
                        activePresetId = builtIn.id,
                        selectedPresetId = builtIn.id,
                        draft = builtIn,
                    ),
                    actions = PresetScreenActions(),
                )
            }
        }

        compose.onNodeWithText("使用中 · 已保存").assertIsDisplayed()
        compose.onNodeWithTag("prompt-enabled-main").assertIsEnabled()
        compose.onNodeWithTag("savePreset").assertIsNotEnabled()
        assertFalse(builtIn.builtIn.not())
    }

    private fun editablePreset(): PresetAsset = BuiltInPresets.default.copy(
        id = "custom",
        name = "Custom",
        sourceSha256 = "source",
        contentSha256 = "content",
        builtIn = false,
        regexScripts = listOf(
            RegexDefinition(
                id = "display",
                name = "Display",
                findRegex = "foo",
                replaceString = "bar",
                placements = setOf(RegexPlacement.AI_OUTPUT),
                markdownOnly = true,
            ),
        ),
    )
}
