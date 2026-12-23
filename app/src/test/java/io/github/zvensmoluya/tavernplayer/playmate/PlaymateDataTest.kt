package io.github.zvensmoluya.tavernplayer.playmate

import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition
import io.github.zvensmoluya.tavernplayer.content.WorldBookEntryDefinition
import io.github.zvensmoluya.tavernplayer.conversation.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaymateDataTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `reading uses visible speakers and distinguishes a changed candidate from an appended turn`() = runBlocking {
        fun line(text: String, role: MessageRole = MessageRole.ASSISTANT) =
            ChatMessageState(ConversationMessage(text, role, text, "甲"))
        val turns = listOf(
            line("secret", MessageRole.SYSTEM), line("first"),
            line("hidden").copy(hidden = true), line("question", MessageRole.USER).copy(turnGuidance = "secret"),
            line("answer"), line("partial").copy(status = ChatMessageStatus.STREAMING),
        )
        suspend fun story(lines: List<ChatMessageState>, previous: ReadingPosition?) =
            readStory(lines, 2, previous) { candidates -> candidates.associate { it.message.id to it.message.content } }
        val read = story(turns, null)
        assertEquals(listOf("第2楼 · 玩家（甲）\nquestion", "第3楼 · 角色（甲）\nanswer"), read.story)
        assertTrue(story(turns, read.position).note.contains("没有变化"))
        assertTrue(story(turns + line("new"), read.position).note.contains("第3楼"))
        assertTrue(story(turns.dropLast(2) + line("alternative"), read.position).note.contains("旧版本"))
        assertTrue(story(turns.take(2), read.position).note.contains("旧版本"))
        val edit = turns.map { if (it.message.id == "first") it.copy(message = it.message.copy(content = "edited")) else it }
        assertTrue(story(edit, read.position).note.contains("旧版本"))
    }

    @Test fun `only card entries and locally edited settings are offered for sharing`() {
        val book = WorldBookDefinition("book", entries = listOf(
            WorldBookEntryDefinition("e", content = "old", enabled = false),
            WorldBookEntryDefinition("other", content = "second"),
        ))
        val card = CharacterAsset("id", "A", description = "old description", personality = "old trait").snapshot()
            .copy(worldBooks = listOf(book, book.copy(id = "other")))
        val state = ConversationWorldBookState(
            characterSettingOverrides = mapOf(CharacterSetting.DESCRIPTION to "description", CharacterSetting.PERSONALITY to ""),
            playerOverrides = mapOf("book" to mapOf("e" to WorldBookEntryOverride(content = "edited"))),
        )
        val entries = shareableEntries(card, state)
        assertEquals(listOf("description", "edited", "second", "old", "second"), entries.map { it.text })
        assertEquals(entries.size, entries.distinctBy { it.id }.size)
    }

    @Test fun `the pinned model is independent and never falls back to another provider`() {
        val connection = StoredConnection("id", "service", "custom", ModelProtocol.OPENAI_CHAT_COMPLETIONS,
            "https://example.org", "https://example.org/api", null, AuthScheme.NONE, null, emptySet(), "first",
            commonModels = listOf("first", "second"))
        val chat = ChatUiState(readyConnections = listOf(connection), selectedConnectionId = "id")
        val settings = PlaymateSettings(connectionId = "id", modelId = "second")
        assertEquals("second", settings.connection(chat)?.selectedModel)
        assertEquals("first", PlaymateSettings().connection(chat)?.selectedModel)
        assertNull(settings.copy(connectionId = "missing").connection(chat))
        assertNull(settings.copy(modelId = "missing").connection(chat))
    }

    @Test fun `a restart restores one transcript and selection per conversation and card`() = runBlocking {
        val store = PlaymateStore(folder.root)
        assertFalse(store.settings().enabled)
        val settings = PlaymateSettings(enabled = true, characterId = "a", recent = 20,
            whiteName = "阿雪", whitePersona = "旧朋友", chatInstructions = "")
        store.save(settings)
        val key = PlaymateKey("first", "a")
        val record = PlaymateRecord(
            shared = setOf("lore"), messages = listOf(ConversationMessage("1", MessageRole.USER, "hello", "Me")),
            runtime = ConversationRuntimeState(generationIndex = 2), position = ReadingPosition(1, "mark"),
        )
        store.save(key, record)
        val restored = PlaymateStore(folder.root)
        assertEquals(settings, restored.settings())
        assertEquals(record, restored.read(key))
        assertEquals(PlaymateRecord(), restored.read(PlaymateKey("first", null)))
        assertEquals(PlaymateRecord(), restored.read(PlaymateKey("first", "b")))
        assertEquals(PlaymateRecord(), restored.read(PlaymateKey("branch", "a")))
    }

    @Test fun `existing settings adopt editable defaults without resetting the chosen model or shortcut`() = runBlocking {
        val directory = folder.newFolder("tavern", "playmates")
        directory.resolve("settings.json").writeText(
            """{"enabled":true,"connectionId":"side","modelId":"first","shareShortcut":"快看"}"""
        )
        val settings = PlaymateStore(folder.root).settings()
        assertEquals(PlaymateSettings(enabled = true, connectionId = "side", modelId = "first", shareShortcut = "快看"), settings)
    }
}
