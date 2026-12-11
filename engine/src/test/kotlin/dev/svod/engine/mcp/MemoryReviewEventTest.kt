package dev.svod.engine.mcp

import dev.svod.engine.events.EventTypes
import dev.svod.engine.events.SvodEvent
import dev.svod.engine.memory.ExtractedMemory
import dev.svod.engine.memory.MemoryExtractor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `memory.review_pending` tells a reviewer that an agent's write is waiting in the Memory review queue. */
class MemoryReviewEventTest {

    private fun McpFixture.toolsWith(
        requireReview: Boolean = false,
        personal: Boolean = false,
        extractor: MemoryExtractor = dev.svod.engine.memory.NoneMemoryExtractor,
    ) = SvodTools(
        engine, index, audit, RateLimiter.default(), eventBus, vaultId = "work",
        requireReview = requireReview, extractor = extractor,
        personalDataScanner = dev.svod.engine.security.PersonalDataScanner(personal),
    )

    private suspend fun McpFixture.nextPending(action: suspend () -> Unit): SvodEvent {
        val payload = CoroutineScope(Dispatchers.Default).async {
            eventBus.events.first { it.type == EventTypes.MEMORY_REVIEW_PENDING }
        }
        delay(150) // let the collector subscribe before the write publishes (replay=0 SharedFlow)
        action()
        return withTimeout(3_000) { payload.await() }
    }

    private fun SvodEvent.str(key: String) = data[key]?.jsonPrimitive?.content

    @Test
    fun `remember under requireReview publishes memory_review_pending`() = runBlocking {
        McpFixture().use { fx ->
            val tools = fx.toolsWith(requireReview = true)
            var commit: String? = null
            val ev = fx.nextPending {
                val r = tools.remember(fx.write, "The build uses Gradle 8.", "fact", null, null, null, null, null, null)
                commit = r.data["commit"]?.jsonPrimitive?.content
            }
            assertEquals("work", ev.str("vault"))
            assertEquals("scribe", ev.str("agentId"))
            assertEquals("remember", ev.str("tool"))
            assertEquals("requireReview", ev.str("reason"))
            assertTrue(ev.str("path")!!.startsWith("memory/fact/"), ev.toString())
            assertEquals(commit, ev.str("commit"))
        }
    }

    @Test
    fun `remember with personal data publishes reason personalData`() = runBlocking {
        McpFixture().use { fx ->
            val tools = fx.toolsWith(personal = true)
            val ev = fx.nextPending {
                tools.remember(fx.write, "Ask jane.doe@example.org about the release.", "fact", null, null, null, null, null, null)
            }
            assertEquals("personalData", ev.str("reason"))
            assertEquals("remember", ev.str("tool"))
        }
    }

    @Test
    fun `extracted memories publish reason extracted`() = runBlocking {
        McpFixture().use { fx ->
            val extractor = object : MemoryExtractor {
                override val isActive = true
                override suspend fun extract(transcript: String, maxMemories: Int) =
                    listOf(ExtractedMemory("The deploy window is Tuesday mornings.", "fact"))
            }
            val tools = fx.toolsWith(extractor = extractor)
            val ev = fx.nextPending { tools.extractMemories(fx.write, "user: when do we deploy?\nassistant: Tuesday mornings.", null) }
            assertEquals("extracted", ev.str("reason"))
        }
    }

    @Test
    fun `write with personal data publishes memory_review_pending`() = runBlocking {
        McpFixture().use { fx ->
            val tools = fx.toolsWith(personal = true)
            val ev = fx.nextPending { tools.write(fx.write, "notes/contact.md", "mail jane.doe@example.org", null) }
            assertEquals("notes/contact.md", ev.str("path"))
            assertEquals("write", ev.str("tool"))
            assertEquals("personalData", ev.str("reason"))
            assertEquals("work", ev.str("vault"))
            assertTrue(!ev.str("commit").isNullOrBlank())
        }
    }

    @Test
    fun `an active write or memory publishes no memory_review_pending`() = runBlocking {
        McpFixture().use { fx ->
            val tools = fx.toolsWith(requireReview = false, personal = true)
            val seen = Collections.synchronizedList(mutableListOf<String>())
            val job = CoroutineScope(Dispatchers.Default).launch { fx.eventBus.events.collect { seen += it.type } }
            delay(150)
            tools.write(fx.write, "notes/plain.md", "nothing personal here", null)
            tools.remember(fx.write, "The build uses Gradle 8.", "fact", null, null, null, null, null, null)
            delay(300)
            job.cancel()
            assertTrue(EventTypes.COMMIT_CREATED in seen, seen.toString())
            assertTrue(EventTypes.MEMORY_REVIEW_PENDING !in seen, seen.toString())
        }
    }
}
