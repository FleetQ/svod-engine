package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.core.WriteOutcome
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** `POST /api/v1/file/revert`: an earlier version written back as one new commit. */
class RevertNoteTest {

    private fun json(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject
    private fun JsonObject.str(k: String): String = this[k]!!.jsonPrimitive.content

    private class Note(val p: String, val c1: String, val b1: String, val c2: String, val b2: String)

    /** v1 then v2 of n/doc.md; returns the commits and blob revisions of both. */
    private fun twoVersions(fx: ApiFixture): Note {
        val p = ApiFixture.enc("n/doc.md")
        val w1 = fx.put("/api/v1/file?path=$p", """{"content":"version one\n"}""")
        assertEquals(200, w1.statusCode(), w1.body())
        val w2 = fx.put("/api/v1/file?path=$p", """{"content":"version two\n","expectedRevision":"${json(w1.body()).str("revision")}"}""")
        assertEquals(200, w2.statusCode(), w2.body())
        return Note(p, json(w1.body()).str("commit"), json(w1.body()).str("revision"), json(w2.body()).str("commit"), json(w2.body()).str("revision"))
    }

    private fun historySize(fx: ApiFixture, p: String): Int =
        json(fx.get("/api/v1/file/history?path=$p").body())["commits"]!!.jsonArray.size

    @Test
    fun `revert writes the old content back as one new commit`() {
        ApiFixture.create().use { fx ->
            val n = twoVersions(fx)
            val r = fx.post("/api/v1/file/revert", """{"path":"n/doc.md","revision":"${n.c1}","expectedRevision":"${n.b2}"}""")
            assertEquals(200, r.statusCode(), r.body())
            val body = json(r.body())
            assertEquals("n/doc.md", body.str("path"))
            assertEquals(n.b1, body.str("revision"))
            assertTrue(body.str("commit") != n.c2)

            assertEquals("version one\n", json(fx.get("/api/v1/file?path=${n.p}").body()).str("content"))
            val commits = json(fx.get("/api/v1/file/history?path=${n.p}").body())["commits"]!!.jsonArray.map { it.jsonObject }
            assertEquals(3, commits.size, "history is kept, one revert commit on top")
            assertEquals(body.str("commit"), commits[0].str("commit"))
            assertTrue(commits[0].str("message").startsWith("revert: n/doc.md"))
        }
    }

    @Test
    fun `a stale expectedRevision is a 409 and leaves the note alone`() {
        ApiFixture.create().use { fx ->
            val n = twoVersions(fx)
            val r = fx.post("/api/v1/file/revert", """{"path":"n/doc.md","revision":"${n.c1}","expectedRevision":"${n.b1}"}""")
            assertEquals(409, r.statusCode(), r.body())
            val body = json(r.body())
            assertEquals(n.b2, body.str("current"))
            assertEquals("version two\n", body.str("currentContent"))
            assertEquals("version two\n", json(fx.get("/api/v1/file?path=${n.p}").body()).str("content"))
            assertEquals(2, historySize(fx, n.p))
        }
    }

    @Test
    fun `an unknown revision or one without the note is 404`() {
        ApiFixture.create().use { fx ->
            val other = fx.put("/api/v1/file?path=${ApiFixture.enc("n/other.md")}", """{"content":"earlier\n"}""")
            assertEquals(200, other.statusCode(), other.body())
            val before = json(other.body()).str("commit")
            val n = twoVersions(fx)
            for (rev in listOf("0".repeat(40), "nope~~^", before)) {
                val r = fx.post("/api/v1/file/revert", """{"path":"n/doc.md","revision":"$rev","expectedRevision":"${n.b2}"}""")
                assertEquals(404, r.statusCode(), "$rev: ${r.body()}")
                assertEquals("not_found", json(r.body()).str("error"))
            }
            assertEquals(2, historySize(fx, n.p))
            assertEquals("version two\n", json(fx.get("/api/v1/file?path=${n.p}").body()).str("content"))
        }
    }

    @Test
    fun `reverting a deleted note re-creates it in one commit`() {
        ApiFixture.create().use { fx ->
            val n = twoVersions(fx)
            val del = fx.delete("/api/v1/file?path=${n.p}&expectedRevision=${n.b2}")
            assertEquals(200, del.statusCode(), del.body())
            assertEquals(404, fx.get("/api/v1/file?path=${n.p}").statusCode())
            val before = historySize(fx, n.p)

            val r = fx.post("/api/v1/file/revert", """{"path":"n/doc.md","revision":"${n.c1}"}""")
            assertEquals(200, r.statusCode(), r.body())
            assertEquals(n.b1, json(r.body()).str("revision"))
            assertEquals("version one\n", json(fx.get("/api/v1/file?path=${n.p}").body()).str("content"))
            assertEquals(before + 1, historySize(fx, n.p))
        }
    }

    @Test
    fun `missing path or revision is 400`() {
        ApiFixture.create().use { fx ->
            val n = twoVersions(fx)
            assertEquals(400, fx.post("/api/v1/file/revert", """{"revision":"${n.c1}"}""").statusCode())
            assertEquals(400, fx.post("/api/v1/file/revert", """{"path":"n/doc.md"}""").statusCode())
            assertEquals(400, fx.post("/api/v1/file/revert", """{"path":"","revision":"${n.c1}"}""").statusCode())
            assertEquals(2, historySize(fx, n.p))
        }
    }

    @Test
    fun `engine revertTo restores the exact old bytes of a binary file`() {
        ApiFixture.create().use { fx ->
            val author = Author("Ui", "ui@example.test")
            val old = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0xFF.toByte(), 0xC3.toByte(), 0x28)
            runBlocking {
                val w1 = assertIs<WriteOutcome.Success>(fx.engine.writeBytes("img/pic.png", old, null, author))
                val w2 = assertIs<WriteOutcome.Success>(fx.engine.writeBytes("img/pic.png", byteArrayOf(1, 2, 3), w1.revision, author))
                val rv = assertIs<WriteOutcome.Success>(fx.engine.revertTo("img/pic.png", w1.commit, w2.revision, author))
                assertEquals(w1.revision, rv.revision)
                assertEquals(fx.engine.blobId(old), rv.revision)
            }
            assertContentEquals(old, java.nio.file.Files.readAllBytes(fx.root.resolve("img/pic.png")))
        }
    }
}
