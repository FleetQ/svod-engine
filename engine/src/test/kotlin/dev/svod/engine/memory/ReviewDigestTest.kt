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
import kotlin.test.assertFalse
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

    private fun item(path: String, agent: String? = "helper", author: String = "Pat", waitDays: Long = 1) =
        ReviewDigest.Item(path, "fact", false, agent, author, 0, waitDays)

    @Test
    fun `chatText keeps client text plain`() {
        val items = listOf(
            item("<!channel>.md", agent = "<https://evil.example|x>"),
            item("a&b @channel `x`\nnext\u2028line.md", agent = null, author = "<!here>"),
        )
        val text = ReviewDigest.chatText(ReviewDigest.Digest(2, items, 1, "x"), null, null) { "https://v.example.com/#review=p" }
        assertFalse("<!" in text, text)
        assertFalse("<https://evil.example" in text, text)
        assertTrue("`&lt;!channel&gt;.md`" in text, text)
        assertTrue("`&lt;https://evil.example|x&gt;`" in text, text)
        assertTrue("`&lt;!here&gt;`" in text, text)
        assertTrue("`a&amp;b @\u200Bchannel 'x' next line.md`" in text, text)
        assertEquals(3, text.lines().size, text)
        assertEquals(2, Regex("<https://v\\.example\\.com/#review=p\\|Review>").findAll(text).count(), text)
        assertEquals(2, text.count { it == '<' }, text)
    }

    @Test
    fun `chatText lists the 20 oldest items and counts the rest`() {
        val items = (1..23).map { item("n%02d.md".format(it), waitDays = 30L - it) }
        val text = ReviewDigest.chatText(ReviewDigest.Digest(23, items, 29, "n01.md"), "2026-01-01", "main", null)
        val lines = text.lines()
        assertEquals(22, lines.size, text)
        assertTrue("23 pending" in lines[0] && "23 shown since 2026-01-01" in lines[0], lines[0])
        assertTrue("29 days" in lines[0] && "main" in lines[0], lines[0])
        assertTrue("n01.md" in lines[1] && "n20.md" in lines[20], text)
        assertEquals("...and 3 more", lines.last())
        assertFalse("n21.md" in text || "<" in text, text)
    }

    @Test
    fun `a waiting note without indexable text still counts`() = runBlocking {
        write("hidden.md", "---\nstatus: provisional\n---\n<private>all of it</private>\n", helper)
        write("blank.md", "---\nneeds-review: true\n---\n", helper)
        val d = build(null, System.currentTimeMillis() / 1000)
        assertEquals(2, d.pending)
        assertEquals(setOf("hidden.md", "blank.md"), d.items.map { it.path }.toSet())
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
