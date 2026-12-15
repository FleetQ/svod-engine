package dev.svod.engine.mcp

import dev.svod.engine.events.EventTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class MemoryReviewEventTest {

    @Test
    fun `remember by a reviewed agent publishes memory review_pending`() = runBlocking {
        McpFixture(vaultId = "personal").use { fx ->
            val payload = async(Dispatchers.Default) {
                fx.eventBus.events.first { it.type == EventTypes.MEMORY_REVIEW_PENDING }.data
            }
            delay(150) // let the collector subscribe (replay=0 SharedFlow)
            val r = fx.tools.remember(
                fx.write, "The deploy window is Tuesday.", "fact", null, null, null, null, null, null,
            )
            val data = withTimeout(3_000) { payload.await() }
            assertEquals("provisional", r.data["memoryStatus"]!!.jsonPrimitive.content)
            assertEquals("personal", data["vault"]!!.jsonPrimitive.content)
            assertEquals(r.data["path"]!!.jsonPrimitive.content, data["path"]!!.jsonPrimitive.content)
            assertEquals(r.data["commit"]!!.jsonPrimitive.content, data["commit"]!!.jsonPrimitive.content)
            assertEquals("scribe", data["agentId"]!!.jsonPrimitive.content)
            assertEquals("remember", data["tool"]!!.jsonPrimitive.content)
            assertEquals("requireReview", data["reason"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `an active memory publishes no review_pending`() = runBlocking {
        McpFixture().use { fx ->
            val seen = async(Dispatchers.Default) {
                withTimeout(1_500) {
                    runCatching { fx.eventBus.events.filter { it.type == EventTypes.MEMORY_REVIEW_PENDING }.first() }.isSuccess
                }
            }
            delay(150)
            // A preference enters active whatever requireReview says.
            fx.tools.remember(fx.write, "Prefers short answers.", "preference", null, null, null, null, null, null)
            fx.tools.write(fx.write, "notes/a.md", "hello", null)
            val got = runCatching { seen.await() }.getOrDefault(false)
            assertEquals(false, got, "no review_pending for writes that wait for nobody")
        }
    }
}
