package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.conversation.MessageRole.ASSISTANT
import io.github.zvensmoluya.tavernplayer.conversation.MessageRole.SYSTEM
import io.github.zvensmoluya.tavernplayer.conversation.MessageRole.USER
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class SPresetPostProcessingTest {
    private fun message(role: MessageRole, text: String, name: String? = null) =
        PreparedMessage(role, text, PromptOrigin("prompt", listOf(text)), authorName = name)

    private fun List<PreparedMessage>.processed(mode: String?) =
        SPresetPostProcessing.apply(this, mode, characterName = "Guide", userName = "Player")

    private fun List<PreparedMessage>.pairs() = map { it.role to it.content }

    private val sample = listOf(
        message(SYSTEM, "a"), message(SYSTEM, "b"), message(ASSISTANT, "c"),
        message(USER, "d"), message(SYSTEM, "e"), message(USER, "f"),
    )

    @Test
    fun inactiveModesLeaveTheOriginalListAndMetadataAlone() {
        for (mode in listOf(null, "", "other", "single_tools")) assertSame(sample, sample.processed(mode))
    }

    @Test
    fun mergeOnlyCombinesConsecutiveRolesAndConvertsNamesOnce() {
        val entries = listOf(
            message(SYSTEM, "one", "example_user"), message(SYSTEM, "two", "example_assistant"),
            message(ASSISTANT, "Guide: three", "Guide"), message(SYSTEM, "four", "ignored"),
            message(USER, "five", "Player"),
        )
        val expected = listOf(
            SYSTEM to "Player: one\n\nGuide: two", ASSISTANT to "Guide: three", SYSTEM to "four", USER to "Player: five",
        )
        for (mode in listOf("merge", "merge_tools", "claude")) {
            val merged = entries.processed(mode)
            assertEquals(expected, merged.pairs())
            assertEquals(emptyList<String>(), merged.mapNotNull { it.authorName })
        }
        assertEquals("one", entries.first().content)
    }

    @Test
    fun semiConvertsMidPromptSystemThenMergesAgainWhileStrictAlsoInsertsFirstUser() {
        val body = listOf(ASSISTANT to "c", USER to "d\n\ne\n\nf")
        val intro = listOf(SYSTEM to "a\n\nb")
        val initialUser = listOf(USER to "[Start a new chat]")
        for (suffix in listOf("", "_tools")) {
            assertEquals(intro + body, sample.processed("semi$suffix").pairs())
            assertEquals(intro + initialUser + body, sample.processed("strict$suffix").pairs())
            assertEquals(initialUser + body, sample.drop(2).processed("strict$suffix").pairs())
            assertEquals(intro + initialUser, sample.take(2).processed("strict$suffix").pairs())
            assertEquals(initialUser, emptyList<PreparedMessage>().processed("merge$suffix").pairs())
        }
    }

    @Test
    fun singleAddsMissingSpeakerNamesAndPreservesContextOffsetsAcrossMerges() {
        val input = listOf(
            message(SYSTEM, "top"),
            message(ASSISTANT, "🌙next").copy(sources = listOf(ContextSource(0, "one"), ContextSource(2, "two"))),
            message(USER, "Player: hi"),
        )
        val result = input.processed("single").single()
        assertEquals(USER, result.role)
        assertEquals("top\n\nGuide: 🌙next\n\nPlayer: hi", result.content)
        assertEquals(input.map { it.content }, result.origin.sourceIds)
        val passages = result.contextPassages()
        assertEquals(result.content, passages.joinToString("") { it.text })
        assertEquals("next", passages.single { it.title == "two" }.text)
    }

    @Test
    fun requiredContentStateContractsAndSignedMessagesRemainBoundaries() {
        val protected = listOf(
            message(SYSTEM, "pinned").copy(required = true),
            message(ASSISTANT, "signed").copy(reasoning = listOf(ReasoningBlock("r", "s")), adapterId = "adapter"),
        ) + listOf(TURN_GUIDANCE_STAGE, "conversation-state", "mvu-state", "assistant-state-contract", "assistant-state-reminder")
            .map { message(SYSTEM, it).copy(origin = PromptOrigin(it, listOf("id"))) }
        for (mode in listOf("merge", "single", "strict")) {
            val result = (listOf(message(USER, "before")) + protected + message(USER, "after")).processed(mode)
            for ((index, message) in protected.withIndex()) assertSame(message, result[index + 1])
        }
    }
}
