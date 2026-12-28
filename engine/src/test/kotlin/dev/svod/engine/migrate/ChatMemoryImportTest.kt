package dev.svod.engine.migrate

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.index.MarkdownChunker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ChatMemoryImportTest {

    private fun engineOn() = run {
        val vault = Files.createTempDirectory("svod-vault-")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default))
    }

    private fun export(name: String, content: String): Path {
        val dir = Files.createTempDirectory("chat-memory-export-")
        return Files.write(dir.resolve(name), content.toByteArray(UTF_8))
    }

    private fun id(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.trim().toByteArray(UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)

    @Test
    fun `plain text bullets become one note each at a hash path`() = runBlocking {
        val text = "﻿# Memories\n- Likes tea\n* Lives in Sofia\n• Has a cat\n1. Plays chess\n2) Reads a lot\n\n   \nLikes tea\n"
        val src = export("m.txt", text)
        engineOn().use { engine ->
            val r = ChatMemoryImport.import(src, engine, ChatMemoryImport.Source.CHATGPT)
            val expected = listOf("Likes tea", "Lives in Sofia", "Has a cat", "Plays chess", "Reads a lot")
                .map { "chatgpt-memory/${id(it)}.md" }.sorted()
            assertEquals(expected, r.imported)
            // Entries count the memory lines kept (the heading and blank lines are not entries).
            assertEquals(listOf("entry 5: duplicate memory"), r.skipped)

            val note = assertNotNull(engine.read("chatgpt-memory/${id("Likes tea")}.md"))
            val doc = MarkdownChunker.parse(note.text)
            assertEquals("Likes tea", doc.frontmatter["title"])
            assertEquals("chatgpt", doc.frontmatter["source"])
            assertEquals(id("Likes tea"), doc.frontmatter["chat_memory_id"])
            assertTrue("type: fact" !in note.text && "status: provisional" !in note.text, note.text)
            assertTrue(note.text.endsWith("Likes tea\n"), note.text)

            val again = ChatMemoryImport.import(src, engine, ChatMemoryImport.Source.CHATGPT)
            assertTrue(again.imported.isEmpty() && again.unchanged.size == 5, again.toString())
        }
    }

    @Test
    fun `json shapes and review marks`() = runBlocking {
        val src = export(
            "m.json",
            """{"memories":[{"content":"Likes tea","created_at":"2026-01-02T10:00:00Z"},{"memory":"Has a cat"},{"text":"Plays chess"},"Reads a lot",{"x":1}]}""",
        )
        engineOn().use { engine ->
            val r = ChatMemoryImport.import(src, engine, ChatMemoryImport.Source.CLAUDE, review = true)
            assertEquals(4, r.imported.size, r.toString())
            assertEquals(1, r.skipped.size, r.toString())
            val note = assertNotNull(engine.read("claude-ai-memory/${id("Likes tea")}.md"))
            val doc = MarkdownChunker.parse(note.text)
            assertEquals("claude-ai", doc.frontmatter["source"])
            assertEquals("fact", doc.frontmatter["type"])
            assertEquals("provisional", doc.frontmatter["status"])
            assertEquals("import", doc.frontmatter["review_cause"])
            assertTrue("2026-01-02T10:00:00Z" in note.text, note.text)
        }
        val arr = export("a.json", """["One","Two"]""")
        engineOn().use { engine ->
            val plain = ChatMemoryImport.import(arr, engine, ChatMemoryImport.Source.CHATGPT, into = "x")
            assertEquals(2, plain.imported.size)
            assertTrue("review_cause" !in engine.read(plain.imported.first())!!.text)
        }
    }

    @Test
    fun `a text list keeps hash-led and bracket-led memories and drops rules and bare bullets`() = runBlocking {
        val src = export("m.txt", "[Work] Uses Kotlin\n## Section\n#1 priority is family\n---\n* * *\n-\n- Likes tea\n")
        engineOn().use { engine ->
            val r = ChatMemoryImport.import(src, engine, ChatMemoryImport.Source.CHATGPT)
            val expected = listOf("[Work] Uses Kotlin", "#1 priority is family", "Likes tea")
                .map { "chatgpt-memory/${id(it)}.md" }.sorted()
            assertEquals(expected, r.imported, r.toString())
            assertTrue(r.skipped.isEmpty(), r.toString())
        }
        val json = export("m.json", """[{"content":"","memory":"Has a cat"}]""")
        engineOn().use { engine ->
            val r = ChatMemoryImport.import(json, engine, ChatMemoryImport.Source.CHATGPT)
            assertEquals(listOf("chatgpt-memory/${id("Has a cat")}.md"), r.imported, r.toString())
        }
    }

    @Test
    fun `title is cut without splitting a surrogate pair and bad input is refused`() = runBlocking {
        val long = "a".repeat(79) + "😀 tail"
        val src = export("m.txt", "- $long\n")
        engineOn().use { engine ->
            ChatMemoryImport.import(src, engine, ChatMemoryImport.Source.CHATGPT)
            val doc = MarkdownChunker.parse(assertNotNull(engine.read("chatgpt-memory/${id(long)}.md")).text)
            assertEquals("a".repeat(79), doc.frontmatter["title"])
            assertFailsWith<IllegalArgumentException> {
                ChatMemoryImport.import(export("bad.json", "[1,"), engine, ChatMemoryImport.Source.CHATGPT)
            }
            assertFailsWith<IllegalArgumentException> {
                ChatMemoryImport.import(src.resolveSibling("nope.txt"), engine, ChatMemoryImport.Source.CHATGPT)
            }
        }
        assertEquals(ChatMemoryImport.Source.CLAUDE, ChatMemoryImport.Source.parse("claude-ai"))
        assertEquals(ChatMemoryImport.Source.CHATGPT, ChatMemoryImport.Source.parse("ChatGPT"))
        assertEquals(null, ChatMemoryImport.Source.parse("other"))
    }
}
