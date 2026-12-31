package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.core.GuardedWrite
import dev.svod.engine.core.VaultFixture
import dev.svod.engine.events.EventTypes
import dev.svod.engine.events.SvodEvent
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.SearchFilters
import dev.svod.engine.index.SearchMode
import dev.svod.engine.index.SearchQuery
import dev.svod.engine.memory.MemoryReview
import dev.svod.engine.memory.ReviewDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The memory review queue (`/api/v1/memory/review`) and the rule book (`/api/v1/memory/rulebook`). */
class MemoryReviewApiTest {

    private val UI = Author("ui", "ui@svod.local")

    private fun obj(body: String) = Json.parseToJsonElement(body).jsonObject
    private fun JsonObject.s(k: String) = this[k]?.jsonPrimitive?.contentOrNull

    private suspend fun note(fx: ApiFixture, path: String, frontmatter: String, body: String) {
        fx.engine.write(path, "---\n$frontmatter\n---\n$body", null, UI)
    }

    private fun review(fx: ApiFixture, query: String = ""): JsonObject {
        val r = fx.get("/api/v1/memory/review$query")
        assertEquals(200, r.statusCode(), r.body())
        return obj(r.body())
    }

    private fun items(list: JsonObject) = list["items"]!!.jsonArray.map { it.jsonObject }
    private fun paths(list: JsonObject) = items(list).map { it.s("path")!! }

    private fun act(fx: ApiFixture, path: String, action: String, expectedRevision: String? = null) =
        fx.post("/api/v1/memory/review", Json.encodeToString(MemoryReviewActionDto.serializer(), MemoryReviewActionDto(path, action, expectedRevision)))

    private suspend fun searchPaths(fx: ApiFixture, text: String): Set<String> {
        fx.index.waitIdle()
        return fx.index.search(SearchQuery(text, SearchFilters(), SearchMode.KEYWORD, 20)).hits.map { it.path }.toSet()
    }

    // ---- review causes ----

    @Test
    fun `the list returns recorded causes in order and omits the field without them`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/fact/c.md", "type: fact\nstatus: provisional\nreview_cause: 'review-required,content-rule:customer-ref'", "A.")
            note(fx, "memory/fact/n.md", "type: fact\nstatus: provisional", "B.")
            fx.index.waitIdle()

            val byPath = items(review(fx)).associateBy { it.s("path")!! }
            assertEquals(
                listOf("review-required", "content-rule:customer-ref"),
                byPath.getValue("memory/fact/c.md")["reviewCauses"]?.jsonArray?.map { it.jsonPrimitive.content },
            )
            assertFalse("reviewCauses" in byPath.getValue("memory/fact/n.md"))
        }
    }

    @Test
    fun `approve and decline remove review_cause and nothing else, and reopen does not restore it`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            for (action in listOf("approve", "decline")) {
                val path = "memory/fact/$action.md"
                note(fx, path, "type: fact\n# keep me\nstatus: provisional\nreview_cause: 'requested'\nsource: chat", "Body of $action.\n")
                assertEquals(200, act(fx, path, action).statusCode())
                val decided = fx.engine.read(path)!!.text
                assertFalse("review_cause" in decided, decided)
                for (line in listOf("type: fact", "# keep me", "source: chat", "Body of $action.")) {
                    assertTrue(line in decided.lines(), "$line in $decided")
                }
                assertEquals(200, act(fx, path, "reopen").statusCode())
                val reopened = fx.engine.read(path)!!.text
                assertFalse("review_cause" in reopened, reopened)
            }
        }
    }

    // ---- review list ----

    @Test
    fun `R1 only provisional memories that are not revoked or superseded are listed`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/fact/p.md", "type: fact\nstatus: provisional", "Provisional fact.")
            note(fx, "memory/fact/a.md", "type: fact\nstatus: active", "Active fact.")
            note(fx, "memory/fact/r.md", "type: fact\nstatus: revoked", "Revoked fact.")
            note(fx, "memory/fact/s.md", "type: fact\nstatus: provisional\nsuperseded_by: memory/fact/p.md", "Superseded fact.")
            fx.index.waitIdle()

            val list = review(fx)
            assertEquals(listOf("memory/fact/p.md"), paths(list))
            assertEquals(1, list["total"]!!.jsonPrimitive.int)
            val item = items(list).single()
            assertEquals("fact", item.s("type")); assertEquals("provisional", item.s("status"))
            assertEquals("false", item.s("needsReview"))
            assertEquals(fx.engine.read("memory/fact/p.md")!!.revision, item.s("revision"))
        }
    }

    @Test
    fun `R2 an active memory flagged needs-review is listed through the index term`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/fact/u.md", "type: fact\nstatus: active\nneeds-review: true", "Uncertain fact.")
            fx.index.waitIdle()

            val list = review(fx)
            assertEquals(listOf("memory/fact/u.md"), paths(list))
            assertEquals("true", items(list).single().s("needsReview"))
        }
    }

    @Test
    fun `R3 private notes are not listed and private spans are masked in the excerpt`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/fact/hidden.md", "type: fact\nstatus: provisional\nprivate: true", "Whole note is private.")
            note(fx, "memory/fact/masked.md", "type: fact\nstatus: provisional", "Visible start <private>api password hunter2</private> visible end.")
            fx.index.waitIdle()

            val list = review(fx)
            assertEquals(listOf("memory/fact/masked.md"), paths(list))
            val excerpt = items(list).single().s("excerpt")!!
            assertFalse(excerpt.contains("hunter2"), excerpt)
            assertTrue(excerpt.startsWith("Visible start") && excerpt.endsWith("visible end."), excerpt)
        }
    }

    @Test
    fun `R4 a captured session carrying status provisional is never listed`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "messy/sessions/2026/s.md", "type: fact\nstatus: provisional", "Transcript.")
            note(fx, "messy/draft.md", "type: fact\nstatus: provisional", "A draft memory.")
            fx.index.waitIdle()

            assertEquals(listOf("messy/draft.md"), paths(review(fx)))
        }
    }

    @Test
    fun `R5 needs-review and contradicting memories come first, then newest, and limits are capped`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/fact/old.md", "type: fact\nstatus: provisional\ncreated: 2026-01-01T00:00:00Z", "Old.")
            note(fx, "memory/fact/new.md", "type: fact\nstatus: provisional\ncreated: 2026-03-01T00:00:00Z", "New.")
            note(fx, "memory/fact/unsure.md", "type: fact\nstatus: provisional\nneeds-review: true\ncreated: 2025-01-01T00:00:00Z", "Unsure.")
            note(fx, "memory/fact/clash.md", "type: fact\nstatus: provisional\ncontradicts: memory/fact/old.md\ncreated: 2025-02-01T00:00:00Z", "Clash.")
            fx.index.waitIdle()

            assertEquals(
                listOf("memory/fact/clash.md", "memory/fact/unsure.md", "memory/fact/new.md", "memory/fact/old.md"),
                paths(review(fx)),
            )
            val limited = review(fx, "?limit=2")
            assertEquals(listOf("memory/fact/clash.md", "memory/fact/unsure.md"), paths(limited))
            assertEquals(4, limited["total"]!!.jsonPrimitive.int, "total counts past the limit")
        }
    }

    @Test
    fun `R5 limit is capped at 500`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val files = (1..501).associate { "memory/fact/n$it.md" to "---\ntype: fact\nstatus: provisional\n---\nFact number $it.\n" }
            assertTrue(fx.engine.writeGuarded(files, files.keys.associateWith { null }, UI, "seed") is GuardedWrite.Applied)
            fx.index.waitIdle()

            val list = review(fx, "?limit=1000")
            assertEquals(500, items(list).size)
            assertEquals(501, list["total"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `R6 a note changed on disk after indexing is judged by its current frontmatter`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/fact/lag.md", "type: fact\nstatus: provisional", "Lagging fact.")
            fx.index.waitIdle()
            assertEquals(listOf("memory/fact/lag.md"), paths(review(fx)))

            // Behind the engine's back, so the index still says provisional.
            Files.writeString(fx.root.resolve("memory/fact/lag.md"), "---\ntype: fact\nstatus: active\n---\nLagging fact.")
            val list = review(fx)
            assertEquals(emptyList(), paths(list))
            assertEquals(0, list["total"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `R3 a note that turned private on disk before reindexing is neither listed nor counted`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/fact/secret.md", "type: fact\nstatus: provisional", "Soon private.")
            fx.index.waitIdle()
            assertEquals(1, review(fx)["total"]!!.jsonPrimitive.int)

            // Behind the engine's back, so the index still lists it as provisional.
            Files.writeString(fx.root.resolve("memory/fact/secret.md"), "---\ntype: fact\nstatus: provisional\nprivate: true\n---\nSoon private.")
            val list = review(fx)
            assertEquals(emptyList(), paths(list))
            assertEquals(0, list["total"]!!.jsonPrimitive.int)
            assertEquals(0, obj(fx.get("/api/v1/memory/dashboard").body())["awaitingReview"]!!.jsonPrimitive.int)
            assertEquals(0, rulebook(fx)["awaitingReview"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `R7 Cyrillic path and body round-trip through list and approve`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/факт/бележка.md"
            note(fx, path, "type: fact\nstatus: provisional\nsubject: база", "Базата е в Германия.")
            fx.index.waitIdle()

            val item = items(review(fx)).single()
            assertEquals(path, item.s("path"))
            assertEquals("Базата е в Германия.", item.s("excerpt"))
            assertEquals("база", item.s("subject"))
            val r = act(fx, path, "approve")
            assertEquals(200, r.statusCode(), r.body())
            assertEquals("active", MarkdownChunker.parse(fx.engine.read(path)!!.text).status)
            assertTrue(fx.engine.read(path)!!.text.endsWith("Базата е в Германия."))
        }
    }

    // ---- who changed a waiting memory, and how long ago ----

    private val PAT = Author("Pat", "pat@example.com", agent = "helper")

    @Test
    fun `W1 a waiting memory names the agent and author of its latest commit and when`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val agentPath = "memory/fact/agent.md"
            val personPath = "memory/fact/person.md"
            note(fx, agentPath, "type: fact\nstatus: provisional", "First.")
            fx.engine.write(agentPath, "---\ntype: fact\nstatus: provisional\n---\nSecond.", fx.engine.read(agentPath)!!.revision, PAT)
            note(fx, personPath, "type: fact\nstatus: provisional", "By a person.")
            fx.index.waitIdle()

            val r = fx.get("/api/v1/memory/review")
            val rows = items(obj(r.body())).associateBy { it.s("path") }
            val agent = rows[agentPath]!!
            assertEquals("helper", agent.s("agent"))
            assertEquals("Pat", agent.s("author"))
            val changed = fx.engine.history(agentPath, 1).first().epochSeconds
            assertEquals(java.time.Instant.ofEpochSecond(changed).toString(), agent.s("changedAt"))
            assertEquals("0", agent.s("waitDays"))
            assertFalse("agent" in rows[personPath]!!, "no agent for a person's commit")
            assertEquals("ui", rows[personPath]!!.s("author"))
            assertFalse("pat@example.com" in r.body(), "the author's email is not returned")
        }
    }

    @Test
    fun `W2 waiting days follow review-digest and do not change order, limit or total`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/fact/a.md", "type: fact\nstatus: provisional\ncreated: 2026-01-01T00:00:00Z", "A.")
            note(fx, "memory/fact/b.md", "type: fact\nstatus: provisional\ncreated: 2026-02-01T00:00:00Z", "B.")
            fx.index.waitIdle()
            val now = System.currentTimeMillis() / 1000

            for (nowEpoch in listOf(now + 5 * 86400 + 60, now - 3 * 86400)) {
                val (rows, total) = MemoryReview.list(fx.engine, fx.index, 1, nowEpoch)
                assertEquals(2, total)
                assertEquals(listOf("memory/fact/b.md"), rows.map { it.path })
                val digest = dev.svod.engine.core.VaultReader.open(fx.engine.root)
                    .use { ReviewDigest.build(it, { c -> c.agent }, null, nowEpoch) }.items.associateBy { it.path }
                val row = rows.single()
                assertEquals(if (nowEpoch > now) 5L else 0L, row.waitDays)
                assertEquals(digest[row.path]!!.waitDays, row.waitDays)
                assertEquals(digest[row.path]!!.author, row.author)
            }
        }
    }

    @Test
    fun `W3 an indexed note without a commit is listed without the commit fields`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            VaultFixture.create().use { other ->
                val path = "memory/fact/loose.md"
                val text = "---\ntype: fact\nstatus: provisional\n---\nNever committed."
                // The index only reads commits, so it gets the path from one vault and is paired with a second
                // engine whose copy of the file was never committed.
                fx.engine.write(path, text, null, UI)
                fx.index.waitIdle()
                val engine = other.open()
                Files.createDirectories(other.root.resolve("memory/fact"))
                Files.writeString(other.root.resolve(path), text)

                val (rows, total) = MemoryReview.list(engine, fx.index, 10)
                assertEquals(1, total)
                val row = rows.single()
                assertEquals(path, row.path)
                assertEquals(listOf(null, null, null, null), listOf(row.agent, row.author, row.changedAt, row.waitDays))
            }
        }
    }

    @Test
    fun `W4 the contract describes the four fields as optional`() {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir)
        val yaml = Files.readString(java.nio.file.Paths.get(projectDir, "..", "contract", "openapi.yaml").normalize())
            .replace("\r\n", "\n")
        val block = yaml.substringAfter("\n    MemoryReviewItem:\n").substringBefore("\n    MemoryReviewList:")
        for (k in listOf("agent", "author", "changedAt", "waitDays")) {
            assertTrue(Regex("\n        $k: \\{[^\n]*nullable: true").containsMatchIn(block), k)
        }
        assertTrue("required: [path, title, excerpt, needsReview, revision]" in block, block)
    }

    // ---- review actions ----

    @Test
    fun `A1 approve activates the memory in one commit by the principal and keeps the body`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/approve.md"
            val body = "Prod DB lives in eu-west-1.\n\n  indented line kept\n"
            note(fx, path, "type: fact\nstatus: provisional\nsubject: infra\nconfidence: 0.8\nneeds-review: true\ncreated: 2026-09-01T10:00:00Z", body)
            fx.index.waitIdle()
            assertFalse("memory/fact/approve.md" in searchPaths(fx, "eu-west-1"), "provisional is hidden before")
            val before = fx.engine.read(path)!!
            val beforeDoc = MarkdownChunker.parse(before.text)
            val commitsBefore = fx.engine.history(path).size

            val r = act(fx, path, "approve", before.revision)
            assertEquals(200, r.statusCode(), r.body())
            val res = obj(r.body())
            assertEquals(path, res.s("path")); assertEquals("active", res.s("status"))
            val after = fx.engine.read(path)!!
            assertEquals(after.revision, res.s("revision"))

            val doc = MarkdownChunker.parse(after.text)
            assertEquals("active", doc.status)
            assertFalse(doc.needsReview)
            assertEquals(beforeDoc.body, doc.body, "body byte-identical")
            assertEquals(
                beforeDoc.frontmatter.keys.filter { it != "needs-review" } + listOf("reviewed_at", "reviewed_by"),
                doc.frontmatter.keys.toList(),
                "other keys kept in order",
            )
            for (k in listOf("type", "subject", "confidence", "created")) assertEquals(beforeDoc.frontmatter[k], doc.frontmatter[k], k)
            assertEquals("svod-ui", doc.frontmatter["reviewed_by"])
            assertNotNull(java.time.Instant.parse(doc.frontmatter["reviewed_at"].toString()))

            val history = fx.engine.history(path)
            assertEquals(commitsBefore + 1, history.size, "exactly one commit")
            assertEquals("svod-ui", history.first().authorName)
            assertEquals(res.s("commit"), history.first().commit)
            assertTrue(path in searchPaths(fx, "eu-west-1"), "approved memory is recallable")
        }
    }

    @Test
    fun `A1 review actions leave untouched frontmatter lines byte-identical`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/handwritten.md"
            val kept = listOf(
                "type: fact",
                "# written by hand, keep this comment",
                "created: 2026-09-01T10:00:00Z",
                "date: 2026-09-01",
                "subject: \"база данни\"",
            )
            val raw = "---\n${kept[0]}\n${kept[1]}\nstatus: provisional\n${kept[2]}\n${kept[3]}\n${kept[4]}\nneeds-review: true\n---\nBody line.\n"
            fx.engine.write(path, raw, null, UI)

            for (action in listOf("approve", "reopen", "decline", "reopen")) {
                val r = act(fx, path, action)
                assertEquals(200, r.statusCode(), r.body())
                val text = fx.engine.read(path)!!.text
                val lines = text.lines()
                for (line in kept) assertTrue(line in lines, "after $action, '$line' is gone:\n$text")
                assertEquals(kept, lines.filter { it in kept }, "after $action the kept lines stay in order")
                assertTrue(text.endsWith("---\nBody line.\n"), text)
                assertEquals(obj(r.body()).s("status"), MarkdownChunker.parse(text).status)
            }
            val last = fx.engine.read(path)!!.text
            assertFalse("needs-review" in last, last)
            assertEquals(1, last.lines().count { it.startsWith("reviewed_at:") }, last)
        }
    }

    @Test
    fun `A2 decline revokes the memory and keeps it hidden`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/decline.md"
            note(fx, path, "type: fact\nstatus: active\nneeds-review: true", "Staging uses zebrafish.")
            fx.index.waitIdle()
            assertTrue(path in searchPaths(fx, "zebrafish"))

            val r = act(fx, path, "decline")
            assertEquals(200, r.statusCode(), r.body())
            assertEquals("revoked", obj(r.body()).s("status"))
            val doc = MarkdownChunker.parse(fx.engine.read(path)!!.text)
            assertEquals("revoked", doc.status); assertFalse(doc.needsReview)
            assertFalse(path in searchPaths(fx, "zebrafish"), "revoked memory is hidden")
            assertEquals(emptyList(), paths(review(fx)))
        }
    }

    @Test
    fun `A2 declining an active never-reviewed memory retires it and lists it as decided`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/retire.md"
            note(fx, path, "type: fact\nstatus: active", "Staging uses axolotls.")
            fx.index.waitIdle()
            assertTrue(path in searchPaths(fx, "axolotls"))
            val revision = obj(fx.get("/api/v1/file?path=${ApiFixture.enc(path)}").body()).s("revision")

            val body = Json.encodeToString(
                MemoryReviewActionDto.serializer(),
                MemoryReviewActionDto(path, "decline", revision, reason = "Out of date"),
            )
            val r = fx.post("/api/v1/memory/review", body)
            assertEquals(200, r.statusCode(), r.body())
            assertEquals("revoked", obj(r.body()).s("status"))
            val text = fx.engine.read(path)!!.text
            assertTrue(text.endsWith("Staging uses axolotls."), text)
            assertFalse(path in searchPaths(fx, "axolotls"))

            val decided = items(obj(fx.get("/api/v1/memory/review/decided").body())).single { it.s("path") == path }
            assertEquals("revoked", decided.s("status"))
            assertEquals("Out of date", decided.s("reviewReason"))
        }
    }

    @Test
    fun `A3 reopen after approve and after decline makes the memory provisional again`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/reopen.md"
            note(fx, path, "type: fact\nstatus: provisional", "Deploys happen on quokka day.")
            fx.index.waitIdle()

            for (first in listOf("approve", "decline")) {
                assertEquals(200, act(fx, path, first).statusCode())
                val r = act(fx, path, "reopen")
                assertEquals(200, r.statusCode(), r.body())
                assertEquals("provisional", obj(r.body()).s("status"))
                assertEquals("provisional", MarkdownChunker.parse(fx.engine.read(path)!!.text).status)
                assertFalse(path in searchPaths(fx, "quokka"), "hidden again after reopening a $first")
                assertEquals(listOf(path), paths(review(fx)))
            }
        }
    }

    @Test
    fun `A4 a stale expectedRevision is a 409 conflict and leaves the file alone`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/stale.md"
            note(fx, path, "type: fact\nstatus: provisional", "First.")
            val stale = fx.engine.read(path)!!.revision
            fx.engine.write(path, "---\ntype: fact\nstatus: provisional\n---\nSecond.", stale, UI)
            val current = fx.engine.read(path)!!

            val r = act(fx, path, "approve", stale)
            assertEquals(409, r.statusCode(), r.body())
            val body = obj(r.body())
            assertEquals(path, body.s("path")); assertEquals(current.revision, body.s("current"))
            assertEquals(current, fx.engine.read(path), "file unchanged")
        }
    }

    @Test
    fun `A5 non-memory, missing, bad action and superseded are refused`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            fx.engine.write("notes/plain.md", "# Plain\nNo frontmatter.", null, UI)
            note(fx, "notes/tagged.md", "tags: [x]", "Frontmatter without status or type.")
            note(fx, "memory/fact/old.md", "type: fact\nstatus: revoked\nsuperseded_by: memory/fact/new.md", "Old.")
            note(fx, "memory/fact/ok.md", "type: fact\nstatus: provisional", "Fine.")

            assertEquals(400, act(fx, "notes/plain.md", "approve").statusCode())
            assertEquals(400, act(fx, "notes/tagged.md", "approve").statusCode())
            assertEquals(404, act(fx, "memory/fact/missing.md", "approve").statusCode())
            val bad = act(fx, "memory/fact/ok.md", "delete")
            assertEquals(400, bad.statusCode()); assertEquals("bad_request", obj(bad.body()).s("error"))
            val sup = act(fx, "memory/fact/old.md", "reopen")
            assertEquals(409, sup.statusCode(), sup.body()); assertEquals("superseded", obj(sup.body()).s("error"))
            assertEquals("revoked", MarkdownChunker.parse(fx.engine.read("memory/fact/old.md")!!.text).status)
            assertEquals("provisional", MarkdownChunker.parse(fx.engine.read("memory/fact/ok.md")!!.text).status)
        }
    }

    @Test
    fun `A7 a review publishes commit created with tool memory review and the vault`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/event.md"
            note(fx, path, "type: fact\nstatus: provisional", "Event fact.")
            val received = CopyOnWriteArrayList<SvodEvent>()
            val job = launch(Dispatchers.Default) { fx.eventBus.events.collect { received.add(it) } }
            delay(200)

            assertEquals(200, act(fx, path, "approve").statusCode())
            withTimeout(5000) { while (received.none { it.type == EventTypes.COMMIT_CREATED }) delay(20) }
            val e = received.first { it.type == EventTypes.COMMIT_CREATED }
            assertEquals("memory.review", e.data["tool"]!!.jsonPrimitive.content)
            assertEquals(path, e.data["path"]!!.jsonPrimitive.content)
            assertTrue(!e.data["vault"]?.jsonPrimitive?.contentOrNull.isNullOrEmpty(), "event carries the vault: ${e.data}")
            job.cancel()
        }
    }

    @Test
    fun `A8 the dashboard awaitingReview equals the queue total`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/fact/one.md", "type: fact\nstatus: provisional", "One.")
            note(fx, "memory/policy/two.md", "type: policy\nstatus: provisional", "Two.")
            note(fx, "memory/fact/three.md", "type: fact\nstatus: active\nneeds-review: true", "Three.")
            note(fx, "memory/fact/four.md", "type: fact\nstatus: active", "Four.")
            fx.index.waitIdle()

            val dash = obj(fx.get("/api/v1/memory/dashboard").body())
            assertEquals(3, dash["awaitingReview"]!!.jsonPrimitive.int)
            assertEquals(review(fx, "?limit=1")["total"]!!.jsonPrimitive.int, dash["awaitingReview"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `A9 approving a provisional procedure revokes the version it supersedes in the same commit`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val v1 = "memory/procedure/v1.md"
            val v2 = "memory/procedure/v2.md"
            note(fx, v1, "type: procedure\nstatus: active\nsubject: deploy-api", "1. Build\n2. Push")
            note(fx, v2, "type: procedure\nstatus: provisional\nsubject: deploy-api\nsupersedes: $v1", "1. Build\n2. Push\n3. Restart")
            fx.index.waitIdle()
            val v1Commits = fx.engine.history(v1).size

            val r = act(fx, v2, "approve")
            assertEquals(200, r.statusCode(), r.body())
            val res = obj(r.body())
            assertEquals("active", res.s("status"))
            assertEquals(fx.engine.read(v2)!!.revision, res.s("revision"))

            val newDoc = MarkdownChunker.parse(fx.engine.read(v2)!!.text)
            assertEquals("active", newDoc.status)
            val oldDoc = MarkdownChunker.parse(fx.engine.read(v1)!!.text)
            assertEquals("revoked", oldDoc.status)
            assertEquals(v2, oldDoc.supersededBy)
            assertEquals("1. Build\n2. Push", oldDoc.body.trim(), "the old steps are kept")

            val oldHistory = fx.engine.history(v1)
            assertEquals(v1Commits + 1, oldHistory.size)
            assertEquals(res.s("commit"), oldHistory.first().commit, "one commit for both files")
            assertEquals(res.s("commit"), fx.engine.history(v2).first().commit)
            assertEquals("svod-ui", oldHistory.first().authorName)
        }
    }

    @Test
    fun `A9 approving a procedure that supersedes a pending version only activates it`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val v1 = "memory/procedure/v1.md"
            val v2 = "memory/procedure/v2.md"
            val v3 = "memory/procedure/v3.md"
            note(fx, v1, "type: procedure\nstatus: active\nsubject: deploy-api", "1. Build\n2. Push")
            note(fx, v2, "type: procedure\nstatus: provisional\nsubject: deploy-api\nsupersedes: $v1", "1. Build\n2. Push\n3. Restart")
            note(fx, v3, "type: procedure\nstatus: provisional\nsubject: deploy-api\nsupersedes: $v2", "1. Build\n2. Push\n3. Restart\n4. Check")
            val v1Before = fx.engine.read(v1)!!
            val v2Before = fx.engine.read(v2)!!

            assertEquals(200, act(fx, v3, "approve").statusCode())
            assertEquals("active", MarkdownChunker.parse(fx.engine.read(v3)!!.text).status)
            assertEquals(v2Before, fx.engine.read(v2), "an unreviewed version is not retired by another's approval")
            assertEquals(v1Before, fx.engine.read(v1), "the chain is not followed")
        }
    }

    @Test
    fun `A9 approving a procedure whose target is already retired never touches the version that replaced it`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val v1 = "memory/procedure/v1.md"
            val v2 = "memory/procedure/v2.md"
            val v3 = "memory/procedure/v3.md"
            note(fx, v1, "type: procedure\nstatus: revoked\nsubject: deploy-api\nsuperseded_by: $v3", "1. Build\n2. Push")
            note(fx, v3, "type: procedure\nstatus: active\nsubject: deploy-api\nsupersedes: $v1", "1. Build\n2. Push\n3. Check")
            note(fx, v2, "type: procedure\nstatus: provisional\nsubject: deploy-api\nsupersedes: $v1", "1. Build\n2. Push\n3. Restart")
            val v1Before = fx.engine.read(v1)!!
            val v3Before = fx.engine.read(v3)!!

            assertEquals(200, act(fx, v2, "approve").statusCode())
            assertEquals("active", MarkdownChunker.parse(fx.engine.read(v2)!!.text).status)
            assertEquals(v1Before, fx.engine.read(v1))
            assertEquals(v3Before, fx.engine.read(v3), "the approved newer version is left active")
        }
    }

    @Test
    fun `A9 approving a procedure never retires a note that is not a procedure`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val policy = "memory/policy/p.md"
            val proc = "memory/procedure/x.md"
            note(fx, policy, "type: policy\nstatus: active", "Deploys go through a PR.")
            note(fx, proc, "type: procedure\nstatus: provisional\nsubject: deploy\nsupersedes: $policy", "1. Open a PR")
            val before = fx.engine.read(policy)!!

            assertEquals(200, act(fx, proc, "approve").statusCode())
            assertEquals("active", MarkdownChunker.parse(fx.engine.read(proc)!!.text).status)
            assertEquals(before, fx.engine.read(policy), "the policy is untouched")
        }
    }

    @Test
    fun `A9 declining a provisional procedure leaves the version it supersedes active`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val v1 = "memory/procedure/v1.md"
            val v2 = "memory/procedure/v2.md"
            note(fx, v1, "type: procedure\nstatus: active\nsubject: deploy-api", "1. Build\n2. Push")
            note(fx, v2, "type: procedure\nstatus: provisional\nsubject: deploy-api\nsupersedes: $v1", "1. Build\n2. Push\n3. Restart")
            val before = fx.engine.read(v1)!!

            assertEquals(200, act(fx, v2, "decline").statusCode())
            assertEquals("revoked", MarkdownChunker.parse(fx.engine.read(v2)!!.text).status)
            assertEquals(before, fx.engine.read(v1), "the active version is untouched")
        }
    }

    @Test
    fun `A10 approving a marked fact revokes the version it supersedes in the same commit`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val old = "memory/fact/old.md"
            val new = "memory/fact/new.md"
            note(fx, old, "type: fact\nstatus: active", "Prod DB is in us-east-1.")
            note(fx, new, "type: fact\nstatus: provisional\nsupersedes: $old\nsupersede_on_approval: true", "Prod DB is in eu-west-1.")

            val r = act(fx, new, "approve")
            assertEquals(200, r.statusCode(), r.body())
            val oldDoc = MarkdownChunker.parse(fx.engine.read(old)!!.text)
            assertEquals("revoked", oldDoc.status)
            assertEquals(new, oldDoc.supersededBy)
            assertEquals(obj(r.body()).s("commit"), fx.engine.history(old).first().commit)
            assertEquals(obj(r.body()).s("commit"), fx.engine.history(new).first().commit)
            assertEquals(true, frontmatter(fx, new)["supersede_on_approval"], "the marker stays for a later reopen")
        }
    }

    @Test
    fun `A10 a hand-written supersedes, another type or a decline changes nothing else`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/fact/old.md", "type: fact\nstatus: active", "Old.")
            note(fx, "memory/policy/p.md", "type: policy\nstatus: active", "A policy.")
            note(fx, "memory/fact/plain.md", "type: fact\nstatus: provisional\nsupersedes: memory/fact/old.md", "Plain.")
            note(fx, "memory/fact/cross.md", "type: fact\nstatus: provisional\nsupersedes: memory/policy/p.md\nsupersede_on_approval: true", "Cross.")
            note(fx, "memory/fact/no.md", "type: fact\nstatus: provisional\nsupersedes: memory/fact/old.md\nsupersede_on_approval: true", "No.")
            val old = fx.engine.read("memory/fact/old.md")!!
            val policy = fx.engine.read("memory/policy/p.md")!!

            assertEquals(200, act(fx, "memory/fact/plain.md", "approve").statusCode())
            assertEquals(200, act(fx, "memory/fact/cross.md", "approve").statusCode())
            assertEquals(200, act(fx, "memory/fact/no.md", "decline").statusCode())
            assertEquals(old, fx.engine.read("memory/fact/old.md"))
            assertEquals(policy, fx.engine.read("memory/policy/p.md"))
        }
    }

    // ---- recently decided ----

    private fun decided(fx: ApiFixture, query: String = ""): JsonObject {
        val r = fx.get("/api/v1/memory/review/decided$query")
        assertEquals(200, r.statusCode(), r.body())
        return obj(r.body())
    }

    @Test
    fun `D1 approved and declined memories are listed with who, when and why`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val yes = "memory/fact/yes.md"
            val no = "memory/fact/no.md"
            note(fx, yes, "type: fact\nstatus: provisional\nsubject: infra\ntitle: Kept", "Approved fact.")
            note(fx, no, "type: fact\nstatus: provisional", "Declined fact.")
            assertEquals(200, act(fx, yes, "approve").statusCode())
            assertEquals(200, actWithReason(fx, no, "decline", "out of date").statusCode())
            fx.index.waitIdle()

            val list = decided(fx)
            assertEquals(2, list["total"]!!.jsonPrimitive.int)
            val rows = items(list).associateBy { it.s("path") }
            val approved = rows[yes]!!
            assertEquals("active", approved.s("status"))
            assertEquals("Kept", approved.s("title"))
            assertEquals("infra", approved.s("subject"))
            assertEquals("fact", approved.s("type"))
            assertEquals("Approved fact.", approved.s("excerpt"))
            assertEquals("svod-ui", approved.s("reviewedBy"))
            assertEquals(frontmatter(fx, yes)["reviewed_at"].toString(), approved.s("reviewedAt"))
            assertFalse("reviewReason" in approved, "no reason was given")
            assertEquals(fx.engine.read(yes)!!.revision, approved.s("revision"))
            val declined = rows[no]!!
            assertEquals("revoked", declined.s("status"))
            assertEquals("out of date", declined.s("reviewReason"))
            assertEquals(fx.engine.read(no)!!.revision, declined.s("revision"))
        }
    }

    @Test
    fun `D2 reopen with the listed revision moves a decision back to the queue`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/again.md"
            note(fx, path, "type: fact\nstatus: provisional", "Think again.")
            assertEquals(200, act(fx, path, "decline").statusCode())
            fx.index.waitIdle()
            val row = items(decided(fx)).single()

            val r = act(fx, path, "reopen", row.s("revision"))
            assertEquals(200, r.statusCode(), r.body())
            fx.index.waitIdle()
            assertEquals(emptyList(), paths(decided(fx)))
            assertEquals(listOf(path), paths(review(fx)))
        }
    }

    @Test
    fun `D3 decisions are ordered newest first then by path, and the limit keeps the total`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/fact/old.md", "type: fact\nstatus: active\nreviewed_at: '2026-01-01T00:00:00Z'", "Old.")
            note(fx, "memory/fact/b.md", "type: fact\nstatus: revoked\nreviewed_at: '2026-03-01T00:00:00Z'", "B.")
            note(fx, "memory/fact/a.md", "type: fact\nstatus: active\nreviewed_at: '2026-03-01T00:00:00Z'", "A.")
            note(fx, "memory/fact/yaml.md", "type: fact\nstatus: active\nreviewed_at: 2026-05-01T10:00:00Z", "Unquoted.")
            note(fx, "memory/fact/bad.md", "type: fact\nstatus: active\nreviewed_at: last tuesday", "Unreadable.")
            fx.index.waitIdle()

            val list = decided(fx)
            val order = listOf("yaml", "a", "b", "old", "bad").map { "memory/fact/$it.md" }
            assertEquals(order, paths(list))
            assertEquals("2026-05-01T10:00:00Z", items(list).first().s("reviewedAt"))
            assertEquals("last tuesday", items(list).last().s("reviewedAt"))

            val cut = decided(fx, "?limit=2")
            assertEquals(order.take(2), paths(cut))
            assertEquals(5, cut["total"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `D4 only current decisions that can be reopened are listed`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val at = "reviewed_at: '2026-01-01T00:00:00Z'"
            note(fx, "memory/fact/never-a.md", "type: fact\nstatus: active", "x")
            note(fx, "memory/fact/never-r.md", "type: fact\nstatus: revoked", "x")
            note(fx, "memory/fact/prov.md", "type: fact\nstatus: provisional\n$at", "x")
            note(fx, "memory/fact/sup.md", "type: fact\nstatus: revoked\nsuperseded_by: memory/fact/ok.md\n$at", "x")
            note(fx, "memory/fact/exp.md", "type: fact\nstatus: active\nexpires_at: 2001-01-01T00:00:00Z\n$at", "x")
            note(fx, "memory/fact/priv.md", "type: fact\nstatus: active\nprivate: true\n$at", "x")
            note(fx, "messy/sessions/2026/s.md", "type: fact\nstatus: active\n$at", "x")
            note(fx, "memory/fact/flag.md", "type: fact\nstatus: active\nneeds-review: true\n$at", "x")
            note(fx, "memory/fact/ok.md", "type: fact\nstatus: active\n$at", "x")
            note(fx, "memory/fact/late.md", "type: fact\nstatus: active\n$at", "x")
            fx.index.waitIdle()
            assertEquals(listOf("memory/fact/late.md", "memory/fact/ok.md"), paths(decided(fx)))
            assertTrue("memory/fact/flag.md" in paths(review(fx)))

            // Behind the engine's back, so the index still lists it as a public active note.
            Files.writeString(fx.root.resolve("memory/fact/late.md"), "---\ntype: fact\nstatus: active\nprivate: true\n$at\n---\nx")
            val list = decided(fx)
            assertEquals(listOf("memory/fact/ok.md"), paths(list))
            assertEquals(1, list["total"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `D5 private spans are removed from a decided row`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val hidden = "<private>HIDDEN</private>"
            note(
                fx, "memory/fact/m.md",
                "type: fact\nstatus: active\ntitle: \"T $hidden\"\nsubject: \"s $hidden\"\nreviewed_at: '2026-01-01T00:00:00Z'\nreview_reason: \"why $hidden\"",
                "Body $hidden end.",
            )
            fx.index.waitIdle()
            val row = items(decided(fx)).single()
            assertFalse("HIDDEN" in row.toString(), row.toString())
            assertEquals("T", row.s("title"))
            assertEquals("s", row.s("subject"))
            assertEquals("why", row.s("reviewReason"))
        }
    }

    // ---- rule book ----

    private fun rulebook(fx: ApiFixture, query: String = ""): JsonObject {
        val r = fx.get("/api/v1/memory/rulebook$query")
        assertEquals(200, r.statusCode(), r.body())
        return obj(r.body())
    }

    @Test
    fun `B0 with a project its rules come first, then mentions, then the newest, and total counts what the limit cut`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/policy/a.md", "type: policy\nstatus: active\ntitle: A general\ncreated: 2026-01-01", "Old rule.")
            note(fx, "memory/policy/b.md", "type: policy\nstatus: active\ntitle: B general\ncreated: 2026-03-01", "New rule.")
            note(fx, "memory/policy/c.md", "type: policy\nstatus: active\ntitle: C\nsubject: svod-engine\ncreated: 2025-01-01", "By subject.")
            note(fx, "memory/preference/d.md", "type: preference\nstatus: active\ntitle: D\ncreated: 2025-06-01", "In Svod Engine write tests.")
            note(fx, "memory/policy/e.md", "type: policy\nstatus: active\ntitle: E\ncreated: 2024-01-01", "About svod-engineering.")
            fx.index.waitIdle()

            val book = rulebook(fx, "?project=svod-engine")
            assertEquals(listOf("C", "D", "B general", "A general", "E"), items(book).map { it.s("title") })
            val cut = rulebook(fx, "?project=svod-engine&limit=2")
            assertEquals(listOf("C", "D"), items(cut).map { it.s("title") })
            assertEquals(5, cut["total"]!!.jsonPrimitive.int)
            assertEquals(items(rulebook(fx)).map { it.s("path") }, items(rulebook(fx, "?project=%20")).map { it.s("path") }, "a blank project changes nothing")
        }
    }

    @Test
    fun `B1 the rule book lists active policies and preferences only`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/policy/a.md", "type: policy\nstatus: active\ntitle: Zeta rule\nsubject: deploy", "Deploy on Tuesdays.")
            note(fx, "memory/policy/b.md", "type: policy\nstatus: active\ntitle: Alpha rule", "Write tests first.")
            note(fx, "memory/preference/c.md", "type: preference\nstatus: active", "Terse answers.")
            note(fx, "memory/policy/prov.md", "type: policy\nstatus: provisional", "Provisional policy.")
            note(fx, "memory/policy/rev.md", "type: policy\nstatus: revoked", "Revoked policy.")
            note(fx, "memory/policy/sup.md", "type: policy\nstatus: active\nsuperseded_by: memory/policy/a.md", "Superseded policy.")
            note(fx, "memory/policy/exp.md", "type: policy\nstatus: active\nexpires_at: 2001-01-01T00:00:00Z", "Expired policy.")
            note(fx, "messy/policy.md", "type: policy\nstatus: active", "Draft policy.")
            note(fx, "memory/fact/f.md", "type: fact\nstatus: active", "A fact.")
            fx.index.waitIdle()

            val book = rulebook(fx)
            val rows = book["items"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("memory/policy/b.md", "memory/policy/a.md", "memory/preference/c.md"), rows.map { it.s("path") })
            assertEquals(listOf("Alpha rule", "Zeta rule", "Terse answers."), rows.map { it.s("title") })
            assertEquals("deploy", rows[1].s("subject"))
            assertEquals(1, book["awaitingReview"]!!.jsonPrimitive.int)

            val facts = rulebook(fx, "?types=fact")["items"]!!.jsonArray.map { it.jsonObject.s("path") }
            assertEquals(listOf("memory/fact/f.md"), facts)
        }
    }

    @Test
    fun `B2 private text in a title or subject is not shown`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            for (status in listOf("active", "provisional")) {
                note(fx, "memory/policy/$status.md", "type: policy\nstatus: $status\ntitle: \"Plan <private>HIDDEN</private>\"\nsubject: \"db <private>HIDDEN</private>\"", "Text.")
            }
            fx.index.waitIdle()
            for (row in listOf(items(rulebook(fx)).single(), items(review(fx)).single())) {
                assertEquals("Plan" to "db", row.s("title") to row.s("subject"))
            }
        }
    }

    @Test
    fun `B2 the summary is the first non-heading line, masked and bounded, and private notes are excluded`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/policy/s.md", "type: policy\nstatus: active", "# Heading\n\nKeep <private>token abc</private> it short.\nSecond line.")
            note(fx, "memory/policy/long.md", "type: policy\nstatus: active", "x".repeat(300))
            note(fx, "memory/policy/p.md", "type: policy\nstatus: active\nprivate: true", "Private policy.")
            fx.index.waitIdle()

            val rows = rulebook(fx)["items"]!!.jsonArray.map { it.jsonObject }.associateBy { it.s("path") }
            assertEquals(setOf("memory/policy/s.md", "memory/policy/long.md"), rows.keys)
            val summary = rows["memory/policy/s.md"]!!.s("summary")!!
            assertTrue(summary.startsWith("Keep") && summary.endsWith("it short."), summary)
            assertFalse(summary.contains("abc"), summary)
            assertEquals("Heading", rows["memory/policy/s.md"]!!.s("title"))
            assertEquals(160, rows["memory/policy/long.md"]!!.s("summary")!!.length)
        }
    }

    private fun actWithReason(fx: ApiFixture, path: String, action: String, reason: String) =
        fx.post(
            "/api/v1/memory/review",
            JsonObject(mapOf("path" to JsonPrimitive(path), "action" to JsonPrimitive(action), "reason" to JsonPrimitive(reason))).toString(),
        )

    private suspend fun frontmatter(fx: ApiFixture, path: String) = MarkdownChunker.parse(fx.engine.read(path)!!.text).frontmatter

    @Test
    fun `a reason is stored in the review commit and a later action without one removes it`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/x.md"
            note(fx, path, "type: fact\n# kept\ncreated: 2026-09-01T10:00:00Z\nstatus: provisional", "The body.\n")
            val before = fx.engine.head()

            val declined = actWithReason(fx, path, "decline", "  out of\n\tdate \u2028 now  ")
            assertEquals(200, declined.statusCode(), declined.body())
            val commit = obj(declined.body()).s("commit")
            assertEquals(commit, fx.engine.head())
            assertEquals(before, fx.engine.history(path, 2)[1].commit, "a single commit")
            val text = fx.engine.read(path)!!.text
            assertTrue(text.startsWith("---\ntype: fact\n# kept\ncreated: 2026-09-01T10:00:00Z\nstatus: revoked\n"), text)
            assertTrue(text.endsWith("---\nThe body.\n"), text)
            val fm = frontmatter(fx, path)
            assertEquals("out of date now", fm["review_reason"])
            assertNotNull(fm["reviewed_at"])
            assertNotNull(fm["reviewed_by"])

            assertEquals(200, act(fx, path, "reopen").statusCode())
            assertFalse("review_reason" in frontmatter(fx, path))

            assertEquals(200, actWithReason(fx, path, "approve", "no").statusCode())
            assertEquals("no", frontmatter(fx, path)["review_reason"])
            assertEquals(200, actWithReason(fx, path, "reopen", "check again").statusCode())
            assertEquals("check again", frontmatter(fx, path)["review_reason"])
            assertEquals(200, actWithReason(fx, path, "decline", "   ").statusCode())
            assertFalse("review_reason" in frontmatter(fx, path))
        }
    }

    @Test
    fun `moving a note named in a reason cannot break the declined note's frontmatter`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/x.md"
            note(fx, path, "type: fact\nstatus: provisional", "The body.\n")
            note(fx, "notes/target.md", "type: fact", "Target.\n")
            assertEquals(200, actWithReason(fx, path, "decline", "replaced by [[target]]").statusCode())
            val target = fx.engine.read("notes/target.md")!!
            val author = dev.svod.engine.core.Author("Person", "person@example.test")
            val moved = fx.engine.moveWithLinks(target.path, "notes/it's new.md", target.revision, author)
            assertTrue(moved.outcome is dev.svod.engine.core.WriteOutcome.Success, "$moved")
            val fm = frontmatter(fx, path)
            assertEquals("revoked", fm["status"])
            assertEquals("replaced by [target]", fm["review_reason"])
        }
    }

    @Test
    fun `a reason over 500 characters is refused and nothing is written`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/x.md"
            note(fx, path, "type: fact\nstatus: provisional", "The body.\n")
            val before = fx.engine.head()
            val r = actWithReason(fx, path, "decline", "a".repeat(501))
            assertEquals(400, r.statusCode(), r.body())
            assertEquals(before, fx.engine.head())
            assertEquals(200, actWithReason(fx, path, "decline", "a".repeat(500)).statusCode())
        }
    }

    @Test
    fun `B3 rule book limit defaults to 40 and is capped at 200`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val files = (1..201).associate { "memory/policy/p$it.md" to "---\ntype: policy\nstatus: active\n---\nPolicy $it.\n" }
            assertTrue(fx.engine.writeGuarded(files, files.keys.associateWith { null }, UI, "seed") is GuardedWrite.Applied)
            fx.index.waitIdle()

            val book = rulebook(fx)
            assertEquals(40, book["items"]!!.jsonArray.size)
            assertEquals(0, book["awaitingReview"]!!.jsonPrimitive.int)
            assertEquals(200, rulebook(fx, "?limit=1000")["items"]!!.jsonArray.size)
        }
    }

    @Test
    fun `B4 a bold first line is the title, and neither a code comment nor a later section heading is`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            // The shape of a live deploy policy whose `# comment` inside a bash block became its title.
            val body = "**Разгръщане на код не пресъздава данните.**\n\n" +
                "```bash\n# първо данните, без --build\ndocker compose up -d postgres\n```\n\n" +
                "Пипа само услугите с код.\n\n## Свързан капан\n\nОще текст.\n"
            note(fx, "memory/policy/deploy.md", "type: policy\nstatus: active", body)
            note(fx, "memory/policy/code-first.md", "type: policy\nstatus: active", "~~~\n# not a title\n~~~\nReal first line.\n")
            fx.index.waitIdle()

            val rows = rulebook(fx)["items"]!!.jsonArray.map { it.jsonObject }.associateBy { it.s("path") }
            assertEquals("Разгръщане на код не пресъздава данните.", rows["memory/policy/deploy.md"]!!.s("title"))
            assertEquals("Пипа само услугите с код.", rows["memory/policy/deploy.md"]!!.s("summary"))
            assertEquals("Real first line.", rows["memory/policy/code-first.md"]!!.s("title"))

            note(fx, "memory/fact/q.md", "type: fact\nstatus: provisional", body)
            fx.index.waitIdle()
            assertEquals("Разгръщане на код не пресъздава данните.", items(review(fx)).single().s("title"))
        }
    }

    // ---- defer ----

    private fun today() = java.time.LocalDate.now(java.time.ZoneOffset.UTC)

    private fun defer(
        fx: ApiFixture, path: String, until: String? = today().plusDays(7).toString(),
        expectedRevision: String? = null, reason: String? = null, action: String = "defer",
    ) = fx.post(
        "/api/v1/memory/review",
        Json.encodeToString(MemoryReviewActionDto.serializer(), MemoryReviewActionDto(path, action, expectedRevision, reason, until)),
    )

    @Test
    fun `defer writes one commit with the two keys and changes nothing else`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/later.md"
            note(fx, path, "type: fact\n# keep me\nstatus: provisional\ncreated: 2026-09-01T10:00:00Z", "Body.\n\n  indented\n")
            fx.index.waitIdle()
            val before = fx.engine.read(path)!!
            val commits = fx.engine.history(path).size
            val until = today().plusDays(7).toString()

            val r = defer(fx, path, until, before.revision)
            assertEquals(200, r.statusCode(), r.body())
            assertEquals("provisional", obj(r.body()).s("status"))
            val after = fx.engine.read(path)!!
            assertEquals(after.revision, obj(r.body()).s("revision"))
            assertEquals(before.text.lines(), after.text.lines().filterNot { it.startsWith("deferred_") })
            assertTrue(after.text.lines().any { it.startsWith("deferred_until:") && until in it }, after.text)
            val fm = frontmatter(fx, path)
            assertEquals("svod-ui", fm["deferred_by"])
            for (k in listOf("reviewed_at", "reviewed_by", "review_reason")) assertFalse(k in fm, k)
            val history = fx.engine.history(path)
            assertEquals(commits + 1, history.size)
            assertEquals("svod-ui", history.first().authorName)
        }
    }

    @Test
    fun `deferred rows come last, soonest first, and are still counted`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            note(fx, "memory/fact/plain.md", "type: fact\nstatus: provisional", "Plain.")
            note(fx, "memory/fact/soon.md", "type: fact\nstatus: provisional\nneeds-review: true", "Soon.")
            note(fx, "memory/fact/far.md", "type: fact\nstatus: provisional\ncontradicts: memory/fact/plain.md", "Far.")
            fx.index.waitIdle()
            val soon = today().plusDays(2).toString()
            val far = today().plusDays(30).toString()
            assertEquals(200, defer(fx, "memory/fact/far.md", far).statusCode())
            assertEquals(200, defer(fx, "memory/fact/soon.md", soon).statusCode())
            fx.index.waitIdle()

            val list = review(fx)
            assertEquals(listOf("memory/fact/plain.md", "memory/fact/soon.md", "memory/fact/far.md"), paths(list))
            assertEquals(listOf(null, soon, far), items(list).map { it.s("deferredUntil") })
            assertEquals(3, list["total"]!!.jsonPrimitive.int)
            val cut = review(fx, "?limit=1")
            assertEquals(listOf("memory/fact/plain.md"), paths(cut))
            assertEquals(3, cut["total"]!!.jsonPrimitive.int)
            assertEquals(3, obj(fx.get("/api/v1/memory/dashboard").body())["awaitingReview"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `a deferred row is back at 00 UTC of its return date`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val date = today().plusDays(10)
            note(fx, "memory/fact/a.md", "type: fact\nstatus: provisional\ncreated: 2026-01-01T00:00:00Z", "A.")
            note(fx, "memory/fact/b.md", "type: fact\nstatus: provisional\ncreated: 2026-02-01T00:00:00Z\ndeferred_until: '$date'", "B.")
            fx.index.waitIdle()
            val midnight = date.atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond()

            val before = MemoryReview.list(fx.engine, fx.index, 10, midnight - 1).first
            assertEquals(listOf("memory/fact/a.md", "memory/fact/b.md"), before.map { it.path })
            assertEquals(date.toString(), before.last().deferredUntil)
            val at = MemoryReview.list(fx.engine, fx.index, 10, midnight).first
            assertEquals(listOf("memory/fact/b.md", "memory/fact/a.md"), at.map { it.path })
            assertEquals(listOf<String?>(null, null), at.map { it.deferredUntil })
        }
    }

    @Test
    fun `a hand-written date counts and a broken, past or far one is ignored`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val unquoted = today().plusDays(5).toString()
            note(fx, "memory/fact/hand.md", "type: fact\nstatus: provisional\ndeferred_until: $unquoted", "Hand.")
            val ignored = listOf("word" to "soon", "past" to today().minusDays(1).toString(), "far" to today().plusDays(366).toString())
            for ((name, value) in ignored) {
                note(fx, "memory/fact/$name.md", "type: fact\nstatus: provisional\ndeferred_until: '$value'", "$name.")
            }
            fx.index.waitIdle()

            val rows = items(review(fx))
            assertEquals(
                listOf("memory/fact/far.md", "memory/fact/past.md", "memory/fact/word.md", "memory/fact/hand.md"),
                rows.map { it.s("path") },
            )
            assertEquals(listOf(null, null, null, unquoted), rows.map { it.s("deferredUntil") })
        }
    }

    @Test
    fun `approve, decline and reopen clear a deferral and a second defer replaces it`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            for (action in listOf("approve", "decline", "reopen")) {
                val path = "memory/fact/$action.md"
                note(fx, path, "type: fact\nstatus: provisional", "Body.")
                assertEquals(200, defer(fx, path, today().plusDays(3).toString()).statusCode())
                val second = today().plusDays(9).toString()
                assertEquals(200, defer(fx, path, second).statusCode())
                val text = fx.engine.read(path)!!.text
                assertTrue(second in text, text)
                assertEquals(1, text.lines().count { it.startsWith("deferred_until:") }, text)
                assertEquals(200, act(fx, path, action).statusCode())
                val fm = frontmatter(fx, path)
                assertFalse("deferred_until" in fm || "deferred_by" in fm, "$fm")
            }
        }
    }

    @Test
    fun `defer keeps the state of the memory`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val flagged = "memory/fact/flagged.md"
            val waiting = "memory/fact/waiting.md"
            note(fx, flagged, "type: fact\nstatus: active\nneeds-review: true", "Flagged.")
            note(fx, waiting, "type: fact\nstatus: provisional", "Narwhal fact.")
            val r = defer(fx, flagged)
            assertEquals(200, r.statusCode(), r.body())
            assertEquals("active", obj(r.body()).s("status"))
            assertEquals(200, defer(fx, waiting).statusCode())
            val doc = MarkdownChunker.parse(fx.engine.read(flagged)!!.text)
            assertEquals("active", doc.status)
            assertTrue(doc.needsReview)
            assertFalse(MemoryReview.isReviewed(fx.engine.read(waiting)!!.text))
            assertFalse(waiting in searchPaths(fx, "narwhal"))
            assertTrue(items(obj(fx.get("/api/v1/memory/review/decided").body())).isEmpty())
        }
    }

    @Test
    fun `bad defer requests are refused and write nothing`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/ok.md"
            note(fx, path, "type: fact\nstatus: provisional", "Fine.")
            note(fx, "memory/fact/on.md", "type: fact\nstatus: active", "Active.")
            note(fx, "memory/fact/off.md", "type: fact\nstatus: revoked", "Revoked.")
            val good = today().plusDays(7).toString()

            val bad = listOf(
                null, "", "tomorrow", "2027-1-5", "2027-02-30", today().toString(),
                today().minusDays(1).toString(), today().plusDays(366).toString(),
            )
            for (until in bad) {
                val r = defer(fx, path, until)
                assertEquals(400, r.statusCode(), "$until: ${r.body()}")
                assertEquals("bad_request", obj(r.body()).s("error"))
            }
            assertEquals(400, defer(fx, path, good, reason = "busy").statusCode())
            assertEquals(400, defer(fx, path, good, action = "approve").statusCode())
            for (other in listOf("memory/fact/on.md", "memory/fact/off.md")) {
                val r = defer(fx, other, good)
                assertEquals(409, r.statusCode(), r.body())
                assertEquals("not_waiting", obj(r.body()).s("error"))
                assertEquals(1, fx.engine.history(other).size)
            }
            val stale = defer(fx, path, good, expectedRevision = "0000000")
            assertEquals(409, stale.statusCode(), stale.body())
            assertNotNull(obj(stale.body()).s("current"))
            assertEquals(1, fx.engine.history(path).size)

            assertEquals(200, defer(fx, path, today().plusDays(365).toString()).statusCode())
        }
    }

    // ---- cut texts ----

    @Test
    fun `an emoji on the edge of a cut text does not fail the lists`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            // With one letter more or less in front, one of each pair is cut inside an emoji.
            for (pad in listOf("", "x")) {
                val body = pad + "😀".repeat(200)
                note(fx, "memory/fact/wait$pad.md", "type: fact\nstatus: provisional", body)
                note(fx, "memory/fact/done$pad.md", "type: fact\nstatus: active\nreviewed_at: 2026-12-01T10:00:00Z", body)
                note(fx, "memory/policy/rule$pad.md", "type: policy\nstatus: active", "$body\n\n$body second")
            }
            fx.index.waitIdle()
            val urls = listOf("/api/v1/memory/review", "/api/v1/memory/review/decided", "/api/v1/memory/rulebook")
            val failed = urls.map { it to fx.get(it) }.filter { (_, r) -> r.statusCode() != 200 }
            assertEquals(emptyList(), failed.map { (url, r) -> "$url ${r.body()}" })
            for (url in urls) {
                val texts = items(obj(fx.get(url).body())).flatMap { listOfNotNull(it.s("title"), it.s("excerpt"), it.s("summary")) }
                assertEquals(4, texts.size, url)
                texts.forEach { assertTrue(Regex("x?(😀)+").matches(it), "$url: $it") }
            }
        }
    }
}
