package io.github.zvensmoluya.tavernplayer.characters

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.core.okio.OkioStorage
import androidx.compose.ui.graphics.Color
import io.github.zvensmoluya.tavernplayer.conversation.DEFAULT_REWRITE_PROMPT
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingAppearance
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingColors
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingTheme
import java.io.File
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CharacterLibraryPreferencesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `layout defaults to grid and survives reopening its store`() = runBlocking {
        val file = File(temporary.newFolder(), "ui.preferences_pb")
        withStore(file) {
            assertEquals(CharacterLibraryLayout.GRID, layout.first())
            setLayout(CharacterLibraryLayout.LIST)
        }
        withStore(file) { assertEquals(CharacterLibraryLayout.LIST, layout.first()) }
    }

    @Test fun `chat avatars default to hidden and survive reopening the store`() = runBlocking {
        val file = File(temporary.newFolder(), "ui.preferences_pb")
        withStore(file) {
            assertEquals(false, showChatAvatars.first())
            setShowChatAvatars(true)
        }
        withStore(file) { assertEquals(true, showChatAvatars.first()) }
    }

    @Test fun `custom rewrite prompt and reset survive reopening the store`() = runBlocking {
        val file = File(temporary.newFolder(), "ui.preferences_pb")
        val custom = "保留对白。\n  {{user}} 的原句也保留。"
        withStore(file) {
            assertEquals(DEFAULT_REWRITE_PROMPT, rewritePrompt.first())
            setRewritePrompt(custom)
        }
        withStore(file) {
            assertTrue(runCatching { setRewritePrompt(" \n") }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(custom, rewritePrompt.first())
            setRewritePrompt(DEFAULT_REWRITE_PROMPT)
        }
        withStore(file) { assertEquals(DEFAULT_REWRITE_PROMPT, rewritePrompt.first()) }
    }

    @Test fun `appearance defaults to system and keeps custom colors across presets and restarts`() = runBlocking {
        val file = File(temporary.newFolder(), "ui.preferences_pb")
        val custom = ReadingColors(Color(0xFF303A38), Color(0xFFD5E3DC), Color(0xFFC9A8BD))
        withStore(file) {
            assertEquals(ReadingAppearance(), appearance.first())
            setAppearance(ReadingAppearance(ReadingTheme.CUSTOM, custom))
        }
        withStore(file) {
            val saved = appearance.first()
            assertEquals(ReadingAppearance(ReadingTheme.CUSTOM, custom), saved)
            setAppearance(saved.copy(theme = ReadingTheme.NIGHT))
        }
        withStore(file) { assertEquals(ReadingAppearance(ReadingTheme.NIGHT, custom), appearance.first()) }
    }

    private suspend fun withStore(file: File, check: suspend CharacterLibraryPreferences.() -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            // JVM tests run on Windows too, where File.renameTo cannot replace an existing preferences file.
            val storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { file.toOkioPath() }
            CharacterLibraryPreferences(PreferenceDataStoreFactory.create(storage = storage, scope = scope)).check()
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }
}
