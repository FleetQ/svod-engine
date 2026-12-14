package dev.svod.engine.mcp

import dev.svod.engine.events.EventTypes
import dev.svod.engine.events.SvodEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** `memory.review_pending` is published when an agent's write waits in the Memory review queue. */
class MemoryReviewEventTest {

    @Test
    fun `remember with requireReview publishes memory review_pending`() = runBlocking {
        McpFixture(vaultId = "v1").use { fx ->
            val event = async(Dispatchers.Default) {
                fx.eventBus.events.first { it.type == EventTypes.MEMORY_REVIEW_PENDING }
            }
            delay(150) // let the collector subscribe (replay=0 SharedFlow)
            val r = fx.tools.remember(fx.write, "The deploy window is Tuesday", "fact", null, null, null, null, null, null)
            val ev: SvodEvent = withTimeout(3_000) { event.await() }
            val d = ev.data
            assertEquals("v1", d["vault"]!!.jsonPrimitive.content)
            assertEquals(r.data["path"]!!.jsonPrimitive.content, d["path"]!!.jsonPrimitive.content)
            assertEquals(r.data["commit"]!!.jsonPrimitive.content, d["commit"]!!.jsonPrimitive.content)
            assertEquals("scribe", d["agentId"]!!.jsonPrimitive.content)
            assertEquals("remember", d["tool"]!!.jsonPrimitive.content)
            assertEquals("requireReview", d["reason"]!!.jsonPrimitive.content)
            assertNotNull(ev.ts)
            Unit
        }
    }

    /** SvodTools with review off and the personal-data / content-rule gates on, bound to vault `v1`. */
    private class GatedFixture(
        extractor: dev.svod.engine.memory.MemoryExtractor = dev.svod.engine.memory.NoneMemoryExtractor,
    ) : AutoCloseable {
        val root: java.nio.file.Path = java.nio.file.Files.createTempDirectory("svod-review-event-")
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val engine = dev.svod.engine.core.SvodEngine.open(root, scope)
        val index = dev.svod.engine.index.IndexService(root, root.resolve(".svod").resolve("index"), dev.svod.engine.index.NoneEmbedder).start()
        val eventBus = dev.svod.engine.events.EventBus()
        val tools = SvodTools(
            engine, index, AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log")), RateLimiter.default(), eventBus,
            requireReview = false,
            personalDataScanner = dev.svod.engine.security.PersonalDataScanner(true),
            contentRuleScanner = dev.svod.engine.security.ContentRuleScanner.from(
                listOf(dev.svod.engine.lifecycle.SvodConfig.ContentRuleSettings("customer-ref", "CUST-\\d+", "review")),
            ),
            extractor = extractor,
            vaultId = "v1",
        )
        val agent: AgentIdentity get() = AgentRegistry(listOf(WRITE_AGENT)).byAgentId("scribe")!!

        init { engine.onCommit { index.onCommit(it) } }

        /** Every memory.review_pending published while [block] runs. */
        fun pending(block: suspend () -> Unit): List<SvodEvent> = runBlocking {
            val seen = java.util.concurrent.CopyOnWriteArrayList<SvodEvent>()
            val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                eventBus.events.collect { if (it.type == EventTypes.MEMORY_REVIEW_PENDING) seen += it }
            }
            delay(150)
            block()
            delay(300)
            job.cancel()
            seen.toList()
        }

        override fun close() { index.close(); engine.close() }
    }

    private fun SvodEvent.str(k: String) = data[k]!!.jsonPrimitive.content

    @Test
    fun `remember reasons are personalData, contentRule and extracted`() {
        val fake = object : dev.svod.engine.memory.MemoryExtractor {
            override val isActive = true
            override suspend fun extract(transcript: String, maxMemories: Int) =
                listOf(dev.svod.engine.memory.ExtractedMemory("Deploys happen on Tuesdays only.", "policy", "deploy"))
        }
        GatedFixture(fake).use { fx ->
            val personal = fx.pending {
                fx.tools.remember(fx.agent, "Reach Jane at jane.doe@example.org", "fact", null, null, null, null, null, null)
            }
            assertEquals(listOf("personalData"), personal.map { it.str("reason") })
            assertEquals("remember", personal.single().str("tool"))
            assertEquals("v1", personal.single().str("vault"))

            val rule = fx.pending {
                fx.tools.remember(fx.agent, "Ticket CUST-4711 is the pilot account", "fact", null, null, null, null, null, null)
            }
            assertEquals(listOf("contentRule"), rule.map { it.str("reason") })

            val extracted = fx.pending { fx.tools.extractMemories(fx.agent, "user: we deploy on Tuesdays only", null) }
            assertEquals(listOf("extracted"), extracted.map { it.str("reason") })
            assertEquals("remember", extracted.single().str("tool"))

            val plain = fx.pending {
                fx.tools.remember(fx.agent, "The office plant is a fern", "fact", null, null, null, null, null, null)
            }
            assertTrue(plain.isEmpty(), "an active memory (review off, nothing flagged) publishes no review event: $plain")
        }
    }

    @Test
    fun `a write that adds personal data or matches a review rule publishes memory review_pending`() {
        GatedFixture().use { fx ->
            var commit = ""
            val personal = fx.pending {
                val r = fx.tools.write(fx.agent, "notes/contact.md", "Call jane.doe@example.org", null)
                commit = r.data["commit"]!!.jsonPrimitive.content
            }
            val ev = personal.single()
            assertEquals("personalData", ev.str("reason"))
            assertEquals("write", ev.str("tool"))
            assertEquals("notes/contact.md", ev.str("path"))
            assertEquals(commit, ev.str("commit"))
            assertEquals("scribe", ev.str("agentId"))
            assertEquals("v1", ev.str("vault"))

            val rule = fx.pending { fx.tools.write(fx.agent, "notes/ticket.md", "See CUST-4711", null) }
            assertEquals(listOf("contentRule"), rule.map { it.str("reason") })

            val plain = fx.pending { fx.tools.write(fx.agent, "notes/plain.md", "nothing to flag", null) }
            assertTrue(plain.isEmpty(), plain.toString())
        }
    }

    @Test
    fun `a note moved in from another vault that waits for review publishes memory review_pending`() {
        GatedFixture().use { fx ->
            val (incoming, refusal) = runBlocking { fx.tools.prepareIncoming(fx.agent, "notes/moved.md", "Ticket CUST-4711") }
            assertEquals(null, refusal)
            val written = runBlocking {
                fx.engine.write("notes/moved.md", incoming!!.text, null, fx.agent.author)
            } as dev.svod.engine.core.WriteOutcome.Success
            val events = fx.pending {
                fx.tools.recordIncoming(fx.agent, written, "other:notes/src.md", incoming!!.personal, incoming.rules)
            }
            val ev = events.single()
            assertEquals("contentRule", ev.str("reason"))
            assertEquals("move", ev.str("tool"))
            assertEquals("notes/moved.md", ev.str("path"))
            assertEquals(written.commit, ev.str("commit"))

            val none = fx.pending { fx.tools.recordIncoming(fx.agent, written, "other:notes/src.md") }
            assertTrue(none.isEmpty(), "a move with nothing flagged publishes no review event: $none")
        }
    }

    @Test
    fun `an active write publishes no review event`() = runBlocking {
        McpFixture().use { fx ->
            val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
            val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                fx.eventBus.events.collect { seen += it.type }
            }
            delay(150)
            fx.tools.write(fx.write, "notes/plain.md", "hello", null)
            delay(300)
            job.cancel()
            assertEquals(false, EventTypes.MEMORY_REVIEW_PENDING in seen, seen.toString())
            assertEquals(true, EventTypes.COMMIT_CREATED in seen, seen.toString())
        }
    }
}
