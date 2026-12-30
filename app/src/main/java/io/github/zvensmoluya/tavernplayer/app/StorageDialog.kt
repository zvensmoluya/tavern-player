package io.github.zvensmoluya.tavernplayer.app

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.zvensmoluya.tavernplayer.conversation.ConversationRepository
import io.github.zvensmoluya.tavernplayer.conversation.storage.ConversationStorageUsage
import kotlinx.coroutines.CancellationException

@Composable
internal fun StorageDialog(repository: ConversationRepository, dismiss: () -> Unit) {
    val context = LocalContext.current
    var usage by remember { mutableStateOf<ConversationStorageUsage?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    fun size(bytes: Long) = Formatter.formatFileSize(context, bytes)
    LaunchedEffect(repository) {
        try {
            usage = repository.storageUsage()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            result = "暂时无法读取存储空间，请稍后再试。"
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("存储空间") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                usage?.let { info ->
                    val rows = listOf("对话数据库" to info.database, "角色卡与图片" to info.characters,
                        "网页资源" to info.web, "旧版对话备份" to info.legacy)
                    for ((name, bytes) in rows) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(name)
                            Text(size(bytes), style = MaterialTheme.typography.titleSmall)
                        }
                    }
                    HorizontalDivider()
                    Text("每场对话保留最近一轮回复及其候选的上下文。更早的回复保留正文、剧情状态和生成摘要。")
                }
                if (usage == null && result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                result?.let { Text(it, modifier = Modifier.testTag("storageResult")) }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("关闭") } },
    )
}
