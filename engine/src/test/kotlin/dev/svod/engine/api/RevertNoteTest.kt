package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.core.WriteOutcome
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RevertNoteTest {
    private fun field(body: String, name: String) = Json.parseToJsonElement(body).jsonObject[name]!!.jsonPrimitive.content

    private fun revert(fx: ApiFixture, path: String, revision: String, expected: String?): java.net.http.HttpResponse<String> {
        val exp = if (expected == null) "" else ""","expectedRevision":"$expected""""
        return fx.post("/api/v1/file/revert", """{"path":"$path","revision":"$revision"$exp}""")
    }

    @Test
    fun `revert writes the old version back as one new commit`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val p = ApiFixture.enc("n/a.md")
            val v1 = fx.put("/api/v1/file?path=$p", """{"content":"# one"}""")
            val rev1 = field(v1.body(), "revision")
            val v2 = fx.put("/api/v1/file?path=$p", """{"content":"# two","expectedRevision":"$rev1"}""")
            val rev2 = field(v2.body(), "revision")
            val commit1 = field(v1.body(), "commit")
            val before = fx.engine.history("n/a.md").size

            val r = revert(fx, "n/a.md", commit1, rev2)
            assertEquals(200, r.statusCode(), r.body())
            assertEquals(rev1, field(r.body(), "revision"))
            assertEquals("# one", field(fx.get("/api/v1/file?path=$p").body(), "content"))
            assertEquals(before + 1, fx.engine.history("n/a.md").size)
        }
    }

    @Test
    fun `stale expectedRevision is a 409 and leaves the note alone`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val p = ApiFixture.enc("n/a.md")
            val v1 = fx.put("/api/v1/file?path=$p", """{"content":"# one"}""")
            val rev1 = field(v1.body(), "revision")
            val v2 = fx.put("/api/v1/file?path=$p", """{"content":"# two","expectedRevision":"$rev1"}""")
            val head = fx.engine.head()
            val r = revert(fx, "n/a.md", field(v1.body(), "commit"), rev1)
            assertEquals(409, r.statusCode(), r.body())
            assertEquals(field(v2.body(), "revision"), field(r.body(), "current"))
            assertEquals("# two", field(r.body(), "currentContent"))
            assertEquals(head, fx.engine.head())
            assertEquals("# two", field(fx.get("/api/v1/file?path=$p").body(), "content"))
        }
    }

    @Test
    fun `unknown revision or a revision before the note existed is 404`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            fx.put("/api/v1/file?path=${ApiFixture.enc("early.md")}", """{"content":"# early"}""")
            val early = fx.engine.history("early.md").first().commit
            val v = fx.put("/api/v1/file?path=${ApiFixture.enc("late.md")}", """{"content":"# late"}""")
            val rev = field(v.body(), "revision")
            val head = fx.engine.head()
            for (bad in listOf("0".repeat(40), "nope~~^", early)) {
                val r = revert(fx, "late.md", bad, rev)
                assertEquals(404, r.statusCode(), "$bad: ${r.body()}")
            }
            assertEquals(head, fx.engine.head())
        }
    }

    @Test
    fun `a path that was a folder at the revision is 404 and commits nothing`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val v = fx.put("/api/v1/file?path=${ApiFixture.enc("dir/a.md")}", """{"content":"# a"}""")
            val commit = field(v.body(), "commit")
            // the folder still exists at HEAD
            val head = fx.engine.head()
            assertEquals(404, revert(fx, "dir", commit, null).statusCode())
            assertEquals(head, fx.engine.head())
            // the folder is gone at HEAD: must not write the raw tree object as a file
            assertEquals(200, fx.delete("/api/v1/file?path=${ApiFixture.enc("dir/a.md")}&expectedRevision=${field(v.body(), "revision")}").statusCode())
            val head2 = fx.engine.head()
            val r = revert(fx, "dir", commit, null)
            assertEquals(404, r.statusCode(), r.body())
            assertEquals(head2, fx.engine.head())
            assertTrue(!java.nio.file.Files.isRegularFile(fx.root.resolve("dir")))
        }
    }

    @Test
    fun `reverting a note deleted at HEAD re-creates it, and missing fields are 400`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val p = ApiFixture.enc("gone.md")
            val v1 = fx.put("/api/v1/file?path=$p", """{"content":"# keep me"}""")
            val rev1 = field(v1.body(), "revision")
            assertEquals(200, fx.delete("/api/v1/file?path=$p&expectedRevision=$rev1").statusCode())
            val r = revert(fx, "gone.md", field(v1.body(), "commit"), null)
            assertEquals(200, r.statusCode(), r.body())
            assertEquals("# keep me", field(fx.get("/api/v1/file?path=$p").body(), "content"))
            assertEquals(400, fx.post("/api/v1/file/revert", """{"path":"","revision":"abc"}""").statusCode())
            assertEquals(400, fx.post("/api/v1/file/revert", """{"path":"gone.md","revision":" "}""").statusCode())
            for (bad in listOf("../out.md", ".git/config", ".trash/gone.md")) {
                val r = fx.post("/api/v1/file/revert", """{"path":"$bad","revision":"HEAD"}""")
                assertEquals(400, r.statusCode(), "$bad: ${r.body()}")
            }
            // the commit message names the pinned commit id, never a relative ref like HEAD~1
            val changed = fx.put("/api/v1/file?path=$p", """{"content":"# changed","expectedRevision":"${field(r.body(), "revision")}"}""")
            val rv = revert(fx, "gone.md", "HEAD~3", field(changed.body(), "revision"))
            assertEquals(200, rv.statusCode(), rv.body())
            assertTrue(fx.engine.history("gone.md").first().message.startsWith("revert: gone.md to ${field(v1.body(), "commit").take(12)}"))
        }
    }

    @Test
    fun `engine revertTo restores binary bytes exactly`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val author = Author("t", "t@x")
            val old = byteArrayOf(0, -1, -2, 0x7f, 1, 2, -128)
            val w1 = fx.engine.writeBytes("bin/a.dat", old, null, author)
            assertIs<WriteOutcome.Success>(w1)
            val w2 = fx.engine.writeBytes("bin/a.dat", byteArrayOf(9, 9, 9), w1.revision, author)
            assertIs<WriteOutcome.Success>(w2)
            val r = fx.engine.revertTo("bin/a.dat", w1.commit, w2.revision, author)
            assertIs<WriteOutcome.Success>(r)
            assertEquals(w1.revision, r.revision)
            assertTrue(old.contentEquals(java.nio.file.Files.readAllBytes(fx.root.resolve("bin/a.dat"))))
            // a stale expectedRevision on a binary live file is a conflict, not an exception
            val stale = fx.engine.revertTo("bin/a.dat", w2.commit, w2.revision, author)
            assertIs<WriteOutcome.Conflict>(stale)
        }
    }
}
