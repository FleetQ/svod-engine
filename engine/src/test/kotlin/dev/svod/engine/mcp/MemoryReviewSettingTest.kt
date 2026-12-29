package dev.svod.engine.mcp

import dev.svod.engine.api.ApiFixture
import dev.svod.engine.api.AppApiServer
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.memory.Classification
import dev.svod.engine.memory.MemoryAdjudicator
import dev.svod.engine.memory.MemoryReview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Memory review: an agent's own `requireReview` wins, else `memory.requireReview` (default off since
 * 1.30.0). On, a remembered fact/policy waits for a person as `provisional`; off, every memory is
 * stored `active`, an UNCERTAIN one flagged `needs-review: true`.
 */
class MemoryReviewSettingTest {

    private class Fixture(
        requireReview: Boolean,
        adjudicator: MemoryAdjudicator? = null,
        agentReview: Boolean? = null,
        protectReviewed: Boolean = false,
    ) : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-review-setting-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val registry = AgentRegistry(listOf(WRITE_AGENT.copy(requireReview = agentReview)))
        val tools = SvodTools(
            engine, index, AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log")),
            RateLimiter.default(), EventBus(), adjudicator, requireReview = requireReview,
            protectReviewed = protectReviewed,
        )

        init { engine.onCommit { index.onCommit(it) } }

        val write: AgentIdentity get() = registry.byAgentId("scribe")!!

        fun remember(content: String, type: String = "fact"): ToolResult = runBlocking {
            tools.remember(write, content, type, "infra", null, null, null, null, null)
        }

        fun fileStatus(path: String): String? = runBlocking { MarkdownChunker.parse(engine.read(path)!!.text).status }

        fun fileText(path: String): String = runBlocking { engine.read(path)!!.text }

        fun queued(): Set<String> = runBlocking {
            index.waitIdle()
            MemoryReview.list(engine, index, MemoryReview.MAX_LIMIT).first.map { it.path }.toSet()
        }

        override fun close() { index.close(); engine.close() }
    }

    private class FixedAdjudicator(private val verdict: Classification) : MemoryAdjudicator {
        override fun adjudicate(incoming: String, candidate: String, type: String) =
            MemoryAdjudicator.Verdict(verdict, 0.88, "stub adjudicator said ${verdict.name}")
    }

    private fun str(r: ToolResult, k: String) = r.data[k]?.jsonPrimitive?.content

    private val US = "Prod DB is in us-east-1."
    private val EU = "Prod DB is in eu-west-1."

    @Test
    fun `default - a remembered fact and policy are provisional and queued`() {
        Fixture(requireReview = true).use { fx ->
            val fact = fx.remember(US)
            val policy = fx.remember("Deploys go through a PR.", "policy")
            for (r in listOf(fact, policy)) {
                assertEquals("provisional", str(r, "memoryStatus"))
                assertEquals("provisional", fx.fileStatus(str(r, "path")!!))
            }
            assertEquals(setOf(str(fact, "path"), str(policy, "path")), fx.queued())
        }
    }

    @Test
    fun `default - a remembered procedure is provisional and queued`() {
        Fixture(requireReview = true).use { fx ->
            val r = fx.remember("1. Run the tests\n2. Push the image", "procedure")
            assertEquals("provisional", str(r, "memoryStatus"))
            assertEquals("provisional", fx.fileStatus(str(r, "path")!!))
            assertEquals(setOf(str(r, "path")), fx.queued())
        }
    }

    @Test
    fun `review off - a remembered procedure is active and not queued`() {
        Fixture(requireReview = false).use { fx ->
            val r = fx.remember("1. Run the tests\n2. Push the image", "procedure")
            assertEquals("active", str(r, "memoryStatus"))
            assertEquals("active", fx.fileStatus(str(r, "path")!!))
            assertTrue(fx.queued().isEmpty())
        }
    }

    @Test
    fun `an agent that turned review off writes an active procedure on an engine that reviews`() {
        Fixture(requireReview = true, agentReview = false).use { fx ->
            val r = fx.remember("1. Run the tests\n2. Push the image", "procedure")
            assertEquals("active", str(r, "memoryStatus"))
            assertTrue(fx.queued().isEmpty())
        }
    }

    @Test
    fun `review off - a remembered fact and policy are active and not queued`() {
        Fixture(requireReview = false).use { fx ->
            val fact = fx.remember(US)
            val policy = fx.remember("Deploys go through a PR.", "policy")
            for (r in listOf(fact, policy)) {
                assertEquals("NEW", str(r, "classification"))
                assertEquals("active", str(r, "memoryStatus"))
                assertEquals("active", fx.fileStatus(str(r, "path")!!))
            }
            assertTrue(fx.queued().isEmpty())

            // DUPLICATE is unchanged: a no-op that reports the stored memory's status.
            val again = fx.remember(US)
            assertEquals("deduped", str(again, "status"))
            assertEquals("active", str(again, "memoryStatus"))
        }
    }

    @Test
    fun `review off - an explicit caller status still wins`() {
        Fixture(requireReview = false).use { fx ->
            val r = runBlocking { fx.tools.remember(fx.write, US, "fact", "infra", null, null, "provisional", null, null) }
            assertEquals("provisional", fx.fileStatus(str(r, "path")!!))
        }
    }

    @Test
    fun `review off - UNCERTAIN is active and flagged for a person to look at`() {
        Fixture(requireReview = false, adjudicator = null).use { fx ->
            val first = fx.remember(US)
            fx.index.waitIdle()
            val r = fx.remember(EU)
            assertEquals("UNCERTAIN", str(r, "classification"))
            assertEquals("active", str(r, "memoryStatus"))
            assertEquals("active", fx.fileStatus(str(r, "path")!!))
            assertTrue("needs-review: true" in fx.fileText(str(r, "path")!!))
            assertEquals(setOf(str(r, "path")), fx.queued(), "listed for a look because of needs-review; ${str(first, "path")} is not")
        }
    }

    @Test
    fun `review off - CONTRADICTION is active and keeps both sides linked`() {
        Fixture(requireReview = false, adjudicator = FixedAdjudicator(Classification.CONTRADICTION)).use { fx ->
            val first = fx.remember(US)
            fx.index.waitIdle()
            val r = fx.remember(EU)
            assertEquals("CONTRADICTION", str(r, "classification"))
            assertEquals(str(first, "path"), str(r, "contradicts"))
            assertEquals("active", str(r, "memoryStatus"))
            assertEquals("active", fx.fileStatus(str(r, "path")!!))
            assertEquals("active", fx.fileStatus(str(first, "path")!!), "the other side is not overwritten")
        }
    }

    @Test
    fun `an agent that turned review off writes active on an engine that reviews`() {
        Fixture(requireReview = true, agentReview = false).use { fx ->
            val r = fx.remember("Deploys go through a PR.", "policy")
            assertEquals("active", str(r, "memoryStatus"))
            assertEquals("active", fx.fileStatus(str(r, "path")!!))
            assertTrue(fx.queued().isEmpty())
        }
    }

    @Test
    fun `an agent that turned review on waits on an engine without review`() {
        Fixture(requireReview = false, agentReview = true).use { fx ->
            val r = fx.remember(US)
            assertEquals("provisional", str(r, "memoryStatus"))
            assertEquals("provisional", fx.fileStatus(str(r, "path")!!))
            assertEquals(setOf(str(r, "path")), fx.queued())
        }
    }

    @Test
    fun `review on - a caller's status cannot make a fact, policy or procedure skip the queue`() {
        // Review on engine-wide, and through the agent's own setting on an engine without review.
        for ((engineReview, agentReview) in listOf(true to null, false to true)) {
            Fixture(requireReview = engineReview, agentReview = agentReview).use { fx ->
                val paths = mutableSetOf<String>()
                for (type in listOf("fact", "policy", "procedure")) {
                    for (status in listOf("active", "revoked")) {
                        val r = runBlocking {
                            fx.tools.remember(fx.write, "A $type passed as $status.", type, "$type-$status", null, null, status, null, null)
                        }
                        assertEquals("written", str(r, "status"), r.data.toString())
                        assertEquals("provisional", str(r, "memoryStatus"), r.data.toString())
                        assertEquals(status, str(r, "ignoredStatus"), r.data.toString())
                        assertTrue(str(r, "statusNote")!!.isNotBlank())
                        assertEquals("provisional", fx.fileStatus(str(r, "path")!!))
                        paths += str(r, "path")!!
                    }
                }
                assertEquals(paths, fx.queued())
            }
        }
    }

    @Test
    fun `ignoredStatus is absent when nothing was ignored`() {
        Fixture(requireReview = true).use { fx ->
            val asked = runBlocking { fx.tools.remember(fx.write, US, "fact", "infra", null, null, "provisional", null, null) }
            val unset = fx.remember("Deploys go through a PR.", "policy")
            val preference = runBlocking {
                fx.tools.remember(fx.write, "Short answers.", "preference", null, null, null, "active", null, null)
            }
            assertEquals("active", str(preference, "memoryStatus"), "other types are not gated")
            for (r in listOf(asked, unset, preference)) {
                assertFalse("ignoredStatus" in r.data, r.data.toString())
                assertFalse("statusNote" in r.data, r.data.toString())
            }
        }
        Fixture(requireReview = false).use { fx ->
            val r = runBlocking { fx.tools.remember(fx.write, US, "fact", "infra", null, null, "active", null, null) }
            assertEquals("active", str(r, "memoryStatus"))
            assertFalse("ignoredStatus" in r.data, r.data.toString())
        }
    }

    @Test
    fun `review on - a supersedes across types is refused and writes nothing`() {
        Fixture(requireReview = true).use { fx ->
            val policy = str(fx.remember("Deploys go through a PR.", "policy"), "path")!!
            val before = fx.fileText(policy)
            val head = runBlocking { fx.engine.head() }
            for (type in listOf("fact", "preference")) {
                val r = runBlocking { fx.tools.remember(fx.write, "Deploys go straight out.", type, "infra", null, null, null, null, policy) }
                assertEquals("bad_request", r.status, r.data.toString())
                assertTrue("policy" in str(r, "message")!!, r.data.toString())
            }
            assertEquals(head, runBlocking { fx.engine.head() })
            assertEquals(before, fx.fileText(policy))
        }
    }

    @Test
    fun `review off - a supersedes across types still revokes at once, but not when the new memory waits`() {
        Fixture(requireReview = false).use { fx ->
            val policy = str(fx.remember("Deploys go through a PR.", "policy"), "path")!!
            val waiting = runBlocking {
                fx.tools.remember(fx.write, "Deploys go out on Fridays.", "fact", "infra", null, null, "provisional", null, policy)
            }
            assertEquals("bad_request", waiting.status, waiting.data.toString())
            val r = runBlocking { fx.tools.remember(fx.write, "Deploys go straight out.", "fact", "infra", null, null, null, null, policy) }
            assertEquals(policy, str(r, "superseded"), r.data.toString())
            assertEquals("revoked", fx.fileStatus(policy))
        }
    }

    @Test
    fun `review on - an approved note at the target path is not overwritten`() {
        Fixture(requireReview = true).use { fx ->
            val path = str(fx.remember(US), "path")!!
            runBlocking {
                val file = fx.engine.read(path)!!
                val changed = file.text.replace("status: provisional", "status: active").replace("us-east-1", "ap-south-1")
                fx.engine.write(path, changed, file.revision, fx.write.author)
                fx.index.waitIdle()
            }
            val before = fx.fileText(path)
            val r = fx.remember(US)
            assertEquals("conflict", r.status, r.data.toString())
            assertEquals(path, str(r, "path"))
            assertEquals(before, fx.fileText(path))
        }
    }

    @Test
    fun `review on with protectReviewed - overwriting an approved note is denied with the reviewer's reason`() {
        Fixture(requireReview = true, protectReviewed = true).use { fx ->
            val reviewer = dev.svod.engine.core.Author("Person", "person@example.test")
            val path = str(fx.remember(US), "path")!!
            runBlocking {
                MemoryReview.apply(fx.engine, path, MemoryReview.Action.APPROVE, null, reviewer, "checked with ops")
                val file = fx.engine.read(path)!!
                fx.engine.write(path, file.text.replace("us-east-1", "ap-south-1"), file.revision, reviewer)
                fx.index.waitIdle()
            }
            val before = fx.fileText(path)
            val r = fx.remember(US)
            assertEquals("denied", r.status, r.data.toString())
            assertTrue("checked with ops" in r.data.toString(), r.data.toString())
            assertEquals(before, fx.fileText(path))
        }
    }

    @Test
    fun `review on - a second pending version names the live note, so approving it retires that note`() {
        Fixture(requireReview = true, adjudicator = FixedAdjudicator(Classification.UPDATE)).use { fx ->
            val reviewer = dev.svod.engine.core.Author("Person", "person@example.test")
            val live = str(fx.remember(US), "path")!!
            runBlocking { MemoryReview.apply(fx.engine, live, MemoryReview.Action.APPROVE, null, reviewer) }
            fx.index.waitIdle()

            val second = fx.remember(EU)
            assertEquals(live, str(second, "pendingSupersede"), second.data.toString())
            fx.index.waitIdle()
            val pending = str(second, "path")!!

            // Declared against the pending version: the live note behind it is the one approval retires.
            val third = runBlocking {
                fx.tools.remember(fx.write, "Prod DB is in ap-south-1.", "fact", "infra", null, null, null, null, pending)
            }
            assertEquals(pending, str(third, "relatedNote"), third.data.toString())
            assertEquals(live, str(third, "pendingSupersede"), third.data.toString())
            val path = str(third, "path")!!
            assertEquals(live, MarkdownChunker.parse(fx.fileText(path)).frontmatter["supersedes"])
            assertEquals("active", fx.fileStatus(live))

            runBlocking { MemoryReview.apply(fx.engine, path, MemoryReview.Action.APPROVE, null, reviewer) }
            assertEquals("revoked", fx.fileStatus(live))
        }
    }

    @Test
    fun `review on - approval retires the old memory however its path was spelled in supersedes`() {
        val reviewer = dev.svod.engine.core.Author("Person", "person@example.test")
        val spellings = listOf<(String) -> String>({ "/$it" }, { it.replace('/', '\\') }, { "$it/" })
        for (type in listOf("fact", "policy", "procedure")) for (spell in spellings) {
            Fixture(requireReview = true).use { fx ->
                fun approve(path: String) = runBlocking { MemoryReview.apply(fx.engine, path, MemoryReview.Action.APPROVE, null, reviewer) }
                fun replace(content: String, target: String) = runBlocking {
                    fx.tools.remember(fx.write, content, type, "infra", null, null, null, null, spell(target))
                }
                val old = str(fx.remember(US, type), "path")!!
                approve(old)

                val second = replace(EU, old)
                val pending = str(second, "path")!!
                assertEquals(old, str(second, "pendingSupersede"), second.data.toString())
                assertEquals(old, MarkdownChunker.parse(fx.fileText(pending)).frontmatter["supersedes"])
                // A further version declared against the pending one finds the live note too (a procedure names what it was given).
                if (type != "procedure") {
                    val third = replace("Prod DB is in ap-south-1.", pending)
                    assertEquals(pending, str(third, "relatedNote"), third.data.toString())
                    assertEquals(old, str(third, "pendingSupersede"), third.data.toString())
                }

                approve(pending)
                assertEquals("active", fx.fileStatus(pending))
                assertEquals("revoked", fx.fileStatus(old), "$type superseded as ${spell(old)}")
            }
        }
    }

    @Test
    fun `MCP text tells agents what the setting does`() {
        val on = SvodMcpServer.instructions(requireReview = true)
        val off = SvodMcpServer.instructions(requireReview = false)
        assertEquals(SvodMcpServer.INSTRUCTIONS, on)
        assertTrue("Do not pass status='active' for a fact or policy" in on)
        assertFalse("until a person approves it in the Svod app. Do not pass" in off)
        assertTrue("Your memories are stored 'active'" in off)
        assertFalse("is stored 'provisional'" in off)
    }

    @Test
    fun `config defaults to review off and reads memory and agent requireReview`() {
        assertFalse(SvodConfig().memory.requireReview)
        val dir = Files.createTempDirectory("svod-config-")
        val unset = dir.resolve("unset.json").also { Files.writeString(it, """{"vaultPath":"/tmp/v"}""") }
        val on = dir.resolve("on.json").also { Files.writeString(it, """{"vaultPath":"/tmp/v","memory":{"requireReview":true}}""") }
        assertFalse(SvodConfig.load(unset).memory.requireReview)
        assertTrue(SvodConfig.load(on).memory.requireReview)

        val agents = dir.resolve("agents.json").also {
            Files.writeString(it, """{"vaultPath":"/tmp/v","memory":{"requireReview":true},"agents":[""" +
                """{"token":"t1","agentId":"own","role":"WRITE","requireReview":false},""" +
                """{"token":"t2","agentId":"inherits","role":"WRITE"}]}""")
        }
        val registry = AgentRegistry(SvodConfig.load(agents).toAgentSpecs())
        assertFalse(registry.byAgentId("own")!!.reviewsMemory(default = true))
        assertTrue(registry.byAgentId("inherits")!!.reviewsMemory(default = true))
    }

    @Test
    fun `settings endpoint exposes memory requireReview`() {
        for (value in listOf(true, false)) {
            ApiFixture(apiConfig = AppApiServer.Config(memoryRequireReview = value)).use { fx ->
                val body = Json.parseToJsonElement(fx.get("/api/v1/settings").body()).jsonObject
                assertEquals(value, body["memory"]!!.jsonObject["requireReview"]!!.jsonPrimitive.boolean)
            }
        }
    }
}
