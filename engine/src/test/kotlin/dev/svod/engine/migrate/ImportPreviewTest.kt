package dev.svod.engine.migrate

import dev.svod.engine.core.Author
import dev.svod.engine.core.BatchEntry
import dev.svod.engine.core.BatchWriter
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.security.SecretScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [ImportPreview] must classify exactly like the non-overwrite branch of SvodEngine.doBatch: these tests are the
 * guard for that.
 */
class ImportPreviewTest {

    /** A fake GitHub token, built at runtime so no key literal is committed. */
    private val token = "gh" + "p_" + ('a'..'z').joinToString("") + "0123456789"
    private val author = Author("t", "t@x")

    private fun tmp(name: String): Path = Files.createTempDirectory("svod-preview-$name-")

    private fun <T> withEngine(vault: Path, scanning: Boolean = true, block: suspend (SvodEngine) -> T): T = runBlocking {
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default), SecretScanner(scanning)).use { block(it) }
    }

    private fun write(dir: Path, rel: String, text: String) {
        val f = dir.resolve(rel)
        Files.createDirectories(f.parent)
        Files.writeString(f, text)
    }

    /**
     * Imports once, then edits the vault note [edit] and removes [remove], lets [addSecret] extend the source, and
     * asserts that a preview and the following real import give the same three lists.
     */
    private fun parity(
        edit: String,
        remove: String,
        addSecret: () -> Unit,
        run: suspend (BatchWriter) -> ObsidianImport.Result,
    ) {
        val vault = tmp("vault")
        withEngine(vault) { run(it) }
        assertTrue(Files.isRegularFile(vault.resolve(edit)), "no $edit after the first import")
        Files.writeString(vault.resolve(edit), "edited locally\n")
        assertTrue(Files.deleteIfExists(vault.resolve(remove)), "no $remove after the first import")
        addSecret()

        val preview = ImportPreview(vault, secretScanning = true)
        val planned = runBlocking { run(preview) }
        val real = withEngine(vault) { run(it) }

        assertEquals(real.imported, planned.imported)
        assertEquals(real.unchanged, planned.unchanged)
        assertEquals(real.skipped, planned.skipped)
        assertTrue(real.imported.isNotEmpty() && real.unchanged.isNotEmpty() && real.skipped.isNotEmpty(), "$real")
        assertEquals(setOf(edit), preview.differs.toSet())
        assertEquals(1, preview.blocked.size, preview.blocked.toString())
    }

    private fun folderSource(): Path {
        val src = tmp("src")
        write(src, "a.md", "---\ntitle: Alpha\nname: alpha\n---\nsee [[Beta]] [[beta]]\n")
        write(src, "b.md", "---\ntitle: Beta\nname: beta\n---\nbody\n")
        write(src, "sub/c.md", "c\n")
        write(src, "data.txt", "data\n")
        Files.createSymbolicLink(src.resolve("link.md"), src.resolve("a.md"))
        return src
    }

    @Test
    fun `obsidian preview matches the real import`() {
        val src = folderSource()
        parity("b.md", "sub/c.md", { write(src, "secret.md", "key $token\n") }) { ObsidianImport.import(src, it) }
    }

    @Test
    fun `basic memory preview matches the real import`() {
        val src = folderSource()
        parity("b.md", "sub/c.md", { write(src, "secret.md", "key $token\n") }) { BasicMemoryImport.import(src, it) }
    }

    @Test
    fun `claude memory preview matches the real import`() {
        val src = folderSource()
        write(src, "MEMORY.md", "index\n")
        parity("claude-memory/b.md", "claude-memory/sub/c.md", { write(src, "secret.md", "key $token\n") }) {
            ClaudeMemoryImport.import(src, it, review = true)
        }
    }

    @Test
    fun `notion preview matches the real import`() {
        val id = "0123456789abcdef0123456789abcdef"
        val src = tmp("notion")
        write(src, "Alpha $id.md", "a\n")
        write(src, "Beta $id.md", "b\n")
        write(src, "Gamma $id.md", "g\n")
        write(src, "Table $id.csv", "x,y\n")
        parity("notion/Beta.md", "notion/Gamma.md", { write(src, "Secret $id.md", "key $token\n") }) { NotionImport.import(src, it) }
    }

    @Test
    fun `mem0 preview matches the real import`() {
        val file = tmp("mem0").resolve("e.json")
        val items = listOf("""{"id":"a","memory":"A"}""", """{"id":"b","memory":"B"}""", """{"id":"c","memory":"C"}""", """{"id":"a","memory":"dup"}""")
        Files.writeString(file, items.joinToString(",", "[", "]"))
        parity("mem0/b.md", "mem0/c.md", {
            Files.writeString(file, (items + """{"id":"s","memory":"key $token"}""").joinToString(",", "[", "]"))
        }) { Mem0Import.import(file, it) }
    }

    @Test
    fun `chat memory preview matches the real import`() {
        val file = tmp("chat").resolve("m.txt")
        Files.writeString(file, "- A\n- B\n- C\n- A\n")
        fun note(text: String) = "chatgpt-memory/${dev.svod.engine.index.sha256Hex(text).take(16)}.md"
        parity(note("B"), note("C"), { Files.writeString(file, "- A\n- B\n- C\n- A\n- key $token\n") }) {
            ChatMemoryImport.import(file, it, ChatMemoryImport.Source.CHATGPT)
        }
    }

    @Test
    fun `jsonl preview matches the real import`() {
        val file = tmp("jsonl").resolve("m.jsonl")
        val lines = "{\"id\":\"a\",\"text\":\"A\"}\n{\"id\":\"b\",\"text\":\"B\"}\n{\"id\":\"c\",\"text\":\"C\"}\nnot json\n"
        Files.writeString(file, lines)
        parity("jsonl/b.md", "jsonl/c.md", { Files.writeString(file, lines + "{\"id\":\"s\",\"text\":\"key $token\"}\n") }) {
            JsonlImport.import(file, it)
        }
    }

    @Test
    fun `rules preview matches the real import`() {
        val src = tmp("rules")
        val rules = "## Alpha\na\n\n## Beta\nb\n\n## Gamma\ng\n"
        write(src, "CLAUDE.md", rules)
        parity("rules/claude/beta.md", "rules/claude/gamma.md", { write(src, "CLAUDE.md", "$rules\n## Secret\nkey $token\n") }) {
            RulesImport.import(src, it)
        }
    }

    @Test
    fun `reasons name differing and blocked notes and never the secret`() {
        val vault = tmp("reasons")
        write(vault, "old.md", "local\n")
        val entries = listOf(
            BatchEntry.Text("old.md", "incoming\n"),
            BatchEntry.Text("secret.md", "first\nkey $token\n"),
            BatchEntry.Bytes("secret.txt", "key $token".toByteArray()),
        )
        val on = ImportPreview(vault, secretScanning = true)
        val r = runBlocking { on.importBatch(entries, author, "m") }
        assertEquals(listOf("old.md"), on.differs.toList())
        assertEquals(listOf(SecretScanner.Finding("github-token", 2)), on.blocked["secret.md"])
        assertEquals(listOf("secret.txt"), r.written, "bytes entries are not scanned")
        assertEquals(listOf("old.md", "secret.md"), r.skipped)
        assertTrue(on.secretWarnings.isEmpty())
        assertFalse(token in "${on.blocked} ${on.differs} ${on.secretWarnings}")
        assertEquals(null, r.commit)

        val off = ImportPreview(vault, secretScanning = false)
        val r2 = runBlocking { off.importBatch(entries, author, "m") }
        assertTrue("secret.md" in r2.written, r2.toString())
        assertTrue(off.blocked.isEmpty())
        assertEquals(listOf("secret.md"), off.secretWarnings.keys.toList())
        assertFalse(token in off.secretWarnings.toString())
        assertFalse(Files.exists(vault.resolve("secret.md")), "a preview writes nothing")
    }

    @Test
    fun `a repeated path is classified as doBatch does, also across batches`() {
        val first = listOf(BatchEntry.Text("x.md", "one\n"), BatchEntry.Text("x.md", "one\n"), BatchEntry.Text("x.md", "two\n"))
        val second = listOf(BatchEntry.Text("x.md", "one\n"), BatchEntry.Text("x.md", "two\n"))
        val vault = tmp("repeat")
        val preview = ImportPreview(vault, secretScanning = true)
        val planned = runBlocking { listOf(preview.importBatch(first, author, "m"), preview.importBatch(second, author, "m")) }
        val real = withEngine(vault) { listOf(it.importBatch(first, author, "m"), it.importBatch(second, author, "m")) }
        for ((p, r) in planned.zip(real)) {
            assertEquals(r.written, p.written)
            assertEquals(r.unchanged, p.unchanged)
            assertEquals(r.skipped, p.skipped)
        }
    }

    @Test
    fun `paths the real import cannot write are refused`() {
        val vault = tmp("refuse")
        write(vault, "dir/inner.md", "i\n")
        write(vault, "file", "f\n")
        fun preview(vararg paths: String) = runBlocking {
            ImportPreview(vault, secretScanning = true).importBatch(paths.map { BatchEntry.Text(it, "x\n") }, author, "m")
        }
        for (bad in listOf(".git/x.md", "dir", "file/x.md", "file/deeper/x.md")) {
            assertFailsWith<IllegalArgumentException>(bad) { preview(bad) }
        }
        assertFailsWith<IllegalArgumentException> { preview("new.md", "new.md/x.md") }
        assertFailsWith<IllegalArgumentException> { preview("n/x.md", "n") }
        val mem0 = tmp("reserved").resolve("e.json")
        Files.writeString(mem0, """[{"id":"a","memory":"A"}]""")
        assertFailsWith<IllegalArgumentException> {
            runBlocking { Mem0Import.import(mem0, ImportPreview(vault, secretScanning = true), into = ".git") }
        }
    }

    @Test
    fun `vault files that cannot be read or looked up are a plain error, not a guess`() {
        val vault = tmp("unreadable")
        write(vault, "note.md", "n\n")
        write(vault, "closed/note.md", "n\n")
        fun preview(path: String) = runBlocking {
            ImportPreview(vault, secretScanning = true).importBatch(listOf(BatchEntry.Text(path, "n\n")), author, "m")
        }
        // A name over the file system limit fails the lookup for every user, root included.
        assertFailsWith<IllegalArgumentException> { preview("x".repeat(300) + ".md") }

        val note = vault.resolve("note.md")
        val closed = vault.resolve("closed")
        val none = emptySet<java.nio.file.attribute.PosixFilePermission>()
        Files.setPosixFilePermissions(note, none)
        Files.setPosixFilePermissions(closed, none)
        try {
            if (Files.isReadable(note)) return // root ignores permissions
            for (path in listOf("note.md", "closed/note.md")) {
                val e = assertFailsWith<IllegalArgumentException>(path) { preview(path) }
                assertTrue(path in (e.message ?: ""), e.message)
            }
        } finally {
            Files.setPosixFilePermissions(closed, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        }
    }
}
