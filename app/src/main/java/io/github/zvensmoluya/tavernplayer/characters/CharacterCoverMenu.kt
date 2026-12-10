package io.github.zvensmoluya.tavernplayer.characters

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.zvensmoluya.tavernplayer.ui.CharacterPortrait
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol
import io.github.zvensmoluya.tavernplayer.ui.ScrollableBottomSheet
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun CharacterCoverMenu(
    characterId: String,
    name: String,
    cover: CharacterCover,
    onReplace: suspend (() -> InputStream?) -> Unit,
    onSelect: suspend (Boolean) -> Unit,
) = key(characterId) {
    var menu by remember { mutableStateOf(false) }
    var sheet by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.contentResolver
    fun save(change: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                change()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.localizedMessage ?: "无法保存卡面"
            } finally {
                busy = false
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) save { onReplace { resolver.openInputStream(uri) } }
    }
    fun pick() = picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    Box {
        IconButton(onClick = { menu = true }) { PlayerIcon(PlayerSymbol.MORE, "更多操作") }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem(text = { Text("卡面") }, onClick = {
                menu = false
                error = null
                sheet = true
            })
        }
    }
    if (sheet) ScrollableBottomSheet(onDismissRequest = { if (!busy) sheet = false }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("卡面", style = MaterialTheme.typography.titleLarge)
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CoverChoice("原始卡面", name, cover.originalPath, !cover.useCustom, !busy, Modifier.weight(1f)) {
                    if (cover.useCustom) save { onSelect(false) }
                }
                if (cover.customPath != null) {
                    CoverChoice("自定义卡面", name, cover.customPath, cover.useCustom, !busy, Modifier.weight(1f)) {
                        if (!cover.useCustom) save { onSelect(true) }
                    }
                } else {
                    Column(Modifier.weight(1f).clickable(enabled = !busy, role = Role.Button, onClick = ::pick)) {
                        Surface(Modifier.fillMaxWidth().aspectRatio(4f / 3f), shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                            Box(contentAlignment = Alignment.Center) { PlayerIcon(PlayerSymbol.ADD, "选择图片") }
                        }
                        Text("自定义卡面", Modifier.padding(vertical = 12.dp))
                    }
                }
            }
            if (cover.customPath != null) TextButton(onClick = ::pick, enabled = !busy) { Text("更换自定义图片") }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun CoverChoice(title: String, name: String, path: String?, selected: Boolean, enabled: Boolean,
    modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.selectable(selected, enabled, Role.RadioButton, onClick = onClick)) {
        CharacterPortrait(path, name, Modifier.fillMaxWidth().aspectRatio(4f / 3f))
        Row(Modifier.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RadioButton(selected, onClick = null, enabled = enabled)
            Text(title)
        }
    }
}
