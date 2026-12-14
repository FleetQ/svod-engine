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
