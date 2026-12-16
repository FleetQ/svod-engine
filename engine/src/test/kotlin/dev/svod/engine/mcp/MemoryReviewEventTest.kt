package dev.svod.engine.mcp

import dev.svod.engine.events.EventTypes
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
