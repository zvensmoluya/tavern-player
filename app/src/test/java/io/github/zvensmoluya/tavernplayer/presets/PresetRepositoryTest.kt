package io.github.zvensmoluya.tavernplayer.presets

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationParameter
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationSettings
import io.github.zvensmoluya.tavernplayer.content.PresetImporter
import java.io.File
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PresetRepositoryTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `playmate copies and imports have independent selection persistence and restore points`() = runTest {
        val root = temporary.newFolder("playmate")
        val io = StandardTestDispatcher(testScheduler)
        val main = PresetRepository(root, ioDispatcher = io)
        main.importPreset(presetJson(0.7), "Writer.json")
        val original = main.captureActive()
        val source = main.save(original.copy(prompts = original.prompts.map {
            if (it.identifier == "main") it.copy(content = "Updated") else it
        }))
        val mainLibrary = main.library.value
        val companion = PresetRepository.playmate(root, io)
        assertEquals(BuiltInPresets.playmate, companion.captureActive())
        assertEquals(4_096, companion.captureActive().generationSettings.maxOutputTokens)
        val first = companion.copyForPlaymate(source)
        val second = companion.copyForPlaymate(source)
        assertNotEquals(first.id, second.id)
        assertNotEquals(first.name, second.name)
        companion.save(second.withPromptSwitches(setOf("main", "chatHistory"), enabled = false))

        val reopened = PresetRepository.playmate(root, io)
        assertEquals(second.id, reopened.captureActive().id)
        assertFalse(reopened.captureActive().promptOrder.single { it.identifier == "main" }.enabled)
        assertTrue(reopened.captureActive().promptOrder.single { it.identifier == "chatHistory" }.enabled)
        val restored = reopened.initialVersion(second.id)
        assertEquals("Updated", restored.prompts.single { it.identifier == "main" }.content)
        assertTrue(restored.promptOrder.single { it.identifier == "main" }.enabled)
        assertTrue(reopened.get(first.id)!!.promptOrder.single { it.identifier == "main" }.enabled)
        reopened.importPreset(presetJson(0.9), "Other.json")
        assertEquals("Other", reopened.captureActive().name)
        reopened.delete(reopened.captureActive().id)
        assertEquals(BuiltInPresets.playmate.id, reopened.captureActive().id)
        val edited = reopened.save(reopened.captureActive().withPromptSwitches(setOf("main"), enabled = false))
        val reset = PresetRepository.playmate(root, io).initialVersion(edited.id)
        assertTrue(reset.promptOrder.single { it.identifier == "main" }.enabled)
        assertEquals(BuiltInPresets.playmate.prompts.first().content, reset.prompts.first().content)
        assertSame(mainLibrary, main.library.value)
        assertEquals(source.id, PresetRepository(root, ioDispatcher = io).captureActive().id)
        assertEquals(source.contentSha256, PresetRepository(root, ioDispatcher = io).captureActive().contentSha256)
    }

    @Test
    fun `world info slots stay out of ordinary switches and order only choices survive a helper edit`() = runTest {
        val root = temporary.newFolder("lore-order")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repository = PresetRepository(root, ioDispatcher = dispatcher)
        val bytes = """
            {"prompts":[{"identifier":"main","content":"Rule"},{"identifier":"worldInfoAfter"}],
             "prompt_order":[{"character_id":100001,"order":[
               {"identifier":"main","enabled":true},{"identifier":"worldInfoBefore","enabled":false},
               {"identifier":"worldInfoAfter","enabled":true}
             ]}]}
        """.trimIndent().encodeToByteArray()
        repository.importPreset(bytes, "Writer.json")
        val original = repository.captureActive()
        assertEquals(listOf("main"), original.quickPromptDefinitions().map { it.identifier })
        val view = original.browserItem().getValue("preset").jsonObject
        assertEquals(2, view.getValue("prompts").jsonArray.size)
        val edited = original.applyBrowserPatch(buildJsonObject {
            put("prompts", view.getValue("prompts"))
            put("prompts_unused", view.getValue("prompts_unused"))
        })
        repository.save(edited)
        val saved = PresetRepository(root, ioDispatcher = dispatcher).captureActive()
        assertEquals(original.promptOrder, saved.promptOrder)
        assertFalse(saved.promptOrder.single { it.identifier == "worldInfoBefore" }.enabled)
        assertFalse(saved.prompts.any { it.identifier == "worldInfoBefore" })
    }

    @Test
    fun `batch switches never move prompts or affect structural and conditional entries`() {
        val base = BuiltInPresets.playmate
        val preset = base.copy(prompts = base.prompts.map {
            if (it.identifier == "main") it.copy(raw = buildJsonObject {
                put("spreset_condition_enabled", true)
            }) else it
        })
        val updated = preset.withPromptSwitches(
            setOf("main", "nsfw", "jailbreak", "chatHistory", "worldInfoAfter", "missing"),
            enabled = false,
        )
        assertEquals(preset.promptOrder.map {
            if (it.identifier == "nsfw" || it.identifier == "jailbreak") it.copy(enabled = false) else it
        }, updated.promptOrder)
        assertEquals(preset.prompts, updated.prompts)
    }

    @Test
    fun `import deduplicates content allocates names and persists complete source`() = runTest {
        val root = temporary.newFolder("preset-import")
        var importedId = 0
        val repository = PresetRepository(
            filesDir = root,
            importer = PresetImporter { "import-${importedId++}" },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        val firstBytes = presetJson(temperature = 0.7, secret = "do-not-store")
        val secondBytes = presetJson(temperature = 0.8, secret = "another-secret")

        val first = repository.importPreset(firstBytes, "Writer.json") as PresetLibraryImportResult.Saved
        val duplicate = repository.importPreset(firstBytes, "Copy.json") as PresetLibraryImportResult.Saved
        val second = repository.importPreset(secondBytes, "writer.JSON") as PresetLibraryImportResult.Saved

        assertFalse(first.duplicate)
        assertTrue(duplicate.duplicate)
        assertEquals(first.preset.id, duplicate.preset.id)
        assertEquals("Writer", first.preset.name)
        assertEquals("writer (2)", second.preset.name)
        assertEquals(3, repository.library.value.presets.size)
        val persisted = File(root, "tavern/presets/library.json").readText()
        assertTrue(persisted.contains("do-not-store"))
        assertTrue(persisted.contains("another-secret"))
        assertTrue(persisted.contains("api.example.com"))

        val restored = PresetRepository(
            filesDir = root,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        val exported = restored.exportPreset(second.preset.id).decodeToString()
        assertTrue(exported.contains("another-secret"))
        assertTrue(exported.contains("api.example.com"))
    }

    @Test
    fun `activation reuses normalized assets and browser items until a preset changes`() = runTest {
        val repository = PresetRepository(temporary.newFolder("active-only"), ioDispatcher = StandardTestDispatcher(testScheduler))
        val copy = repository.saveAs(BuiltInPresets.default, "Copy")
        val before = repository.library.value
        val items = before.browserView.getValue("items")
        repository.activate(BuiltInPresets.DEFAULT_ID)
        val switched = repository.library.value
        assertSame(before.presets, switched.presets)
        assertSame(items, switched.browserView.getValue("items"))
        assertEquals(BuiltInPresets.DEFAULT_ID, switched.browserView.text("activeId"))
        assertEquals(before.version + 1, switched.browserView.getValue("version").jsonPrimitive.long)

        val command = buildJsonObject {
            put("version", switched.version)
            put("activeId", switched.activePresetId)
            put("operation", "load")
            put("id", copy.id)
        }
        repository.writeFromBrowser(command)
        assertSame(items, repository.library.value.browserView.getValue("items"))
        assertEquals(copy.id, repository.library.value.browserView.text("activeId"))
        assertTrue(runCatching { repository.writeFromBrowser(command) }.isFailure)
        repository.rename(copy.id, "Updated")
        val updated = repository.library.value.browserView.getValue("items")
        assertNotSame(items, updated)
        assertEquals("Updated", updated.jsonObject.getValue(copy.id).jsonObject.text("name"))
    }

    @Test
    fun `legacy library activates preserved SPreset rules without resurrecting deleted native rules`() = runTest {
        val root = temporary.newFolder("legacy-rules")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = PresetRepository(root, ioDispatcher = dispatcher)
        val old = repo.saveAs(BuiltInPresets.default, "Legacy")
        val deleted = repo.saveAs(BuiltInPresets.default, "Deleted")
        val manifest = File(root, "tavern/presets/library.json")
        val library = Json.parseToJsonElement(manifest.readText()).jsonObject
        val bindings = Json.parseToJsonElement("""{"RegexBinding":{"regexes":[{"id":"r"}]},"MacroNest":true}""")
        val legacy = JsonObject(library + ("presets" to JsonArray(library.getValue("presets").jsonArray.map { item ->
            val row = item.jsonObject
            val id = row.text("id")
            if (id != old.id && id != deleted.id) return@map row
            fun source(native: String) = JsonObject(row.getValue("source").jsonObject + ("extensions" to buildJsonObject {
                put("SPreset", bindings)
                put("regex_scripts", Json.parseToJsonElement(native))
            }))
            JsonObject(row + mapOf(
                "source" to source("[]"),
                "initialState" to buildJsonObject {
                    put("source", source(if (id == deleted.id) """[{"id":"original"}]""" else "[]"))
                },
            ))
        })))
        manifest.writeText(legacy.toString())
        val loaded = PresetRepository(root, ioDispatcher = dispatcher)
        val restored = requireNotNull(loaded.get(old.id))
        assertEquals("r", restored.regexScripts.single().id)
        assertTrue(restored.sPreset.macroNest)
        assertTrue(requireNotNull(loaded.get(deleted.id)).regexScripts.isEmpty())
        assertEquals("original", loaded.initialVersion(deleted.id).regexScripts.single().id)
        loaded.save(restored.copy(regexScripts = emptyList()))
        val restarted = PresetRepository(root, ioDispatcher = dispatcher)
        assertTrue(requireNotNull(restarted.get(old.id)).regexScripts.isEmpty())
        assertEquals("r", restarted.initialVersion(old.id).regexScripts.single().id)
    }

    @Test
    fun `legacy library uses compact selection until the next content revision supersedes it`() = runTest {
        val root = temporary.newFolder("legacy")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val original = PresetRepository(root, ioDispatcher = dispatcher)
        val first = original.saveAs(BuiltInPresets.default, "First")
        val manifest = File(root, "tavern/presets/library.json")
        val selection = File(root, "tavern/presets/selection.json")
        val legacy = JsonObject(Json.parseToJsonElement(manifest.readText()).jsonObject - "revision").toString()
        manifest.writeText(legacy)
        val repo = PresetRepository(root, ioDispatcher = dispatcher)
        assertEquals(first.id, repo.captureActive().id)
        repo.activate(BuiltInPresets.DEFAULT_ID)
        assertEquals(legacy, manifest.readText())
        assertTrue(selection.length() in 1L..256L)
        val restarted = PresetRepository(root, ioDispatcher = dispatcher)
        assertEquals(BuiltInPresets.DEFAULT_ID, restarted.captureActive().id)
        val next = restarted.saveAs(first, "Second")
        assertEquals(next.id, PresetRepository(root).captureActive().id)
        selection.writeText("{")
        assertEquals(next.id, PresetRepository(root).captureActive().id)
    }

    @Test
    fun `failed selection write cannot publish a switch`() = runTest {
        val root = temporary.newFolder("broken-selection")
        val repo = PresetRepository(root, ioDispatcher = StandardTestDispatcher(testScheduler))
        val copy = repo.saveAs(BuiltInPresets.default, "Copy")
        val old = repo.library.value
        val conflict = File(root, "tavern/presets/selection.json").apply { mkdirs() }
        File(conflict, "block").writeText("conflict")
        assertTrue(runCatching { repo.activate(BuiltInPresets.DEFAULT_ID) }.isFailure)
        assertSame(old, repo.library.value)
        assertEquals(copy.id, repo.activePreset.value.id)
        assertTrue(conflict.parentFile!!.listFiles()!!.none { it.extension == "tmp" })
    }

    @Test
    fun `active preset survives restart and deleting it atomically falls back to default`() = runTest {
        val root = temporary.newFolder("preset-active")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repository = PresetRepository(root, ioDispatcher = dispatcher)
        val imported = repository.importPreset(
            presetJson(temperature = 0.4),
            "Focused.json",
        ) as PresetLibraryImportResult.Saved

        repository.save(
            imported.preset.copy(
                generationSettings = imported.preset.generationSettings
                    .withEnabled(PresetGenerationParameter.TEMPERATURE, false),
            ),
        )
        repository.activate(imported.preset.id)
        val restored = PresetRepository(root, ioDispatcher = dispatcher)
        assertEquals(imported.preset.id, restored.library.value.activePresetId)
        assertEquals(imported.preset.id, restored.captureActive().id)
        assertFalse(
            restored.captureActive().generationSettings.isEnabled(PresetGenerationParameter.TEMPERATURE),
        )

        restored.delete(imported.preset.id)
        assertEquals(BuiltInPresets.DEFAULT_ID, restored.library.value.activePresetId)
        assertEquals(BuiltInPresets.DEFAULT_ID, restored.activePreset.value.id)
        val restartedAfterDelete = PresetRepository(root, ioDispatcher = dispatcher)
        assertEquals(BuiltInPresets.DEFAULT_ID, restartedAfterDelete.captureActive().id)
    }

    @Test
    fun `built in preset can be edited restored and saved as a new active branch`() = runTest {
        val root = temporary.newFolder("preset-copy")
        var copyId = 0
        val repository = PresetRepository(
            root,
            idFactory = { "copy-${copyId++}" },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        val editedDefault = repository.save(
            BuiltInPresets.default.copy(
                name = "Changed",
                generationSettings = PresetGenerationSettings(maxOutputTokens = 2_048, temperature = 0.6),
            ),
        )
        val directDelete = runCatching {
            repository.delete(BuiltInPresets.DEFAULT_ID)
        }.exceptionOrNull()
        assertTrue(editedDefault.builtIn)
        assertEquals("Changed", repository.activePreset.value.name)
        assertTrue(directDelete is BuiltInPresetMutationException)

        val restarted = PresetRepository(root, ioDispatcher = StandardTestDispatcher(testScheduler))
        assertEquals("Changed", restarted.get(BuiltInPresets.DEFAULT_ID)?.name)
        val restored = restarted.initialVersion(BuiltInPresets.DEFAULT_ID)
        assertEquals("Changed", restored.name)
        assertEquals(BuiltInPresets.default.generationSettings, restored.generationSettings)

        val branch = repository.saveAs(editedDefault, "My Default")
        assertFalse(branch.builtIn)
        assertNotEquals(BuiltInPresets.DEFAULT_ID, branch.id)
        assertEquals(branch.id, repository.library.value.activePresetId)
        assertEquals(2_048, branch.generationSettings.maxOutputTokens)
        repository.save(branch.copy(generationSettings = branch.generationSettings.copy(maxOutputTokens = 4_096)))
        assertEquals(2_048, repository.initialVersion(branch.id).generationSettings.maxOutputTokens)
        repository.save(restored)
        assertEquals(
            BuiltInPresets.default.generationSettings,
            PresetRepository(root, ioDispatcher = StandardTestDispatcher(testScheduler))
                .get(BuiltInPresets.DEFAULT_ID)?.generationSettings,
        )

        val conflict = runCatching { repository.saveAs(editedDefault, "MY DEFAULT") }.exceptionOrNull()
        assertTrue(conflict is PresetNameConflictException)
    }

    @Test fun `browser sees the effective reasoning setting when returning to model default`() {
        val off = BuiltInPresets.default.applyBrowserPatch(buildJsonObject {
            putJsonObject("settings") { put("reasoning_effort", "none") }
        })
        val follow = off.copy(generationSettings =
            off.generationSettings.withEnabled(PresetGenerationParameter.REASONING_EFFORT, false))
        fun effort(item: JsonObject) = item.getValue("preset").jsonObject.getValue("settings")
            .jsonObject.getValue("reasoning_effort").jsonPrimitive.content
        assertEquals("none", effort(off.browserItem()))
        assertEquals("auto", effort(follow.browserItem()))
    }

    @Test fun `browser preset changes persist without rewriting unrelated fields or the reset point`() = runTest {
        val root = temporary.newFolder("helper")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repository = PresetRepository(root, ioDispatcher = dispatcher)
        val raw = Json.parseToJsonElement(presetJson(0.7, "private-field").decodeToString()).jsonObject
        val extra = Json.parseToJsonElement("""
            {"regex_scripts":[{"id":"r","scriptName":"R","findRegex":"test","replaceString":"new",
              "placement":[2],"substituteRegex":2,"disabled":true,"unknown":"opaque"}],
             "tavern_helper":[["scripts",[{"type":"folder","id":"f","scripts":[
              {"type":"script","id":"s","name":"S","enabled":false,"content":"hiddenSource()"}]}]],["variables",{}]]}
        """)
        val source = JsonObject(raw + ("extensions" to extra))
        repository.importPreset(source.toString().encodeToByteArray(), "A.json")
        val original = repository.captureActive()
        val draft = repository.save(original.copy(generationSettings =
            original.generationSettings.withEnabled(PresetGenerationParameter.TEMPERATURE, false)))
        val view = repository.library.value.browserView
        assertFalse(view.toString().contains("private-field"))
        assertFalse(view.toString().contains("hiddenSource"))
        val preset = view.getValue("items").jsonObject.getValue(original.id).jsonObject.getValue("preset").jsonObject
        fun JsonElement.enabled(value: Boolean) = JsonObject(jsonObject + ("enabled" to JsonPrimitive(value)))
        val extensions = preset.getValue("extensions").jsonObject
        val patch = buildJsonObject {
            put("prompts", JsonArray(preset.getValue("prompts").jsonArray.map { it.enabled(false) }))
            put("prompts_unused", preset.getValue("prompts_unused"))
            put("regex_scripts", JsonArray(extensions.getValue("regex_scripts").jsonArray.map { it.enabled(true) }))
            val folder = extensions.getValue("tavern_helper").jsonObject.getValue("scripts").jsonArray.single().jsonObject
            val scripts = folder.getValue("scripts").jsonArray.map { it.enabled(true) }
            put("scripts", JsonArray(listOf(JsonObject(folder + ("scripts" to JsonArray(scripts))))))
            putJsonObject("variables") { put("flag", true) }
            putJsonObject("settings") { put("max_completion_tokens", 888) }
        }
        val command = buildJsonObject {
            put("operation", "replace")
            put("version", view.getValue("version"))
            put("activeId", original.id)
            put("id", original.id)
            put("patch", patch)
        }
        repository.writeFromBrowser(command)
        assertTrue(runCatching { repository.writeFromBrowser(command) }.isFailure)
        assertTrue(runCatching { repository.save(draft) }.isFailure)
        val reopened = PresetRepository(root, ioDispatcher = dispatcher)
        val saved = reopened.captureActive()
        assertTrue(saved.promptOrder.none { it.enabled })
        assertEquals(888, saved.generationSettings.maxOutputTokens)
        assertEquals(draft.generationSettings.disabledParameters, saved.generationSettings.disabledParameters)
        assertEquals(original.regexScripts.single().copy(disabled = false), saved.regexScripts.single())
        val program = io.github.zvensmoluya.tavernplayer.content.BrowserProgramReader.preset(saved.source)
        assertTrue(program.sources.single().enabled)
        assertEquals("hiddenSource()", program.sources.single().content)
        assertEquals(JsonPrimitive(true), program.variables["flag"])
        assertTrue(saved.source.toString().contains("private-field"))
        assertEquals(original.promptOrder, reopened.initialVersion(saved.id).promptOrder)
        assertTrue(original.promptOrder.all { it.enabled })
    }

    @Test fun `browser library operations keep selection global reject conflicts and protect the default`() = runTest {
        val root = temporary.newFolder("selection")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = PresetRepository(root, ioDispatcher = dispatcher)
        val fallback = repo.captureActive()
        suspend fun write(operation: String, id: String, name: String = "") = repo.writeFromBrowser(buildJsonObject {
            put("version", repo.library.value.version)
            put("activeId", repo.library.value.activePresetId)
            put("operation", operation)
            put("id", id)
            put("name", name)
            if (operation == "create") putJsonObject("patch") {
                val preset = fallback.browserItem().getValue("preset").jsonObject
                put("prompts", preset.getValue("prompts"))
                put("prompts_unused", preset.getValue("prompts_unused"))
            }
        })
        val id = write("create", "", "Test").text("id")
        assertEquals(fallback.id, repo.captureActive().id)
        assertTrue(runCatching { write("create", "", "test") }.isFailure)
        write("load", id)
        write("rename", id, "Renamed")
        assertEquals("Renamed", PresetRepository(root, ioDispatcher = dispatcher).captureActive().name)
        assertTrue(runCatching { write("delete", fallback.id) }.isFailure)
        write("delete", id)
        assertEquals(fallback.id, repo.captureActive().id)
        assertEquals(1, repo.library.value.presets.size)
    }

    private fun presetJson(temperature: Double, secret: String? = null): ByteArray = """
        {
          "temperature": $temperature,
          "openai_max_tokens": 512,
          "reverse_proxy": "https://api.example.com/v1",
          "proxy_password": ${secret?.let { "\"$it\"" } ?: "null"},
          "prompts": [
            {"identifier":"main","name":"Main","role":"system","content":"Reply naturally."},
            {"identifier":"chatHistory","name":"History","role":"system","marker":true}
          ],
          "prompt_order": [
            {"character_id":100001,"order":[
              {"identifier":"main","enabled":true},
              {"identifier":"chatHistory","enabled":true}
            ]}
          ]
        }
    """.trimIndent().encodeToByteArray()
}
