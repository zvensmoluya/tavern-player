package io.github.zvensmoluya.tavernplayer.worldbooks

import io.github.zvensmoluya.tavernplayer.conversation.*
import io.github.zvensmoluya.tavernplayer.content.CharacterAsset
import io.github.zvensmoluya.tavernplayer.content.WorldBookImporter
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorldBookRepositoryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val bytes = """{"unknown":3,"entries":{"0":{"uid":0,"key":["gate"],"content":"original","disable":true}}}""".toByteArray()
    @Test fun `saving a single entry also restricts exported source and preserves its rules`() = runTest {
        val source = """{"name":"Atlas","scan_depth":5,"entries":[{"id":7,"content":"sibling"},{"id":2,"comment":"Gate","content":"gate text","keys":["key"],"extensions":{"position":4,"depth":3,"custom":"kept"}}]}"""
        val book = WorldBookImporter().import(source.toByteArray(), "card").book
        val card = CharacterAsset("card", name = "sample", worldBooks = listOf(book),
            rawCard = Json.parseToJsonElement("""{"data":{"character_book":$source}}""").jsonObject)
        val repository = WorldBookRepository(temporary.root)
        val whole = repository.saveFromCharacter(card, book.id)
        val saved = repository.saveFromCharacter(card, book.id, 1)
        assertFalse(saved.enabled)
        assertEquals("Gate", saved.book.name)
        assertEquals(saved.book.id, repository.saveFromCharacter(card, book.id, 1).book.id)
        assertEquals(2, repository.library.value.size)
        assertEquals(2, whole.book.entries.size)
        val exported = saved.source.toString()
        assertFalse(exported.contains("sibling"))
        assertTrue(exported.contains("\"custom\":\"kept\""))
        val imported = WorldBookImporter().import(exported.toByteArray(), "saved").book
        assertEquals(5, imported.scanDepth)
        val entry = imported.entries.single()
        assertEquals(listOf("key"), entry.keys)
        assertEquals(3, entry.depth)
        assertEquals(book.entries[1].position, entry.position)
        assertEquals("gate text", entry.content)
    }
    @Test fun `saving an attached book keeps source fields and borrowing freezes current library changes`() = runTest {
        val source = """{"name":"Atlas","unknown":42,"entries":[{"id":7,"keys":["gate"],"content":"original","enabled":false,"extensions":{"depth":3,"position":4,"custom":"keep"}}]}"""
        val definition = WorldBookImporter().import(source.toByteArray(), "card").book
        val card = CharacterAsset("card", name = "Author", description = "separate description", worldBooks = listOf(definition),
            rawCard = Json.parseToJsonElement("""{"data":{"character_book":$source}}""").jsonObject)
        val repository = WorldBookRepository(temporary.root)
        val saved = repository.saveFromCharacter(card, definition.id)
        assertFalse(saved.enabled)
        assertNotEquals(definition.id, saved.book.id)
        assertEquals(saved.book.id, repository.saveFromCharacter(card, definition.id).book.id)
        assertEquals(1, repository.library.value.size)
        val entry = saved.book.entries.single()
        repository.setMode(saved.book.id, entry.id, WorldBookEntryMode.FORCED)
        repository.setContent(saved.book.id, entry.id, "library edit")
        val reloaded = WorldBookRepository(temporary.root).also { it.initialize() }.library.value.single()
        repository.duplicate(saved.book.id)
        val exported = repository.library.value.last().source.toString()
        assertTrue(exported.contains("\"unknown\":42"))
        assertTrue(exported.contains("\"custom\":\"keep\""))
        assertFalse(exported.contains(card.description))
        val imported = WorldBookImporter().import(exported.toByteArray(), "export").book.entries.single()
        assertEquals(entry.position, imported.position)
        assertEquals(3, imported.depth)
        assertEquals(listOf("gate"), imported.keys)
        val copy = reloaded.borrow()
        val local = copy.book.entries.single()
        assertEquals("library edit", local.content)
        assertEquals(setOf(local.id), copy.forcedEntries)
        assertTrue(local.enabled)
        assertNotEquals(entry.id, local.id)
        assertEquals(saved.book.id, copy.libraryId)
        repository.delete(saved.book.id)
        assertEquals("library edit", copy.book.entries.single().content)
        assertEquals("original", card.worldBooks.single().entries.single().content)
    }
    @Test fun `import does not enable and saved capture stays immutable across edits and restart`() = runTest {
        val repository = WorldBookRepository(temporary.root)
        val asset = repository.import(bytes, "sample.json")
        assertTrue(repository.capture().books.isEmpty())
        repository.setEnabled(asset.book.id, true)
        repository.setMode(asset.book.id, asset.book.entries.single().id, WorldBookEntryMode.FORCED)
        val before = repository.capture()
        repository.setContent(asset.book.id, asset.book.entries.single().id, "changed")
        assertNull(before.overrides[asset.book.id]?.get(asset.book.entries.single().id)?.content)
        val restored = WorldBookRepository(temporary.root)
        assertEquals("changed", restored.capture().overrides[asset.book.id]?.get(asset.book.entries.single().id)?.content)
        assertEquals(WorldBookEntryMode.FORCED, restored.capture().overrides[asset.book.id]?.get(asset.book.entries.single().id)?.mode)
        repository.import(bytes, "again.json")
        assertEquals(1, repository.library.value.size)
        repository.delete(asset.book.id)
        assertTrue(repository.capture().books.isEmpty())
        assertEquals(1, before.books.size)
    }
    @Test fun `copy preserves unknown source and force without misusing constant`() = runTest {
        val repository = WorldBookRepository(temporary.root)
        val asset = repository.import(bytes, "sample.json")
        val id = asset.book.entries.single().id
        repository.setMode(asset.book.id, id, WorldBookEntryMode.FORCED)
        repository.setContent(asset.book.id, id, "edited")
        repository.duplicate(asset.book.id)
        val exported = repository.library.value.last().source.toString()
        assertTrue(exported.contains("\"unknown\":3"))
        val imported = repository.import(exported.toByteArray(), "copy.json")
        assertEquals("edited", imported.book.entries.single().content)
        assertFalse(imported.book.entries.single().constant)
        assertEquals(WorldBookEntryMode.FORCED, imported.state.entryMode(imported.book.id, imported.book.entries.single()))
        repository.setContent(asset.book.id, id, "original")
        repository.setMode(asset.book.id, id, null)
        val original = repository.library.value.first()
        assertNull(original.overrides[id]?.content)
        assertEquals(WorldBookEntryMode.DISABLED, original.state.entryMode(original.book.id, original.book.entries.single()))
    }
    @Test fun `corrupt storage is preserved and cannot be silently overwritten`() = runTest {
        val file = java.io.File(temporary.root, "tavern/worldbooks/library.json")
        requireNotNull(file.parentFile).mkdirs(); file.writeText("broken")
        val repository = WorldBookRepository(temporary.root)
        try { repository.import(bytes, "sample.json"); fail("Must reject corrupt storage") } catch (_: IllegalArgumentException) { }
        assertEquals("broken", file.readText())
    }
}
