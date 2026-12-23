package io.github.zvensmoluya.tavernplayer.playmate

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import io.github.zvensmoluya.modelgateway.GatewayException
import io.github.zvensmoluya.tavernplayer.conversation.ConversationMessage
import io.github.zvensmoluya.tavernplayer.conversation.GenerationTraceState
import io.github.zvensmoluya.tavernplayer.conversation.MessageRole
import io.github.zvensmoluya.tavernplayer.conversation.PlaymateRequest
import io.github.zvensmoluya.tavernplayer.conversation.PlaymateResult
import io.github.zvensmoluya.tavernplayer.conversation.userMessage
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Activity-scoped like the main chat, with its own draft, cancellation and save order. */
internal class PlaymateThread(
    val key: PlaymateKey,
    private val store: PlaymateStore,
    private val scope: CoroutineScope,
) {
    private val writes = Mutex()
    private var pendingWrites = 0
    private var loading = false
    private var job: Job? = null
    private var record by mutableStateOf<PlaymateRecord?>(null, referentialEqualityPolicy())
    private var question by mutableStateOf("")
    private var preview by mutableStateOf("")
    var draft by mutableStateOf("")
    var visible = false
    var unread by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
    // Only the current request, never serialized alongside the chat.
    var lastTrace by mutableStateOf<GenerationTraceState?>(null, referentialEqualityPolicy())
    var unsaved by mutableStateOf(false)
        private set

    val running get() = question.isNotEmpty()
    val ready get() = record != null
    val shared get() = record?.shared.orEmpty()
    val canRelease get() = !running && !loading && pendingWrites == 0 && !unsaved && draft.isEmpty() && !unread
    val lines: List<PlaymateLine> get() = buildList {
        record?.messages?.forEach { add(PlaymateLine(it.role == MessageRole.USER, it.content)) }
        if (running) add(PlaymateLine(true, question))
        if (preview.isNotEmpty()) add(PlaymateLine(false, preview))
    }

    fun open() {
        visible = true
        unread = false
        if (ready || loading) return
        loading = true
        scope.launch {
            try {
                record = store.read(key)
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "没有读到玩伴聊天，请重新打开。原记录已保留。"
            } finally {
                loading = false
            }
        }
    }

    private fun save(next: PlaymateRecord) {
        record = next
        pendingWrites++
        scope.launch {
            try {
                withContext(NonCancellable) { writes.withLock { store.save(key, next) } }
                if (next === record) unsaved = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (next === record) unsaved = true
            } finally {
                pendingWrites--
            }
        }
    }

    fun retrySave() { record?.let(::save) }

    fun share(ids: Set<String>) {
        record?.let { save(it.copy(shared = ids.toSet())) }
    }

    fun clear() {
        if (!ready || running) return
        error = null
        draft = ""
        lastTrace = null
        save(PlaymateRecord(shared = shared))
    }

    fun stop() { job?.cancel() }

    fun send(
        text: String,
        typed: Boolean,
        prepare: suspend (PlaymateRecord, String) -> Pair<PlaymateStory, PlaymateRequest>,
        generate: suspend (PlaymateRequest, (String) -> Unit) -> PlaymateResult,
    ) {
        val before = record ?: return
        if (running || unsaved || text.isBlank()) return
        if (typed) draft = ""
        question = text
        error = null
        lastTrace = null
        job = scope.launch {
            var replied = false
            try {
                val (reading, request) = withContext(Dispatchers.Default) { prepare(before, text) }
                val result = withContext(Dispatchers.Default) {
                    generate(request) { partial -> preview = partial }
                }
                currentCoroutineContext().ensureActive()
                val user = request.history.last()
                val reply = ConversationMessage(
                    UUID.randomUUID().toString(), MessageRole.ASSISTANT, result.text, request.speaker.name,
                    sourceText = result.sourceText, createdAtEpochMillis = System.currentTimeMillis(),
                )
                // A new sharing selection made while streaming applies to the next request.
                save(PlaymateRecord(
                    shared = shared,
                    messages = before.messages + user.copy(sourceText = result.userSourceText ?: user.sourceText) + reply,
                    runtime = result.runtime,
                    position = reading.position,
                ))
                replied = true
                error = result.warning
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = when (e) {
                    is GatewayException -> e.userMessage()
                    is IllegalArgumentException, is IllegalStateException -> e.message ?: "玩伴回复失败"
                    else -> "玩伴回复失败，请检查连接或预设后重试"
                }
            } finally {
                if (!replied && typed && draft.isEmpty()) draft = text
                preview = ""
                question = ""
                unread = !visible && (replied || error != null)
            }
        }
    }
}
