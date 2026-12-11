package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.core.WriteOutcome
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** POST /api/v1/file/revert: an earlier version written back as one new commit; history is never rewritten. */
class RevertNoteTest {

    private val ui = Author("ui", "ui@svod.local")

    private fun field(body: String, name: String): String? =
        Json.parseToJsonElement(body).jsonObject[name]?.jsonPrimitive?.let { if (it.isString) it.content else null }

    private fun json(s: String) = Json.encodeToString(kotlinx.serialization.serializer<String>(), s)

    /** Writes v1 then v2 of [path] through the API; returns (v1 commit, v1 blob, v2 blob). */
    private fun twoVersions(fx: ApiFixture, path: String): Triple<String, String, String> {
        val p = ApiFixture.enc(path)
        val w1 = fx.put("/api/v1/file?path=$p", """{"content":"# v1\nfirst"}""")
        assertEquals(200, w1.statusCode(), w1.body())
        val v1Blob = field(w1.body(), "revision")!!
        val v1Commit = field(w1.body(), "commit")!!
        Thread.sleep(1100)
        val w2 = fx.put("/api/v1/file?path=$p", """{"content":"# v2\nsecond","expectedRevision":"$v1Blob"}""")
        assertEquals(200, w2.statusCode(), w2.body())
        return Triple(v1Commit, v1Blob, field(w2.body(), "revision")!!)
    }

    @Test
    fun `revert writes the old version back as one new commit`(): Unit = runBlocking {
        ApiFixture().use { fx ->
            val (v1Commit, v1Blob, v2Blob) = twoVersions(fx, "notes/r.md")
            val before = fx.engine.history("notes/r.md").size
            val r = fx.post("/api/v1/file/revert", """{"path":"notes/r.md","revision":"$v1Commit","expectedRevision":"$v2Blob"}""")
            assertEquals(200, r.statusCode(), r.body())
            assertEquals(v1Blob, field(r.body(), "revision"))
            assertEquals("notes/r.md", field(r.body(), "path"))
            val read = fx.get("/api/v1/file?path=${ApiFixture.enc("notes/r.md")}")
            assertEquals("# v1\nfirst", field(read.body(), "content"))
            val hist = fx.engine.history("notes/r.md")
            assertEquals(before + 1, hist.size, "exactly one new commit, nothing rewritten")
            assertEquals(field(r.body(), "commit"), hist.first().commit)
            assertTrue(hist.first().message.startsWith("revert: notes/r.md"), hist.first().message)
            assertTrue(hist.any { it.commit == v1Commit }, "the old commit is still in history")
        }
    }

    @Test
    fun `a stale expectedRevision is a 409 with the live note and nothing changes`(): Unit = runBlocking {
        ApiFixture().use { fx ->
            val (v1Commit, v1Blob, v2Blob) = twoVersions(fx, "s.md")
            val head = fx.engine.head()
            val r = fx.post("/api/v1/file/revert", """{"path":"s.md","revision":"$v1Commit","expectedRevision":"$v1Blob"}""")
            assertEquals(409, r.statusCode(), r.body())
            assertEquals(v2Blob, field(r.body(), "current"))
            assertEquals("# v2\nsecond", field(r.body(), "currentContent"))
            assertEquals(head, fx.engine.head())
            assertEquals("# v2\nsecond", fx.engine.read("s.md")!!.text)
        }
    }

    @Test
    fun `an unknown or malformed revision, or one before the note existed, is 404`(): Unit = runBlocking {
        ApiFixture().use { fx ->
            fx.engine.write("other.md", "# other", null, ui)
            val beforeNote = fx.engine.head()!!
            Thread.sleep(1100)
            val (_, _, v2Blob) = twoVersions(fx, "u.md")
            val head = fx.engine.head()
            for (rev in listOf("0".repeat(40), "nope~~^", beforeNote)) {
                val r = fx.post("/api/v1/file/revert", """{"path":"u.md","revision":${json(rev)},"expectedRevision":"$v2Blob"}""")
                assertEquals(404, r.statusCode(), "$rev: ${r.body()}")
                assertTrue("not_found" in r.body(), r.body())
            }
            assertEquals(head, fx.engine.head(), "no commit for a refused revert")
        }
    }

    @Test
    fun `a note deleted at HEAD is re-created with expectedRevision omitted, and missing fields are 400`(): Unit = runBlocking {
        ApiFixture().use { fx ->
            val (v1Commit, _, v2Blob) = twoVersions(fx, "d.md")
            val del = fx.delete("/api/v1/file?path=d.md&expectedRevision=$v2Blob")
            assertEquals(200, del.statusCode(), del.body())
            val before = fx.engine.history("d.md").size
            val r = fx.post("/api/v1/file/revert", """{"path":"d.md","revision":"$v1Commit"}""")
            assertEquals(200, r.statusCode(), r.body())
            assertEquals("# v1\nfirst", fx.engine.read("d.md")!!.text)
            assertEquals(before + 1, fx.engine.history("d.md").size)

            val head = fx.engine.head()
            assertEquals(400, fx.post("/api/v1/file/revert", """{"revision":"$v1Commit"}""").statusCode())
            assertEquals(400, fx.post("/api/v1/file/revert", """{"path":"d.md"}""").statusCode())
            assertEquals(400, fx.post("/api/v1/file/revert", """{"path":"","revision":""}""").statusCode())
            assertEquals(head, fx.engine.head())
        }
    }

    @Test
    fun `reverting to a version that holds a secret is 422 and nothing is committed`(): Unit = runBlocking {
        ApiFixture(scanSecrets = true).use { fx ->
            // Built at runtime so this file holds no secret literal; writeBytes does not scan, so the old version can hold it.
            val leaked = "# cfg\napi_key = \"" + "abcd1234efgh5678ijkl9012mnop\"\n"
            val w1 = fx.engine.writeBytes("leak.md", leaked.toByteArray(), null, ui) as WriteOutcome.Success
            val w2 = fx.engine.write("leak.md", "# cfg\nclean", w1.revision, ui) as WriteOutcome.Success
            val head = fx.engine.head()
            val r = fx.post("/api/v1/file/revert", """{"path":"leak.md","revision":"${w1.commit}","expectedRevision":"${w2.revision}"}""")
            assertEquals(422, r.statusCode(), r.body())
            assertTrue("blocked" in r.body(), r.body())
            assertEquals(head, fx.engine.head())
            assertEquals("# cfg\nclean", fx.engine.read("leak.md")!!.text)
        }
    }

    @Test
    fun `engine revertTo restores the exact old bytes of a binary file`(): Unit = runBlocking {
        ApiFixture().use { fx ->
            val old = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0xFF.toByte(), 0xFE.toByte(), 0x80.toByte())
            val w1 = fx.engine.writeBytes("img/a.png", old, null, ui) as WriteOutcome.Success
            val w2 = fx.engine.writeBytes("img/a.png", byteArrayOf(1, 2, 3), w1.revision, ui) as WriteOutcome.Success
            val r = fx.engine.revertTo("img/a.png", w1.commit, w2.revision, ui)
            assertTrue(r is WriteOutcome.Success, r.toString())
            assertEquals(w1.revision, r.revision)
            assertContentEquals(old, fx.engine.readBytes("img/a.png"))
        }
    }
}
