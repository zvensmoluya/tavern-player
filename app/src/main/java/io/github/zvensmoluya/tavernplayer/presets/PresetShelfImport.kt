package io.github.zvensmoluya.tavernplayer.presets

import androidx.compose.runtime.Composable
import io.github.zvensmoluya.tavernplayer.transfer.ShelfTransferClient
import io.github.zvensmoluya.tavernplayer.transfer.rememberShelfScanner

@Composable
internal fun rememberPresetShelfImport(viewModel: PresetViewModel): () -> Unit =
    rememberShelfScanner(viewModel::reportMessage) { url ->
        viewModel.importPreset { ShelfTransferClient().receivePreset(url) }
    }
