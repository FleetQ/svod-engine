package dev.svod.engine.mcp

import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.events.EventTypes
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.security.ContentRuleScanner
import dev.svod.engine.events.SvodEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `memory.review_pending` is published when an agent's write waits in the Memory review queue. */
class MemoryReviewEventTest {

    private suspend fun McpFixture.collecting(block: suspend () -> Unit): List<SvodEvent> {
        val seen = CopyOnWriteArrayList<SvodEvent>()
        val scope = CoroutineScope(Dispatchers.Default)
        scope.launch { eventBus.events.collect { if (it.type == EventTypes.MEMORY_REVIEW_PENDING) seen += it } }
        delay(150) // let the collector subscribe (replay=0 SharedFlow)
        block()
        delay(300)
        scope.cancel()
        return seen.toList()
    }

    @Test
    fun `remember under requireReview publishes memory review pending`() = runBlocking {
        McpFixture(vaultId = "personal").use { fx ->
            var path = ""
            val events = fx.collecting {
                val r = fx.tools.remember(fx.write, "The deploy window is Tuesday.", "fact", null, null, null, null, null, null)
                path = r.data["path"]!!.jsonPrimitive.content
            }
            val e = events.single()
            assertEquals(path, e.data["path"]!!.jsonPrimitive.content)
            assertEquals("scribe", e.data["agentId"]!!.jsonPrimitive.content)
            assertEquals("remember", e.data["tool"]!!.jsonPrimitive.content)
            assertEquals("requireReview", e.data["reason"]!!.jsonPrimitive.content)
            assertEquals("personal", e.data["vault"]!!.jsonPrimitive.content)
            assertTrue(e.data["commit"]!!.jsonPrimitive.content.isNotBlank())
        }
    }

    private val reviewRule = listOf(SvodConfig.ContentRuleSettings("customer-ref", "CUST-\\d+", "review"))

    private fun McpFixture.toolsWith(
        extractor: dev.svod.engine.memory.MemoryExtractor = dev.svod.engine.memory.NoneMemoryExtractor,
    ) = SvodTools(
        engine, index, audit, RateLimiter.default(), eventBus, vaultId = "personal",
        requireReview = false, contentRuleScanner = ContentRuleScanner.from(reviewRule), extractor = extractor,
    )

    private fun str(e: SvodEvent, k: String) = e.data[k]!!.jsonPrimitive.content

    @Test
    fun `a write held by a review content rule publishes memory review pending`() = runBlocking {
        McpFixture().use { fx ->
            val tools = fx.toolsWith()
            val events = fx.collecting { tools.write(fx.write, "notes/c.md", "# C\nCall CUST-4711 today.\n", null) }
            val e = events.single()
            assertEquals("notes/c.md", str(e, "path"))
            assertEquals("write", str(e, "tool"))
            assertEquals("contentRule", str(e, "reason"))
            assertEquals("scribe", str(e, "agentId"))
            assertEquals("personal", str(e, "vault"))
            assertTrue(str(e, "commit").isNotBlank())
        }
    }

    @Test
    fun `a note moved in from another vault that is held publishes memory review pending`() = runBlocking {
        McpFixture().use { fx ->
            val tools = fx.toolsWith()
            val text = "# M\nCUST-4711\n"
            val written = fx.engine.write("notes/m.md", text, null, fx.write.author) as WriteOutcome.Success
            val rules = ContentRuleScanner.from(reviewRule).scan("notes/m.md", text)
            val events = fx.collecting { tools.recordIncoming(fx.write, written, "work:notes/m.md", rules = rules) }
            val e = events.single()
            assertEquals("move", str(e, "tool"))
            assertEquals("contentRule", str(e, "reason"))
            assertEquals(written.commit, str(e, "commit"))
            assertEquals("personal", str(e, "vault"))
            val none = fx.collecting { tools.recordIncoming(fx.write, written, "work:notes/m.md") }
            assertTrue(none.isEmpty(), none.toString())
        }
    }

    @Test
    fun `extracted memories give reason extracted, a caller-asked provisional does not`() = runBlocking {
        McpFixture().use { fx ->
            val extractor = object : dev.svod.engine.memory.MemoryExtractor {
                override val isActive = true
                override suspend fun extract(transcript: String, maxMemories: Int) =
                    listOf(dev.svod.engine.memory.ExtractedMemory("Deploys happen on Tuesdays only.", "policy", "deploy"))
            }
            val tools = fx.toolsWith(extractor)
            val extracted = fx.collecting { tools.extractMemories(fx.write, "user: we deploy on Tuesdays", null) }
            assertEquals("extracted", str(extracted.single(), "reason"))
            assertEquals("remember", str(extracted.single(), "tool"))

            val asked = fx.collecting {
                tools.remember(fx.write, "Releases are tagged on Fridays.", "fact", null, null, null, "provisional", null, null)
            }
            assertEquals("requireReview", str(asked.single(), "reason"))
        }
    }

    @Test
    fun `remember without review and a plain write publish nothing`() = runBlocking {
        McpFixture().use { fx ->
            val open = SvodTools(fx.engine, fx.index, fx.audit, RateLimiter.default(), fx.eventBus, requireReview = false)
            val events = fx.collecting {
                open.remember(fx.write, "Standups are at nine.", "fact", null, null, null, null, null, null)
                fx.tools.write(fx.write, "notes/a.md", "hello", null)
            }
            assertTrue(events.isEmpty(), events.toString())
        }
    }
}
