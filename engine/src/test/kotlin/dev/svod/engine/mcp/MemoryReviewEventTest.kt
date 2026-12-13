package dev.svod.engine.mcp

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.events.EventBus
import dev.svod.engine.events.EventTypes
import dev.svod.engine.events.SvodEvent
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.security.PersonalDataScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `memory.review_pending`: an agent write that lands `provisional` tells a reviewer it is waiting. */
class MemoryReviewEventTest {

    private class Fixture(requireReview: Boolean, scanning: Boolean = false, vaultId: String? = "team") : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-review-event-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val eventBus = EventBus()
        val registry = AgentRegistry(listOf(WRITE_AGENT))
        val tools = SvodTools(
            engine, index, AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log")), RateLimiter.default(), eventBus,
            vaultId = vaultId, requireReview = requireReview, personalDataScanner = PersonalDataScanner(scanning),
        )
        val events: MutableList<SvodEvent> = Collections.synchronizedList(mutableListOf())

        init { engine.onCommit { index.onCommit(it) } }

        val agent: AgentIdentity get() = registry.byAgentId("scribe")!!

        /** Runs [block] while every event is collected; returns the memory.review_pending ones. */
        fun pending(block: suspend () -> Unit): List<SvodEvent> = runBlocking {
            val job = launch(Dispatchers.Default) { eventBus.events.collect { events += it } }
            delay(150) // replay=0: subscribe before the write publishes
            block()
            delay(300)
            job.cancelAndJoin()
            events.filter { it.type == EventTypes.MEMORY_REVIEW_PENDING }
        }

        override fun close() { index.close(); engine.close(); scope.cancel() }
    }

    private fun SvodEvent.s(key: String): String? = data[key]?.jsonPrimitive?.content

    @Test
    fun `remember under requireReview publishes review_pending`() {
        Fixture(requireReview = true).use { fx ->
            var path = ""
            var commit = ""
            val got = fx.pending {
                val r = fx.tools.remember(fx.agent, "The deploy window is Tuesday.", "fact", null, null, null, null, null, null)
                assertEquals("provisional", r.data["memoryStatus"]?.jsonPrimitive?.content)
                path = r.data["path"]!!.jsonPrimitive.content
                commit = r.data["commit"]!!.jsonPrimitive.content
            }
            assertEquals(1, got.size, "one review_pending event")
            val ev = got.single()
            assertEquals("team", ev.s("vault"))
            assertEquals(path, ev.s("path"))
            assertEquals(commit, ev.s("commit"))
            assertEquals("scribe", ev.s("agentId"))
            assertEquals("remember", ev.s("tool"))
            assertEquals("requireReview", ev.s("reason"))
            assertTrue(ev.data.keys.none { it == "content" || it == "text" }, "no note content in the event")
        }
    }

    @Test
    fun `remember without review publishes no review_pending`() {
        Fixture(requireReview = false).use { fx ->
            val got = fx.pending {
                val r = fx.tools.remember(fx.agent, "The deploy window is Tuesday.", "fact", null, null, null, null, null, null)
                assertEquals("active", r.data["memoryStatus"]?.jsonPrimitive?.content)
            }
            assertTrue(got.isEmpty(), "an active memory waits for nobody")
            assertTrue(fx.events.any { it.type == EventTypes.COMMIT_CREATED }, "commit.created is still published")
        }
    }

    @Test
    fun `remember asking for provisional itself falls back to requireReview as the reason`() {
        Fixture(requireReview = false).use { fx ->
            val got = fx.pending {
                fx.tools.remember(fx.agent, "The deploy window is Tuesday.", "fact", null, null, null, "provisional", null, null)
            }
            assertEquals(listOf("requireReview"), got.map { it.s("reason") })
        }
    }

    @Test
    fun `remember with personal data names personalData as the reason`() {
        Fixture(requireReview = false, scanning = true).use { fx ->
            val got = fx.pending {
                fx.tools.remember(fx.agent, "Contact jane.doe@example.org for access.", "note", null, null, null, null, null, null)
            }
            assertEquals(listOf("personalData"), got.map { it.s("reason") })
        }
    }

    @Test
    fun `a write that adds personal data publishes review_pending`() {
        Fixture(requireReview = false, scanning = true).use { fx ->
            val got = fx.pending {
                val r = fx.tools.write(fx.agent, "notes/contact.md", "# Contact\nMail jane.doe@example.org.\n", null)
                assertEquals("provisional", r.data["memoryStatus"]?.jsonPrimitive?.content)
            }
            assertEquals(1, got.size)
            val ev = got.single()
            assertEquals("notes/contact.md", ev.s("path"))
            assertEquals("write", ev.s("tool"))
            assertEquals("personalData", ev.s("reason"))
            assertEquals("scribe", ev.s("agentId"))
            assertTrue(!ev.data.toString().contains("jane.doe"), "the matched value never reaches the event")
        }
    }

    @Test
    fun `a plain write publishes no review_pending`() {
        Fixture(requireReview = true, scanning = true).use { fx ->
            val got = fx.pending { fx.tools.write(fx.agent, "notes/plain.md", "# Plain\nnothing to review\n", null) }
            assertTrue(got.isEmpty())
        }
    }
}
