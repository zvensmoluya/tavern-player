package io.github.zvensmoluya.tavernplayer.conversation

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class QuickJsSPresetPostScriptTest {
    private val rows = Json.parseToJsonElement("""[{"role":"user","content":"hello"}]""")

    @Test fun arraysAcceptInPlaceAndReplacementForms() {
        val edit = QuickJsSPresetPostScript("messages => { messages[0].content += '!'; }")
        assertEquals("hello!", edit.evaluate(rows)!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content)
        val append = QuickJsSPresetPostScript("msgs => [...msgs, {role: 'assistant', content:'ok'}];")
        assertEquals(2, append.evaluate(rows)!!.jsonArray.size)
        assertEquals("hello", rows.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test fun repeatedBudgetProbesReuseOnlyIdenticalInputs() {
        val script = QuickJsSPresetPostScript("str => str + Math.random()")
        val first = script.evaluate(JsonPrimitive("first"))
        assertNotNull(first)
        assertTrue(script.evaluate(JsonPrimitive("other"))!!.jsonPrimitive.content.startsWith("other"))
        assertSame(first, script.evaluate(JsonPrimitive("first")))
    }

    @Test fun badReturnTypesExceptionsAndTimeoutDoNotLeakPartialEdits() {
        assertNull(QuickJsSPresetPostScript("msgs => { msgs.pop(); throw new Error('private'); }").evaluate(rows))
        assertNull(QuickJsSPresetPostScript("x => 1").evaluate(rows))
        assertNull(QuickJsSPresetPostScript("x => undefined").evaluate(JsonPrimitive("text")))
        assertNull(QuickJsSPresetPostScript("x => { while (true) {} }").evaluate(rows))
        val result = QuickJsSPresetPostScript("x => x + typeof fetch + typeof Android").evaluate(JsonPrimitive("x"))
        assertEquals(JsonPrimitive("xundefinedundefined"), result)
    }
}
