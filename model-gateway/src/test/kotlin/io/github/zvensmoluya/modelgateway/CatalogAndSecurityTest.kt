package io.github.zvensmoluya.modelgateway

import io.github.zvensmoluya.modelgateway.responses.ResponsesInputMessage
import io.github.zvensmoluya.modelgateway.responses.ResponsesRequest
import io.github.zvensmoluya.modelgateway.responses.ResponsesRole
import io.github.zvensmoluya.modelgateway.transport.GatewayTransport
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Response
import mockwebserver3.MockResponse
import okhttp3.Headers.Companion.headersOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class CatalogAndSecurityTest {
    @Test
    fun `catalog preserves opaque OpenAI and Anthropic model ids`() = runBlocking {
        HttpsTestServer().use { test ->
            test.server.enqueue(
                MockResponse(body = """{"models":[{"name":"models/compatible-a","displayName":"A"}]}"""),
            )
            test.server.enqueue(
                MockResponse(body = """{"data":[{"id":"tenant/models/claude-compatible","display_name":"Claude Compatible"}]}"""),
            )

            val gateway = test.gateway()
            val openAiCatalog = gateway.modelCatalog.list(
                test.target(
                    protocol = ModelProtocol.OPENAI_RESPONSES,
                    path = "/v1/responses",
                    catalogPath = "/v1/models",
                ),
            )
            val anthropicCatalog = gateway.modelCatalog.list(
                test.target(
                    protocol = ModelProtocol.ANTHROPIC_MESSAGES,
                    path = "/v1/messages",
                    authScheme = AuthScheme.X_API_KEY,
                    catalogPath = "/v1/models",
                ),
            )

            assertEquals(listOf("TavernPlayer"), test.server.takeRequest().headers.values("User-Agent"))
            assertEquals(listOf("models/compatible-a"), openAiCatalog.models.map { it.id })
            assertEquals("A", openAiCatalog.models.single().name)
            assertEquals(listOf("tenant/models/claude-compatible"), anthropicCatalog.models.map { it.id })
            assertEquals("Claude Compatible", anthropicCatalog.models.single().name)
        }
    }

    @Test
    fun `catalog rejects a successful response without a recognizable model list`() = runBlocking {
        HttpsTestServer().use { test ->
            test.server.enqueue(MockResponse(body = """{"result":"ok"}"""))

            assertFails<GatewayException.Protocol> {
                runBlocking {
                    test.gateway().modelCatalog.list(
                        test.target(
                            protocol = ModelProtocol.OPENAI_RESPONSES,
                            path = "/v1/responses",
                            catalogPath = "/v1/models",
                        ),
                    )
                }
            }
        }
        Unit
    }

    @Test
    fun `gemini catalog paginates normalizes ids and records only explicit capabilities`() = runBlocking {
        HttpsTestServer().use { test ->
            test.server.enqueue(
                MockResponse(
                    body = """{"models":[{"name":"models/gemini-a","displayName":"A","inputTokenLimit":100,"outputTokenLimit":20,"supportedGenerationMethods":["generateContent"]}],"nextPageToken":"next"}""",
                ),
            )
            test.server.enqueue(
                MockResponse(
                    body = """{"models":[{"name":"models/gemini-b","displayName":"B"}]}""",
                ),
            )

            val catalog = test.gateway().modelCatalog.list(
                test.target(
                    protocol = ModelProtocol.GEMINI_GENERATE_CONTENT,
                    path = "/v1beta/models/{model}:streamGenerateContent?alt=sse",
                    authScheme = AuthScheme.X_GOOG_API_KEY,
                    catalogPath = "/v1beta/models?pageSize=1000",
                ),
            )

            assertEquals(listOf("gemini-a", "gemini-b"), catalog.models.map { it.id })
            assertEquals(100L, catalog.models.first().inputTokenLimit)
            assertEquals(setOf("generateContent"), catalog.models.first().supportedOperations)
            assertTrue(catalog.models.last().supportedOperations.isEmpty())
            assertFalse(catalog.truncated)
            test.server.takeRequest()
            assertTrue(test.server.takeRequest().target.contains("pageToken=next"))
        }
    }

    @Test
    fun `all authentication schemes use only their controlled location`() = runBlocking {
        val cases = listOf(
            AuthScheme.BEARER to "Authorization",
            AuthScheme.X_API_KEY to "x-api-key",
            AuthScheme.X_GOOG_API_KEY to "x-goog-api-key",
            AuthScheme.QUERY_KEY to null,
            AuthScheme.NONE to null,
        )
        cases.forEach { (scheme, expectedHeader) ->
            HttpsTestServer().use { test ->
                test.enqueueSse("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n")
                val target = test.target(ModelProtocol.OPENAI_RESPONSES, "/responses", scheme)
                test.gateway().responses.stream(
                    target,
                    ResponsesRequest("model", listOf(ResponsesInputMessage(ResponsesRole.USER, "hi"))),
                ).toList()
                val request = test.server.takeRequest()
                when (scheme) {
                    AuthScheme.BEARER -> assertEquals("Bearer test-secret", request.headers[expectedHeader!!])
                    AuthScheme.X_API_KEY, AuthScheme.X_GOOG_API_KEY -> assertEquals("test-secret", request.headers[expectedHeader!!])
                    AuthScheme.QUERY_KEY -> assertEquals("test-secret", request.url.queryParameter("key"))
                    AuthScheme.NONE -> {
                        assertEquals(null, request.headers["Authorization"])
                        assertEquals(null, request.url.queryParameter("key"))
                    }
                }
            }
        }
        Unit
    }

    @Test
    fun `invalid user agent fails validation before a request`() {
        val target = ConnectionTarget(ModelProtocol.OPENAI_RESPONSES, "https://example.com/responses", authScheme = AuthScheme.NONE)
        listOf("Client\r\nNext: value", "Café", "   ").forEach { invalid ->
            assertFails<GatewayException.Configuration> { target.copy(userAgent = invalid).validate() }
        }
    }

    @Test
    fun `endpoint rules reject insecure or secret bearing urls and enforce placeholder`() {
        assertFails<GatewayException.Configuration> {
            EndpointRules.validate("http://example.com/v1/responses", ModelProtocol.OPENAI_RESPONSES)
        }
        assertFails<GatewayException.Configuration> {
            EndpointRules.validate("https://user:pass@example.com/v1/responses", ModelProtocol.OPENAI_RESPONSES)
        }
        assertFails<GatewayException.Configuration> {
            EndpointRules.validate("https://example.com/v1/responses?key=secret", ModelProtocol.OPENAI_RESPONSES)
        }
        assertFails<GatewayException.Configuration> {
            EndpointRules.validate("https://example.com/v1/responses#fragment", ModelProtocol.OPENAI_RESPONSES)
        }
        assertFails<GatewayException.Configuration> {
            EndpointRules.validate("https://example.com/v1/models/model:streamGenerateContent", ModelProtocol.GEMINI_GENERATE_CONTENT)
        }
        assertFails<GatewayException.Configuration> {
            EndpointRules.validate("https://example.com/v1/{model}", ModelProtocol.OPENAI_RESPONSES)
        }
        assertEquals(
            "gemini-test",
            EndpointRules.normalizeGeminiModelId(" models/gemini-test "),
        )
    }

    @Test
    fun `same origin redirect is followed but cross origin redirect is rejected`() = runBlocking {
        HttpsTestServer().use { first ->
            first.server.enqueue(
                MockResponse(
                    code = 307,
                    headers = headersOf("Location", first.server.url("/next").toString()),
                ),
            )
            first.enqueueSse("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n")
            first.gateway().responses.stream(
                first.target(ModelProtocol.OPENAI_RESPONSES, "/start").copy(userAgent = "Reader/1.0"),
                ResponsesRequest("model", listOf(ResponsesInputMessage(ResponsesRole.USER, "hi"))),
            ).toList()
            for (path in listOf("/start", "/next")) {
                val received = first.server.takeRequest()
                assertEquals(path, received.target)
                assertEquals(listOf("Reader/1.0"), received.headers.values("User-Agent"))
            }
        }

        HttpsTestServer().use { first ->
            HttpsTestServer().use { second ->
                first.server.enqueue(
                    MockResponse(
                        code = 307,
                        headers = headersOf("Location", second.server.url("/stolen").toString()),
                    ),
                )
                assertFails<GatewayException.Security> {
                    runBlocking {
                        first.gateway().responses.stream(
                            first.target(ModelProtocol.OPENAI_RESPONSES, "/start"),
                            ResponsesRequest("model", listOf(ResponsesInputMessage(ResponsesRole.USER, "hi"))),
                        ).toList()
                    }
                }
                assertEquals(0, second.server.requestCount)
            }
        }
    }

    @Test
    fun `malformed json and response size are typed protocol failures`() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse("data: not-json\n")
            assertFails<GatewayException.Protocol> {
                runBlocking {
                    test.gateway().responses.stream(
                        test.target(ModelProtocol.OPENAI_RESPONSES, "/responses"),
                        ResponsesRequest("model", listOf(ResponsesInputMessage(ResponsesRole.USER, "hi"))),
                    ).toList()
                }
            }
        }
        HttpsTestServer().use { test ->
            test.enqueueSse("data: {\"type\":\"${"x".repeat(200)}\"}\n")
            val transport = GatewayTransport(
                credentialResolver = CredentialResolver { SecretValue("secret") },
                client = test.client,
                maxResponseBytes = 64,
            )
            assertFails<GatewayException.ResponseTooLarge> {
                runBlocking {
                    transport.postSse(
                        target = test.target(ModelProtocol.OPENAI_RESPONSES, "/responses"),
                        url = test.server.url("/responses"),
                        jsonBody = "{}",
                    ).toList()
                }
            }
        }
        Unit
    }

    @Test
    fun `http authentication failure retains metadata and redacts echoed credential`() = runBlocking {
        HttpsTestServer().use { test ->
            test.server.enqueue(
                MockResponse(
                    code = 401,
                    headers = headersOf("x-request-id", "req_123"),
                    body = """{"error":{"message":"bad test-secret"}}""",
                ),
            )
            val error = assertFails<GatewayException.AuthenticationFailure> {
                runBlocking {
                    test.gateway().responses.stream(
                        test.target(ModelProtocol.OPENAI_RESPONSES, "/responses"),
                        ResponsesRequest("model", listOf(ResponsesInputMessage(ResponsesRole.USER, "hi"))),
                    ).toList()
                }
            }
            assertEquals(401, error.status)
            assertEquals("req_123", error.requestId)
            assertFalse(error.diagnostic.contains("test-secret"))
            assertTrue(error.diagnostic.contains("[redacted]"))
        }
    }

    @Test
    fun `cancelling while waiting for the first SSE frame closes the HTTP call`() = runBlocking {
        HttpsTestServer().use { test ->
            test.server.enqueue(
                MockResponse.Builder()
                    .addHeader("Content-Type", "text/event-stream")
                    .body("data: {\"type\":\"response.output_text.delta\",\"delta\":\"a\"}\n\n")
                    .bodyDelay(5, TimeUnit.SECONDS)
                    .build(),
            )
            val headers = CompletableDeferred<Unit>()
            val disconnected = CompletableDeferred<Unit>()
            val client = test.client.newBuilder().eventListener(object : EventListener() {
                override fun responseHeadersEnd(call: Call, response: Response) { headers.complete(Unit) }
                override fun canceled(call: Call) { disconnected.complete(Unit) }
            }).build()
            val gateway = ModelGateway(CredentialResolver { SecretValue("test") }, client)
            val job = async {
                gateway.responses.stream(
                    test.target(ModelProtocol.OPENAI_RESPONSES, "/responses"),
                    ResponsesRequest("model", listOf(ResponsesInputMessage(ResponsesRole.USER, "hi"))),
                ).toList()
            }
            withTimeout(5_000) { headers.await() }
            withTimeout(2_000) {
                job.cancelAndJoin()
                disconnected.await()
            }
            assertTrue(job.isCancelled)
        }
    }

    @Test
    fun `partial stream parse failure is never retried`() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse(
                """
                data: {"type":"response.output_text.delta","delta":"partial"}

                data: malformed

                """,
            )
            assertFails<GatewayException.Protocol> {
                runBlocking {
                    test.gateway().responses.stream(
                        test.target(ModelProtocol.OPENAI_RESPONSES, "/responses"),
                        ResponsesRequest("model", listOf(ResponsesInputMessage(ResponsesRole.USER, "hi"))),
                    ).toList()
                }
            }
            assertEquals(1, test.server.requestCount)
        }
    }

    @Test
    fun `read timeout is a typed network failure`() = runBlocking {
        HttpsTestServer().use { test ->
            test.server.enqueue(
                MockResponse.Builder()
                    .addHeader("Content-Type", "text/event-stream")
                    .body("data: {}\n\n")
                    .bodyDelay(5, TimeUnit.SECONDS)
                    .build(),
            )
            val shortClient = test.client.newBuilder().readTimeout(100, TimeUnit.MILLISECONDS).build()
            val gateway = ModelGateway(CredentialResolver { SecretValue("test-secret") }, shortClient)
            assertFails<GatewayException.Network> {
                runBlocking {
                    gateway.responses.stream(
                        test.target(ModelProtocol.OPENAI_RESPONSES, "/responses"),
                        ResponsesRequest("model", listOf(ResponsesInputMessage(ResponsesRole.USER, "hi"))),
                    ).toList()
                }
            }
        }
        Unit
    }
}

private inline fun <reified T : Throwable> assertFails(block: () -> Unit): T {
    val error = runCatching(block).exceptionOrNull()
    assertTrue("Expected ${T::class.simpleName}, got $error", error is T)
    return error as T
}
