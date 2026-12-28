package io.github.zvensmoluya.tavernplayer.presets

import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationParameter
import io.github.zvensmoluya.tavernplayer.content.PresetPromptDefinition
import io.github.zvensmoluya.tavernplayer.content.planRemoval
import io.github.zvensmoluya.tavernplayer.conversation.MainDispatcherRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PresetViewModelTest {
    @get:Rule
    val mainDispatcher = MainDispatcherRule()

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `keep and clean distinguish conditional unused and protected entries`() {
        val base = BuiltInPresets.playmate
        val source = base.copy(
            prompts = base.prompts.map {
                when (it.identifier) {
                    "main" -> it.copy(raw = buildJsonObject { put("spreset_condition_enabled", true) })
                    "chatHistory" -> it.copy(marker = false)
                    else -> it
                }
            } + PresetPromptDefinition("unused") + PresetPromptDefinition("SPresetSettings"),
            promptOrder = base.promptOrder.map { if (it.identifier == "main") it.copy(enabled = false) else it },
        )
        val entries = source.batchEntries(regex = false)
        assertEquals(setOf("enhanceDefinitions"), RemovalMode.CLEAN.targets(entries, emptySet()))
        assertEquals(setOf("main", "nsfw", "jailbreak", "unused"), RemovalMode.KEEP.targets(entries, setOf("enhanceDefinitions")))
        assertTrue(RemovalMode.KEEP.targets(entries, emptySet()).isEmpty())
        assertEquals(EntryStatus.CONDITIONAL, entries.single { it.id == "main" }.status)
        assertEquals(EntryStatus.UNUSED, entries.single { it.id == "unused" }.status)
    }

    @Test
    fun `playmate deletion stays in draft and can undo discard save and restore`() = runTest {
        val root = temporary.newFolder("playmate-removal")
        val repo = PresetRepository.playmate(root, mainDispatcher.dispatcher)
        val vm = PresetViewModel(repo)
        val active = repo.captureActive()
        fun draft() = requireNotNull(vm.uiState.value.draft)
        fun removeMain() {
            val original = draft()
            vm.applyRemoval(original, original.planRemoval(promptIds = setOf("main")))
        }

        vm.openEditor(active.id)
        val stale = draft()
        val plan = stale.planRemoval(promptIds = setOf("main"))
        removeMain()
        assertFalse(draft().prompts.any { it.identifier == "main" })
        assertTrue(vm.uiState.value.dirty)
        assertEquals(active, repo.captureActive())
        vm.undoRemoval()
        assertEquals(active, draft())
        assertFalse(vm.uiState.value.dirty)
        vm.setPromptEnabled("nsfw", false)
        val edited = draft()
        vm.applyRemoval(stale, plan)
        assertEquals(edited, draft())
        removeMain()
        vm.undoRemoval()
        assertEquals(edited, draft())
        assertTrue(vm.uiState.value.dirty)

        removeMain()
        vm.cancelEditor()
        vm.openEditor(active.id)
        assertNull(vm.uiState.value.removalUndo)
        assertEquals(active, draft())
        removeMain()
        vm.save()
        assertNull(vm.uiState.value.removalUndo)
        assertFalse(PresetRepository.playmate(root).captureActive().prompts.any { it.identifier == "main" })
        assertEquals(BuiltInPresets.default, PresetRepository(root).captureActive())
        vm.restoreInitial()
        assertTrue(draft().prompts.any { it.identifier == "main" })
        assertFalse(repo.captureActive().prompts.any { it.identifier == "main" })
        vm.save()
        assertTrue(PresetRepository.playmate(root).captureActive().prompts.any { it.identifier == "main" })
    }

    @Test
    fun `low memory gives an actionable error and file length hints cannot truncate input`() {
        val error = OutOfMemoryError("Failed to allocate a 55813512 byte allocation")
        assertTrue(error.displayMessage().contains("内存不足"))
        assertFalse(error.displayMessage().contains("55813512"))
        val bytes = "中文预设".encodeToByteArray()
        for (hint in listOf(-1L, 1L, bytes.size.toLong(), 20L)) {
            assertTrue(bytes.contentEquals(readPresetBytes(bytes.inputStream(), hint)))
        }
        assertTrue(runCatching { readPresetBytes(bytes.inputStream(), Long.MAX_VALUE) }.isFailure)
    }

    @Test
    fun `quick switching keeps only the last pending tap including a switch back`() = runTest {
        val root = temporary.newFolder("quick-switch")
        val repository = PresetRepository(root, ioDispatcher = StandardTestDispatcher(testScheduler))
        val first = repository.saveAs(BuiltInPresets.default, "First")
        val second = repository.saveAs(BuiltInPresets.default, "Second")
        val viewModel = PresetViewModel(repository)
        val version = repository.library.value.version

        viewModel.activate(first.id)
        viewModel.activate(BuiltInPresets.DEFAULT_ID)
        viewModel.activate(second.id)
        assertEquals(second.id, viewModel.uiState.value.pendingActivationId)
        assertTrue(viewModel.uiState.value.busy)
        testScheduler.advanceUntilIdle()

        assertEquals(version + 2, repository.library.value.version)
        assertEquals(second.id, PresetRepository(root).captureActive().id)
        assertEquals(second.id, viewModel.uiState.value.activePresetId)
        assertNull(viewModel.uiState.value.pendingActivationId)
        assertNull(viewModel.uiState.value.message)
        assertNull(viewModel.uiState.value.draft)
        assertFalse(viewModel.uiState.value.busy)
    }

    @Test
    fun `failed switch can be retried independently of editing`() = runTest {
        val repository = PresetRepository(temporary.newFolder("switch-error"), ioDispatcher = StandardTestDispatcher(testScheduler))
        val copy = repository.saveAs(BuiltInPresets.default, "Copy")
        val viewModel = PresetViewModel(repository)

        viewModel.activate("missing")
        testScheduler.advanceUntilIdle()
        assertEquals(copy.id, viewModel.uiState.value.activePresetId)
        assertTrue(viewModel.uiState.value.activationError!!.contains("切换预设失败"))
        assertNull(viewModel.uiState.value.pendingActivationId)
        assertFalse(viewModel.uiState.value.busy)
        viewModel.clearActivationError()
        assertNull(viewModel.uiState.value.activationError)

        viewModel.activate(BuiltInPresets.DEFAULT_ID)
        viewModel.openEditor(copy.id)
        testScheduler.advanceUntilIdle()
        assertNull(viewModel.uiState.value.draft)
        assertEquals(BuiltInPresets.DEFAULT_ID, repository.captureActive().id)
    }

    @Test
    fun `editing renaming and restoring an inactive preset leave the selection unchanged`() = runTest {
        val root = temporary.newFolder("inactive")
        val repo = PresetRepository(root, ioDispatcher = mainDispatcher.dispatcher)
        val other = repo.saveAs(BuiltInPresets.default, "Other")
        val active = repo.activate(BuiltInPresets.DEFAULT_ID)
        val vm = PresetViewModel(repo)
        val version = repo.library.value.version

        vm.openEditor(other.id)
        assertEquals(other, vm.uiState.value.draft)
        assertEquals(active, vm.uiState.value.activePreset)
        vm.cancelEditor()
        assertEquals(version, repo.library.value.version)

        vm.openEditor(other.id)
        vm.updateDraft { it.copy(generationSettings = it.generationSettings.copy(maxOutputTokens = 3333)) }
        vm.saveAndClose()
        assertNull(vm.uiState.value.draft)
        assertEquals(3333, repo.get(other.id)?.generationSettings?.maxOutputTokens)
        assertEquals(active, repo.captureActive())
        vm.rename(other.id, active.name)
        assertTrue(vm.uiState.value.message!!.contains("名称已存在"))
        assertEquals(other.name, repo.get(other.id)?.name)
        vm.rename(other.id, "Renamed")
        vm.restorePreset(other.id)
        assertNull(vm.uiState.value.draft)
        val reopened = PresetRepository(root)
        assertEquals(active.id, reopened.captureActive().id)
        assertEquals("Renamed", reopened.get(other.id)?.name)
        assertEquals(other.generationSettings, reopened.get(other.id)?.generationSettings)

        vm.saveAs(requireNotNull(repo.get(other.id)), "New")
        assertEquals("New", vm.uiState.value.activePreset?.name)
        assertNull(vm.uiState.value.draft)
    }

    @Test
    fun `import waits for the source then enables new and duplicate presets in the list`() = runTest {
        val repo = PresetRepository(temporary.newFolder("import"), ioDispatcher = mainDispatcher.dispatcher)
        val vm = PresetViewModel(repo)
        val bytes = """{"main_prompt":"Sample"}""".encodeToByteArray()
        val source = CompletableDeferred<Pair<ByteArray, String>>()
        vm.importPreset { source.await() }
        assertTrue(vm.uiState.value.busy)
        vm.openEditor(BuiltInPresets.DEFAULT_ID)
        vm.importPreset { error("Already importing") }
        assertTrue(vm.uiState.value.busy)
        source.complete(bytes to "Sample.json")
        testScheduler.advanceUntilIdle()

        val imported = repo.captureActive()
        assertEquals("Sample", imported.name)
        assertEquals("已导入并启用 Sample", vm.uiState.value.message)
        assertFalse(vm.uiState.value.busy)
        assertNull(vm.uiState.value.draft)
        vm.clearMessage()
        assertNull(vm.uiState.value.message)
        vm.activate(BuiltInPresets.DEFAULT_ID)
        vm.importPreset { bytes to "Duplicate.json" }
        assertEquals(imported.id, vm.uiState.value.activePresetId)
        assertEquals(2, vm.uiState.value.presets.size)
        assertEquals("预设已存在，已启用 Sample", vm.uiState.value.message)
        assertNull(vm.uiState.value.draft)
        vm.importPreset { error("无法读取文件") }
        assertEquals("无法读取文件", vm.uiState.value.message)
        assertFalse(vm.uiState.value.busy)
        vm.importPreset { throw CancellationException() }
        assertFalse(vm.uiState.value.busy)
        assertNull(vm.uiState.value.message)
        assertEquals(imported.id, vm.uiState.value.activePresetId)
    }

    @Test
    fun `playmate copy enables an independent preset without opening the editor`() = runTest {
        val root = temporary.newFolder("playmate-copy")
        val main = PresetRepository(root, ioDispatcher = mainDispatcher.dispatcher)
        val original = main.saveAs(BuiltInPresets.default, "Source")
        val vm = PresetViewModel(PresetRepository.playmate(root, mainDispatcher.dispatcher))
        vm.copyForPlaymate(original)
        assertNull(vm.uiState.value.draft)
        assertEquals("已复制并启用 Source", vm.uiState.value.message)
        val copy = PresetRepository.playmate(root).captureActive()
        assertEquals(copy.id, vm.uiState.value.activePresetId)
        assertNotEquals(original.id, copy.id)
        assertEquals(original.id, PresetRepository(root).captureActive().id)
    }

    @Test
    fun `active editing is local until save and stable switches do not rewrite order`() = runTest {
        val repository = PresetRepository(
            filesDir = temporary.newFolder("preset-view-model"),
            idFactory = { "copy" },
            ioDispatcher = mainDispatcher.dispatcher,
        )
        val viewModel = PresetViewModel(repository)

        viewModel.openEditor(BuiltInPresets.DEFAULT_ID)
        val active = viewModel.uiState.value.draft!!
        val originalOrder = active.promptOrder.map { it.identifier }

        viewModel.updateDraft { it.copy(name = "Unsaved") }
        assertEquals("Unsaved", viewModel.uiState.value.draft?.name)
        assertEquals(active.name, repository.get(active.id)?.name)
        viewModel.setPromptEnabled(originalOrder.first(), false)
        viewModel.setPromptEnabled("not-in-order", true)
        assertEquals(originalOrder, viewModel.uiState.value.draft?.promptOrder?.map { it.identifier })

        viewModel.cancelEditor()
        assertNull(viewModel.uiState.value.draft)
        viewModel.openEditor(active.id)
        assertEquals(active.name, viewModel.uiState.value.draft?.name)

        viewModel.updateDraft {
            it.copy(
                name = "Saved",
                generationSettings = it.generationSettings.copy(maxOutputTokens = 2_048),
            )
        }
        viewModel.setGenerationParameterEnabled(PresetGenerationParameter.OUTPUT_LIMIT, false)
        viewModel.save()

        assertEquals("Saved", repository.get(active.id)?.name)
        assertEquals(2_048, repository.get(active.id)?.generationSettings?.maxOutputTokens)
        assertFalse(
            repository.get(active.id)?.generationSettings
                ?.isEnabled(PresetGenerationParameter.OUTPUT_LIMIT) == true,
        )
        assertFalse(viewModel.uiState.value.dirty)

        viewModel.restoreInitial()
        assertEquals("Saved", viewModel.uiState.value.draft?.name)
        assertEquals(
            BuiltInPresets.default.promptOrder.map { it.identifier to it.enabled },
            viewModel.uiState.value.draft?.promptOrder?.map { it.identifier to it.enabled },
        )
        assertTrue(viewModel.uiState.value.dirty)

        viewModel.updateDraft {
            it.copy(generationSettings = it.generationSettings.copy(maxOutputTokens = 3_333))
        }
        viewModel.saveAs("Experiment")
        assertEquals("Experiment", viewModel.uiState.value.draft?.name)
        assertEquals(viewModel.uiState.value.draft?.id, repository.library.value.activePresetId)
        assertEquals(3_333, repository.activePreset.value.generationSettings.maxOutputTokens)
        assertEquals(3_333, repository.initialVersion(repository.activePreset.value.id).generationSettings.maxOutputTokens)
        assertFalse(viewModel.uiState.value.draft?.builtIn == true)
    }
}
