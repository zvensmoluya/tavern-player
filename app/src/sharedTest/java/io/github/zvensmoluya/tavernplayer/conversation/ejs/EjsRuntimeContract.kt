package io.github.zvensmoluya.tavernplayer.conversation.ejs

import io.github.zvensmoluya.tavernplayer.conversation.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

object EjsRuntimeContract {
    fun request(template: String) = EjsTemplateRequest("book:template", template,
        Json.parseToJsonElement("""{"stat_data":{"score":2,"inventory":{"tea":{"quantity":3}},"outfit":{}}}""").jsonObject,
        listOf(EjsHistoryMessage("user", "Tea please."), EjsHistoryMessage("assistant", "A coat."), EjsHistoryMessage("user", "Continue.")))

    suspend fun verify(bundle: String) {
        val runtime = QuickJsEjsRuntime(loadBundle = { bundle })
        val input = request("""
            |<%_ const bag = getvar('stat_data.inventory'); _%>
            |<%_ if (bag.tea.quantity === 3 && Object.keys(getvar('stat_data.outfit')).length === 0) { _%>
            |<%= await Promise.resolve('<tea>') %><% print(getvar('missing', {defaults: '!'})) %>
            |<%_ } else { _%>wrong<%_ } _%>
        """.trimMargin())
        val actual = runtime.render(input)
        check(actual == "<tea>!\n") { "Unexpected whitespace: ${kotlinx.serialization.json.JsonPrimitive(actual)}" }
        check(runtime.render(request("<%= matchChatMessages('Tea', {start:-2,end:0,role:'user'}) %>")) == "false")
        check(runtime.render(request("<%= matchChatMessages('T.a', {start:-3}) %>")) == "true")
        check(runtime.render(request("<%= getChatMessages(-2,'user').join('|') %>")) == "Tea please.|Continue.")
        val selected = input.copy(
            userName = "Reader", characterName = "Guide", modelId = "demo", generateType = "regenerate",
            localVariables = Json.parseToJsonElement("""{"stat_data":{"score":1}}""").jsonObject,
            history = listOf(input.history.first(), input.history[1].copy(
                variables = Json.parseToJsonElement("""{"stat_data":{"score":7}}""").jsonObject, swipeId = 2,
            ), input.history.last()),
        )
        check(runtime.render(selected.copy(template = """
            |<%_ const key = 'stat_data.score'; _%>
            |<%= [getLocalVar(key), getMessageVar(key), getMessageVar(key, {withMsg:{id:-2,swipe_id:2}}),
            |     getvar(key, {scope:'message', withMsg:{role:'assistant'}}),
            |     getMessageVar(key, {withMsg:{id:1,swipe_id:0},defaults:'unselected'}),
            |     findVariables(key).stat_data.score].join('|') %>
        """.trimMargin())) == "1|2|7|7|unselected|7")
        check(runtime.render(selected.copy(template = """
            |<%= [runType, generateType, isDryRun, userName, assistantName, charName, model, lastMessageId,
            |     lastUserMessageId, lastUserMessage, lastCharMessageId, lastCharMessage].join('|') %>
        """.trimMargin())) == "generate|regenerate|false|Reader|Guide|Guide|demo|2|2|Continue.|1|A coat.")
        val nested = selected.copy(
            template = """<%- await getwi('extra', 8, {label:'L'}) %>|<%- await getWorldInfo(/^stage$/i) %>|<%= typeof label %>""",
            worldInfo = listOf(
                EjsWorldInfo("main", "Stage", 1, false, "Main"),
                EjsWorldInfo("extra", "Stage", 1, false, "Extra"),
                EjsWorldInfo("extra", "Source", 8, true,
                    """<%= label %>/<%= world_info.comment %>/<%= generateBuffer %>/<%- await getwi("Stage") %>"""),
            ),
            generateBuffer = "Previous",
        )
        check(runtime.render(nested) == "L/Source/Previous/Extra|Main|undefined")
        runtime.render(request("<% getvar('stat_data.inventory').tea.quantity = 500; globalThis.leaked = true; %>"))
        check(runtime.render(request("<%= getvar('stat_data.inventory').tea.quantity %>|<%= typeof leaked %>")) == "3|undefined")
        check(input.variables["stat_data"]!!.jsonObject["score"].toString() == "2")
    }
}
