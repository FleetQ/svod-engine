package dev.svod.engine.mcp

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AuditLogRotateTest {

    private fun withTmp(block: (java.nio.file.Path) -> Unit) {
        val tmp = Files.createTempDirectory("svod-audit-rotate-")
        try { block(tmp) } finally { tmp.toFile().deleteRecursively() }
    }

    @Test
    fun `rotate moves the log unchanged and starts an anchored chain`() = withTmp { root ->
        val file = AuditLog.fileFor(root)
        val log = AuditLog(file)
        repeat(3) { log.record("a", "write", "ok", "n$it.md") }
        val before = Files.readAllBytes(file)
        val lastHash = AuditLog.verify(file).lastHash
        assertNotNull(lastHash)

        val res = AuditLog.rotate(file) { 1_700_000_000_000L }
        assertEquals(AuditRotateResult.Status.ROTATED, res.status)
        val seg = AuditLog.archiveDirFor(file).resolve(res.segment!!)
        assertTrue(Regex("""^audit-[0-9]{8}T[0-9]{9}Z(-[0-9]+)?\.log$""").matches(res.segment!!))
        assertTrue(before.contentEquals(Files.readAllBytes(seg)), "segment must be byte-identical")
        assertEquals(3, res.archivedChained)

        val entries = log.entries()
        val anchor = entries.single()
        assertEquals("svod-audit-rotate", anchor.agentId)
        assertEquals("audit-rotate", anchor.tool)
        assertEquals("archive/${res.segment}", anchor.target)
        assertEquals(lastHash, anchor.prevHash)
        assertEquals(AuditLog.hashOf(anchor), anchor.hash)

        val rep = AuditLog.verify(file)
        assertEquals(AuditChainReport.Status.OK, rep.status, rep.reason)
        assertEquals(4, rep.chained)
        assertEquals(1, rep.segments)

        log.record("a", "write", "ok", "after.md")
        assertEquals(5, AuditLog.verify(file).chained)
    }

    @Test
    fun `verify follows several rotations`() = withTmp { root ->
        val file = AuditLog.fileFor(root)
        val log = AuditLog(file)
        log.record("a", "write", "ok", "1.md")
        AuditLog.rotate(file) { 1_700_000_000_000L }
        log.record("a", "write", "ok", "2.md")
        AuditLog.rotate(file) { 1_700_000_000_000L }   // same millisecond: name gets a suffix
        val rep = AuditLog.verify(file)
        assertEquals(AuditChainReport.Status.OK, rep.status, rep.reason)
        assertEquals(2, rep.segments)
        assertEquals(2, Files.list(AuditLog.archiveDirFor(file)).use { it.count() }.toInt())
    }

    @Test
    fun `verify detects a missing, edited or unlinked archived segment`() = withTmp { root ->
        val file = AuditLog.fileFor(root)
        val log = AuditLog(file)
        log.record("a", "write", "ok", "1.md")
        val res = AuditLog.rotate(file)
        val seg = AuditLog.archiveDirFor(file).resolve(res.segment!!)
        val original = Files.readAllBytes(seg)

        Files.writeString(seg, String(original).replace("1.md", "2.md"))
        assertEquals(AuditChainReport.Status.BROKEN, AuditLog.verify(file).status)

        Files.write(seg, original)
        assertEquals(AuditChainReport.Status.OK, AuditLog.verify(file).status)

        // an extra archived file no anchor reaches
        val stray = AuditLog.archiveDirFor(file).resolve("audit-20200101T000000000Z.log")
        Files.write(stray, original)
        val strayReport = AuditLog.verify(file)
        assertEquals(AuditChainReport.Status.BROKEN, strayReport.status)
        assertEquals(null, strayReport.headHash, "a broken chain must not report a head hash")
        assertEquals(null, strayReport.lastHash, "a broken chain must not report a last hash")
        Files.delete(stray)

        Files.delete(seg)
        val gone = AuditLog.verify(file)
        assertEquals(AuditChainReport.Status.BROKEN, gone.status)
        assertTrue("missing" in gone.reason!!, gone.reason)
    }

    @Test
    fun `rotate refuses an absent, broken or unchained log and moves nothing`() = withTmp { root ->
        val file = AuditLog.fileFor(root)
        assertEquals(AuditRotateResult.Status.NOTHING, AuditLog.rotate(file).status)
        assertFalse(Files.exists(AuditLog.archiveDirFor(file)))

        val log = AuditLog(file)
        log.record("a", "write", "ok", "x.md")
        log.record("a", "write", "ok", "y.md")
        Files.writeString(file, Files.readString(file).replace("x.md", "z.md"))
        val bad = AuditLog.rotate(file)
        assertEquals(AuditRotateResult.Status.REFUSED, bad.status)
        assertTrue(Files.exists(file))
        assertFalse(Files.exists(AuditLog.archiveDirFor(file)))

        Files.writeString(file, "{\"ts\":1,\"agentId\":\"a\",\"tool\":\"t\",\"outcome\":\"ok\"}\n")
        assertEquals(AuditRotateResult.Status.REFUSED, AuditLog.rotate(file).status)
        assertTrue(Files.exists(file))
    }
}
