package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.PresetTools
import kotlin.random.Random
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PlayerDiceToolTest {
    private fun json(source: String) = Json.parseToJsonElement(source).jsonObject

    @Test fun declarationHasOnlyTheTwoSupportedParameters() {
        val definition = PlayerDiceTool.definition
        val tools = PresetTools(listOf(definition))
        assertEquals(tools, PresetTools.parse(tools.toWire()))
        assertEquals("player_roll_dice", definition.name)
        val schema = definition.parameters
        assertEquals(JsonPrimitive("object"), schema["type"])
        assertEquals(JsonPrimitive(false), schema["additionalProperties"])
        assertEquals(JsonArray(listOf(JsonPrimitive("sides"))), schema["required"])
        val properties = schema.getValue("properties").jsonObject
        assertEquals(setOf("sides", "count"), properties.keys)
        for ((key, range) in mapOf("sides" to 2..1000, "count" to 1..20)) {
            val parameter = properties.getValue(key).jsonObject
            assertEquals(JsonPrimitive("integer"), parameter["type"])
            assertEquals(JsonPrimitive(range.first), parameter["minimum"])
            assertEquals(JsonPrimitive(range.last), parameter["maximum"])
        }
        assertEquals(JsonPrimitive(1), properties.getValue("count").jsonObject["default"])
    }

    @Test fun omittedCountRollsOneDieUsingTheSuppliedSource() {
        val seed = 42
        val expected = Random(seed).nextInt(1, 7)
        val result = PlayerDiceTool.roll(json("""{"sides":6}"""), Random(seed))
        assertEquals(json("""{"sides":6,"count":1,"rolls":[$expected],"total":$expected}"""), result)
    }

    @Test fun minimumAndMaximumOutcomesAreInclusiveAndBounded() {
        val alternating = object : Random() {
            var draws = 0
            override fun nextBits(bitCount: Int): Int = error("Unexpected draw")
            override fun nextInt(from: Int, until: Int) = if (draws++ % 2 == 0) from else until - 1
        }
        val result = PlayerDiceTool.roll(json("""{"sides":1000,"count":20}"""), alternating)
        assertEquals(List(20) { if (it % 2 == 0) 1 else 1000 }, result.getValue("rolls").jsonArray.map { it.jsonPrimitive.int })
        assertEquals(JsonPrimitive(10010), result["total"])
        assertEquals(20, alternating.draws)
        assertEquals(json("""{"sides":2,"count":1,"rolls":[1],"total":1}"""),
            PlayerDiceTool.roll(json("""{"sides":2,"count":1}"""), alternating))
    }

    @Test fun invalidArgumentsNeitherDrawRandomnessNorLeakInput() {
        val noDraws = object : Random() {
            override fun nextBits(bitCount: Int): Int = error("Invalid arguments must not roll dice")
        }
        fun reject(source: String, field: String) {
            val error = assertThrows(IllegalArgumentException::class.java) { PlayerDiceTool.roll(json(source), noDraws) }
            assertTrue(error.message.orEmpty().contains(field))
            assertFalse(error.message.orEmpty().contains("secret"))
        }
        reject("{}", "sides")
        reject("""{"sides":6,"secret":"secret"}""", "count")
        val invalid = listOf("null", "false", "\"secret\"", "\"6\"", "6.0", "6e0", "{}", "[]", "-1", "0", "2147483648")
        for (value in invalid + listOf("1", "1001")) reject("""{"sides":$value}""", "sides")
        for (value in invalid + "21") reject("""{"sides":6,"count":$value}""", "count")
    }
}
