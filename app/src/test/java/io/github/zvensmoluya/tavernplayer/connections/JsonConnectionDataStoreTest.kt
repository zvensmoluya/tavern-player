package io.github.zvensmoluya.tavernplayer.connections

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.zvensmoluya.modelgateway.AuthScheme
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JsonConnectionDataStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `legacy connection derives its user facing address`() {
        val decoded = JsonConnectionDataStore.decodeState(
            """
            {
              "schemaVersion": 1,
              "connections": [{
                "id": "legacy",
                "name": "Legacy",
                "templateId": "openai-responses",
                "protocol": "OPENAI_RESPONSES",
                "streamEndpoint": "https://gateway.example.test/v1/responses",
                "catalogEndpoint": "https://wrong.example.test/v1/models",
                "authScheme": "X_API_KEY",
                "credentialRef": "credential_legacy",
                "approvedOrigins": [
                  "https://gateway.example.test:443",
                  "https://wrong.example.test:443"
                ],
                "selectedModel": "model-a"
              }]
            }
            """.trimIndent(),
        )

        val connection = decoded.connections.single()
        assertEquals(GatewayAppState.CURRENT_SCHEMA_VERSION, decoded.schemaVersion)
        assertEquals("https://gateway.example.test/v1", connection.apiAddress)
        assertEquals("https://gateway.example.test/v1/models", connection.catalogEndpoint)
        assertEquals(AuthScheme.BEARER, connection.authScheme)
        assertEquals(setOf("https://gateway.example.test:443"), connection.approvedOrigins)
        assertEquals(listOf("model-a"), connection.commonModels)
        assertEquals(ReplyOutputMode.STANDARD, connection.replyOutputMode)
        val changed = decoded.copy(connections = listOf(connection.copy(replyOutputMode = ReplyOutputMode.READ_WRITE)))
        val encoded = JsonConnectionDataStore.encodeState(changed)
        assertEquals(changed, JsonConnectionDataStore.decodeState(encoded))
        assertEquals(decoded, JsonConnectionDataStore.decodeState(encoded.replace("READ_WRITE", "future-mode")))
    }

    @Test
    fun `common models preserve order and always include the selected model`() {
        val decoded = JsonConnectionDataStore.decodeState(
            """
            {
              "schemaVersion": 2,
              "connections": [{
                "id": "one",
                "name": "Chat",
                "templateId": "openai-responses",
                "protocol": "OPENAI_RESPONSES",
                "streamEndpoint": "https://gateway.example.test/v1/responses",
                "selectedModel": "model-c",
                "commonModels": ["model-b", " model-a ", "model-b", "", null, {}]
              }]
            }
            """.trimIndent(),
        )
        assertEquals(listOf("model-b", "model-a", "model-c"), decoded.connections.single().commonModels)
        assertEquals(decoded, JsonConnectionDataStore.decodeState(JsonConnectionDataStore.encodeState(decoded)))
    }

    @Test
    fun `data store persists versioned connection state`() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
            java.io.File(temporaryFolder.root, "connections.preferences_pb")
        }
        try {
            val store = JsonConnectionDataStore(dataStore, scope)
            val template = ConnectionTemplates.openAiChat
            val connection = StoredConnection(
                id = "one",
                name = "Chat",
                templateId = template.id,
                protocol = template.protocol,
                apiAddress = ConnectionEndpointResolver.displayAddress(template.protocol, template.streamEndpoint),
                streamEndpoint = template.streamEndpoint,
                catalogEndpoint = template.catalogEndpoint,
                authScheme = AuthScheme.BEARER,
                credentialRef = "credential_one",
                approvedOrigins = setOf("https://api.openai.com:443"),
                selectedModel = "chat-model",
                commonModels = listOf("model-b", "chat-model", "model-a"),
                modelTokenLimitOverrides = mapOf(
                    "chat-model" to ModelTokenLimits(contextTokens = 128_000, outputTokens = 16_384),
                ),
            )

            assertEquals(GatewayAppState(), store.state.first())
            store.update { it.copy(connections = listOf(connection), recentConnectionId = connection.id) }

            assertEquals(GatewayAppState(connections = listOf(connection), recentConnectionId = "one"), store.current())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a transient storage read error does not freeze the shared connection list`() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        try {
            val expected = GatewayAppState(recentConnectionId = "saved")
            val prefs = preferencesOf(stringPreferencesKey("gateway_state_json_v1") to JsonConnectionDataStore.encodeState(expected))
            var reads = 0
            val flaky = object : DataStore<Preferences> {
                override val data = kotlinx.coroutines.flow.flow {
                    if (++reads == 1) throw java.io.IOException("temporary read error")
                    emit(prefs)
                }
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(prefs)
            }
            val store = JsonConnectionDataStore(flaky, scope)
            assertEquals(expected, kotlinx.coroutines.withTimeout(5000) { store.state.first() })
            assertEquals(2, reads)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `malformed state falls back without hanging`() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
            java.io.File(temporaryFolder.root, "malformed.preferences_pb")
        }
        try {
            val key = stringPreferencesKey("gateway_state_json_v1")
            dataStore.edit { it[key] = "not-json" }
            val store = JsonConnectionDataStore(dataStore, scope)

            assertEquals(GatewayAppState(), store.state.first())
        } finally {
            scope.cancel()
        }
    }
}
