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

class JsonlImportTest {

    private fun engineOn() = run {
        val vault = Files.createTempDirectory("svod-vault-")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default))
    }

    private fun file(content: String): Path {
        val dir = Files.createTempDirectory("jsonl-export-")
        return Files.write(dir.resolve("m.jsonl"), content.toByteArray(UTF_8))
    }

    private fun id(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.trim().toByteArray(UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)

    @Test
    fun `id and hash paths, frontmatter, idempotence`() = runBlocking {
        val src = file(
            "﻿" +
                """{"id":"m-1","text":"Likes tea","title":"Tea","created":"2026-01-02","tags":["#Food Drink","food-drink"]}""" + "\n" +
                "\n" +
                """{"text":"  Lives in Sofia  "}""" + "\n" +
                """{"id":42,"text":"Has a cat"}""" + "\n",
        )
        engineOn().use { engine ->
            val r = JsonlImport.import(src, engine)
            assertEquals(listOf("jsonl/42.md", "jsonl/${id("Lives in Sofia")}.md", "jsonl/m-1.md").sorted(), r.imported)
            val note = assertNotNull(engine.read("jsonl/m-1.md"))
            val doc = MarkdownChunker.parse(note.text)
            assertEquals("Tea", doc.frontmatter["title"])
            assertEquals("jsonl", doc.frontmatter["source"])
            assertEquals("m-1", doc.frontmatter["import_id"])
            assertTrue("2026-01-02" in note.text && "Food-Drink" in note.text && "jsonl-import" in note.text, note.text)
            assertTrue("type:" !in note.text && "status: provisional" !in note.text, note.text)
            assertTrue(note.text.endsWith("Likes tea\n"), note.text)

            val again = JsonlImport.import(src, engine)
            assertTrue(again.imported.isEmpty() && again.unchanged.size == 3, again.toString())
        }
    }

    @Test
    fun `review marks and skipped lines`() = runBlocking {
        val src = file(
            """{"id":"a","text":"One","type":"Policy"}""" + "\n" +
                """{"id":"b","text":"Two","type":"weird"}""" + "\n" +
                "not json\n[1]\n" +
                """{"id":"c","text":"  "}""" + "\n" +
                """{"id":"../x","text":"Bad"}""" + "\n" +
                """{"id":"A","text":"Dup"}""" + "\n" +
                """{"id":"d","content":"Unmapped"}""" + "\n",
        )
        engineOn().use { engine ->
            val r = JsonlImport.import(src, engine, review = true)
            assertEquals(listOf("jsonl/a.md", "jsonl/b.md"), r.imported)
            assertEquals(
                listOf("line 3: not valid JSON", "line 4: not an object", "line 5: blank text", "line 6: unsafe id", "line 7: duplicate",
                    "line 8: no text string"),
                r.skipped,
            )
            val a = assertNotNull(engine.read("jsonl/a.md")).text
            assertTrue("type: policy" in a && "status: provisional" in a, a)
            val b = assertNotNull(engine.read("jsonl/b.md")).text
            assertTrue("type: fact" in b && "status: provisional" in b, b)
            assertTrue("review_cause: import" in a && "review_cause: import" in b, a + b)
        }
        engineOn().use { engine ->
            JsonlImport.import(src, engine)
            val plain = assertNotNull(engine.read("jsonl/a.md")).text
            assertTrue("review_cause" !in plain, plain)
        }
    }

    @Test
    fun `a locally edited note is never overwritten and a json array is refused`() = runBlocking {
        val src = file("""{"id":"a","text":"One"}""" + "\n")
        engineOn().use { engine ->
            JsonlImport.import(src, engine)
            val cur = assertNotNull(engine.read("jsonl/a.md"))
            assertTrue(cur.text.isNotEmpty())
            val changed = file("""{"id":"a","text":"One changed"}""" + "\n")
            val r = JsonlImport.import(changed, engine)
            assertTrue(r.imported.isEmpty() && r.skipped.isNotEmpty(), r.toString())
            assertTrue(assertNotNull(engine.read("jsonl/a.md")).text.endsWith("One\n"))

            val e = assertFailsWith<IllegalArgumentException> { JsonlImport.import(file("[{\"text\":\"x\"}]"), engine) }
            assertTrue("jq" in (e.message ?: ""), e.message)
            val p = assertFailsWith<IllegalArgumentException> { JsonlImport.import(file("{\n  \"text\": \"x\"\n}\n"), engine) }
            assertTrue("pretty-printed" in (p.message ?: ""), p.message)
        }
    }

    @Test
    fun `big integer ids are kept, object ids are unsafe, bad lines stay in file order`() = runBlocking {
        val lines = (1..9).map { """{"id":{"x":$it},"text":"Obj $it"}""" } +
            """{"id":18446744073709551615,"text":"Big"}""" +
            """{"id":[1],"text":"Arr"}"""
        engineOn().use { engine ->
            val r = JsonlImport.import(file(lines.joinToString("\n") + "\n"), engine)
            assertEquals(listOf("jsonl/18446744073709551615.md"), r.imported)
            assertEquals((1..9).map { "line $it: unsafe id" } + "line 11: unsafe id", r.skipped)
        }
    }
}
