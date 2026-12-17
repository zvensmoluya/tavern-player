package io.github.zvensmoluya.tavernplayer.conversation

import java.util.concurrent.CancellationException
import kotlinx.serialization.json.*

/** Bound to one generation. The script sees plain message data or a single merged string. */
fun interface SPresetPostScript {
    fun evaluate(target: JsonElement): JsonElement?
}

internal class SPresetPostProcessor(
    private val script: SPresetPostScript?,
    private val diagnostics: MutableList<CompilationDiagnostic>,
) {
    // Bound aggregate output even when many identical segments hit the same cached JS result.
    private var remainingText = MAX_CHARS

    private inline fun <T> process(original: T, operation: (SPresetPostScript) -> T): T {
        return try {
            operation(requireNotNull(script))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Neither script exceptions nor invalid return values are safe to log.
            diagnostics += CompilationDiagnostic(DiagnosticSeverity.WARNING, "SPRESET_POST_SCRIPT_FAILED",
                "聊天记录后处理失败、结果不受支持或超出资源限制，沿用处理前的内容")
            original
        }
    }

    fun text(original: String): String = process(original) { runtime ->
        val result = runtime.evaluate(JsonPrimitive(original)) as JsonPrimitive
        require(result.isString && result.content.isNotBlank() && result.content.length <= remainingText)
        remainingText -= result.content.length
        result.content
    }

    fun messages(original: List<PreparedMessage>): List<PreparedMessage> = process(original) { runtime ->
        require(original.sumOf { it.content.length.toLong() } <= MAX_CHARS)
        val result = requireNotNull(runtime.evaluate(SPresetMessages.encode(original)))
        SPresetMessages.decode(result, original, "spreset-post-script")
    }

    private companion object {
        const val MAX_CHARS = 1024 * 1024
    }
}
