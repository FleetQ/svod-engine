package dev.svod.engine.mcp

import dev.svod.engine.core.Author
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.memory.MemoryReview
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** recent_changes marks a changed path with a person's review decision. */
class RecentChangesReviewTest {

    private val person = Author("Person", "person@example.test")
    private val marks = setOf("decision", "reason", "yourProposal")

    private suspend fun McpFixture.remember(content: String, subject: String): String {
        index.waitIdle()
        val r = tools.remember(write, content, "fact", subject, null, null, null, null, null)
        assertEquals("ok", r.status, r.data.toString())
        return r.data["path"]!!.jsonPrimitive.content
    }

    private suspend fun McpFixture.put(path: String, text: String, author: Author = person): String {
        val out = engine.write(path, text, engine.read(path)?.revision, author)
        assertTrue(out is WriteOutcome.Success, "$out")
        return out.commit
    }

    private suspend fun McpFixture.review(path: String, action: MemoryReview.Action, reason: String? = null): String {
        val out = MemoryReview.apply(engine, path, action, null, person, reason)
        assertTrue(out is MemoryReview.ReviewOutcome.Written, "$out")
        val written = out.outcome
        assertTrue(written is WriteOutcome.Success, "$out")
        return written.commit
    }

    /** The feed entry of [path] in [commit], as [agent] sees it. */
    private suspend fun McpFixture.entry(commit: String, path: String, agent: AgentIdentity = write): JsonObject {
        val r = tools.recentChanges(agent, null, null, 200)
        assertEquals("ok", r.status, r.data.toString())
        val change = r.data["changes"]!!.jsonArray.map { it.jsonObject }.single { it["commit"]!!.jsonPrimitive.content == commit }
        return change["paths"]!!.jsonArray.map { it.jsonObject }.single { it["path"]!!.jsonPrimitive.content == path }
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content

    private fun assertUnmarked(entry: JsonObject) = assertFalse(entry.keys.any { it in marks }, entry.toString())

    @Test
    fun `a declined fact carries the decision and reason, and yourProposal only for its author`() = runBlocking {
        McpFixture().use { fx ->
            val path = fx.remember("The database is in us-east-1.", "infra")
            val commit = fx.review(path, MemoryReview.Action.DECLINE, "It moved to eu-west-1")

            val own = fx.entry(commit, path)
            assertEquals("declined", own.str("decision"))
            assertEquals("It moved to eu-west-1", own.str("reason"))
            assertTrue(own["yourProposal"]!!.jsonPrimitive.boolean)

            val other = fx.entry(commit, path, fx.read)
            assertEquals("declined", other.str("decision"))
            assertEquals("It moved to eu-west-1", other.str("reason"))
            assertFalse("yourProposal" in other, other.toString())
        }
    }

    @Test
    fun `an agent bound to a person still gets yourProposal for what it proposed before`() = runBlocking {
        McpFixture().use { fx ->
            val proposal = "---\nstatus: provisional\ntype: fact\n---\nThe office is in Sofia.\n"
            fx.put("office.md", proposal, Author("Scribe", "scribe@agents.svod.local"))
            val commit = fx.review("office.md", MemoryReview.Action.APPROVE)

            val bound = fx.write.copy(userId = "person", author = person.copy(agent = "scribe"))
            assertTrue(fx.entry(commit, "office.md", bound)["yourProposal"]!!.jsonPrimitive.boolean)
            assertFalse("yourProposal" in fx.entry(commit, "office.md", fx.read))
        }
    }

    @Test
    fun `each decision keeps its own kind and reason on its own commit`() = runBlocking {
        McpFixture().use { fx ->
            val path = fx.remember("Deploys run on Fridays.", "deploys")
            val approve = fx.review(path, MemoryReview.Action.APPROVE)
            val decline = fx.review(path, MemoryReview.Action.DECLINE, "Not any more")
            val reopen = fx.review(path, MemoryReview.Action.REOPEN, "Asking the team")

            val approved = fx.entry(approve, path)
            assertEquals("approved", approved.str("decision"))
            assertFalse("reason" in approved, approved.toString())
            assertEquals("declined" to "Not any more", fx.entry(decline, path).let { it.str("decision") to it.str("reason") })
            assertEquals("reopened" to "Asking the team", fx.entry(reopen, path).let { it.str("decision") to it.str("reason") })
        }
    }

    @Test
    fun `the add, a later edit and a defer carry nothing`() = runBlocking {
        McpFixture().use { fx ->
            val path = fx.remember("The build takes ten minutes.", "build")
            val add = fx.engine.history(path).first().commit
            val approve = fx.review(path, MemoryReview.Action.APPROVE)
            val edit = fx.put(path, fx.engine.read(path)!!.text + "Measured on a laptop.\n")

            val waiting = fx.remember("The office closes at six.", "office")
            val out = MemoryReview.apply(
                fx.engine, waiting, MemoryReview.Action.DEFER, null, person,
                until = java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(7),
            )
            assertTrue(out is MemoryReview.ReviewOutcome.Written, "$out")
            val written = out.outcome
            assertTrue(written is WriteOutcome.Success, "$out")

            assertEquals("approved", fx.entry(approve, path).str("decision"))
            assertUnmarked(fx.entry(add, path))
            assertUnmarked(fx.entry(edit, path))
            assertUnmarked(fx.entry(written.commit, waiting))
        }
    }

    @Test
    fun `private and session notes get nothing, and a private span in a reason is not returned`() = runBlocking {
        McpFixture().use { fx ->
            val proposal = "---\nstatus: provisional\ntype: fact\n---\nA note about the office.\n"
            fx.put("now.md", proposal)
            val now = fx.review("now.md", MemoryReview.Action.DECLINE, "no")
            fx.put("now.md", fx.engine.read("now.md")!!.text.replace("type: fact", "type: fact\nprivate: true"))

            fx.put("then.md", proposal.replace("type: fact", "type: fact\nprivate: true"))
            val then = fx.review("then.md", MemoryReview.Action.DECLINE, "no")
            fx.put("then.md", fx.engine.read("then.md")!!.text.replace("private: true\n", ""))

            val reviewed = "status: revoked\nreviewed_at: '2026-01-02T00:00:00Z'"
            fx.put("messy/sessions/s.md", proposal)
            val session = fx.put(
                "messy/sessions/s.md", proposal.replace("status: provisional", "$reviewed\nreview_reason: no"),
            )
            fx.put("span.md", proposal)
            val span = fx.put(
                "span.md", proposal.replace("status: provisional", "$reviewed\nreview_reason: '<private>hidden</private>'"),
            )

            assertUnmarked(fx.entry(now, "now.md"))
            assertUnmarked(fx.entry(then, "then.md"))
            assertUnmarked(fx.entry(session, "messy/sessions/s.md"))
            val masked = fx.entry(span, "span.md")
            assertEquals("declined", masked.str("decision"))
            assertFalse("reason" in masked, masked.toString())
        }
    }

    @Test
    fun `a reason a person made private after the review is not returned`() = runBlocking {
        McpFixture().use { fx ->
            val path = fx.remember("The office moved.", "office")
            val commit = fx.review(path, MemoryReview.Action.DECLINE, "Ask Jane first")
            assertEquals("Ask Jane first", fx.entry(commit, path).str("reason"))

            fx.put(path, fx.engine.read(path)!!.text.replace("Ask Jane first", "Ask <private>Jane</private> first"))
            val entry = fx.entry(commit, path)
            assertEquals("declined", entry.str("decision"))
            assertFalse("reason" in entry, entry.toString())
        }
    }

    @Test
    fun `a note whose history cannot be read does not cost the other notes their marks`() = runBlocking {
        McpFixture().use { fx ->
            val good = fx.remember("The cache is Redis.", "cache")
            val bad = fx.remember("The queue is Kafka.", "queue")
            val blob = fx.engine.read(bad)!!.revision
            val goodCommit = fx.review(good, MemoryReview.Action.APPROVE)
            val badCommit = fx.review(bad, MemoryReview.Action.APPROVE)
            fx.index.waitIdle()
            val stored = fx.root.resolve(".git").resolve("objects").resolve(blob.take(2)).resolve(blob.drop(2))
            assertTrue(java.nio.file.Files.deleteIfExists(stored), "$stored")

            assertEquals("approved", fx.entry(goodCommit, good).str("decision"))
            assertUnmarked(fx.entry(badCommit, bad))
        }
    }

    @Test
    fun `an agent's own status and reviewed_at are not a decision`() = runBlocking {
        McpFixture().use { fx ->
            fun selfApproved(text: String) =
                text.replace("status: provisional", "status: active\nreviewed_at: '2026-01-02T00:00:00Z'")

            val byEmail = fx.remember("The cache is Redis.", "cache")
            val revision = fx.engine.read(byEmail)!!.revision
            val r = fx.tools.write(fx.write, byEmail, selfApproved(fx.engine.read(byEmail)!!.text), expectedRevision = revision)
            assertEquals("ok", r.status, r.data.toString())
            val emailCommit = fx.engine.history(byEmail).first().commit

            val byTrailer = fx.remember("The queue is Kafka.", "queue")
            val trailerCommit = fx.put(
                byTrailer, selfApproved(fx.engine.read(byTrailer)!!.text),
                Author("Helper", "helper@example.test", agent = "helper"),
            )

            assertUnmarked(fx.entry(emailCommit, byEmail))
            assertUnmarked(fx.entry(trailerCommit, byTrailer))
        }
    }

    @Test
    fun `an approval that supersedes a procedure marks only the approved path`() = runBlocking {
        McpFixture().use { fx ->
            val old = "memory/procedure/old.md"
            val new = "memory/procedure/new.md"
            fx.put(old, "---\ntype: procedure\nstatus: active\n---\n1. Build.\n2. Ship.\n")
            fx.put(new, "---\ntype: procedure\nstatus: provisional\nsupersedes: $old\n---\n1. Build.\n2. Test.\n3. Ship.\n")
            val commit = fx.review(new, MemoryReview.Action.APPROVE)

            assertEquals("approved", fx.entry(commit, new).str("decision"))
            assertUnmarked(fx.entry(commit, old))
        }
    }
}
