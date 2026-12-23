package io.github.zvensmoluya.tavernplayer.presets

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationParameter
import io.github.zvensmoluya.tavernplayer.content.RegexDefinition
import io.github.zvensmoluya.tavernplayer.content.RegexPlacement
import io.github.zvensmoluya.tavernplayer.ui.theme.TavernPlayerTheme
import kotlinx.coroutines.Dispatchers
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
        compose.onNodeWithTag("copyFromMainPreset").performClick()
        compose.onNodeWithTag("copy-preset-${original.id}").performClick()
        compose.onNodeWithTag("prompt-enabled-main").performClick()
        compose.onNodeWithTag("cancelPresetEdit").performClick()
        compose.onNodeWithText("保存并返回").performClick()
        compose.onNodeWithText("玩伴预设").assertIsDisplayed()
        compose.onNodeWithText("返回").performClick()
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

    @Test
    fun `center shows active metadata and opens an asset`() {
        val custom = editablePreset()
        var opened: String? = null
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    state = PresetUiState(
                        presets = listOf(BuiltInPresets.default, custom),
                        activePresetId = custom.id,
                    ),
                    actions = PresetScreenActions(openEditor = { opened = it }),
                )
            }
        }

        compose.onNodeWithTag("preset-custom").assertIsDisplayed().performClick()
        compose.onNodeWithText("使用中").assertIsDisplayed()
        compose.onNodeWithText("4 个快速项 · 1 Regex · 回复 32768").assertIsDisplayed()
        assertEquals("custom", opened)
    }

    @Test
    fun `center shows the pending activation but accepts another selection`() {
        val custom = editablePreset()
        var opened: String? = null
        compose.setContent {
            TavernPlayerTheme {
                PresetScreen(
                    state = PresetUiState(
                        presets = listOf(BuiltInPresets.default, custom),
                        activePresetId = custom.id,
                        busy = true,
                        pendingActivationId = BuiltInPresets.DEFAULT_ID,
                    ),
                    actions = PresetScreenActions(openEditor = { opened = it }),
                )
            }
        }
        compose.onNodeWithText("切换中…").assertIsDisplayed()
        compose.onNodeWithTag("importPreset").assertIsNotEnabled()
        compose.onNodeWithTag("preset-custom").assertIsEnabled().performClick()
        assertEquals(custom.id, opened)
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
        compose.onNodeWithText("保存对 Preset 的修改？").assertIsDisplayed()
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
