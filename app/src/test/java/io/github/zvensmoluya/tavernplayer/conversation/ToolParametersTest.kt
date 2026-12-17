package io.github.zvensmoluya.tavernplayer.conversation

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ToolParametersTest {
    private fun obj(source: String) = Json.parseToJsonElement(source).jsonObject

    @Test fun registrationRejectsUnenforcedOrMalformedRulesEvenOnOptionalBranches() {
        for (bad in listOf(
            """{"type":"array"}""",
            """{"type":"object","properties":{"hidden":{"type":"mistake"}}}""",
            """{"properties":{"opt":{"oneOf":[{"type":"string"},{"unsupported":true}]}}}""",
            """{"required":[true]}""",
            """{"additionalProperties":"false"}""",
            """{"properties":{"opt":{"pattern":"["}}}""",
            """{"items":{"multipleOf":0}}""",
        )) {
            assertFalse(bad, supportedToolParameters(obj(bad)))
        }
    }

    @Test fun recursiveObjectConstraintsTreatUnicodeNumbersAndNullAsJsonValues() {
        val schema = obj("""
            {"type":"object","additionalProperties":false,"required":["item","rolls"],
             "properties":{"item":{"anyOf":[{"enum":[null]},{"type":"string","minLength":1,"maxLength":1}]},
                "rolls":{"type":"array","minItems":1,"maxItems":3,"uniqueItems":true,
                    "items":{"type":"integer","minimum":1,"exclusiveMaximum":8,"multipleOf":2}}}}
        """)
        assertTrue(supportedToolParameters(schema))
        assertTrue(matchesToolParameters(schema, obj("""{"item":"🔑","rolls":[2.0,6]}""")))
        assertTrue(matchesToolParameters(schema, obj("""{"item":null,"rolls":[2,4]}""")))
        for (bad in listOf(
            """{"rolls":[2]}""",
            """{"item":false,"rolls":[2]}""",
            """{"item":"ab","rolls":[2]}""",
            """{"item":"a","rolls":[2,"4"]}""",
            """{"item":"a","rolls":[1]}""",
            """{"item":"a","rolls":[8]}""",
            """{"item":"a","rolls":[2,2.0]}""",
            """{"item":"a","rolls":[2],"extra":1}""",
        )) assertFalse(bad, matchesToolParameters(schema, obj(bad)))
    }

    @Test fun compositionAndAdditionalPropertySchemasAreEnforced() {
        val schema = obj("""
            {"type":"object","minProperties":1,"maxProperties":2,"additionalProperties":{"allOf":[
                {"type":"string"},{"pattern":"^[a-z]+$"},{"not":{"const":"bad"}},
                {"oneOf":[{"enum":["a","b"]},{"minLength":3}]}
            ]}}
        """)
        assertTrue(supportedToolParameters(schema))
        assertTrue(matchesToolParameters(schema, obj("""{"x":"a","y":"door"}""")))
        for (bad in listOf("{}", """{"x":"bad"}""", """{"x":"hi"}""", """{"x":"DOOR"}""",
            """{"x":"a","y":"a","z":"a"}""")) assertFalse(matchesToolParameters(schema, obj(bad)))
    }

    @Test fun parserAndResultGuardsBoundNestingAndSerializedLength() {
        assertNull(parseToolObject("{\"key\":" + "[".repeat(1000) + "]".repeat(1000) + "}"))
        assertNotNull(parseToolObject("""{"key":"\"[[[}"}"""))
        val deep = (1..40).fold<Int, JsonElement>(JsonNull) { value, _ -> JsonArray(listOf(value)) }
        assertFalse(boundedToolJson(deep, 1024))
        assertTrue(boundedToolJson(JsonPrimitive("\n"), 4))
        assertFalse(boundedToolJson(JsonPrimitive("\n"), 3))
        assertFalse(boundedToolJson(JsonPrimitive(Double.NaN), 32))
        assertFalse(boundedToolJson(Json.parseToJsonElement("1e999999"), 32))
    }
}
