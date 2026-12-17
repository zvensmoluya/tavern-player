package io.github.zvensmoluya.tavernplayer.conversation

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.json.JsonElement
import java.util.concurrent.CancellationException

/** One instance per generation, shared with re-clips. The compiler runs on the projection dispatcher. */
internal class QuickJsSPresetPostScript(private val script: String) : SPresetPostScript {
    private val results = mutableMapOf<JsonElement, JsonElement?>()
    private var remainingChars = 8 * 1024 * 1024
    private var remainingNanos = 2_000_000_000L

    override fun evaluate(target: JsonElement): JsonElement? {
        if (results.containsKey(target)) return results[target]
        if (remainingNanos <= 0 || remainingChars <= 0 || results.size >= 128) return null
        val start = System.nanoTime()
        val result = try {
            runBlocking {
                SPresetJs.run(script, target, """
                    const result = fn(input);
                    if (Array.isArray(input)) {
                        if (result === undefined) return input;
                        if (!Array.isArray(result)) throw new TypeError();
                    } else if (typeof result !== 'string') throw new TypeError();
                    return result;
                """.trimIndent())
            }
        } catch (_: TimeoutCancellationException) {
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } finally {
            remainingNanos -= System.nanoTime() - start
        }
        remainingChars -= target.toString().length + (result?.toString()?.length ?: 0)
        results[target] = result
        return result
    }
}
