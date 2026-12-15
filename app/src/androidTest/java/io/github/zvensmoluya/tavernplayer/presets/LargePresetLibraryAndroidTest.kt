package io.github.zvensmoluya.tavernplayer.presets

import android.system.Os
import android.util.JsonReader
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import io.github.zvensmoluya.tavernplayer.content.PresetExporter
import io.github.zvensmoluya.tavernplayer.content.PresetInitialState
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LargePresetLibraryAndroidTest {
    @Test
    fun legacyLibrarySurvivesRepeatedSwitchesAndANewImport() = runBlocking {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = Files.createTempDirectory(cache.toPath(), "preset-stress-").toFile()
        try {
            val directory = root.resolve("tavern/presets").apply { mkdirs() }
            val manifest = directory.resolve("library.json")
            val selection = directory.resolve("selection.json")
            writeLegacyLibrary(manifest)
            val before = Os.stat(manifest.absolutePath)
            Log.i("PresetStress", "libraryBytes=${before.st_size}, heapMiB=${Runtime.getRuntime().maxMemory() / MIB}")
            assertTrue(before.st_size in 55 * MIB..65 * MIB)

            val repository = PresetRepository(root)
            assertEquals(COUNT + 1, repository.library.value.presets.size)
            assertEquals("large-0", repository.activePreset.value.id)
            val items = repository.library.value.browserView.getValue("items")
            repeat(20) { index ->
                val id = "large-${index + 1}"
                repository.activate(id)
                assertEquals(id, repository.activePreset.value.id)
                assertSame(items, repository.library.value.browserView.getValue("items"))
                assertEquals(before.st_ino, Os.stat(manifest.absolutePath).st_ino)
                assertEquals(before.st_size, manifest.length())
                assertTrue(selection.length() in 1L..512L)
                val saved = Json.parseToJsonElement(selection.readText()).jsonObject
                assertEquals(id, saved.getValue("activePresetId").jsonPrimitive.content)
            }

            val small = """{"main_prompt":"Small import."}""".encodeToByteArray()
            val result = repository.importPreset(small, "small.json") as PresetLibraryImportResult.Saved
            assertFalse(result.duplicate)
            assertEquals(result.preset.id, repository.activePreset.value.id)
            assertEquals(COUNT + 2, repository.library.value.presets.size)
            verifySavedLibrary(manifest, result.preset.id)
        } finally {
            root.deleteRecursively()
        }
    }

    // Schema 3 before selection.json had no revision. Each prompt appears in the definition,
    // the exported source and the reset point. Keep only one encoded asset in memory at a time.
    private fun writeLegacyLibrary(file: File) {
        val body = "雨落在窗沿。".repeat(18_000)
        val json = Json { encodeDefaults = true }
        file.bufferedWriter().use { writer ->
            writer.write("""{"schemaVersion":3,"activePresetId":"large-0","presets":[""")
            writer.write(json.encodeToString(BuiltInPresets.default))
            repeat(COUNT) { index ->
                val draft = BuiltInPresets.default.copy(
                    id = "large-$index", name = "Sample $index", builtIn = false,
                    prompts = BuiltInPresets.default.prompts.map {
                        if (it.identifier == "main") it.copy(content = "$index $body") else it
                    },
                )
                val source = PresetExporter.exportToJson(draft)
                val hash = PresetExporter.fingerprint(draft)
                val asset = draft.copy(source = source, initialState = PresetInitialState(source),
                    sourceSha256 = hash, contentSha256 = hash)
                writer.write(",")
                writer.write(json.encodeToString(asset))
            }
            writer.write("]}")
        }
    }

    // Read through the entire replacement without retaining a second decoded library.
    private fun verifySavedLibrary(file: File, activeId: String) {
        var revision = ""
        var active = ""
        val ids = mutableSetOf<String>()
        JsonReader(file.bufferedReader()).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) when (reader.nextName()) {
                "revision" -> revision = reader.nextString()
                "activePresetId" -> active = reader.nextString()
                "presets" -> {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            if (reader.nextName() == "id") ids.add(reader.nextString()) else reader.skipValue()
                        }
                        reader.endObject()
                    }
                    reader.endArray()
                }
                else -> reader.skipValue()
            }
            reader.endObject()
        }
        assertTrue(revision.isNotBlank())
        assertEquals(activeId, active)
        assertEquals((0 until COUNT).map { "large-$it" }.toSet() + BuiltInPresets.DEFAULT_ID + activeId, ids)
    }

    private companion object {
        const val COUNT = 64
        const val MIB = 1024L * 1024
    }
}
