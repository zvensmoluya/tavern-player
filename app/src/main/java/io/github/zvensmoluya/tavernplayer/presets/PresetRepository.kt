package io.github.zvensmoluya.tavernplayer.presets

import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import io.github.zvensmoluya.tavernplayer.content.CompatibilityDiagnostic
import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.content.PresetExporter
import io.github.zvensmoluya.tavernplayer.content.PresetImportResult
import io.github.zvensmoluya.tavernplayer.content.PresetImporter
import io.github.zvensmoluya.tavernplayer.content.PresetInitialState
import io.github.zvensmoluya.tavernplayer.content.currentCompatibilityDiagnostics
import io.github.zvensmoluya.tavernplayer.storage.AtomicFileStore
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

@Serializable
private data class PresetLibraryManifest(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val revision: String? = null,
    val activePresetId: String = BuiltInPresets.DEFAULT_ID,
    val presets: List<PresetAsset> = emptyList(),
)

// A new manifest atomically invalidates any selection made against the previous one.
// Existing libraries have no revision until their first content change.
@Serializable
private data class PresetSelection(val revision: String?, val activePresetId: String)

class PresetLibraryState internal constructor(
    val presets: List<PresetAsset>,
    val activePresetId: String,
    val version: Long = 0,
    private val browserItems: Lazy<JsonObject> = lazy {
        buildJsonObject { presets.forEach { put(it.id, it.browserItem()) } }
    },
) {
    // Active-only changes keep both the normalized assets and the helper's immutable views.
    internal fun withActive(id: String) = PresetLibraryState(presets, id, version + 1, browserItems)

    internal val browserView by lazy {
        buildJsonObject {
            put("version", version)
            put("activeId", activePresetId)
            put("items", browserItems.value)
        }
    }

    val activePreset: PresetAsset
        get() = presets.firstOrNull { it.id == activePresetId } ?: presets.first { it.builtIn }
}

interface ActivePresetSource {
    val activePreset: StateFlow<PresetAsset>

    /** A deep immutable capture for one conversation or generation transaction. */
    fun captureActive(): PresetAsset = activePreset.value.snapshot()
}

sealed interface PresetLibraryImportResult {
    val diagnostics: List<CompatibilityDiagnostic>

    data class Saved(
        val preset: PresetAsset,
        val duplicate: Boolean,
        override val diagnostics: List<CompatibilityDiagnostic>,
    ) : PresetLibraryImportResult

    data class Rejected(
        override val diagnostics: List<CompatibilityDiagnostic>,
    ) : PresetLibraryImportResult
}

sealed class PresetRepositoryException(message: String) : IllegalArgumentException(message)

class PresetNotFoundException(id: String) : PresetRepositoryException("预设不存在：$id")

class BuiltInPresetMutationException : PresetRepositoryException("内置预设不能删除")

class PresetNameConflictException(name: String) : PresetRepositoryException("预设名称已存在：$name")

class InvalidPresetNameException : PresetRepositoryException("预设名称不能为空")

/**
 * The manifest holds the complete assets and the active ID at the last content change.
 * Only a selection made against that revision can override it. Imported connection fields
 * and extensions remain inert data unless a separate supported runtime explicitly consumes them.
 */
@OptIn(ExperimentalSerializationApi::class)
class PresetRepository private constructor(
    private val root: File,
    private val builtIn: PresetAsset,
    private val importer: PresetImporter = PresetImporter(),
    private val idFactory: () -> String = { UUID.randomUUID().toString() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ActivePresetSource {
    constructor(
        filesDir: File,
        importer: PresetImporter = PresetImporter(),
        idFactory: () -> String = { UUID.randomUUID().toString() },
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(File(filesDir, "tavern/presets"), BuiltInPresets.default, importer, idFactory, ioDispatcher)

    private val manifestFile = File(root, MANIFEST_FILE)
    private val selectionFile = File(root, "selection.json")
    private var manifestRevision: String? = null
    private val mutex = Mutex()
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private val _library = MutableStateFlow(run {
        root.mkdirs()
        AtomicFileStore.cleanupTemporaryFiles(root)
        loadState()
    })
    val library: StateFlow<PresetLibraryState> = _library.asStateFlow()
    private val _activeChanges = MutableStateFlow(0)
    internal val activeChanges = _activeChanges.asStateFlow()
    private val _activePreset = MutableStateFlow(_library.value.activePreset)
    override val activePreset: StateFlow<PresetAsset> = _activePreset.asStateFlow()
    override fun captureActive(): PresetAsset = _library.value.activePreset.snapshot()

    fun get(presetId: String): PresetAsset? =
        _library.value.presets.firstOrNull { it.id == presetId }?.snapshot()

    // Register intent before dispatching IO. Several sessions may write concurrently,
    // and a sequence of native taps must stay pending across the intermediate saves.
    internal suspend fun <T> changingActive(block: suspend () -> T): T {
        _activeChanges.update { it + 1 }
        try {
            return block()
        } finally {
            _activeChanges.update { it - 1 }
        }
    }

    private suspend fun <T> write(affectsActive: Boolean = true, block: suspend () -> T): T =
        if (affectsActive) changingActive { withContext(ioDispatcher) { block() } }
        else withContext(ioDispatcher) { block() }

    suspend fun importPreset(sourceBytes: ByteArray, sourceName: String): PresetLibraryImportResult =
        write {
            mutex.withLock {
                when (val result = importer.import(sourceBytes, sourceName)) {
                    is PresetImportResult.Rejected -> PresetLibraryImportResult.Rejected(result.diagnostics)
                    is PresetImportResult.Ready -> {
                        val duplicate = _library.value.presets.firstOrNull {
                            it.sourceSha256 == result.preset.sourceSha256 ||
                                it.contentSha256 == result.preset.contentSha256
                        }
                        if (duplicate != null) {
                            if (_library.value.activePresetId != duplicate.id) {
                                persistSelection(duplicate.id)
                            }
                            PresetLibraryImportResult.Saved(
                                preset = duplicate.snapshot(),
                                duplicate = true,
                                diagnostics = result.diagnostics,
                            )
                        } else {
                            val users = _library.value.presets
                            val name = allocateName(result.preset.name, _library.value.presets)
                            val preset = normalize(
                                result.preset.copy(
                                    id = uniqueId(result.preset.id),
                                    name = name,
                                    builtIn = false,
                                ),
                            )
                            persistAndPublish(users + preset, preset.id)
                            PresetLibraryImportResult.Saved(
                                preset = preset.snapshot(),
                                duplicate = false,
                                diagnostics = result.diagnostics,
                            )
                        }
                    }
                }
            }
        }

    suspend fun activate(presetId: String): PresetAsset = write {
        mutex.withLock {
            val preset = findRequired(presetId)
            if (_library.value.activePresetId != presetId) {
                persistSelection(presetId)
            }
            preset.snapshot()
        }
    }

    suspend fun save(preset: PresetAsset): PresetAsset = updatePreset(preset.id) { preset }

    suspend fun rename(presetId: String, name: String): PresetAsset =
        updatePreset(presetId) { it.copy(name = name) }

    internal suspend fun restorePreset(presetId: String): PresetAsset =
        updatePreset(presetId) { initialVersion(it) }

    private suspend fun updatePreset(
        presetId: String,
        edit: (PresetAsset) -> PresetAsset,
    ): PresetAsset = write(presetId == library.value.activePresetId) {
        mutex.withLock {
            val existing = findRequired(presetId)
            val preset = edit(existing)
            require(existing.contentSha256 == preset.contentSha256) { "预设已被修改，请重新打开或另存为" }
            val name = preset.name.trim().takeIf(String::isNotEmpty) ?: throw InvalidPresetNameException()
            if (hasNameConflict(name, excludingId = preset.id)) throw PresetNameConflictException(name)
            val saved = normalize(
                preset.copy(
                    id = existing.id,
                    sourceSha256 = existing.sourceSha256,
                    name = name,
                    initialState = existing.initialState,
                    builtIn = existing.builtIn,
                ),
            )
            val stored = _library.value.presets.map { current -> if (current.id == saved.id) saved else current }
            persistAndPublish(stored, _library.value.activePresetId)
            saved.snapshot()
        }
    }

    suspend fun saveAs(preset: PresetAsset, requestedName: String): PresetAsset = write {
        mutex.withLock {
            findRequired(preset.id)
            val requested = requestedName.trim().takeIf(String::isNotEmpty) ?: throw InvalidPresetNameException()
            if (hasNameConflict(requested)) throw PresetNameConflictException(requested)
            copyAndActivate(preset, requested)
        }
    }

    // The current source becomes the copy's reset point, independently of the original preset.
    // A second copy intentionally remains distinct even when the source JSON hasn't changed.
    internal suspend fun copyForPlaymate(preset: PresetAsset): PresetAsset = write {
        check(builtIn.id == BuiltInPresets.playmate.id)
        mutex.withLock {
            copyAndActivate(preset, allocateName(preset.name, _library.value.presets))
        }
    }

    private fun copyAndActivate(preset: PresetAsset, name: String): PresetAsset {
        val current = PresetExporter.withCurrentSource(preset)
        val source = current.source
        val fingerprint = PresetExporter.fingerprint(source)
        val copied = current.snapshot().copy(
            id = uniqueId(),
            sourceSha256 = fingerprint,
            contentSha256 = fingerprint,
            name = name,
            initialState = PresetInitialState(source),
            builtIn = false,
        )
        persistAndPublish(_library.value.presets + copied, copied.id)
        return copied.snapshot()
    }

    fun initialVersion(presetId: String): PresetAsset = initialVersion(findRequired(presetId))

    private fun initialVersion(existing: PresetAsset): PresetAsset {
        val initial = existing.initialState ?: PresetInitialState(existing.source)
        val restored = when (val result = importer.import(initial.source, "${existing.name}.json", existing.sourceSha256)) {
            is PresetImportResult.Ready -> result.preset
            is PresetImportResult.Rejected -> error(result.diagnostics.firstOrNull()?.message ?: "无法恢复预设的初始设置")
        }
        return restored.copy(
            id = existing.id,
            sourceSha256 = existing.sourceSha256,
            contentSha256 = existing.contentSha256,
            name = existing.name,
            source = initial.source,
            initialState = initial,
            builtIn = existing.builtIn,
        ).snapshot()
    }

    suspend fun delete(presetId: String): PresetAsset = write(presetId == library.value.activePresetId) {
        mutex.withLock {
            val preset = findRequired(presetId)
            if (preset.builtIn) throw BuiltInPresetMutationException()
            val users = _library.value.presets.filterNot { it.id == presetId }
            val nextActive = if (_library.value.activePresetId == presetId) {
                builtIn.id
            } else {
                _library.value.activePresetId
            }
            persistAndPublish(users, nextActive)
            preset.snapshot()
        }
    }

    /** Compare and commit under the same lock as import, the editor and native activation. */
    internal suspend fun writeFromBrowser(args: JsonObject): JsonObject = write(
        affectsActive = args.text("operation") == "load" || args["id"] == args["activeId"],
    ) {
        mutex.withLock {
            val before = _library.value
            require(args.getValue("version").jsonPrimitive.long == before.version &&
                args.text("activeId") == before.activePresetId) { "预设库已更新，请重新读取预设" }
            val operation = args.text("operation")
            val target = if (operation == "create") null else findRequired(args.text("id"))
            val id = target?.id ?: uniqueId()
            var active = before.activePresetId
            var presets = before.presets
            when (operation) {
                "load" -> active = id
                "delete" -> {
                    if (requireNotNull(target).builtIn) throw BuiltInPresetMutationException()
                    presets = presets.filterNot { it.id == id }
                    if (active == id) active = builtIn.id
                }
                "rename", "create", "replace" -> {
                    val name = if (operation == "replace") requireNotNull(target).name else args.text("name").trim()
                    if (name.isEmpty() || name == "in_use") throw InvalidPresetNameException()
                    if (hasNameConflict(name, excludingId = id)) throw PresetNameConflictException(name)
                    val saved = when (operation) {
                        "rename" -> requireNotNull(target).copy(name = name)
                        "replace" -> requireNotNull(target).applyBrowserPatch(args.getValue("patch").jsonObject)
                        else -> {
                            val base = args["sourceId"]?.let { findRequired(args.text("sourceId")).copy(
                                id = id, name = name, initialState = null, builtIn = false,
                            ) } ?: PresetAsset(id, "", "", name, emptyList(), emptyList())
                            val created = base.applyBrowserPatch(args.getValue("patch").jsonObject)
                            require(created.promptOrder.isNotEmpty()) { "预设需要有效的提示词顺序" }
                            created
                        }
                    }
                    val normalized = normalize(saved).let { if (target == null) it.copy(sourceSha256 = it.contentSha256) else it }
                    presets = if (target == null) presets + normalized else presets.map { if (it.id == id) normalized else it }
                }
                else -> error("未知的预设操作")
            }
            if (operation == "load") persistSelection(active)
            else persistAndPublish(presets, active)
            val after = _library.value
            buildJsonObject {
                put("id", id)
                put("activeId", after.activePresetId)
                put("version", after.version)
                if (operation != "load" && operation != "delete") {
                    put("item", after.browserView.getValue("items").jsonObject.getValue(id))
                }
            }
        }
    }

    fun exportPreset(presetId: String): ByteArray = PresetExporter.export(findRequiredSnapshot(presetId))

    private fun findRequiredSnapshot(presetId: String): PresetAsset =
        get(presetId) ?: throw PresetNotFoundException(presetId)

    private fun findRequired(presetId: String): PresetAsset =
        _library.value.presets.firstOrNull { it.id == presetId } ?: throw PresetNotFoundException(presetId)

    private fun hasNameConflict(name: String, excludingId: String? = null): Boolean {
        val key = name.nameKey()
        return _library.value.presets.any { it.id != excludingId && it.name.nameKey() == key }
    }

    private fun allocateName(requested: String, existing: List<PresetAsset>): String {
        val base = requested.trim().ifBlank { "未命名预设" }
        val keys = existing.mapTo(mutableSetOf()) { it.name.nameKey() }
        if (base.nameKey() !in keys) return base
        var suffix = 2
        while ("$base ($suffix)".nameKey() in keys) suffix += 1
        return "$base ($suffix)"
    }

    private fun uniqueId(preferred: String? = null): String {
        val existing = _library.value.presets.mapTo(mutableSetOf(), PresetAsset::id)
        preferred?.takeIf { it.isNotBlank() && it !in existing }?.let { return it }
        repeat(MAX_ID_ATTEMPTS) {
            idFactory().takeIf { it.isNotBlank() && it !in existing }?.let { return it }
        }
        error("无法生成唯一 Preset ID")
    }

    private fun persistSelection(id: String) {
        val state = _library.value.withActive(id)
        val selection = PresetSelection(manifestRevision, id)
        AtomicFileStore.writeUtf8(selectionFile, json.encodeToString(selection))
        publish(state)
    }

    private fun persistAndPublish(presets: List<PresetAsset>, requestedActiveId: String) {
        val state = libraryState(presets, requestedActiveId, _library.value.version + 1)
        val manifest = PresetLibraryManifest(
            revision = UUID.randomUUID().toString(),
            activePresetId = state.activePresetId,
            presets = state.presets,
        )
        AtomicFileStore.write(manifestFile) { json.encodeToStream(manifest, it) }
        manifestRevision = manifest.revision
        publish(state)
    }

    private fun publish(state: PresetLibraryState) {
        _library.value = state
        _activePreset.value = state.activePreset
    }

    private inline fun <reified T> readJson(file: File): T? {
        if (!file.isFile) return null
        return try {
            file.inputStream().buffered().use { json.decodeFromStream<T>(it) }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private fun loadState(): PresetLibraryState {
        val manifest = readJson<PresetLibraryManifest>(manifestFile)
        manifestRevision = manifest?.revision
        val presets = normalizeLoaded(manifest?.presets.orEmpty())
        val selection = readJson<PresetSelection>(selectionFile)
        val active = selection?.takeIf { choice ->
            choice.revision == manifestRevision && presets.any { it.id == choice.activePresetId }
        }?.activePresetId ?: manifest?.activePresetId
        return libraryState(presets, active, version = 0)
    }

    private fun libraryState(presets: List<PresetAsset>, requestedActiveId: String?, version: Long): PresetLibraryState {
        val activeId = requestedActiveId?.takeIf { id -> presets.any { it.id == id } } ?: builtIn.id
        return PresetLibraryState(
            presets = listOf(presets.first { it.id == builtIn.id }) +
                presets.filter { it.id != builtIn.id }.sortedWith(PRESET_ORDER),
            activePresetId = activeId,
            version = version,
        )
    }

    private fun normalizeLoaded(presets: List<PresetAsset>): List<PresetAsset> {
        val accepted = mutableListOf<PresetAsset>()
        val ids = mutableSetOf<String>()
        val persistedBuiltIn = presets.firstOrNull { it.id == builtIn.id }
        accepted += persistedBuiltIn?.copy(
            sourceSha256 = builtIn.sourceSha256,
            initialState = builtIn.initialState,
            builtIn = true,
        )?.let(::normalize) ?: builtIn
        ids += builtIn.id
        presets.forEach { candidate ->
            if (candidate.id.isBlank() || !ids.add(candidate.id)) return@forEach
            val named = candidate.copy(
                name = allocateName(candidate.name, accepted),
                builtIn = false,
            )
            accepted += normalize(importer.restoreLegacyRegex(named))
        }
        return accepted
    }

    private fun normalize(preset: PresetAsset): PresetAsset {
        val current = PresetExporter.withCurrentSource(preset)
        return current.copy(
            diagnostics = current.currentCompatibilityDiagnostics(),
            initialState = preset.initialState ?: PresetInitialState(current.source),
            contentSha256 = PresetExporter.fingerprint(current.source),
        )
    }

    companion object {
        private const val MANIFEST_FILE = "library.json"
        private const val MAX_ID_ATTEMPTS = 100

        fun playmate(filesDir: File, ioDispatcher: CoroutineDispatcher = Dispatchers.IO): PresetRepository =
            PresetRepository(File(filesDir, "tavern/playmate-presets"), BuiltInPresets.playmate, ioDispatcher = ioDispatcher)
    }
}

private const val CURRENT_SCHEMA_VERSION = 3

private val PRESET_ORDER = compareBy<PresetAsset> { it.name.lowercase(Locale.ROOT) }.thenBy(PresetAsset::id)

private fun String.nameKey(): String = trim().lowercase(Locale.ROOT)
