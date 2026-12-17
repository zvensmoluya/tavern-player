package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.PresetToolDefinition
import kotlinx.serialization.json.*
import kotlin.random.Random

object PlayerDiceTool {
    private val sidesRange = 2..1000
    private val countRange = 1..20

    val definition = PresetToolDefinition(
        name = "player_roll_dice",
        description = "Roll dice only when the user requests a roll or the scene's rules require one. " +
            "Call at most once per turn. Use the returned rolls and total to continue the reply.",
        parameters = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("sides") {
                    put("type", "integer")
                    put("description", "Number of faces on each die.")
                    put("minimum", sidesRange.first)
                    put("maximum", sidesRange.last)
                }
                putJsonObject("count") {
                    put("type", "integer")
                    put("description", "Number of dice to roll together. Defaults to one.")
                    put("minimum", countRange.first)
                    put("maximum", countRange.last)
                    put("default", 1)
                }
            }
            putJsonArray("required") { add("sides") }
            put("additionalProperties", false)
        },
    )

    fun roll(arguments: JsonObject, random: Random): JsonObject {
        require(arguments.keys.all { it == "sides" || it == "count" }) { "掷骰只接受 sides 和 count 两个参数" }
        require("sides" in arguments) { "掷骰缺少骰子面数 sides" }
        val sides = integer(arguments["sides"], sidesRange, "骰子面数 sides")
        val count = if ("count" in arguments) integer(arguments["count"], countRange, "骰子数量 count") else 1
        val rolls = List(count) { random.nextInt(1, sides + 1) }
        return buildJsonObject {
            put("sides", sides)
            put("count", count)
            putJsonArray("rolls") { rolls.forEach { add(it) } }
            put("total", rolls.sum())
        }
    }

    private fun integer(value: JsonElement?, range: IntRange, label: String): Int {
        // A mathematically integral floating-point or exponent literal is still not an integer token.
        val text = (value as? JsonPrimitive)?.takeUnless { it.isString }?.content
        val number = text?.toIntOrNull()
        require(number != null && number.toString() == text && number in range) {
            "$label 必须是 ${range.first} 至 ${range.last} 的整数"
        }
        return number
    }
}
