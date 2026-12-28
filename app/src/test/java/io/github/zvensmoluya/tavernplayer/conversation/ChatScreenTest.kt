package io.github.zvensmoluya.tavernplayer.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.tavernplayer.connections.ModelCache
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.*
import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import io.github.zvensmoluya.tavernplayer.presets.PresetUiState
import io.github.zvensmoluya.tavernplayer.ui.theme.TavernPlayerTheme
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ChatScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @Test fun `restart confirms discarded history and keeps the edit on cancellation`() {
        val screen = state(messages = listOf(ChatMessageState(message(), variantCount = 2),
            ChatMessageState(message(id = "next", role = MessageRole.USER))))
        val edits = mutableListOf<Pair<MessageEditMode, String>>()
        compose.setContent { TavernPlayerTheme { ChatScreen(screen, actions().copy(
            editMessage = { _, text, mode -> edits.add(mode to text) })) } }
        compose.onAllNodesWithContentDescription("编辑消息")[0].performClick()
        compose.onNodeWithTag("webMessageEditor").performTextReplacement("换一句")
        compose.onNodeWithText("原地重来").performClick()
        compose.onNodeWithText("后续 1 条消息和这条消息的 1 个其他候选", substring = true).assertIsDisplayed()
        compose.onNodeWithText("返回编辑").performClick()
        assertTrue(edits.isEmpty())
        compose.onNodeWithTag("webMessageEditor").assertTextEquals("换一句")
        compose.onNodeWithText("原地重来").performClick()
        compose.onNodeWithText("确认重来").performClick()
        assertEquals(listOf(MessageEditMode.RESTART to "换一句"), edits)
    }

    @Test fun `streaming permits drafting and leaving but not editing or sending`() {
        var draft = ""
        var left = false
        compose.setContent { TavernPlayerTheme { ChatScreen(state(running = true),
            actions().copy(updateInput = { draft = it }, back = { left = true })) } }
        compose.onNodeWithTag("chatInput").performTextReplacement("下一句")
        assertEquals("下一句", draft)
        compose.onAllNodesWithTag("sendMessage").assertCountEquals(0)
        compose.onAllNodesWithContentDescription("编辑消息")[0].assertIsNotEnabled()
        compose.onNodeWithTag("backToCharacter").performClick()
        assertTrue(left)
    }

    @Config(sdk = [35], qualifiers = "w320dp-h480dp")
    @Test fun `dice is opt in per conversation and explains billing before enabling`() {
        var screen by mutableStateOf(state().copy(conversationId = "first"))
        val changes = mutableListOf<Boolean>()
        compose.setContent {
            TavernPlayerTheme {
                ChatScreen(screen, actions().copy(setDiceToolEnabled = { enabled ->
                    changes += enabled
                    screen = screen.copy(diceToolEnabled = enabled, diceToolPaused = false)
                }))
            }
        }
        fun openDice() {
            compose.onNodeWithTag("chatMore").performClick()
            compose.onNodeWithTag("diceTool").performClick()
        }
        openDice()
        compose.onNodeWithText("可能多一次计费请求", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        assertTrue(changes.isEmpty())
        openDice()
        compose.onNodeWithText("开启掷骰").performClick()
        compose.onNodeWithText("掷骰已开启", substring = true).assertIsDisplayed()
        compose.runOnIdle { screen = screen.copy(diceToolPaused = true) }
        compose.onNodeWithText("掷骰已暂停", substring = true).assertIsDisplayed()
        openDice()
        compose.onNodeWithText("关闭掷骰").performClick()
        assertEquals(listOf(true, false), changes)
        openDice()
        compose.runOnIdle { screen = screen.copy(conversationId = "next") }
        compose.onNodeWithText("开启掷骰").assertDoesNotExist()
    }

    @Test fun `dice follow up keeps progress and cancel visible but prevents toggling during a reply`() {
        val progress = "已掷出 7 点，正在发送额外续写请求"
        val screen = state(running = true).copy(conversationId = "current", diceToolEnabled = true, toolProgress = progress)
        compose.setContent {
            TavernPlayerTheme {
                Box(Modifier.size(320.dp, 260.dp)) { ChatScreen(screen, actions()) }
            }
        }
        compose.onNodeWithText(progress).assertIsDisplayed()
        compose.onNodeWithTag("cancelGeneration").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("chatMore").performClick()
        compose.onNodeWithTag("diceTool").assertIsNotEnabled()
    }

    @Config(sdk = [35], qualifiers = "w320dp-h480dp")
    @Test fun `preset tool authorization belongs to the displayed code and requires explicit trust`() {
        var screen by mutableStateOf(state().copy(conversationId = "current", activePresetName = "Demo"))
        val changes = mutableListOf<Pair<String, Boolean>>()
        compose.setContent {
            TavernPlayerTheme {
                ChatScreen(screen, actions().copy(setPresetToolsEnabled = { key, enabled ->
                    changes += key to enabled
                    screen = screen.copy(presetToolsEnabled = enabled, presetToolsPaused = false)
                }))
            }
        }
        fun open() {
            compose.onNodeWithTag("chatMore").performClick()
            compose.onNodeWithTag("presetTools").performClick()
        }
        compose.onNodeWithTag("chatMore").performClick()
        compose.onNodeWithTag("presetTools").assertDoesNotExist()
        compose.runOnIdle { screen = screen.copy(presetToolCount = 2, presetToolKey = "first") }
        compose.onNodeWithText("2 项绑定 · 已关闭").assertIsDisplayed()
        compose.onNodeWithTag("presetTools").performClick()
        for (notice in listOf("定义工具的代码", "变量、消息和世界书", "每轮可能多一次计费请求", "新分支会继承")) {
            compose.onNodeWithText(notice, substring = true).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("取消").performClick()
        open()
        compose.runOnIdle { screen = screen.copy(presetToolKey = "second") }
        compose.onNodeWithText("信任并开启").assertDoesNotExist()
        assertTrue(changes.isEmpty())
        open()
        compose.onNodeWithText("信任并开启").performClick()
        compose.onNodeWithText("预设工具已开启", substring = true).assertIsDisplayed()
        compose.runOnIdle { screen = screen.copy(diceToolEnabled = true) }
        compose.onNodeWithText("预设工具和掷骰已开启", substring = true).assertIsDisplayed()
        compose.runOnIdle { screen = screen.copy(presetToolsPaused = true, diceToolPaused = true) }
        compose.onNodeWithText("预设工具和掷骰已暂停", substring = true).assertIsDisplayed()
        open()
        compose.onNodeWithText("关闭预设工具").performClick()
        assertEquals(listOf("second" to true, "second" to false), changes)
        compose.runOnIdle { screen = screen.copy(generationPhase = GenerationPhase.ACTIVE) }
        compose.onNodeWithTag("chatMore").performClick()
        compose.onNodeWithTag("presetTools").assertIsNotEnabled()
    }

    @Test fun `composer shows stop throughout generation and reports finalization`() {
        var screen by mutableStateOf(state().copy(browserOperationRunning = true))
        var stops = 0
        compose.setContent { TavernPlayerTheme { ChatScreen(screen, actions(cancel = { stops++ })) } }
        compose.onAllNodesWithTag("cancelGeneration").assertCountEquals(0)
        compose.runOnIdle { screen = screen.copy(generationPhase = GenerationPhase.ACTIVE) }
        compose.onNodeWithTag("cancelGeneration").assertIsDisplayed().performClick()
        assertEquals(1, stops)
        compose.runOnIdle { screen = screen.copy(generationPhase = GenerationPhase.STOPPING) }
        compose.onNodeWithText("正在停止…").assertIsNotEnabled()
        compose.runOnIdle { screen = screen.copy(generationPhase = GenerationPhase.FINISHING) }
        compose.onNodeWithText("正在保存…").assertIsNotEnabled()
    }

    @Test fun `incompatible progress displays saved messages without a send action`() {
        val screen = state(input = "Saved draft").copy(readOnlyReason = "已有历史缺少 MVU 检查点")
        compose.setContent { TavernPlayerTheme { ChatScreen(state = screen, actions = actions()) } }
        compose.onNodeWithText("欢迎来到旅店。").assertIsDisplayed()
        compose.onNodeWithText("仅可阅读历史 · 已有历史缺少 MVU 检查点").assertIsDisplayed()
        compose.onAllNodesWithTag("sendMessage").assertCountEquals(0)
        compose.onNodeWithTag("turnGuidance").assertDoesNotExist()
    }

    @Test fun `saved messages keep sent guidance collapsed until the player opens it`() {
        val player = ChatMessageState(
            message(role = MessageRole.USER, content = "我撑起伞。"),
            turnGuidance = "描写街上的雨声。",
        )
        val screen = state(messages = listOf(player)).copy(readOnlyReason = "仅有已保存的文字")
        compose.setContent { TavernPlayerTheme { ChatScreen(screen, actions()) } }

        val toggle = compose.onNodeWithText("本轮提示")
        val guidance = compose.onNodeWithText(player.turnGuidance)
        compose.onNodeWithText(player.message.content).assertIsDisplayed()
        guidance.assertDoesNotExist()
        toggle.assertIsDisplayed().performClick()
        guidance.assertIsDisplayed()
        toggle.performClick()
        guidance.assertDoesNotExist()
        compose.onNodeWithText(player.message.content).assertIsDisplayed()
    }

    @Test fun `save retry stays available while business actions are blocked`() {
        val screen = state().copy(storageFailed = true)
        var retries = 0
        compose.setContent { TavernPlayerTheme { ChatScreen(state = screen, actions = actions().copy(retrySave = { retries++ })) } }
        compose.onNodeWithTag("retrySave").assertIsDisplayed().performClick()
        compose.onNodeWithTag("sendMessage").assertIsNotEnabled()
        compose.onNodeWithTag("turnGuidance").assertIsNotEnabled()
        assertEquals(1, retries)
    }

    @Test fun `world book opens as a full reader during generation and returns to chat`() {
        val screen = state().copy(generationPhase = GenerationPhase.ACTIVE, character = state().character.copy(worldBooks = listOf(
            WorldBookDefinition("book", entries = listOf(WorldBookEntryDefinition("entry", comment = "中性内容", content = "阅读正文"))))))
        compose.setContent { TavernPlayerTheme { ChatScreen(state = screen, actions = actions()) } }
        compose.onNodeWithTag("openWorldBook").performClick()
        compose.onNodeWithText("角色描述").performClick()
        compose.onNodeWithTag("worldBookEditContent").assertIsNotEnabled()
        compose.onNodeWithTag("worldBookBack").performClick()
        compose.onNodeWithTag("worldBookEntries").performScrollToNode(hasTestTag("worldBookEntry-0-0"))
        compose.onNodeWithTag("worldBookEntry-0-0").performClick()
        compose.onNodeWithTag("worldBookText-0").assertTextEquals("阅读正文")
        compose.onNodeWithTag("worldBookUsage").assertIsNotEnabled()
        compose.onNodeWithTag("worldBookBack").performClick()
        compose.onNodeWithTag("worldBookEntry-0-0").assertIsDisplayed()
        compose.onNodeWithTag("worldBookBack").performClick()
        compose.onNodeWithTag("openWorldBook").assertIsDisplayed()
    }

    @Test
    fun `composer sends input`() {
        var input = ""
        var sent = false
        compose.setContent {
            TavernPlayerTheme {
                ChatScreen(
                    state = state(input = "你好"),
                    actions = actions(
                        updateInput = { input = it },
                        send = { sent = true },
                    ),
                )
            }
        }

        compose.onNodeWithTag("expandChatInput").assertDoesNotExist()
        compose.onNodeWithTag("sendMessage").performClick()

        assertEquals("", input)
        assertTrue(sent)
    }

    @Test
    fun `guidance needs a nonblank message and is absent from the next draft`() {
        var screen by mutableStateOf(state())
        val sent = mutableListOf<Pair<String, String>>()
        compose.setContent {
            TavernPlayerTheme {
                ChatScreen(screen, actions(
                    updateInput = { screen = screen.copy(input = it) },
                    updateTurnGuidance = { screen = screen.copy(turnGuidance = it) },
                    send = {
                        sent.add(screen.input to screen.turnGuidance)
                        screen = screen.copy(input = "", turnGuidance = "")
                    },
                ))
            }
        }

        val guidance = compose.onNodeWithTag("turnGuidance")
        val send = compose.onNodeWithTag("sendMessage")
        send.assertIsNotEnabled()
        guidance.assertIsDisplayed().performClick()
        compose.onNodeWithText("随正文发送，只影响本轮回复", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("turnGuidanceInput").assertIsFocused().performTextReplacement("让雨停下来。")
        compose.onNodeWithText("完成").performClick()
        assertEquals("已填写", guidance.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        send.assertIsNotEnabled()
        compose.onNodeWithTag("chatInput").performTextReplacement(" \n ")
        send.assertIsNotEnabled()
        compose.onNodeWithTag("chatInput").performTextReplacement("我撑起伞。")
        send.assertIsEnabled().performClick()
        assertEquals(listOf("我撑起伞。" to "让雨停下来。"), sent)
        assertEquals("未填写", guidance.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        send.assertIsNotEnabled()
    }

    @Test
    fun `editing and clearing guidance across composer sizes leaves the message untouched`() {
        val draft = "走到窗前。\n打开窗户。\n我望向远处。"
        var screen by mutableStateOf(state(input = draft))
        compose.setContent {
            TavernPlayerTheme {
                ChatScreen(screen, actions(
                    updateInput = { screen = screen.copy(input = it) },
                    updateTurnGuidance = { screen = screen.copy(turnGuidance = it) },
                ))
            }
        }

        val guidance = compose.onNodeWithTag("turnGuidance")
        val editor = compose.onNodeWithTag("turnGuidanceInput")
        guidance.performClick()
        editor.performTextReplacement("多写一些环境细节。")
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithTag("expandChatInput").performClick()
        guidance.assertIsDisplayed().performClick()
        editor.assertTextEquals("多写一些环境细节。").performTextReplacement("多写一些声音。")
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithTag("collapseChatInput").performClick()
        guidance.performClick()
        editor.assertTextEquals("多写一些声音。")
        compose.onNodeWithText("清空").performClick()
        compose.onNodeWithText("完成").performClick()
        assertEquals("", screen.turnGuidance)
        compose.onNodeWithTag("chatInput").assertTextEquals(draft)
        compose.onNodeWithTag("sendMessage").assertIsEnabled()
    }

    @Config(sdk = [35], qualifiers = "w411dp-h891dp")
    @Test
    fun `third line offers more writing room without losing the cursor or selection`() {
        var screen by mutableStateOf(state(input = "第一行\n第二行"))
        compose.setContent {
            TavernPlayerTheme {
                ChatScreen(screen, actions(updateInput = { screen = screen.copy(input = it) }))
            }
        }

        val input = compose.onNodeWithTag("chatInput")
        val draft = "第一行\n第二行\n第三行"
        compose.onNodeWithTag("expandChatInput").assertDoesNotExist()
        input.performTextReplacement(draft)
        input.performTextInputSelection(TextRange(2))
        val compact = input.fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("expandChatInput").assertIsDisplayed().performClick()

        val expanded = input.fetchSemanticsNode()
        assertTrue(expanded.boundsInRoot.width > compact.width)
        assertTrue(expanded.boundsInRoot.height > compact.height)
        assertEquals(TextRange(2), expanded.config[SemanticsProperties.TextSelectionRange])
        input.assertTextEquals(draft)
        input.performTextInputSelection(TextRange(4, 7))
        compose.onNodeWithTag("collapseChatInput").assertIsDisplayed().performClick()

        compose.onNodeWithTag("expandChatInput").assertIsDisplayed()
        input.assertTextEquals(draft)
        assertEquals(TextRange(4, 7), input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun `wrapped draft stays expanded through a rewrite and collapses when sent`() {
        var screen by mutableStateOf(state(input = "沿着河岸慢慢向前走。".repeat(24)))
        val sent = mutableListOf<String>()
        compose.setContent {
            TavernPlayerTheme {
                ChatScreen(screen, actions(
                    updateInput = { screen = screen.copy(input = it) },
                    send = { sent.add(screen.input); screen = screen.copy(input = "") },
                ))
            }
        }

        compose.onNodeWithTag("expandChatInput").assertIsDisplayed().performClick()
        val input = compose.onNodeWithTag("chatInput").assertIsFocused()
        input.performTextClearance()
        compose.onNodeWithTag("collapseChatInput").assertIsDisplayed()
        compose.onNodeWithTag("sendMessage").assertIsNotEnabled()
        input.performTextReplacement("重新写一句。")
        compose.onNodeWithTag("collapseChatInput").assertIsDisplayed()
        compose.onNodeWithTag("sendMessage").performClick()

        assertEquals(listOf("重新写一句。"), sent)
        compose.onNodeWithTag("collapseChatInput").assertDoesNotExist()
        compose.onNodeWithTag("expandChatInput").assertDoesNotExist()
        compose.onNodeWithTag("sendMessage").assertIsNotEnabled()
    }

    @Test
    fun `waiting for a send keeps the editor open until the draft is consumed`() {
        val draft = "第一行\n第二行\n第三行"
        var screen by mutableStateOf(state(input = draft).copy(turnGuidance = "慢一点。"))
        compose.setContent {
            TavernPlayerTheme {
                ChatScreen(screen, actions(
                    updateInput = { screen = screen.copy(input = it) },
                    updateTurnGuidance = { screen = screen.copy(turnGuidance = it) },
                    send = { screen = screen.copy(message = "正在等待角色状态保存…") },
                ))
            }
        }
        compose.onNodeWithTag("expandChatInput").performClick()
        compose.onNodeWithTag("sendMessage").performClick()
        compose.onNodeWithText("正在等待角色状态保存…").assertIsDisplayed()
        compose.onNodeWithTag("chatInput").performTextClearance()
        compose.onNodeWithTag("turnGuidance").performClick()
        compose.onNodeWithText("清空").performClick()
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithTag("collapseChatInput").assertIsDisplayed()
        compose.onNodeWithTag("chatInput").performTextReplacement(draft)
        compose.onNodeWithTag("turnGuidance").performClick()
        compose.onNodeWithTag("turnGuidanceInput").performTextReplacement("快一点。")
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithTag("sendMessage").performClick()
        compose.runOnIdle { screen = screen.copy(input = "") }
        compose.onNodeWithTag("collapseChatInput").assertIsDisplayed()
        compose.runOnIdle { screen = screen.copy(turnGuidance = "", message = null, generationPhase = GenerationPhase.ACTIVE) }
        compose.onNodeWithTag("collapseChatInput").assertDoesNotExist()
        compose.onNodeWithTag("cancelGeneration").assertIsDisplayed()
    }

    @Test
    fun `stopping generation keeps the expanded draft ready to send`() {
        var screen by mutableStateOf(state(input = "第一行\n第二行\n第三行", running = true))
        compose.setContent {
            TavernPlayerTheme {
                ChatScreen(screen, actions(
                    updateInput = { screen = screen.copy(input = it) },
                    cancel = { screen = screen.copy(generationPhase = GenerationPhase.STOPPING) },
                ))
            }
        }

        compose.onNodeWithTag("expandChatInput").performClick()
        compose.onNodeWithTag("chatInput").performTextReplacement("下一条草稿")
        compose.onNodeWithTag("turnGuidance").assertIsEnabled()
        compose.onNodeWithTag("sendMessage").assertDoesNotExist()
        compose.onNodeWithTag("cancelGeneration").assertIsDisplayed().performClick()
        compose.onNodeWithTag("cancelGeneration").assertIsNotEnabled()
        compose.runOnIdle { screen = screen.copy(generationPhase = GenerationPhase.IDLE) }
        compose.onNodeWithTag("collapseChatInput").assertIsDisplayed()
        compose.onNodeWithTag("chatInput").assertTextEquals("下一条草稿")
        compose.onNodeWithTag("sendMessage").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun `composer keeps the send button beside the input when little vertical room remains`() {
        compose.setContent {
            TavernPlayerTheme {
                Box(modifier = Modifier.size(width = 420.dp, height = 260.dp).testTag("compactChatWindow")) {
                    ChatScreen(
                        state = state(input = "第一行\n第二行\n第三行\n第四行\n第五行"),
                        actions = actions(),
                    )
                }
            }
        }

        val window = compose.onNodeWithTag("compactChatWindow").fetchSemanticsNode().boundsInRoot
        val input = compose.onNodeWithTag("chatInput").fetchSemanticsNode().boundsInRoot
        val send = compose.onNodeWithTag("sendMessage").fetchSemanticsNode().boundsInRoot

        // 键盘占去高度后剩下的可视区很矮，发送按钮不能掉到输入框下面或可见区之外。
        assertTrue("发送按钮应与输入框处在同一行", send.top < input.bottom && send.bottom > input.top)
        assertTrue("发送按钮必须留在可见区内", send.top >= window.top - 0.5f && send.bottom <= window.bottom + 0.5f)
        compose.onNodeWithTag("chatInput").assertIsDisplayed()
        compose.onNodeWithTag("turnGuidance").assertIsDisplayed()
        compose.onNodeWithTag("sendMessage").assertIsDisplayed()
    }

    @Config(sdk = [35], qualifiers = "w411dp-h891dp")
    @Test
    fun `keyboard insets lift the composer and hand the message area to the keyboard`() {
        var insets by mutableStateOf(WindowInsets(0, 0, 0, 0))
        compose.setContent {
            TavernPlayerTheme {
                Box(modifier = Modifier.size(width = 420.dp, height = 700.dp).testTag("insetChatWindow")) {
                    ChatScreen(state = state(), actions = actions(), bottomBarInsets = insets)
                }
            }
        }

        val window = compose.onNodeWithTag("insetChatWindow").fetchSemanticsNode().boundsInRoot
        val before = compose.onNodeWithTag("webMessageArea").fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { insets = WindowInsets(0, 0, 0, 300) }
        val after = compose.onNodeWithTag("webMessageArea").fetchSemanticsNode().boundsInRoot
        val send = compose.onNodeWithTag("sendMessage").fetchSemanticsNode().boundsInRoot

        // 键盘高度由消息区让出，输入栏随之抬到键盘之上，而不是被压在下面。
        assertEquals(300f, before.height - after.height, 1f)
        assertTrue(send.top >= window.top - 0.5f && send.bottom <= window.bottom + 0.5f)
    }

    @Test
    fun `saved dice results distinguish local rolls from attempted and confirmed follow ups`() {
        val roll = NativeToolCallRecord(
            generationId = "turn", callId = "call", name = "player_roll_dice",
            arguments = Json.parseToJsonElement("""{"count":2,"sides":6}""").jsonObject,
            result = Json.parseToJsonElement("""{"count":2,"sides":6,"rolls":[3,4],"total":7}""").jsonObject,
        )
        var record by mutableStateOf(roll)
        compose.setContent {
            val plan = GenerationPlan(emptyList(), 512, null, "", "demo", "Demo",
                diagnostics = emptyList(), trace = emptyList(), nativeToolCall = record)
            TavernPlayerTheme {
                GenerationContextScreen(GenerationTraceState(plan = plan), null, { null }, {})
            }
        }
        compose.onNodeWithText("上一轮上下文").assertIsDisplayed()
        compose.onNodeWithText("本机掷骰 · 合计 7 点").assertIsDisplayed()
        compose.onNodeWithText("2 枚 6 面骰 · 3、4").assertIsDisplayed()
        compose.onNodeWithText("技术详情").performClick()
        compose.onNodeWithText("未发起额外请求").assertIsDisplayed()
        compose.runOnIdle { record = roll.copy(followUpStarted = true, followUpInputTokens = 120, followUpMaxOutputTokens = 512) }
        compose.onNodeWithText("尚未确认模型收到请求", substring = true).assertIsDisplayed()
        compose.onNodeWithText("续写输入计数 · 120 Token", substring = true).assertIsDisplayed()
        compose.onNodeWithText("续写回复上限 · 512 Token", substring = true).assertIsDisplayed()
        compose.runOnIdle { record = record.copy(followUpConfirmed = true) }
        compose.onNodeWithText("已收到模型的续写响应", substring = true).assertIsDisplayed()
    }

    @Test fun `preset tool summaries distinguish dice and keep verifiable local results`() {
        var record by mutableStateOf(NativeToolCallRecord(
            generationId = "turn", callId = "call", name = "lookup",
            arguments = Json.parseToJsonElement("""{"id":7}""").jsonObject,
            result = Json.parseToJsonElement("""{"count":1,"sides":6,"rolls":[3],"total":3}"""),
            displayName = "查阅", formattedMessage = "找到一条记录",
        ))
        compose.setContent {
            val plan = GenerationPlan(emptyList(), 512, null, "", "demo", "Demo",
                diagnostics = emptyList(), trace = emptyList(), nativeToolCall = record)
            TavernPlayerTheme {
                GenerationContextScreen(GenerationTraceState(plan = plan), null, { null }, {})
            }
        }
        compose.onNodeWithText("预设工具 · 查阅").assertIsDisplayed()
        compose.onNodeWithText("找到一条记录").assertIsDisplayed()
        compose.onNodeWithText("本机掷骰", substring = true).assertDoesNotExist()
        compose.runOnIdle {
            record = record.copy(followUpStarted = true, result = Json.parseToJsonElement("[7,8]"))
        }
        compose.onNodeWithText("技术详情").performClick()
        compose.onNodeWithText("尚未确认模型收到请求", substring = true).assertIsDisplayed()
        compose.onNodeWithText("本机工具调用 · lookup · call").assertIsDisplayed()
        compose.onNodeWithText("[7,8]").assertIsDisplayed()
    }

    @Test
    fun `saved context details load when the player opens the sheet`() {
        val warning = CompilationDiagnostic(DiagnosticSeverity.WARNING, "SAVED", "历史警告")
        val plan = GenerationPlan(emptyList(), 512, null, "", "demo", "Demo",
            diagnostics = listOf(warning), trace = emptyList())
        val trace = GenerationTraceState(plan = plan.copy(diagnostics = emptyList(), deferredPartsVariantId = "selected"))
        val reads = mutableListOf<String>()
        compose.setContent {
            TavernPlayerTheme {
                ChatScreen(state = state(lastTrace = trace), actions = actions().copy(readSavedPlan = { id ->
                    reads.add(id)
                    plan
                }))
            }
        }
        compose.runOnIdle { assertTrue(reads.isEmpty()) }
        compose.onNodeWithTag("chatMore").performClick()
        compose.onNodeWithTag("openTrace").performClick()
        compose.onNodeWithText("编排后的内容").assertExists()
        compose.onNodeWithText("WARNING: SAVED").assertDoesNotExist()
        compose.onNodeWithText("技术详情").performClick()
        compose.onNodeWithText("WARNING: SAVED").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("selected"), reads) }
    }

    @Test fun `reasoning details distinguish preset script request and missing usage`() {
        var trace by mutableStateOf(GenerationTraceState(
            plan = GenerationPlan(emptyList(), 512, null, "", "p", "Demo",
                diagnostics = emptyList(), trace = emptyList(),
                presetReasoningEffort = PresetReasoningEffort.HIGH,
                generationSettings = PresetGenerationSettings(reasoningEffort = PresetReasoningEffort.LOW),
                sentReasoning = ReasoningRequest(mapOf("reasoning.effort" to "low"))),
            usage = GenerationUsage(reasoningTokens = 1263)))
        compose.setContent {
            TavernPlayerTheme { GenerationContextScreen(trace, null, { null }, {}) }
        }
        compose.onNodeWithText("技术详情").performClick()
        compose.onNodeWithText("高").assertIsDisplayed()
        compose.onNodeWithText("预设脚本调整为「低」").assertIsDisplayed()
        compose.onNodeWithText("reasoning.effort = low").assertIsDisplayed()
        compose.onNodeWithText("1,263 tokens").assertIsDisplayed()
        compose.runOnIdle {
            trace = trace.copy(plan = trace.plan!!.copy(sentReasoning = ReasoningRequest(emptyMap(), "模型能力未知")),
                usage = GenerationUsage(reasoningTokens = 0))
        }
        compose.onNodeWithText("未指定思考强度，跟随模型").assertIsDisplayed()
        compose.onNodeWithText("模型能力未知").assertIsDisplayed()
        compose.onNodeWithText("0 tokens").assertIsDisplayed()
        compose.runOnIdle { trace = trace.copy(plan = trace.plan!!.copy(sentReasoning = null), usage = null) }
        compose.onNodeWithText("未记录").assertIsDisplayed()
        compose.onNodeWithText("未报告").assertIsDisplayed()
    }

    @Test
    fun `trace sheet shows compilation provider usage and finish data`() {
        val warning = CompilationDiagnostic(
            severity = DiagnosticSeverity.WARNING,
            code = "CONTEXT_BUDGET_NOT_ENFORCED",
            message = "本阶段未执行 token 裁剪。",
        )
        val prepared = PreparedMessage(
            role = MessageRole.SYSTEM,
            content = "系统提示",
            origin = PromptOrigin("relative", listOf("main")),
        )
        val trace = GenerationTraceState(
            plan = GenerationPlan(
                messages = listOf(prepared),
                maxOutputTokens = 512,
                declaredContextTokens = 8_192,
                assistantPrefill = "",
                presetId = "demo",
                presetName = "Demo",
                sentPassages = listOf(ContextPassage("角色卡 · 角色描述", "系统提示")),
                contextNotes = listOf(ContextPassage("世界书 · 雪原", "已停用")),
                diagnostics = listOf(warning),
                trace = emptyList(),
            ),
            compileDiagnostics = listOf(warning),
            providerPreview = ProviderRequestPreview(
                protocol = ModelProtocol.OPENAI_RESPONSES,
                model = "gpt-test",
                systemInstruction = null,
                messages = listOf(ProviderPreviewMessage("system", "系统提示")),
                maxOutputTokens = 512,
                store = false,
                usesHostedState = false,
                assistantPrefillApplied = false,
            ),
            usage = GenerationUsage(12, 3, 15),
            finishReason = "stop",
        )
        compose.setContent {
            TavernPlayerTheme {
                ChatScreen(state = state(lastTrace = trace), actions = actions())
            }
        }

        compose.onNodeWithTag("chatMore").performClick()
        compose.onNodeWithTag("openTrace").performClick()

        compose.onNodeWithTag("traceSheet").assertIsDisplayed()
        compose.onNodeWithText("上一轮发送内容").assertExists()
        compose.onNodeWithText("角色卡 · 角色描述").assertIsDisplayed()
        compose.onNodeWithText("系统提示").assertIsDisplayed()
        compose.onNodeWithText("未加入条目").performClick()
        compose.onNodeWithText("世界书 · 雪原").assertIsDisplayed()
        compose.onNodeWithText("技术详情").performClick()
        compose.onNodeWithText("WARNING: CONTEXT_BUDGET_NOT_ENFORCED").assertIsDisplayed()
        compose.onNodeWithTag("traceSheet").performScrollToNode(hasText("Provider 映射"))
        compose.onNodeWithText("Provider 映射").assertExists()
        compose.onNodeWithTag("traceSheet").performScrollToNode(
            hasText("输入 12 · 输出 3 · 合计 15"),
        )
        compose.onNodeWithText("输入 12 · 输出 3 · 合计 15").assertExists()
        compose.onNodeWithTag("traceSheet").performScrollToNode(hasText("stop"))
        compose.onNodeWithText("stop").assertExists()
    }

    @Config(sdk = [35], qualifiers = "w320dp-h480dp")
    @Test fun `long model connection and preset names keep more menu targets in place`() {
        var chat by mutableStateOf(state().copy(activePresetName = "默认"))
        compose.setContent { TavernPlayerTheme { ChatScreen(chat, actions()) } }
        compose.onNodeWithTag("chatMore").performClick()
        val model = compose.onNodeWithTag("chooseModel")
        val preset = compose.onNodeWithTag("choosePreset")
        val modelBounds = model.assertWidthIsEqualTo(176.dp).fetchSemanticsNode().boundsInRoot
        val presetBounds = preset.fetchSemanticsNode().boundsInRoot
        val longName = "very-long-name-".repeat(8)
        compose.runOnIdle {
            chat = chat.copy(
                readyConnections = listOf(connection(model = longName).copy(name = longName)),
                activePresetName = longName,
            )
        }
        assertEquals(modelBounds, model.fetchSemanticsNode().boundsInRoot)
        assertEquals(presetBounds, preset.fetchSemanticsNode().boundsInRoot)
        model.performClick()
        compose.onNodeWithTag("model-connection-$longName").assertIsSelected()
    }

    @Test
    fun `model picker groups common models and selects the exact pair without discarding the draft`() {
        val first = connection().copy(commonModels = listOf("model-one", "model-two"))
        val second = connection(id = "second", model = "model-two").copy(name = "Other")
        var chat by mutableStateOf(state(input = "草稿", readyConnections = listOf(first, second)))
        var manageCalled = false
        compose.setContent {
            TavernPlayerTheme {
                ChatScreen(
                    state = chat,
                    actions = actions(
                        selectModel = { id, model ->
                            chat = chat.copy(selectedConnectionId = id, readyConnections = chat.readyConnections.map {
                                if (it.id == id) it.copy(selectedModel = model) else it
                            })
                        },
                        openModels = { manageCalled = true },
                    ),
                )
            }
        }

        compose.onNodeWithText("model-one", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("chatMore").performClick()
        compose.onNodeWithTag("chooseModel").performClick()
        compose.onNodeWithText("Test").assertIsDisplayed()
        compose.onNodeWithTag("model-connection-model-one").assertIsSelected()
        compose.onNodeWithTag("model-connection-model-two").assertIsNotSelected().performClick()
        compose.onNodeWithText("已选用 model-two · Test").assertIsDisplayed()
        compose.onNodeWithTag("chatInput").assertTextEquals("草稿")

        compose.onNodeWithTag("chatMore").performClick()
        compose.onNodeWithTag("chooseModel").performClick()
        compose.onNodeWithTag("model-connection-model-two").assertIsSelected()
        compose.onNodeWithTag("modelChoices").performScrollToNode(hasTestTag("model-second-model-two"))
        compose.onNodeWithTag("model-second-model-two").assertIsNotSelected().performClick()
        compose.onNodeWithText("已选用 model-two · Other").assertIsDisplayed()

        compose.onNodeWithTag("chatMore").performClick()
        compose.onNodeWithTag("chooseModel").performClick()
        compose.onNodeWithText("管理模型连接").performClick()
        assertTrue(manageCalled)
    }

    @Test
    fun `preset picker switches an asset and opens preset management`() {
        var selected: String? = null
        var manageCalled = false
        val first = BuiltInPresets.default
        val second = first.copy(id = "second-preset", name = "Focused", builtIn = false)
        var active by mutableStateOf(first)
        var pending by mutableStateOf<String?>(null)
        compose.setContent {
            TavernPlayerTheme {
                ChatScreen(
                    state = state(input = "草稿").copy(activePresetId = active.id, activePresetName = active.name),
                    presetState = PresetUiState(presets = listOf(second, first),
                        pendingActivationId = pending, busy = pending != null),
                    actions = actions(
                        selectPreset = { selected = it; pending = it },
                        openPresets = { manageCalled = true },
                    ),
                )
            }
        }

        compose.onNodeWithTag("chatMore").performClick()
        compose.onNodeWithTag("choosePreset").performClick()
        val current = compose.onNodeWithTag("quick-preset-${first.id}").assertIsSelected().assertTextEquals(first.name)
        val other = compose.onNodeWithTag("quick-preset-second-preset").assertIsNotSelected().assertTextEquals(second.name)
        assertTrue(current.fetchSemanticsNode().boundsInRoot.top < other.fetchSemanticsNode().boundsInRoot.top)
        other.performClick()
        assertEquals("second-preset", selected)
        compose.onNodeWithText("已切换到 Focused").assertDoesNotExist()
        compose.onNodeWithText("正在保存预设，完成后可发送。").assertIsDisplayed()
        compose.onNodeWithTag("sendMessage").assertIsNotEnabled()
        compose.onNodeWithTag("chatInput").assertIsEnabled().assertTextEquals("草稿")
        compose.onNodeWithTag("turnGuidance").assertIsEnabled()
        compose.onNodeWithTag("chatMore").performClick()
        compose.onNodeWithTag("choosePreset").performClick()
        compose.onNodeWithText("切换中").assertIsDisplayed()
        compose.onNodeWithTag("quick-preset-${first.id}").performClick()
        assertEquals(first.id, selected)
        compose.runOnIdle { pending = null }
        compose.onNodeWithText("已切换到 ${active.name}").assertIsDisplayed()
        compose.onNodeWithTag("sendMessage").assertIsEnabled()

        compose.onNodeWithTag("chatMore").performClick()
        compose.onNodeWithTag("choosePreset").performClick()
        compose.onNodeWithText("管理预设").performClick()
        assertTrue(manageCalled)
    }

    private fun state(
        input: String = "",
        running: Boolean = false,
        messages: List<ChatMessageState> = listOf(ChatMessageState(message())),
        readyConnections: List<StoredConnection> = listOf(connection()),
        lastTrace: GenerationTraceState? = null,
        conversationState: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    ) = ChatUiState(
        character = DemoConversationContent.character.snapshot(),
        persona = DemoConversationContent.persona,
        messages = messages,
        input = input,
        readyConnections = readyConnections,
        selectedConnectionId = readyConnections.firstOrNull()?.id,
        loadingConnections = false,
        generationPhase = if (running) GenerationPhase.ACTIVE else GenerationPhase.IDLE,
        lastTrace = lastTrace,
        conversationState = conversationState,
    )

    private fun message(
        id: String = "opening",
        content: String = "欢迎来到旅店。",
        reasoning: List<ReasoningBlock> = emptyList(),
        role: MessageRole = MessageRole.ASSISTANT,
    ) = ConversationMessage(
        id = id,
        role = role,
        content = content,
        authorName = if (role == MessageRole.USER) "旅人" else "米拉",
        reasoning = reasoning,
    )

    private fun connection(
        id: String = "connection",
        model: String = "model-one",
    ) = StoredConnection(
        id = id,
        name = "Test",
        templateId = "test",
        protocol = ModelProtocol.OPENAI_RESPONSES,
        apiAddress = "https://example.com/v1",
        streamEndpoint = "https://example.com/v1/responses",
        catalogEndpoint = null,
        authScheme = AuthScheme.NONE,
        credentialRef = null,
        approvedOrigins = emptySet(),
        selectedModel = model,
        modelCache = ModelCache(),
    )

    private fun actions(
        updateInput: (String) -> Unit = {},
        updateTurnGuidance: (String) -> Unit = {},
        send: () -> Unit = {},
        cancel: () -> Unit = {},
        retry: () -> Unit = {},
        selectModel: (String, String) -> Unit = { _, _ -> },
        reset: () -> Unit = {},
        openModels: () -> Unit = {},
        previousVariant: () -> Unit = {},
        nextVariant: () -> Unit = {},
        selectPreset: (String) -> Unit = {},
        openPresets: () -> Unit = {},
        editMessage: (String, String, MessageEditMode) -> Unit = { _, _, _ -> },
    ) = ChatScreenActions(
        updateInput = updateInput,
        updateTurnGuidance = updateTurnGuidance,
        send = send,
        cancel = cancel,
        retry = retry,
        selectModel = selectModel,
        reset = reset,
        openModels = openModels,
        previousVariant = previousVariant,
        nextVariant = nextVariant,
        selectPreset = selectPreset,
        openPresets = openPresets,
        editMessage = editMessage,
    )
}
