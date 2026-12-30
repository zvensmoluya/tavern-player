package io.github.zvensmoluya.tavernplayer.app

import android.graphics.Color
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.zvensmoluya.tavernplayer.conversation.PlaymateGenerator
import io.github.zvensmoluya.tavernplayer.playmate.PlaymateViewModel
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import io.github.zvensmoluya.tavernplayer.characters.CharacterLibraryViewModel
import io.github.zvensmoluya.tavernplayer.connections.ModelConnectionsViewModel
import io.github.zvensmoluya.tavernplayer.conversation.ChatViewModel
import io.github.zvensmoluya.tavernplayer.personas.PersonaViewModel
import io.github.zvensmoluya.tavernplayer.presets.PresetViewModel
import io.github.zvensmoluya.tavernplayer.ui.theme.TavernPlayerTheme
import io.github.zvensmoluya.tavernplayer.ui.theme.darkReadingSurface

class MainActivity : ComponentActivity() {
    private val notifications by viewModels<ReplyNotifications>()
    private val graph by lazy { AppGraph(this) }
    private val playmates by viewModels<PlaymateViewModel> {
        val services = graph
        val app = application
        viewModelFactory {
            initializer {
                PlaymateViewModel(app, { services.presetRepository }, {
                    PlaymateGenerator(services.conversationGenerator, ejsRuntime = services.ejsRuntime)
                })
            }
        }
    }
    private val modelConnectionsViewModel by viewModels<ModelConnectionsViewModel> {
        ModelConnectionsViewModel.Factory(graph.connectionRepository, graph.gateway)
    }
    private val chatViewModel by viewModels<ChatViewModel> {
        ChatViewModel.Factory(
            graph.connectionRepository,
            graph.promptCompiler,
            graph.conversationGenerator,
            graph.conversationRepository,
            graph.presetRepository,
            graph.mvuRuntime,
            graph.ejsRuntime,
            graph.browserEnvironment,
            globalWorldBooks = graph.worldBookRepository::capture,
            replies = notifications.tracker,
        )
    }
    private val characterLibraryViewModel by viewModels<CharacterLibraryViewModel> {
        CharacterLibraryViewModel.Factory(
            graph.characterRepository,
            { graph.conversationRepository },
            graph.personaRepository,
            { graph.presetRepository },
            graph.shelfTransferClient,
            { graph.worldBookRepository },
            graph.libraryPreferences,
        )
    }
    private val presetViewModel by viewModels<PresetViewModel> {
        PresetViewModel.Factory(graph.presetRepository)
    }
    private val personaViewModel by viewModels<PersonaViewModel> {
        PersonaViewModel.Factory(graph.personaRepository)
    }

    override fun onStart() {
        super.onStart()
        notifications.visible = true
    }

    override fun onStop() {
        if (!isChangingConfigurations) notifications.visible = false
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        notifications.receive(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) notifications.receive(intent)
        // 键盘避让统一交给 Compose 的 WindowInsets：只有 API 30 起系统才会在关闭 decor 适配后
        // 继续派发 IME inset；更低版本保留系统的 adjustResize 收缩窗口路径，否则输入栏会被键盘盖住。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        setContent {
            val appearance = graph.libraryPreferences.appearance.collectAsState(initial = null).value ?: return@setContent
            TavernPlayerTheme(appearance) {
                val scheme = MaterialTheme.colorScheme
                LaunchedEffect(scheme) {
                    val paper = scheme.background.toArgb()
                    window.setBackgroundDrawable(ColorDrawable(paper))
                    @Suppress("DEPRECATION")
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                        window.statusBarColor = paper
                        window.navigationBarColor = paper
                    }
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !scheme.darkReadingSurface
                        isAppearanceLightNavigationBars = !scheme.darkReadingSurface
                    }
                }
                TavernPlayerApp(
                    { chatViewModel },
                    { modelConnectionsViewModel },
                    characterLibraryViewModel,
                    { presetViewModel },
                    { personaViewModel },
                    { graph.worldBookRepository },
                    appearance, graph.libraryPreferences::setAppearance,
                    notifications = notifications,
                    storage = { graph.conversationRepository },
                    playmates = { playmates },
                )
            }
        }
    }
}
