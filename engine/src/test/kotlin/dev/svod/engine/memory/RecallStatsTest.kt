package dev.svod.engine.memory

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecallStatsTest {

    @Test
    fun `record counts each distinct path and keeps since from creation`() {
        val root = Files.createTempDirectory("svod-recall-stats-")
        assertNull(RecallStats.load(root))

        RecallStats.record(root, listOf("a.md", "b.md", "a.md"), 1_000)
        val first = RecallStats.load(root)!!
        assertEquals(1_000, first.since)
        assertEquals(RecallStats.Entry(1, 1_000), first.notes["a.md"])
        assertEquals(RecallStats.Entry(1, 1_000), first.notes["b.md"])

        RecallStats.record(root, listOf("a.md"), 2_000)
        val second = RecallStats.load(root)!!
        assertEquals(1_000, second.since)
        assertEquals(RecallStats.Entry(2, 2_000), second.notes["a.md"])
        assertEquals(RecallStats.Entry(1, 1_000), second.notes["b.md"])
    }

    @Test
    fun `the file lives under dot-svod, is owner-only and holds no note text`() {
        val root = Files.createTempDirectory("svod-recall-stats-")
        RecallStats.record(root, listOf("notes/x.md"), 1_000)
        val file = RecallStats.fileFor(root)
        assertEquals(root.resolve(".svod/recall/stats.json"), file)
        assertTrue(Files.isRegularFile(file))
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(file))
        }
        val text = Files.readString(file)
        assertTrue("notes/x.md" in text)
        assertFalse(Files.list(file.parent).use { s -> s.anyMatch { it.fileName.toString().endsWith(".svod-tmp") } })
    }

    @Test
    fun `a corrupt file loads as empty and recording starts afresh`() {
        val root = Files.createTempDirectory("svod-recall-stats-")
        val file = RecallStats.fileFor(root)
        Files.createDirectories(file.parent)
        Files.writeString(file, "{not json")
        val loaded = RecallStats.load(root)!!
        assertTrue(loaded.notes.isEmpty())

        RecallStats.record(root, listOf("a.md"), 5_000)
        val after = RecallStats.load(root)!!
        assertEquals(5_000, after.since)
        assertEquals(RecallStats.Entry(1, 5_000), after.notes["a.md"])
    }
}
