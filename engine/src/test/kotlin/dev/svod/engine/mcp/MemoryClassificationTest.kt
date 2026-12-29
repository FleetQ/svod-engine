package dev.svod.engine.mcp

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.Embedder
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.index.SearchFilters
import dev.svod.engine.index.SearchQuery
import dev.svod.engine.memory.Classification
import dev.svod.engine.memory.MemoryAdjudicator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `remember` fact-classification layer: one test per branch (NEW / DUPLICATE / UPDATE /
 * CONTRADICTION / UNCERTAIN), plus an integration test that drives CONTRADICTION through the
 * single-writer actor under concurrent writes.
 */
class MemoryClassificationTest {

    // ---- fixtures ----

    /** Like [McpFixture] but with a pluggable adjudicator + embedder, which is what classification turns on. */
    private class ClassifyFixture(
        adjudicator: MemoryAdjudicator? = null,
        embedder: Embedder = NoneEmbedder,
        requireReview: Boolean = true,
    ) : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-classify-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), embedder).start()
        val registry = AgentRegistry(listOf(WRITE_AGENT))
        val tools = SvodTools(
            engine, index,
            AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log")),
            RateLimiter.default(), EventBus(), adjudicator, requireReview = requireReview,
        )

        init { engine.onCommit { index.onCommit(it) } }

        val write: AgentIdentity get() = registry.byAgentId("scribe")!!

        override fun close() { index.close(); engine.close() }
    }

    /** Always returns [verdict] — stands in for a configured LLM without needing one. */
    private class FixedAdjudicator(private val verdict: Classification) : MemoryAdjudicator {
        var calls = 0
        override fun adjudicate(incoming: String, candidate: String, type: String): MemoryAdjudicator.Verdict {
            calls++
            return MemoryAdjudicator.Verdict(verdict, 0.88, "stub adjudicator said ${verdict.name}")
        }
    }

    /** Deterministic embedder with hand-scripted vectors, so a cosine band can be targeted exactly. */
    private class ScriptedEmbedder(private val vectors: Map<String, FloatArray>) : Embedder {
        override val model = "scripted-test"
        override val dim = 3
        override fun embedPassages(texts: List<String>): List<FloatArray> =
            texts.map { vectors[it.trim()] ?: floatArrayOf(0f, 0f, 1f) }
        override fun embedQuery(text: String): FloatArray = embedPassages(listOf(text)).first()
    }

    private fun str(r: ToolResult, k: String) = r.data[k]?.jsonPrimitive?.content
    private fun fm(fx: ClassifyFixture, path: String) = runBlocking {
        MarkdownChunker.parse(fx.engine.read(path)!!.text)
    }

    private val US = "Prod DB is in us-east-1."
    private val EU = "Prod DB is in eu-west-1."

    // ---- one test per classification branch ----

    @Test
    fun `NEW - nothing comparable stored yet`() = runBlocking {
        ClassifyFixture().use { fx ->
            val r = fx.tools.remember(fx.write, US, "fact", "infra", null, null, null, null, null)
            assertEquals("written", str(r, "status"))
            assertEquals("NEW", str(r, "classification"))
            assertNull(r.data["relatedNote"], "nothing to relate to")
            assertEquals(false, fm(fx, str(r, "path")!!).frontmatter.containsKey("needs-review"))
        }
    }

    @Test
    fun `NEW - an unrelated fact about the same type is not forced into a relation`() = runBlocking {
        ClassifyFixture().use { fx ->
            fx.tools.remember(fx.write, US, "fact", "infra", null, null, null, null, null)
            fx.index.waitIdle()

            val r = fx.tools.remember(fx.write, "The CI runner has 8 vCPU.", "fact", "infra", null, null, null, null, null)
            assertEquals("written", str(r, "status"))
            assertEquals("NEW", str(r, "classification"), "no token/vector overlap ⇒ unrelated")
        }
    }

    @Test
    fun `DUPLICATE - exact restatement is a no-op that points at the original`() = runBlocking {
        ClassifyFixture().use { fx ->
            val first = fx.tools.remember(fx.write, US, "fact", "infra", null, null, null, null, null)
            fx.index.waitIdle()

            // Same text, different spacing/case/punctuation — still the same statement.
            val again = fx.tools.remember(fx.write, "  prod db is in us-east-1  ", "fact", "infra", null, null, null, null, null)
            assertEquals("deduped", str(again, "status"))
            assertEquals("DUPLICATE", str(again, "classification"))
            assertEquals(str(first, "path"), str(again, "relatedNote"))
            assertEquals(1, fx.engine.list().count { it.startsWith("memory/fact/") }, "no second note")
        }
    }

    @Test
    fun `DUPLICATE - near-duplicate detected by embedding cosine, not by wording`() = runBlocking {
        val a = "Prod DB lives in us-east-1."
        val b = "The production database is hosted in us-east-1."
        // Deliberately low lexical overlap, deliberately high cosine: only the vector path can catch this.
        val embedder = ScriptedEmbedder(
            mapOf(a to floatArrayOf(1f, 0f, 0f), b to floatArrayOf(0.99f, 0.141f, 0f)),
        )
        ClassifyFixture(embedder = embedder).use { fx ->
            val first = fx.tools.remember(fx.write, a, "fact", "infra", null, null, null, null, null)
            fx.index.waitIdle()

            val second = fx.tools.remember(fx.write, b, "fact", "infra", null, null, null, null, null)
            assertEquals("deduped", str(second, "status"), "cosine ≥ 0.97 ⇒ duplicate")
            assertEquals("DUPLICATE", str(second, "classification"))
            assertEquals(str(first, "path"), str(second, "relatedNote"))
        }
    }

    @Test
    fun `UNCERTAIN - ambiguous band with no LLM configured persists flagged for review`() = runBlocking {
        ClassifyFixture(adjudicator = null).use { fx ->
            fx.tools.remember(fx.write, US, "fact", "infra", null, null, null, null, null)
            fx.index.waitIdle()

            val r = fx.tools.remember(fx.write, EU, "fact", "infra", null, null, null, null, null)
            assertEquals("written", str(r, "status"), "still persisted — never dropped")
            assertEquals("UNCERTAIN", str(r, "classification"))
            assertEquals(true, r.data["needsReview"]?.jsonPrimitive?.content?.toBoolean())
            assertEquals(true, fm(fx, str(r, "path")!!).frontmatter["needs-review"])
            assertEquals(2, fx.engine.list().count { it.startsWith("memory/fact/") }, "both memories kept")
        }
    }

    @Test
    fun `CONTRADICTION - both memories persist, linked, neither overwritten`() = runBlocking {
        val judge = FixedAdjudicator(Classification.CONTRADICTION)
        ClassifyFixture(adjudicator = judge).use { fx ->
            val first = fx.tools.remember(fx.write, US, "fact", "infra", null, null, null, null, null)
            fx.index.waitIdle()
            val firstPath = str(first, "path")!!
            val firstRevision = fx.engine.read(firstPath)!!.revision

            val second = fx.tools.remember(fx.write, EU, "fact", "infra", null, null, null, null, null)
            val secondPath = str(second, "path")!!

            assertEquals("written", str(second, "status"))
            assertEquals("CONTRADICTION", str(second, "classification"))
            assertEquals(firstPath, str(second, "contradicts"), "surfaced in the tool response")
            assertEquals(firstPath, str(second, "relatedNote"))
            assertTrue(judge.calls > 0, "the ambiguous band consulted the adjudicator")

            // The new note carries the link...
            assertEquals(firstPath, fm(fx, secondPath).frontmatter["contradicts"])
            assertTrue(fm(fx, secondPath).body.contains("eu-west-1"))
            // ...and the older memory is byte-for-byte untouched: not revoked, not rewritten.
            assertEquals(firstRevision, fx.engine.read(firstPath)!!.revision, "predecessor must not be overwritten")
            assertEquals("provisional", fm(fx, firstPath).status)
            assertNull(fm(fx, firstPath).supersededBy)
        }
    }

    @Test
    fun `UPDATE - predecessor is revoked and linked, its history survives`() = runBlocking {
        ClassifyFixture(adjudicator = FixedAdjudicator(Classification.UPDATE), requireReview = false).use { fx ->
            val first = fx.tools.remember(fx.write, US, "fact", "infra", null, null, null, null, null)
            fx.index.waitIdle()
            val firstPath = str(first, "path")!!

            val second = fx.tools.remember(fx.write, EU, "fact", "infra", null, null, null, null, null)
            val secondPath = str(second, "path")!!

            assertEquals("written", str(second, "status"))
            assertEquals("UPDATE", str(second, "classification"))
            assertEquals(firstPath, str(second, "superseded"))

            // Predecessor revoked + linked forward; successor links back.
            assertEquals("revoked", fm(fx, firstPath).status)
            assertEquals(secondPath, fm(fx, firstPath).supersededBy)
            assertEquals(firstPath, fm(fx, secondPath).frontmatter["supersedes"])

            // jgit keeps the predecessor's earlier content reachable — an update is not a deletion.
            val history = fx.engine.history(firstPath, 10)
            assertTrue(history.size >= 2, "predecessor has both its original and its revocation commit")
            val original = fx.engine.getRevision(firstPath, history.last().commit)
            assertTrue(original!!.text.contains("us-east-1"), "original content recoverable from history")
        }
    }

    @Test
    fun `UPDATE - a caller-declared supersedes is honored without inference`() = runBlocking {
        // No adjudicator and an inference-hostile pair: the caller's own declaration must still win.
        ClassifyFixture(adjudicator = null, requireReview = false).use { fx ->
            val first = fx.tools.remember(fx.write, US, "fact", "infra", null, null, null, null, null)
            fx.index.waitIdle()
            val firstPath = str(first, "path")!!

            val second = fx.tools.remember(fx.write, "Unrelated wording entirely.", "fact", "infra", null, null, null, null, supersedes = firstPath)
            assertEquals("written", str(second, "status"))
            assertEquals("UPDATE", str(second, "classification"))
            assertEquals(firstPath, str(second, "superseded"))
            assertEquals("revoked", fm(fx, firstPath).status)
        }
    }

    @Test
    fun `UPDATE under review - the predecessor stays until a person approves`() = runBlocking {
        ClassifyFixture(adjudicator = FixedAdjudicator(Classification.UPDATE)).use { fx ->
            assertUpdateWaits(fx, declared = false)
        }
    }

    @Test
    fun `UPDATE under review - a caller-declared supersedes waits for approval too`() = runBlocking {
        ClassifyFixture(adjudicator = null).use { fx -> assertUpdateWaits(fx, declared = true) }
    }

    private suspend fun assertUpdateWaits(fx: ClassifyFixture, declared: Boolean) {
        val firstPath = str(fx.tools.remember(fx.write, US, "fact", "infra", null, null, null, null, null), "path")!!
        val reviewer = Author("ui", "ui@svod.local")
        dev.svod.engine.memory.MemoryReview.apply(fx.engine, firstPath, dev.svod.engine.memory.MemoryReview.Action.APPROVE, null, reviewer)
        fx.index.waitIdle()
        val before = fx.engine.read(firstPath)!!

        val second = fx.tools.remember(fx.write, EU, "fact", "infra", null, null, null, null, if (declared) firstPath else null)
        val secondPath = str(second, "path")!!
        assertEquals("UPDATE", str(second, "classification"))
        assertEquals("provisional", str(second, "memoryStatus"))
        assertEquals(firstPath, str(second, "pendingSupersede"))
        assertNull(second.data["superseded"])
        assertEquals(before, fx.engine.read(firstPath), "nothing changes before a person approves")
        assertEquals(firstPath, fm(fx, secondPath).frontmatter["supersedes"])
        assertEquals(true, fm(fx, secondPath).frontmatter["supersede_on_approval"])

        dev.svod.engine.memory.MemoryReview.apply(fx.engine, secondPath, dev.svod.engine.memory.MemoryReview.Action.APPROVE, null, reviewer)
        assertEquals("revoked", fm(fx, firstPath).status)
        assertEquals(secondPath, fm(fx, firstPath).supersededBy)
        assertEquals("active", fm(fx, secondPath).status)
    }

    @Test
    fun `a missing supersedes target is reported, not silently ignored`() = runBlocking {
        ClassifyFixture().use { fx ->
            val r = fx.tools.remember(fx.write, US, "fact", "infra", null, null, null, null, supersedes = "memory/fact/nope.md")
            assertEquals("not_found", r.status)
            assertEquals(emptyList(), fx.engine.list().filter { it.startsWith("memory/fact/") })
        }
    }

    @Test
    fun `classification never compares across subjects`() = runBlocking {
        ClassifyFixture(adjudicator = FixedAdjudicator(Classification.CONTRADICTION)).use { fx ->
            fx.tools.remember(fx.write, US, "fact", "infra", null, null, null, null, null)
            fx.index.waitIdle()

            // Same wording, different subject entity ⇒ not a candidate at all.
            val other = fx.tools.remember(fx.write, EU, "fact", "billing", null, null, null, null, null)
            assertEquals("NEW", str(other, "classification"))
            assertNull(other.data["relatedNote"])
        }
    }

    @Test
    fun `a new subject close to an existing one names it, an unrelated one does not`() = runBlocking {
        ClassifyFixture().use { fx ->
            val first = fx.tools.remember(fx.write, US, "fact", "prod database", null, null, null, null, null)
            assertNull(first.data["similarSubjects"], "nothing stored yet")
            fx.index.waitIdle()

            val close = fx.tools.remember(fx.write, EU, "fact", "database", null, null, null, null, null)
            assertEquals("NEW", str(close, "classification"))
            val similar = close.data["similarSubjects"]!!.jsonArray.single().jsonObject
            assertEquals("prod database", similar["subject"]!!.jsonPrimitive.content)
            assertEquals(str(first, "path"), similar["path"]!!.jsonPrimitive.content)
            assertTrue(str(close, "path")!! in str(close, "subjectHint")!!)
            fx.index.waitIdle()

            val far = fx.tools.remember(fx.write, "Invoices go out on Mondays.", "fact", "billing", null, null, null, null, null)
            assertNull(far.data["similarSubjects"])
            fx.index.waitIdle()

            // Found by one shared word, but neither the subject nor the text is close.
            val weak = fx.tools.remember(fx.write, "The office printer runs out of toner every month.", "fact", "printer", null, null, null, null, null)
            assertNull(weak.data["similarSubjects"])
            // Close by subject only, then by text only.
            val bySubject = fx.tools.remember(fx.write, "Backups of every table are kept for thirty days in cold storage.", "fact", "prod database backups", null, null, null, null, null)
            assertTrue("prod database" in bySubject.data["similarSubjects"].toString(), bySubject.data.toString())
            val byText = fx.tools.remember(fx.write, "$US Really.", "fact", "hosting", null, null, null, null, null)
            assertTrue("prod database" in byText.data["similarSubjects"].toString(), byText.data.toString())
            fx.index.waitIdle()

            // The subject is already in use: nothing to suggest, also when the memory that has it records no outcome.
            fx.tools.remember(fx.write, "$US Tried once.", "episode", "prod database", null, null, null, null, null)
            fx.tools.remember(fx.write, "$US Tried twice.", "episode", "database", null, null, null, null, null)
            fx.index.waitIdle()
            val attempt = fx.tools.remember(fx.write, "$US It broke.", "episode", "prod database", null, null, null, null, null, outcome = "failed")
            assertEquals("NEW", str(attempt, "classification"))
            assertNull(attempt.data["similarSubjects"])
            val same = fx.tools.remember(fx.write, "Prod DB has 64 GB of memory.", "fact", "prod database", null, null, null, null, null)
            assertNull(same.data["similarSubjects"])
        }
    }

    @Test
    fun `a subject in use further down the results gets no hint`() = runBlocking {
        ClassifyFixture().use { fx ->
            suspend fun seed(name: String, subject: String, body: String) =
                fx.engine.write("memory/fact/$name.md", "---\ntype: fact\nstatus: active\nsubject: $subject\n---\n$body", null, Author("ui", "ui@svod.local"))
            repeat(6) { seed("n$it", "database node$it", "$US Node $it.") }
            fx.index.waitIdle()
            val fresh = fx.tools.remember(fx.write, "$US Fresh.", "fact", "database", null, null, null, null, null)
            assertEquals(3, fresh.data["similarSubjects"]!!.jsonArray.size)
            suspend fun replaceFresh(status: String, subject: String) {
                val path = str(fresh, "path")!!
                fx.engine.write(path, "---\ntype: fact\nstatus: $status\nsubject: $subject\n---\nVacuum runs weekly.", fx.engine.read(path)!!.revision, Author("ui", "ui@svod.local"))
                fx.index.waitIdle()
            }
            replaceFresh("revoked", "database")
            val free = fx.tools.remember(fx.write, "$US Once more.", "fact", "database", null, null, null, null, null)
            assertEquals(3, free.data["similarSubjects"]!!.jsonArray.size, "a revoked memory does not hold its subject")
            fx.engine.delete(str(free, "path")!!, fx.engine.read(str(free, "path")!!)!!.revision, Author("ui", "ui@svod.local"))
            replaceFresh("active", "\"database <private>x</private>\"")
            val used = fx.tools.remember(fx.write, "$US Again.", "fact", "database", null, null, null, null, null)
            assertEquals("NEW", str(used, "classification"))
            assertNull(used.data["similarSubjects"], used.data.toString())
        }
    }

    @Test
    fun `private text of another memory neither makes it close nor is shown`() = runBlocking {
        ClassifyFixture().use { fx ->
            fx.engine.write(
                "memory/fact/p.md",
                "---\ntype: fact\nstatus: active\nsubject: \"billing <private>HIDDEN</private>\"\n---\nInvoices leave monthly. <private>$US</private>",
                null, Author("ui", "ui@svod.local"),
            )
            fx.index.waitIdle()
            val far = fx.tools.remember(fx.write, "$US Invoices.", "fact", "hosting", null, null, null, null, null)
            assertNull(far.data["similarSubjects"], far.data.toString())
            val close = fx.tools.remember(fx.write, "Invoices are blue.", "fact", "billing colours", null, null, null, null, null)
            assertEquals("billing", close.data["similarSubjects"]!!.jsonArray.single().jsonObject["subject"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `secret content is refused before classification can embed it`() = runBlocking {
        // A remote embedder/LLM would otherwise see the secret before the write-time scan refused it.
        val root = Files.createTempDirectory("svod-classify-secret-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = SvodEngine.open(root, scope, dev.svod.engine.security.SecretScanner(enabled = true))
        val index = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        try {
            var embedded = false
            val judge = object : MemoryAdjudicator {
                override fun adjudicate(incoming: String, candidate: String, type: String): MemoryAdjudicator.Verdict? {
                    embedded = true
                    return null
                }
            }
            val tools = SvodTools(
                engine, index, AuditLog(root.resolve(".svod/audit/a.log")),
                RateLimiter.default(), EventBus(), judge,
            )
            val agent = AgentRegistry(listOf(WRITE_AGENT)).byAgentId("scribe")!!
            val secret = "-----BEGIN RSA PRIVATE KEY-----\nMIIabc\n-----END RSA PRIVATE KEY-----"
            val r = tools.remember(agent, secret, "fact", "infra", null, null, null, null, null)

            assertTrue(r.isError, "secret content must be blocked")
            assertEquals("blocked", r.status)
            assertTrue(!embedded, "the adjudicator must never see secret content")
            assertEquals(emptyList(), engine.list().filter { it.startsWith("memory/") })
        } finally { index.close(); engine.close() }
    }

    // ---- procedure: versioned by subject, not judged by similarity ----

    private val PROC_V1 = "1. Run the unit tests\n2. Build the docker image\n3. Push the image to the registry"
    private val PROC_V2 = "1. Run the unit tests\n2. Build the docker image with cache\n3. Push the image to the registry\n4. Restart the api pods"

    @Test
    fun `procedure - first version is stored active under memory slash procedure`() = runBlocking {
        ClassifyFixture(requireReview = false).use { fx ->
            val r = fx.tools.remember(fx.write, PROC_V1, "procedure", "deploy-api", null, null, null, null, null)
            assertEquals("written", str(r, "status"))
            assertEquals("NEW", str(r, "classification"))
            val path = str(r, "path")!!
            assertTrue(path.startsWith("memory/procedure/"), "stored under memory/procedure/, got $path")
            assertEquals("active", str(r, "memoryStatus"))
            val note = fm(fx, path)
            assertEquals("active", note.status)
            assertEquals("procedure", note.frontmatter["type"]?.toString())
            assertEquals("deploy-api", note.frontmatter["subject"]?.toString())
            assertEquals(PROC_V1, note.body.trim(), "multi-line steps kept verbatim")
        }
    }

    @Test
    fun `procedure - a refined version on the same subject revokes and links the previous one without an adjudicator`() = runBlocking {
        ClassifyFixture(adjudicator = null, requireReview = false).use { fx ->
            val first = fx.tools.remember(fx.write, PROC_V1, "procedure", "deploy-api", null, null, null, null, null)
            fx.index.waitIdle()
            val firstPath = str(first, "path")!!

            val second = fx.tools.remember(fx.write, PROC_V2, "procedure", "Deploy-API", null, null, null, null, null)
            val secondPath = str(second, "path")!!

            assertEquals("written", str(second, "status"))
            assertEquals("UPDATE", str(second, "classification"), "a new version replaces the old one with no judge")
            assertEquals(firstPath, str(second, "superseded"))
            assertEquals(firstPath, str(second, "relatedNote"))
            assertNull(second.data["needsReview"], "a versioned procedure is not flagged for review")
            assertEquals("active", str(second, "memoryStatus"))

            assertEquals("revoked", fm(fx, firstPath).status)
            assertEquals(secondPath, fm(fx, firstPath).supersededBy)
            assertEquals(firstPath, fm(fx, secondPath).frontmatter["supersedes"])
            assertEquals("active", fm(fx, secondPath).status)

            // The previous version stays reachable through git history.
            val history = fx.engine.history(firstPath, 10)
            assertTrue(history.size >= 2, "predecessor has its original and its revocation commit")
            val original = fx.engine.getRevision(firstPath, history.last().commit)
            assertTrue(original!!.text.contains("Build the docker image"), "original steps recoverable")
        }
    }

    @Test
    fun `procedure - different subjects or no subject are never merged`() = runBlocking {
        ClassifyFixture(adjudicator = null, requireReview = false).use { fx ->
            val api = fx.tools.remember(fx.write, PROC_V1, "procedure", "deploy-api", null, null, null, null, null)
            fx.index.waitIdle()
            val web = fx.tools.remember(fx.write, PROC_V2, "procedure", "deploy-web", null, null, null, null, null)
            assertEquals("NEW", str(web, "classification"))
            assertEquals("active", fm(fx, str(api, "path")!!).status)
            assertEquals("active", fm(fx, str(web, "path")!!).status)
        }
        ClassifyFixture(adjudicator = null, requireReview = false).use { fx ->
            val a = fx.tools.remember(fx.write, PROC_V1, "procedure", null, null, null, null, null, null)
            fx.index.waitIdle()
            val b = fx.tools.remember(fx.write, PROC_V2, "procedure", null, null, null, null, null, null)
            assertEquals("UNCERTAIN", str(b, "classification"), "no subject keeps the generic similarity path")
            assertEquals("active", fm(fx, str(a, "path")!!).status)
            assertNull(fm(fx, str(a, "path")!!).supersededBy)
        }
    }

    @Test
    fun `procedure - a provisional version names the active one but does not retire it`() = runBlocking {
        ClassifyFixture(adjudicator = null, requireReview = false).use { fx ->
            val first = fx.tools.remember(fx.write, PROC_V1, "procedure", "deploy-api", null, null, null, null, null)
            fx.index.waitIdle()
            val firstPath = str(first, "path")!!

            val second = fx.tools.remember(fx.write, PROC_V2, "procedure", "deploy-api", null, null, "provisional", null, null)
            val secondPath = str(second, "path")!!
            assertEquals("written", str(second, "status"))
            assertEquals("provisional", str(second, "memoryStatus"))
            assertEquals("UPDATE", str(second, "classification"))
            assertEquals(firstPath, str(second, "pendingSupersede"))
            assertNull(second.data["superseded"])
            assertEquals(firstPath, fm(fx, secondPath).frontmatter["supersedes"])
            assertEquals("active", fm(fx, firstPath).status)
            assertNull(fm(fx, firstPath).supersededBy)
        }
    }

    @Test
    fun `procedure - an active write still picks its predecessor by overlap among every live version`() = runBlocking {
        ClassifyFixture(adjudicator = null, requireReview = false).use { fx ->
            val first = fx.tools.remember(fx.write, PROC_V1, "procedure", "deploy-api", null, null, null, null, null)
            fx.index.waitIdle()
            val pending = fx.tools.remember(fx.write, PROC_V2, "procedure", "deploy-api", null, null, "provisional", null, null)
            fx.index.waitIdle()
            val pendingPath = str(pending, "path")!!

            // Closest to the pending version; an active write keeps choosing by overlap, as before.
            val third = fx.tools.remember(fx.write, PROC_V2 + "\n5. Check the health endpoint", "procedure", "deploy-api", null, null, null, null, null)
            assertEquals("UPDATE", str(third, "classification"))
            assertEquals(pendingPath, str(third, "superseded"))
            assertEquals("revoked", fm(fx, pendingPath).status)
            assertEquals("active", fm(fx, str(first, "path")!!).status)
        }
    }

    @Test
    fun `procedure - context_pack enumerate type=procedure returns only the active version in full`() = runBlocking {
        ClassifyFixture(adjudicator = null, requireReview = false).use { fx ->
            fx.tools.remember(fx.write, PROC_V1, "procedure", "deploy-api", null, null, null, null, null)
            fx.index.waitIdle()
            val second = fx.tools.remember(fx.write, PROC_V2, "procedure", "deploy-api", null, null, null, null, null)
            val secondPath = str(second, "path")!!
            fx.index.waitIdle()

            val r = fx.tools.contextPack(
                fx.write, SearchQuery("", SearchFilters(type = "procedure")), tokenBudget = 1, enumerate = true,
            )
            assertEquals("enumerate", str(r, "mode"))
            val blocks = r.data["blocks"]!!.jsonArray
            assertEquals(listOf(secondPath), blocks.map { it.jsonObject["path"]!!.jsonPrimitive.content })
            val content = blocks.single().jsonObject["content"]!!.jsonPrimitive.content
            assertTrue(content.contains("4. Restart the api pods"), "every step present: $content")
            assertTrue(content.contains("1. Run the unit tests"), "every step present: $content")
        }
    }

    // ---- integration: through the actor, under concurrency ----

    @Test
    fun `concurrent identical remembers collapse to exactly one note`() = runBlocking {
        ClassifyFixture().use { fx ->
            // Same content ⇒ same deterministic path ⇒ the writers race on ONE path. Only the guard
            // inside the actor can stop the losers from clobbering the winner: each is refused as
            // stale, re-plans against live state, and sees the note that landed.
            val results = (1..8).map {
                async { fx.tools.remember(fx.write, US, "fact", "infra", null, null, null, null, null) }
            }.awaitAll()

            assertEquals(1, fx.engine.list().count { it.startsWith("memory/fact/") }, "exactly one note survives")
            assertEquals(1, results.count { str(it, "status") == "written" }, "exactly one writer won")
            assertEquals(7, results.count { str(it, "status") == "deduped" }, "every loser re-planned into a dedup")
            assertTrue(results.map { str(it, "path") }.toSet().size == 1, "all callers agree on the path")
        }
    }

    @Test
    // ": Unit" is load-bearing — the block ends in a value-returning assertion, and a @Test method
    // that compiles to a non-void return is silently not collected by JUnit.
    fun `CONTRADICTION under concurrent writes keeps every memory and overwrites none`(): Unit = runBlocking {
        ClassifyFixture(adjudicator = FixedAdjudicator(Classification.CONTRADICTION)).use { fx ->
            val seed = fx.tools.remember(fx.write, US, "fact", "infra", null, null, null, null, null)
            fx.index.waitIdle()
            val seedPath = str(seed, "path")!!
            val seedRevision = fx.engine.read(seedPath)!!.revision

            // Contradictory facts about the SAME subject, all in flight at once. Each plans off the
            // actor and applies inside it; whoever's evidence moved gets replanned, never clobbered.
            val regions = listOf("eu-west-1", "ap-south-1", "sa-east-1", "af-south-1")
            val results = regions.map { region ->
                async { fx.tools.remember(fx.write, "Prod DB is in $region.", "fact", "infra", null, null, null, null, null) }
            }.awaitAll()

            // Every call ended in a defined state — written, or refused as a conflict. Never a silent loss.
            assertTrue(
                results.all { str(it, "status") == "written" || it.status == "conflict" },
                "unexpected statuses: ${results.map { it.status }}",
            )

            val written = results.filter { str(it, "status") == "written" }
            val notes = fx.engine.list().filter { it.startsWith("memory/fact/") }
            assertEquals(1 + written.size, notes.size, "exactly the seed plus each successful write")

            // Each successful write is intact and distinct — no write landed on another's path.
            assertEquals(written.size, written.map { str(it, "path") }.toSet().size, "distinct paths")
            for (r in written) {
                val path = str(r, "path")!!
                val body = fm(fx, path).body
                val region = regions.first { body.contains(it) }
                assertTrue(body.contains("Prod DB is in $region."), "content preserved verbatim at $path")
            }

            // The seed was never overwritten, never revoked — CONTRADICTION keeps both sides.
            assertEquals(seedRevision, fx.engine.read(seedPath)!!.revision, "seed memory untouched")
            assertEquals("provisional", fm(fx, seedPath).status)
            assertNull(fm(fx, seedPath).supersededBy)

            // At least one contradiction link was recorded against the seed.
            val linked = written.mapNotNull { str(it, "contradicts") }
            assertTrue(linked.isNotEmpty(), "concurrent contradictions must still be linked")
            assertNotNull(fm(fx, str(written.first(), "path")!!).frontmatter["contradicts"])
        }
    }
}
