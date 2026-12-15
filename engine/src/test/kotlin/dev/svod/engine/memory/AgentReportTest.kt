package dev.svod.engine.memory

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.VaultFixture
import dev.svod.engine.core.WriteOutcome
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `svod-engine agent-report`: per-agent commit, note and review counts, read-only. */
class AgentReportTest {

    private lateinit var fx: VaultFixture
    private lateinit var engine: SvodEngine

    private val person = Author("Pat", "pat@example.com")
    private val bot = Author("bot", "bot@agents.svod.local")
    private val helper = Author("Pat", "pat@example.com", agent = "helper")

    @BeforeTest
    fun setUp() {
        fx = VaultFixture.create()
        engine = fx.open()
    }

    @AfterTest
    fun tearDown() = fx.close()

    private suspend fun write(path: String, content: String, author: Author) {
        val out = engine.write(path, content, engine.read(path)?.revision, author)
        assertTrue(out is WriteOutcome.Success, "write $path: $out")
    }

    private val identify: (dev.svod.engine.core.ChangeEntry) -> String? = { c ->
        c.agent ?: if (c.authorEmail == "bot@agents.svod.local") "bot" else null
    }

    private fun report(since: String? = null, audit: Map<String, Map<String, Int>> = emptyMap(), configured: List<String> = emptyList()) =
        runBlocking {
            AgentReport.build(engine, identify, configured, since, audit, nowEpoch = System.currentTimeMillis() / 1000 + 10)
        }

    @Test
    fun `counts commits, kinds, paths and held notes per agent`() = runBlocking {
        write("b.md", "old\n", person)
        write("a.md", "one\n", bot)
        write("a.md", "two\n", bot)
        val del = engine.delete("b.md", engine.read("b.md")!!.revision, bot)
        assertTrue(del is WriteOutcome.Success, "$del")
        write("c.md", "---\nstatus: provisional\n---\nbody\n", helper)
        write("p.md", "mine\n", person)

        val r = report(configured = listOf("idle"))
        val bots = r.rows.single { it.agent == "bot" }
        assertEquals(3, bots.commits)
        assertEquals(1, bots.created)
        assertEquals(1, bots.changed)
        assertEquals(1, bots.deleted)
        assertEquals(2, bots.paths)
        assertNotNull(bots.firstEpoch)
        assertTrue(bots.held.isEmpty())
        val h = r.rows.single { it.agent == "helper" }
        assertEquals(1, h.commits)
        assertEquals(listOf("c.md"), h.held)
        val idle = r.rows.single { it.agent == "idle" }
        assertTrue(idle.configured)
        assertEquals(0, idle.commits)
        assertNull(idle.lastEpoch)
        assertEquals(listOf("bot", "helper", "idle"), r.rows.map { it.agent })
        // Pat's two commits without a trailer (plus the fixture's own initial commit, if it makes one).
        assertTrue(r.otherCommits >= 2, "others: ${r.otherCommits}")
    }

    @Test
    fun `since filters commits and audit counts show up, audit-only agents get a row`() = runBlocking {
        write("a.md", "one\n", bot)
        Thread.sleep(2100)
        val between = Instant.now().toString()
        Thread.sleep(2100)
        write("b.md", "two\n", bot)

        assertEquals(2, report().rows.single { it.agent == "bot" }.commits)
        val later = report(since = between, audit = mapOf("bot" to mapOf("ok" to 2, "blocked" to 1), "ghost" to mapOf("denied" to 1)))
        val b = later.rows.single { it.agent == "bot" }
        assertEquals(1, b.commits)
        assertEquals(mapOf("ok" to 2, "blocked" to 1), b.audit)
        assertEquals(mapOf("denied" to 1), later.rows.single { it.agent == "ghost" }.audit)
        assertEquals(0, later.rows.single { it.agent == "ghost" }.commits)
    }

    @Test
    fun `a provisional note a person changed later is not held`() = runBlocking {
        write("c.md", "---\nstatus: provisional\n---\nbody\n", bot)
        assertEquals(listOf("c.md"), report().rows.single { it.agent == "bot" }.held)
        write("c.md", "---\nstatus: provisional\n---\nbody edited\n", person)
        assertTrue(report().rows.single { it.agent == "bot" }.held.isEmpty())
    }
}
