package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.ChatSquashSettings
import io.github.zvensmoluya.tavernplayer.conversation.MessageRole.ASSISTANT
import io.github.zvensmoluya.tavernplayer.conversation.MessageRole.SYSTEM
import io.github.zvensmoluya.tavernplayer.conversation.MessageRole.USER
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SPresetChatSquashTest {
    private val settings = ChatSquashSettings(
        enabled = true, parseClewd = false, role = "follow",
        userPrefix = "U[", userSuffix = "]", charPrefix = "A[", charSuffix = "]",
        prefixSystem = "S[", suffixSystem = "]",
    )
    private val diagnostics = mutableListOf<CompilationDiagnostic>()

    private fun message(role: MessageRole, body: String, stage: String = "chat-history") =
        PreparedMessage(role, body, PromptOrigin(stage, listOf(body)))

    private fun apply(
        messages: List<PreparedMessage>,
        config: ChatSquashSettings = settings,
        expand: (String) -> String = { it },
    ) = SPresetChatSquash.apply(messages, config, diagnostics, expand = expand)

    @Test
    fun disabledOrMissingConditionNeverEvaluatesMacros() {
        val input = listOf(message(USER, "a"), message(ASSISTANT, "b"))
        for (config in listOf(
            settings.copy(enabled = false),
            settings.copy(conditionalEnabled = true, conditionalTag = ""),
            settings.copy(conditionalEnabled = true, conditionalTag = "missing"),
        )) {
            assertSame(input, apply(input, config) { error("unexpected expansion") })
        }
        val outside = listOf(message(SYSTEM, "instruction", "prompt"))
        assertSame(outside, apply(outside, settings.copy(separateChatHistory = true)) { error("no history") })
        assertTrue(diagnostics.isEmpty())
    }

    @Test
    fun affixesApplyOncePerContiguousRoleAndSourcesRemainAddressable() {
        val input = listOf(
            message(SYSTEM, "abc").copy(sources = listOf(ContextSource(0, "one"), ContextSource(1, "two"))),
            message(USER, "def"), message(USER, "ghi"), message(ASSISTANT, "jkl").copy(adapterId = "provider"),
        )
        val result = apply(input, settings.copy(userPrefix = "{{user}}[")) { it.replace("{{user}}", "玩家") }.single()
        assertEquals(SYSTEM, result.role)
        assertEquals("S[abc]玩家[def\nghi]A[jkl]", result.content)
        assertEquals(listOf("abc", "def", "ghi", "jkl"), result.origin.sourceIds)
        assertEquals(listOf("S[a", "bc]", "玩家[def", "\nghi]", "A[jkl]"), result.contextPassages().map { it.text })
        assertTrue(diagnostics.isEmpty())
    }

    @Test
    fun historyOnlyConsumesTagsAndKeepsOutsideInstructions() {
        val input = listOf(
            message(SYSTEM, "#goStart#go", "prompt"),
            message(SYSTEM, "new", "control").copy(origin = PromptOrigin("control", listOf("newChatPrompt"))),
            message(USER, "wait"), message(SYSTEM, "depth", "depth-injection"),
            message(ASSISTANT, "#goreply"), message(SYSTEM, "end", "prompt"),
        )
        val result = apply(input, settings.copy(
            conditionalEnabled = true, conditionalTag = "#go", separateChatHistory = true,
            userRoleSystem = true, role = "user",
        ))
        assertEquals(listOf("Start", "U[new\nwait\ndepth]A[reply]", "end"), result.map { it.content })
        assertEquals(listOf(SYSTEM, USER, SYSTEM), result.map { it.role })
        assertEquals("#goreply", input[4].content)
    }

    @Test
    fun boundariesProtectNativePayloadsRequiredInstructionsAndTurnGuidance() {
        val named = message(USER, "x").copy(authorName = "甲")
        val signed = message(ASSISTANT, "y").copy(reasoning = listOf(ReasoningBlock("thought", "signature")))
        val required = message(SYSTEM, "content<|join|>x", "world-book").copy(required = true)
        val guidance = message(USER, "hint", TURN_GUIDANCE_STAGE)
        val result = apply(listOf(message(USER, "a"), named, signed, required, guidance, message(USER, "b")))
        assertEquals(listOf(named, signed, required, guidance), result.subList(1, 5))
        assertEquals("U[a]", result.first().content)
        assertEquals("U[b]", result.last().content)
        assertEquals(ASSISTANT, result.last().role)
    }

    @Test
    fun plainAndRegexSeparatorsSetTheFollowingRole() {
        for (pattern in listOf(false, true)) {
            val result = apply(
                listOf(message(USER, "a"), message(SYSTEM, "b[1]"), message(ASSISTANT, "c")),
                settings.copy(enableSquashedSeparator = true, squashedSeparatorRegex = pattern,
                    squashedSeparatorString = if (pattern) """\[\d\]""" else "[1]"),
            )
            assertEquals(listOf("U[a]", "b", "A[c]"), result.map { it.content })
            assertEquals(listOf(USER, SYSTEM, SYSTEM), result.map { it.role })
        }
    }

    @Test
    fun clewdAppliesInlineRulesByOrderBeforeCleaningWhitespaceAndBoundaries() {
        val body = "go1 go2<|space|>a <|join|> b<|curtail|>end\r\n" +
            """<regex>"/GO(\d)/g":"X$1"</regex>""" + "\n" +
            """<regex order=1>"/go/g":"GO"</regex>"""
        val result = apply(
            listOf(message(USER, body), message(ASSISTANT, "<|no-trans|>unchanged"), message(USER, "foo")),
            ChatSquashSettings(enabled = true),
        )
        assertEquals(listOf("\n\nUser:X1 X2 ab\nend", "unchanged", "\n\nUser:foo"), result.map { it.content })
        assertTrue(diagnostics.isEmpty())
    }

    @Test
    fun reSplitRestoresRolesAfterGrouping() {
        val result = apply(
            listOf(message(USER, "a"), message(USER, "b"), message(ASSISTANT, "c")),
            settings.copy(reSplit = true),
        )
        assertEquals(listOf("a\nb", "c"), result.map { it.content })
        assertEquals(listOf(USER, ASSISTANT), result.map { it.role })
    }

    @Test
    fun brokenPatternsEmptyOutputAndImpossibleSplitRevertEverything() {
        val input = listOf(message(USER, "#go"))
        for (config in listOf(
            settings.copy(enableSquashedSeparator = true, squashedSeparatorRegex = true, squashedSeparatorString = "["),
            settings.copy(conditionalEnabled = true, conditionalTag = "#go"),
            settings.copy(reSplit = true, userPrefix = ""),
        )) {
            assertSame(input, apply(input, config))
        }
        assertEquals(List(3) { "SPRESET_CHAT_SQUASH_SKIPPED" }, diagnostics.map { it.code })
    }
}
