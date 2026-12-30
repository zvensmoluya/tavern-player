package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.GatewayException
import java.io.InterruptedIOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ReplyResult { COMPLETE, PARTIAL, FAILED }

/** Owned by the activity's chat model. Only one session may generate at a time. */
class ReplyTracker(private val onResult: (String, ReplyResult) -> Unit = { _, _ -> }) {
    private val active = MutableStateFlow<String?>(null)
    val generatingId = active.asStateFlow()
    private var displayedId: String? = null
    private var nextEntry = 0
    private val entries = MutableStateFlow<Map<String, Int>>(emptyMap())
    internal val replyEntries = entries.asStateFlow()

    // A mounted reader already handles the stream. Only a later visit or a notification
    // tap needs a new position. Keep the request stable for the lifetime of that screen.
    internal fun showConversation(id: String) { displayedId = id }

    internal fun leaveConversation(id: String) {
        if (displayedId == id) displayedId = null
        entries.value -= id
    }

    internal fun openReply(id: String) {
        entries.value += id to ++nextEntry
    }

    internal fun begin(id: String) {
        check(active.compareAndSet(null, id)) { "另一场对话正在生成回复" }
    }

    internal fun movedToBranch(id: String) { active.value = id }

    internal fun end(result: ReplyResult?) {
        val id = checkNotNull(active.value)
        if (id != displayedId && (result == ReplyResult.COMPLETE || result == ReplyResult.PARTIAL)) openReply(id)
        active.value = null
        if (result != null) onResult(id, result)
    }
}

// Transport EOF alone cannot confirm that the provider finished writing the reply.
internal fun replyIssue(reason: String?, error: Throwable? = null): ReplyIssue? = when (error) {
    is GatewayException if error.isContextLimit -> ReplyIssue.CONTEXT_LIMIT
    is GatewayException.Network -> if (error.cause is InterruptedIOException) ReplyIssue.TIMEOUT else ReplyIssue.DISCONNECTED
    is GatewayException.ResponseTooLarge -> ReplyIssue.SIZE_LIMIT
    is GatewayException.Protocol -> ReplyIssue.PROTOCOL
    null -> when (reason?.lowercase()) {
        "completed", "stop", "end_turn", "stop_sequence" -> null
        "length", "max_tokens", "max_output_tokens" -> ReplyIssue.OUTPUT_LIMIT
        "content_filter", "safety", "recitation", "blocklist", "prohibited_content", "spii", "refusal" -> ReplyIssue.FILTERED
        null, "" -> ReplyIssue.MISSING_END
        else -> if (GatewayException.isContextLimitReason(reason)) ReplyIssue.CONTEXT_LIMIT else ReplyIssue.EARLY_END
    }
    else -> ReplyIssue.PROCESSING
}

internal fun ReplyIssue.label() = when (this) {
    ReplyIssue.OUTPUT_LIMIT -> "已达到模型输出上限"
    ReplyIssue.CONTEXT_LIMIT -> "已超出模型上下文容量，请减少发送内容或切换模型后重试"
    ReplyIssue.FILTERED -> "模型服务限制了输出"
    ReplyIssue.EARLY_END -> "模型服务提前结束生成"
    ReplyIssue.MISSING_END -> "未收到结束信号，回复可能不完整"
    ReplyIssue.TIMEOUT -> "模型请求超时"
    ReplyIssue.DISCONNECTED -> "连接已中断"
    ReplyIssue.SIZE_LIMIT -> "模型响应超过大小限制"
    ReplyIssue.PROTOCOL -> "模型返回异常，回复可能不完整"
    ReplyIssue.PROCESSING -> "回复处理未完成"
}
