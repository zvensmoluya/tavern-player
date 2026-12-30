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
import io.github.zvensmoluya.tavernplayer.conversation.storage.CompactionResult
import io.github.zvensmoluya.tavernplayer.conversation.storage.InvalidArchiveException
import io.github.zvensmoluya.tavernplayer.conversation.storage.ConversationStorageUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun StorageDialog(repository: ConversationRepository, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var usage by remember { mutableStateOf<ConversationStorageUsage?>(null) }
    var progress by remember { mutableStateOf<String?>(null) }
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
                    Text("整理会压缩旧的生成明细并回收数据库空闲空间。保留所有对话、候选和每轮上下文。其他文件不变。")
                }
                if (progress != null || usage == null && result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                progress?.let { Text(it) }
                result?.let { Text(it, modifier = Modifier.testTag("storageResult")) }
            }
        },
        confirmButton = {
            TextButton(enabled = usage != null && progress == null, modifier = Modifier.testTag("compactStorage"), onClick = {
                progress = "正在检查对话数据库…"
                result = null
                scope.launch {
                    try {
                        val before = repository.storageUsage()
                        val outcome = repository.compactStorage { done, total ->
                            progress = if (done == total) "正在回收空间…" else "正在整理生成明细  $done / $total"
                        }
                        val after = repository.storageUsage()
                        usage = after
                        val released = before.database - after.database
                        result = when (outcome) {
                            CompactionResult.DONE -> if (released > 0) "整理完成，已释放 ${size(released)}。" else "整理完成，暂无更多空间可释放。"
                            CompactionResult.BUSY -> "数据库正在使用中。请等回复结束或重新打开中断的对话后再整理。"
                            CompactionResult.LOW_SPACE -> "临时空间不足。请腾出一些设备空间后继续整理。"
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: InvalidArchiveException) {
                        result = "有一轮生成明细未通过核对，已保留原记录并停止整理。"
                    } catch (_: Exception) {
                        result = "整理未完成，已完成的进度会保留。请检查设备剩余空间后重试。"
                    } finally {
                        progress = null
                    }
                }
            }) { Text("整理对话数据库") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(if (progress == null) "关闭" else "停止并关闭") } },
    )
}
