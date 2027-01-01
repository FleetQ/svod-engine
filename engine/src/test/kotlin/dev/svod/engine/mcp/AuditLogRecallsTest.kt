package dev.svod.engine.mcp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `AuditLog.recalls`: which agents were handed a note by context_pack, first, last and how often. */
class AuditLogRecallsTest {

    private val tmp: Path = Files.createTempDirectory("svod-audit-recalls-")
    private val file: Path = AuditLog.fileFor(tmp)
    private var now = 0L
    private val log by lazy { AuditLog(file) { now } }

    @AfterTest
    fun cleanup() { tmp.toFile().deleteRecursively() }

    private fun deliver(ts: Long, agent: String, vararg paths: String) {
        now = ts
        log.record(agent, "context_pack", AuditLog.RECALLED, paths = paths.toList())
    }

    @Test
    fun `groups by agent with first, last and count, newest last delivery first`() {
        deliver(100, "a", "a.md", "b.md")
        deliver(300, "b", "a.md")
        deliver(200, "a", "a.md")
        // The clock stepped back: first and last come from the timestamps, not the file order.
        deliver(50, "a", "a.md")

        val r = AuditLog.recalls(file, "a.md")
        assertEquals(listOf(AgentRecall("b", 300, 300, 1), AgentRecall("a", 50, 200, 3)), r.agents)
        assertEquals(50L, r.recordedSince)
        assertEquals(0, r.skipped)
    }

    @Test
    fun `matches exact paths only and ignores other tools and outcomes`() {
        deliver(100, "a", "aa.md", "dir/a.md")
        now = 110
        log.record("a", "read", "recalled", paths = listOf("a.md"))
        log.record("a", "context_pack", "ok", paths = listOf("a.md"))
        log.record("a", "write", "ok", path = "a.md")

        val r = AuditLog.recalls(file, "a.md")
        assertTrue(r.agents.isEmpty(), r.toString())
        assertEquals(100L, r.recordedSince, "the earliest recorded delivery of any note")
        assertEquals(1, AuditLog.recalls(file, "aa.md").agents.single().count)
    }

    @Test
    fun `includes archived segments after rotate`() {
        deliver(100, "a", "a.md")
        now = 200
        assertEquals(AuditRotateResult.Status.ROTATED, AuditLog.rotate(file) { now }.status)
        deliver(300, "a", "a.md")

        val r = AuditLog.recalls(file, "a.md")
        assertEquals(listOf(AgentRecall("a", 100, 300, 2)), r.agents)
        assertEquals(100L, r.recordedSince)
    }

    @Test
    fun `counts unreadable lines and never creates or writes anything`() {
        val absent = AuditLog.recalls(file, "a.md")
        assertTrue(absent.agents.isEmpty())
        assertNull(absent.recordedSince)
        assertTrue(!Files.exists(file.parent), "a read must not create the audit directory")

        deliver(100, "a", "a.md")
        Files.writeString(file, "garbage\n{\"ts\":1,", StandardOpenOption.APPEND)
        val before = Files.readAllBytes(file)
        val r = AuditLog.recalls(file, "a.md")
        assertEquals(2, r.skipped)
        assertEquals(1, r.agents.single().count)
        assertTrue(before.contentEquals(Files.readAllBytes(file)))
    }

    @Test
    fun `deliveries are the distinct paths at or after the cutoff, with the earliest delivery of any age`() {
        deliver(100, "a", "old.md")
        deliver(200, "a", "edge.md", "b.md")
        deliver(300, "b", "b.md")
        now = 400
        log.record("a", "read", AuditLog.RECALLED, paths = listOf("read.md"))
        log.record("a", "context_pack", "ok", paths = listOf("ok.md"))

        val d = AuditLog.deliveries(file, 200)
        assertEquals(setOf("edge.md", "b.md"), d.paths)
        assertEquals(100L, d.recordedSince)
        assertEquals(0, d.skipped)
    }

    @Test
    fun `deliveries read archived segments, count unreadable lines and never create anything`() {
        val absent = AuditLog.deliveries(file, 0)
        assertTrue(absent.paths.isEmpty())
        assertNull(absent.recordedSince)
        assertTrue(!Files.exists(file.parent), "a read must not create the audit directory")

        deliver(100, "a", "a.md")
        now = 200
        assertEquals(AuditRotateResult.Status.ROTATED, AuditLog.rotate(file) { now }.status)
        deliver(300, "a", "b.md")
        Files.writeString(file, "garbage\n", StandardOpenOption.APPEND)

        val d = AuditLog.deliveries(file, 0)
        assertEquals(setOf("a.md", "b.md"), d.paths)
        assertEquals(100L, d.recordedSince)
        assertEquals(1, d.skipped)
    }

    @Test
    fun `query passes the paths through`() {
        deliver(100, "a", "a.md", "b.md")
        now = 200
        log.record("a", "write", "ok", "c.md")
        val (write, recalled) = AuditLog.query(file).entries
        assertNull(write.paths)
        assertEquals(listOf("a.md", "b.md"), recalled.paths)
    }
}
