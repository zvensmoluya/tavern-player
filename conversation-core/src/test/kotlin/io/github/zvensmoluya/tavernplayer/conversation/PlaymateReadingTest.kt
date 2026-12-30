package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import io.github.zvensmoluya.tavernplayer.content.RegexDefinition
import io.github.zvensmoluya.tavernplayer.content.RegexPlacement
import io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition
import io.github.zvensmoluya.tavernplayer.content.WorldBookEntryDefinition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaymateReadingTest {
    private val compiler = PromptCompiler()
    private val input = NormalGenerationInput(
        character = CharacterAsset("reader", "白", description = "朋友 {{char}}").snapshot().copy(
            worldBooks = listOf(WorldBookDefinition("book", entries = listOf(
                WorldBookEntryDefinition("own", keys = listOf("茶杯"), content = "杯子里是茶"),
                WorldBookEntryDefinition("plot", keys = listOf("路灯"), content = "不可误触发"),
            ))),
            regexScripts = listOf(RegexDefinition("test", "test", "路灯", "不该替换",
                placements = setOf(RegexPlacement.USER_INPUT), promptOnly = true)),
        ),
        persona = Persona("player", "阿青"),
        preset = BuiltInPresets.playmate,
        history = listOf(
            ConversationMessage("1", MessageRole.USER, "上次说的事", "阿青"),
            ConversationMessage("2", MessageRole.ASSISTANT, "我记得。", "白"),
            ConversationMessage("3", MessageRole.USER, "你也看见茶杯了？", "阿青"),
        ),
        playmateReading = PlaymateReading(
            story = listOf("旅人：路灯 {{incvar::secret}} <%= ignored %>", "店主：天黑了。"),
            shared = listOf("设定：路灯 {{char}}"),
            note = "上一楼发生了变化。",
        ),
    )

    @Test fun `story stays literal and separate from the playmate's own conversation and world`() {
        val result = (compiler.compile(input) as CompilationResult.Success).plan
        val messages = result.messages
        val prompt = messages.joinToString("\n") { it.content }
        assertTrue("朋友 白" in prompt && "阿青" in prompt)
        assertTrue("旅人：路灯 {{incvar::secret}} <%= ignored %>" in prompt)
        assertTrue("设定：路灯 {{char}}" in prompt)
        assertTrue("上一楼发生了变化。" in prompt)
        assertFalse("secret" in result.runtimeState.localVariables)
        assertTrue("杯子里是茶" in prompt)
        assertFalse("不可误触发" in prompt)
        assertEquals(input.history.map { it.content }, messages.filter { it.origin.stage == "chat-history" }.map { it.content })
        assertTrue(messages.filter { it.origin.stage == PLAYMATE_STORY_STAGE }.all { it.role == MessageRole.USER && it.isSPresetProtected })
        assertTrue(messages.single { it.origin.sourceIds == listOf("3") }.required)
        assertTrue(prompt.indexOf("店主：") < prompt.indexOf("上次说的事"))
        assertFalse(result.nativeToolsEnabled)
    }

    @Test fun `shared text chat instructions reflect available story without rewriting the question`() {
        val question = input.history.last().copy(content = "你看这个！")
        for (story in listOf(input.playmateReading!!.story, emptyList())) {
            val request = input.copy(
                history = input.history.dropLast(1) + question,
                playmateReading = PlaymateReading(story = story),
            )
            val messages = (compiler.compile(request) as CompilationResult.Success).plan.messages
            val instruction = messages.single { it.origin == PromptOrigin("playmate", listOf("instructions")) }
            assertTrue("纯文字聊天" in instruction.content && "不能发送图片或附件" in instruction.content)
            assertEquals(story.isNotEmpty(), "最近聊的话题和最新剧情" in instruction.content)
            assertEquals(story.isEmpty(), "没有可读的剧情" in instruction.content)
            assertEquals(question.content, messages.last { it.origin.stage == "chat-history" }.content)
        }
    }

    @Test fun `player floors belong to the side chat partner even under a different in-game name`() {
        val floor = "第15楼 · 玩家（旅人）\n我对店主说：「别再来找我了。」"
        val request = input.copy(
            history = listOf(ConversationMessage("q", MessageRole.USER, "我是不是太狠了？", "阿青")),
            playmateReading = PlaymateReading(story = listOf(floor)),
        )
        val messages = (compiler.compile(request) as CompilationResult.Success).plan.messages
        val instruction = messages.single { it.origin == PromptOrigin("playmate", listOf("instructions")) }
        assertTrue(instruction.required && instruction.role == MessageRole.SYSTEM)
        assertTrue("标为「玩家」的楼层也都是正在和你聊天的阿青发的" in instruction.content)
        assertTrue("用「你」称呼对方" in instruction.content)
        assertTrue("别当成玩家在对你说话" in instruction.content)
        assertTrue(messages.single { it.origin.stage == PLAYMATE_STORY_STAGE }.content.endsWith(floor))
        assertEquals("我是不是太狠了？", messages.single { it.origin.stage == "chat-history" }.content)
    }

    @Test fun `context cuts old floors before the latest story and preserves shared entries and question`() {
        val base = input.copy(playmateReading = input.playmateReading!!.copy(
            story = listOf("old".repeat(3000), "current"),
        ))
        val compiled = compiler.compile(base.copy(maxInputTokens = 2048)) as CompilationResult.Success
        val prompt = compiled.plan.messages.joinToString("\n") { it.content }
        assertFalse("oldold" in prompt)
        assertTrue("current" in prompt && "设定：路灯" in prompt && "你也看见茶杯了？" in prompt)
        val overflow = compiler.compile(base.copy(maxInputTokens = 10)) as CompilationResult.Failure
        assertTrue(overflow.diagnostics.any { it.code == "MANDATORY_CONTEXT_OVERFLOW" && "玩伴" in it.message })
    }

    @Test fun `independent settings are required and survive preset processing and context cuts`() {
        val reading = input.playmateReading!!.copy(
            story = listOf("old".repeat(3000), "last"),
            builtInPersona = "{{char}}爱看热闹。",
            chatInstructions = "只对{{user}}说话。{{incvar::test}}",
        )
        val trimmed = input.copy(playmateReading = reading, maxInputTokens = 2048)
        val plan = (compiler.compile(trimmed) as CompilationResult.Success).plan
        assertFalse(plan.messages.any { "oldold" in it.content })
        val settings = plan.messages.filter { it.origin.stage == "playmate" &&
            it.origin.sourceIds.single() in setOf("persona", "chat-instructions") }
        assertEquals(2, settings.size)
        assertTrue(settings.all { it.required && it.isSPresetProtected && it.role == MessageRole.SYSTEM })
        assertTrue("白爱看热闹" in settings.first().content)
        assertTrue("只对阿青说话。{{incvar::test}}" in settings.last().content)
        assertFalse("test" in plan.runtimeState.localVariables)
        val overflow = trimmed.copy(playmateReading = reading.copy(chatInstructions = "word ".repeat(6000)))
        val failed = compiler.compile(overflow) as CompilationResult.Failure
        assertTrue(failed.diagnostics.any { it.code == "MANDATORY_CONTEXT_OVERFLOW" })
    }

    @Test fun `missing history or a blank question cannot become a request to continue the story`() {
        val preset = input.preset.copy(promptOrder = input.preset.promptOrder.filterNot { it.identifier == "chatHistory" })
        for (request in listOf(input.copy(preset = preset), input.copy(history = input.history.dropLast(1)))) {
            val failure = compiler.compile(request) as CompilationResult.Failure
            assertTrue(failure.diagnostics.any { it.code == "PLAYMATE_MISSING_INPUT" })
        }
    }
}
