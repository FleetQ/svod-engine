package dev.svod.engine.mcp

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.memory.MemoryReview
import dev.svod.engine.memory.SelfContainmentScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `memory.selfContainmentCheck`: a remembered memory that only makes sense inside its conversation is
 * stored with `needs-review: true`, keeps its status, and the result lists the findings with a hint.
 */
class SelfContainmentReviewTest {

    private class Fixture(check: Boolean = true) : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-self-containment-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val auditPath: Path = root.resolve(".svod").resolve("audit").resolve("audit.log")
        val registry = AgentRegistry(listOf(WRITE_AGENT))
        val tools = SvodTools(
            engine, index, AuditLog(auditPath), RateLimiter.default(), EventBus(),
            requireReview = false, selfContainmentScanner = SelfContainmentScanner(check),
        )

        init { engine.onCommit { index.onCommit(it) } }

        val agent: AgentIdentity get() = registry.byAgentId("scribe")!!

        fun remember(content: String): ToolResult =
            runBlocking { tools.remember(agent, content, "fact", "runner", null, null, null, null, null) }
        fun doc(path: String) = MarkdownChunker.parse(runBlocking { engine.read(path)!!.text })
        fun queued(): Set<String> = runBlocking {
            index.waitIdle()
            MemoryReview.list(engine, index, MemoryReview.MAX_LIMIT).first.map { it.path }.toSet()
        }
        fun audit(): String = if (Files.exists(auditPath)) Files.readString(auditPath) else ""

        override fun close() { index.close(); engine.close() }
    }

    private fun findings(r: ToolResult): List<String> =
        r.data["selfContainment"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()

    private fun ToolResult.str(key: String): String? = data[key]?.jsonPrimitive?.content

    @Test
    fun `a memory that leans on its conversation is flagged for review and keeps its status`() {
        Fixture().use { fx ->
            val r = fx.remember("They moved the CI runner yesterday")
            assertEquals("written", r.str("status"))
            assertEquals(
                listOf("leading-pronoun (line 1): 'They'", "relative-time (line 1): 'yesterday'"),
                findings(r),
            )
            assertEquals("true", r.str("needsReview"))
            val path = r.str("path")!!
            assertTrue(r.str("hint")!!.endsWith("supersedes=$path."), "hint names the path to supersede")
            assertEquals("active", r.str("memoryStatus"), "status is not forced to provisional")
            val doc = fx.doc(path)
            assertTrue(doc.needsReview)
            assertEquals("active", doc.status)
            assertTrue(path in fx.queued())
            assertTrue("self-containment: leading-pronoun, relative-time" in fx.audit())
        }
    }

    @Test
    fun `a self-contained memory is written without a flag`() {
        Fixture().use { fx ->
            val r = fx.remember("The svod-engine CI runner moved to a self-hosted macOS host on 2026-11-29")
            assertEquals("written", r.str("status"))
            assertNull(r.data["selfContainment"])
            assertNull(r.data["needsReview"])
            assertNull(r.data["hint"])
            assertFalse(fx.doc(r.str("path")!!).needsReview)
            assertFalse("self-containment" in fx.audit())
        }
    }

    @Test
    fun `check off - the same memory is stored without a flag, and off is the default`() {
        Fixture(check = false).use { fx ->
            val r = fx.remember("They moved the CI runner yesterday")
            assertNull(r.data["selfContainment"])
            assertNull(r.data["needsReview"])
            assertFalse(fx.doc(r.str("path")!!).needsReview)
        }
        assertFalse(SvodConfig().memory.selfContainmentCheck, "the setting is opt-in")
        val on = Files.createTempFile("svod-config-", ".json")
        Files.writeString(on, """{"vaultPath":"/tmp/v","memory":{"selfContainmentCheck":true}}""")
        try { assertTrue(SvodConfig.load(on).memory.selfContainmentCheck) } finally { Files.deleteIfExists(on) }
    }

    @Test
    fun `restating a flagged memory is a no-op`() {
        Fixture().use { fx ->
            val first = fx.remember("They moved the CI runner yesterday")
            val again = fx.remember("They moved the CI runner yesterday")
            assertEquals("deduped", again.str("status"))
            assertEquals(first.str("path"), again.str("path"))
            assertNull(again.data["selfContainment"], "nothing was written, so nothing is flagged")
        }
    }
}
