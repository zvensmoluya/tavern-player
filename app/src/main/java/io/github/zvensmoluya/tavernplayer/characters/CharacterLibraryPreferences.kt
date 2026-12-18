package io.github.zvensmoluya.tavernplayer.characters

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import io.github.zvensmoluya.tavernplayer.conversation.DEFAULT_REWRITE_PROMPT
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingAppearance
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingColors
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingTheme
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

enum class CharacterLibraryLayout { GRID, LIST }

class CharacterLibraryPreferences(private val store: DataStore<Preferences>) {
    val layout = store.data.map { if (it[LAYOUT] == "list") CharacterLibraryLayout.LIST else CharacterLibraryLayout.GRID }

    suspend fun setLayout(layout: CharacterLibraryLayout) {
        store.edit { it[LAYOUT] = if (layout == CharacterLibraryLayout.LIST) "list" else "grid" }
    }

    val showChatAvatars = store.data.map { it[SHOW_CHAT_AVATARS] ?: false }

    suspend fun setShowChatAvatars(show: Boolean) {
        store.edit { it[SHOW_CHAT_AVATARS] = show }
    }

    val rewritePrompt = store.data.map { it[REWRITE_PROMPT] ?: DEFAULT_REWRITE_PROMPT }

    suspend fun setRewritePrompt(prompt: String) {
        require(prompt.isNotBlank())
        store.edit { preferences ->
            if (prompt == DEFAULT_REWRITE_PROMPT) preferences.remove(REWRITE_PROMPT)
            else preferences[REWRITE_PROMPT] = prompt
        }
    }

    val appearance = store.data.map { preferences ->
        val theme = ReadingTheme.entries.firstOrNull { it.name == preferences[THEME] } ?: ReadingTheme.SYSTEM
        val paper = preferences[PAPER]
        val ink = preferences[INK]
        val accent = preferences[ACCENT]
        val custom = if (paper != null && ink != null && accent != null) ReadingColors(Color(paper), Color(ink), Color(accent)) else null
        ReadingAppearance(theme, custom)
    }.retryWhen { error, attempt ->
        if (error !is IOException) return@retryWhen false
        if (attempt == 0L) emit(ReadingAppearance())
        delay(1000)
        true
    }.distinctUntilChanged()

    suspend fun setAppearance(appearance: ReadingAppearance) {
        store.edit { preferences ->
            preferences[THEME] = appearance.theme.name
            val custom = appearance.custom
            if (custom == null) {
                preferences.remove(PAPER)
                preferences.remove(INK)
                preferences.remove(ACCENT)
            } else {
                preferences[PAPER] = custom.paper.toArgb()
                preferences[INK] = custom.ink.toArgb()
                preferences[ACCENT] = custom.accent.toArgb()
            }
        }
    }

    private companion object {
        val LAYOUT = stringPreferencesKey("character_library_layout")
        val SHOW_CHAT_AVATARS = booleanPreferencesKey("show_chat_avatars")
        val REWRITE_PROMPT = stringPreferencesKey("rewrite_prompt")
        val THEME = stringPreferencesKey("reading_theme")
        val PAPER = intPreferencesKey("reading_paper")
        val INK = intPreferencesKey("reading_ink")
        val ACCENT = intPreferencesKey("reading_accent")
    }
}
