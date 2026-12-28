package dev.svod.engine.mcp

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.memory.MemoryReview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** `reviewUrl` on a `remember` result: the web viewer link to a memory that waits in the review queue. */
class ReviewUrlTest {

    private val base = "http://127.0.0.1:7517/"

    private class Fixture(requireReview: Boolean, viewer: String?) : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-reviewurl-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val registry = AgentRegistry(listOf(WRITE_AGENT))
        val tools = SvodTools(
            engine, index, AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log")), RateLimiter.default(),
            requireReview = requireReview, reviewViewerUrl = { viewer },
        )

        init { engine.onCommit { index.onCommit(it) } }

        val write: AgentIdentity get() = registry.byAgentId("scribe")!!

        suspend fun remember(content: String, type: String = "fact", into: String? = null, subject: String? = null) =
            tools.remember(write, content, type, subject, null, null, null, into, null)

        override fun close() { index.close(); engine.close() }
    }

    private fun str(r: ToolResult, k: String) = r.data[k]?.jsonPrimitive?.content

    private val fact = "Prod DB is in us-east-1."

    @Test
    fun `a provisional memory carries a link with the encoded path`(): Unit = runBlocking {
        Fixture(requireReview = true, viewer = base).use { fx ->
            val r = fx.remember(fact, into = "team notes/a+b")
            assertEquals("provisional", str(r, "memoryStatus"), r.data.toString())
            val path = str(r, "path")!!
            val file = path.substringAfterLast('/')
            assertEquals("$base#review=team%20notes/a%2Bb/fact/$file", str(r, "reviewUrl"))
        }
    }

    @Test
    fun `the link names the stored path when into uses backslashes`(): Unit = runBlocking {
        Fixture(requireReview = true, viewer = base).use { fx ->
            val r = fx.remember(fact, into = "team\\notes")
            val file = str(r, "path")!!.substringAfterLast('/')
            assertEquals("$base#review=team/notes/fact/$file", str(r, "reviewUrl"))
            fx.index.waitIdle()
            assertEquals(listOf("team/notes/fact/$file"), MemoryReview.list(fx.engine, fx.index, 10).first.map { it.path })
        }
    }

    @Test
    fun `restating a waiting memory returns the link again, exactly or nearly`(): Unit = runBlocking {
        Fixture(requireReview = true, viewer = base).use { fx ->
            val first = fx.remember(fact, subject = "infra")
            val url = "$base#review=${str(first, "path")}"
            assertEquals(url, str(first, "reviewUrl"))
            fx.index.waitIdle()

            val exact = fx.remember(fact, subject = "infra")
            assertEquals("deduped", str(exact, "status"))
            assertEquals(url, str(exact, "reviewUrl"))

            val near = fx.remember("  prod db is in us-east-1  ", subject = "infra")
            assertEquals("deduped", str(near, "status"), near.data.toString())
            assertEquals(url, str(near, "reviewUrl"))
        }
    }

    @Test
    fun `an active memory flagged needs-review carries the link, a plain active one does not`(): Unit = runBlocking {
        Fixture(requireReview = false, viewer = base).use { fx ->
            val first = fx.remember(fact, subject = "infra")
            assertEquals("active", str(first, "memoryStatus"))
            assertNull(str(first, "reviewUrl"))
            fx.index.waitIdle()
            assertNull(str(fx.remember(fact, subject = "infra"), "reviewUrl"), "restating an active memory")

            val r = fx.remember("Prod DB is in eu-west-1.", subject = "infra")
            assertEquals("UNCERTAIN", str(r, "classification"), r.data.toString())
            assertEquals("active", str(r, "memoryStatus"))
            assertEquals("$base#review=${str(r, "path")}", str(r, "reviewUrl"))
        }
    }

    @Test
    fun `a decided memory carries no link`(): Unit = runBlocking {
        for (action in listOf(MemoryReview.Action.APPROVE, MemoryReview.Action.DECLINE)) {
            Fixture(requireReview = true, viewer = base).use { fx ->
                val path = str(fx.remember(fact), "path")!!
                fx.index.waitIdle()
                MemoryReview.apply(fx.engine, path, action, null, fx.write.author)
                fx.index.waitIdle()

                val again = fx.remember(fact)
                assertEquals("deduped", str(again, "status"), again.data.toString())
                assertNull(str(again, "reviewUrl"), "$action")
            }
        }
    }

    @Test
    fun `a memory the queue does not list carries no link`(): Unit = runBlocking {
        Fixture(requireReview = true, viewer = base).use { fx ->
            val r = fx.remember(fact, into = "messy/sessions")
            assertEquals("written", str(r, "status"), r.data.toString())
            assertNull(str(r, "reviewUrl"))

            val hidden = fx.remember("<private>The door code is on the blue card.</private>")
            assertEquals("written", str(hidden, "status"), hidden.data.toString())
            assertNull(str(hidden, "reviewUrl"), "text that is all private is not indexed")
            fx.index.waitIdle()
            assertEquals(0, MemoryReview.list(fx.engine, fx.index, 10).second)
        }
    }

    @Test
    fun `without a viewer there is no link`(): Unit = runBlocking {
        Fixture(requireReview = true, viewer = null).use { fx ->
            val r = fx.remember(fact)
            assertEquals("provisional", str(r, "memoryStatus"))
            assertNull(str(r, "reviewUrl"))
        }
    }
}
