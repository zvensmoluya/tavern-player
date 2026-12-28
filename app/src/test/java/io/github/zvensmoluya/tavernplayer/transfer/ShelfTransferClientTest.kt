package io.github.zvensmoluya.tavernplayer.transfer

import io.github.zvensmoluya.tavernplayer.conversation.MainDispatcherRule
import io.github.zvensmoluya.tavernplayer.presets.PresetRepository
import io.github.zvensmoluya.tavernplayer.presets.PresetViewModel
import java.security.MessageDigest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShelfTransferClientTest {
    @get:Rule val mainDispatcher = MainDispatcherRule()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `preset scanner refuses other resources before download`() = runTest {
        MockWebServer().use { server ->
            server.start()
            val client = ShelfTransferClient()
            for (kind in listOf("character", "worldbook")) {
                server.enqueue(MockResponse(body = manifest(server.url("/source").toString(), byteArrayOf(), kind)))
            }
            repeat(2) {
                val error = runCatching { client.receivePreset(server.url("/transfer").toString()) }.exceptionOrNull()
                assertEquals("请扫描 Tavern Shelf 中的预设二维码", error?.message)
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun `scanned preset activates only in the receiving library`() = runBlocking {
        val source = """{"chat_completion_source":"openai","main_prompt":"Hello","temperature":0.7}""".encodeToByteArray()
        MockWebServer().use { server ->
            server.start()
            for (playmate in listOf(false, true)) {
                val root = temporary.newFolder()
                val main = PresetRepository(root)
                val playmateLibrary = PresetRepository.playmate(root)
                val target = if (playmate) playmateLibrary else main
                val other = if (playmate) main else playmateLibrary
                val initial = other.captureActive()
                val model = PresetViewModel(target)
                server.enqueue(MockResponse(body = manifest(server.url("/source").toString(), source, "preset")))
                server.enqueue(MockResponse(body = source.decodeToString()))

                model.importPreset { ShelfTransferClient().receivePreset(server.url("/transfer").toString()) }
                withTimeout(5_000) { model.uiState.first { !it.busy } }

                assertEquals("lantern", target.captureActive().name)
                assertEquals(2, target.library.value.presets.size)
                assertEquals(initial, other.captureActive())
                assertEquals(1, other.library.value.presets.size)
            }
        }
    }

    @Test
    fun `receives manifest and verifies original source`() = runTest {
        val source = """{"spec":"chara_card_v2","data":{"name":"Lantern"}}""".encodeToByteArray()
        MockWebServer().use { server ->
            server.start()
            val sourceUrl = server.url("/v1/transfers/token/source")
            server.enqueue(MockResponse(body = manifest(sourceUrl.toString(), source, kind = "character")))
            server.enqueue(MockResponse(body = source.decodeToString()))

            val transfer = ShelfTransferClient().receive(server.url("/v1/transfers/token").toString())

            assertEquals("character", transfer.manifest.kind)
            assertEquals("lantern.json", transfer.manifest.filename)
            assertArrayEquals(source, transfer.sourceBytes)
            assertEquals("/v1/transfers/token", server.takeRequest().url.encodedPath)
            assertEquals("/v1/transfers/token/source", server.takeRequest().url.encodedPath)
        }
    }

    @Test
    fun `preserves preset subtype as descriptive metadata`() = runTest {
        val source = """{"name":"ChatML","input_sequence":"<user>"}""".encodeToByteArray()
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse(
                    body = manifest(
                        server.url("/v1/transfers/preset/source").toString(),
                        source,
                        kind = "preset",
                        subtype = "instruct",
                    ),
                ),
            )
            server.enqueue(MockResponse(body = source.decodeToString()))

            val transfer = ShelfTransferClient().receive(server.url("/v1/transfers/preset").toString())

            assertEquals("preset", transfer.manifest.kind)
            assertEquals("instruct", transfer.manifest.subtype)
        }
    }

    @Test
    fun `rejects a source whose digest differs from the manifest`() {
        assertThrows(ShelfTransferException::class.java) {
            runBlocking {
                MockWebServer().use { server ->
                    server.start()
                    val declared = "original".encodeToByteArray()
                    server.enqueue(
                        MockResponse(
                            body = manifest(server.url("/source").toString(), declared, kind = "worldbook"),
                        ),
                    )
                    server.enqueue(MockResponse(body = "changed"))
                    ShelfTransferClient().receive(server.url("/transfer").toString())
                }
            }
        }
    }

    private fun manifest(
        sourceUrl: String,
        source: ByteArray,
        kind: String,
        subtype: String? = null,
    ): String {
        val subtypeField = subtype?.let { "\"subtype\":\"$it\"," }.orEmpty()
        return """
            {
              "protocol":"tavern-shelf-transfer",
              "version":1,
              "kind":"$kind",
              $subtypeField
              "name":"Lantern",
              "filename":"lantern.json",
              "size":${source.size},
              "sha256":"${sha256(source)}",
              "mediaType":"application/json",
              "sourceUrl":"$sourceUrl",
              "expiresAt":"2026-09-02T12:10:00+08:00"
            }
        """.trimIndent()
    }

    private fun sha256(source: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(source)
        .joinToString("") { byte -> "%02x".format(byte) }
}
