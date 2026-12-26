package dev.svod.engine.memory

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.VaultFixture
import dev.svod.engine.core.VaultReader
import dev.svod.engine.core.WriteOutcome
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `svod-engine review-digest`: queued notes with who last changed them and how long they wait, read-only. */
class ReviewDigestTest {

    private lateinit var fx: VaultFixture
    private lateinit var engine: SvodEngine

    private val person = Author("Pat", "pat@example.com")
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

    private val identify: (dev.svod.engine.core.CommitInfo) -> String? = { c -> c.agent }

    /** Built from a [VaultReader] while the fixture engine stays open. */
    private fun build(sinceEpoch: Long?, nowEpoch: Long) =
        VaultReader.open(fx.root).use { ReviewDigest.build(it, identify, sinceEpoch, nowEpoch) }

    @Test
    fun `lists only queued notes with author, agent and wait`() = runBlocking {
        write("a.md", "---\nstatus: provisional\ntype: fact\n---\nbody one\n", helper)
        write("b.md", "---\nneeds-review: true\n---\nbody two\n", person)
        write("c.md", "---\nstatus: active\n---\nfine\n", person)
        write("d.md", "---\nstatus: revoked\n---\nrevoked\n", person)
        write("e.md", "---\nstatus: provisional\nprivate: true\n---\nprivate\n", person)
        write("f.md", "---\nstatus: provisional\nexpires_at: 2000-01-01\n---\nexpired\n", person)
        write("messy/sessions/s.md", "---\nstatus: provisional\n---\nsession\n", person)

        val now = System.currentTimeMillis() / 1000 + 5 * 86400
        val d = build(null, now)
        assertEquals(2, d.pending)
        assertEquals(listOf("a.md", "b.md"), d.items.map { it.path })
        val a = d.items.first { it.path == "a.md" }
        assertEquals("helper", a.agent)
        assertEquals("fact", a.type)
        assertEquals(5L, a.waitDays)
        val b = d.items.first { it.path == "b.md" }
        assertNull(b.agent)
        assertEquals("Pat", b.author)
        assertTrue(b.needsReview)
        assertEquals(5L, d.oldestWaitDays)
        assertEquals("a.md", d.oldestPath)
    }

    @Test
    fun `since filters the items but not the pending count`() = runBlocking {
        write("a.md", "---\nstatus: provisional\n---\nx\n", helper)
        val now = System.currentTimeMillis() / 1000 + 86400
        val d = build(now + 1000, now)
        assertEquals(1, d.pending)
        assertTrue(d.items.isEmpty())
        assertEquals("a.md", d.oldestPath)
    }

    @Test
    fun `an empty queue gives an empty digest`() = runBlocking {
        write("a.md", "plain\n", person)
        val d = build(null, System.currentTimeMillis() / 1000)
        assertEquals(0, d.pending)
        assertNull(d.oldestWaitDays)
        assertNull(d.oldestPath)
    }
}
