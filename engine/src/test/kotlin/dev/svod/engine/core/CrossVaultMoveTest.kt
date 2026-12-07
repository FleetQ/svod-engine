package dev.svod.engine.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val ACTOR = Author("mover", "mover@svod.test", agent = "mover-agent")

class CrossVaultMoveTest {

    private fun twoVaults(body: suspend (src: SvodEngine, dst: SvodEngine, srcFx: VaultFixture, dstFx: VaultFixture) -> Unit) {
        VaultFixture.create().use { a ->
            VaultFixture.create().use { b ->
                runBlocking { body(a.open(), b.open(), a, b) }
            }
        }
    }

    @Test
    fun `note lands in the target, source goes to trash and source links are qualified`() = twoVaults { src, dst, srcFx, dstFx ->
        val body = "# Note\nexact bytes — кирилица\n"
        src.write("notes/note.md", body, null, ACTOR)
        src.write("a.md", "see [[note]] and [[notes/note#h|alias]] and [[other]]", null, ACTOR)
        src.write("other.md", "plain", null, ACTOR)
        val rev = src.read("notes/note.md")!!.revision

        val r = CrossVaultMove.apply(src, dst, "work", "notes/note.md", "inbox/note.md", body, rev, ACTOR)
        val o = r.outcome
        assertTrue(o is WriteOutcome.Success, "got $o")
        assertEquals("inbox/note.md", o.path)
        assertEquals(o.revision, r.targetRevision)
        assertEquals(listOf("a.md"), r.rewrittenBacklinks)

        // exact bytes at the target
        assertTrue(body.toByteArray(Charsets.UTF_8).contentEquals(Files.readAllBytes(dstFx.root.resolve("inbox/note.md"))))
        // source gone, soft-deleted into .trash/
        assertNull(src.read("notes/note.md"))
        assertEquals(".trash/notes/note.md", r.sourceTrashPath)
        assertTrue(Files.isRegularFile(srcFx.root.resolve(".trash/notes/note.md")))

        // links in the source vault are qualified, suffixes kept
        val a = src.read("a.md")!!.text
        assertEquals("see [[work:inbox/note]] and [[work:inbox/note#h|alias]] and [[other]]", a)

        // one source commit covers trash + rewrite, attributed to the caller
        val head = src.history("a.md", 1).single()
        assertEquals(r.sourceCommit, head.commit)
        assertEquals(src.head(), head.commit)
        assertTrue(GitCli.isWorkingTreeClean(srcFx.root), "trash move and rewrite are committed")
        assertTrue(head.message.startsWith("move-out: notes/note.md -> work:inbox/note.md (trash: .trash/notes/note.md) (+1 backlinks)"), head.message)
        assertEquals("mover", head.authorName)
        assertEquals("mover-agent", head.agent)
        assertEquals("mover", dst.history("inbox/note.md", 1).single().authorName)

        // restorable
        assertTrue(src.restore(".trash/notes/note.md", author = ACTOR) is WriteOutcome.Success)
        assertEquals(body, src.read("notes/note.md")!!.text)
    }

    @Test
    fun `stale or null revision is a conflict and changes neither vault`() = twoVaults { src, dst, _, _ ->
        src.write("n.md", "v1", null, ACTOR)
        val srcHead = src.head(); val dstHead = dst.head()

        val stale = CrossVaultMove.apply(src, dst, "work", "n.md", "n.md", "v1", "0000000000000000000000000000000000000000", ACTOR)
        assertTrue(stale.outcome is WriteOutcome.Conflict, "got ${stale.outcome}")
        val nul = CrossVaultMove.apply(src, dst, "work", "n.md", "n.md", "v1", null, ACTOR)
        assertTrue(nul.outcome is WriteOutcome.Conflict, "got ${nul.outcome}")

        assertEquals("v1", src.read("n.md")!!.text)
        assertEquals(srcHead, src.head())
        assertNull(dst.read("n.md"))
        assertEquals(dstHead, dst.head())
    }

    @Test
    fun `existing target refuses and leaves the source alone`() = twoVaults { src, dst, _, _ ->
        src.write("n.md", "mine", null, ACTOR)
        dst.write("n.md", "theirs", null, ACTOR)
        val rev = src.read("n.md")!!.revision
        val srcHead = src.head(); val dstHead = dst.head()

        val r = CrossVaultMove.apply(src, dst, "work", "n.md", "n.md", "mine", rev, ACTOR)
        val o = r.outcome
        assertTrue(o is WriteOutcome.Conflict, "got $o")
        assertEquals("n.md", o.path)
        assertEquals("theirs", o.currentContent)
        assertEquals(srcHead, src.head())
        assertEquals(dstHead, dst.head())
        assertEquals("mine", src.read("n.md")!!.text)
        assertEquals("theirs", dst.read("n.md")!!.text)
    }

    @Test
    fun `a binary attachment is copied byte for byte`() = twoVaults { src, dst, srcFx, dstFx ->
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0xFF.toByte(), 0xFE.toByte(), 0x80.toByte())
        assertTrue(src.writeBytes("img/pic.png", png, null, ACTOR) is WriteOutcome.Success)
        // a .md that is not valid UTF-8 must not be decoded either
        val latin1 = "café".toByteArray(Charsets.ISO_8859_1)
        assertTrue(src.writeBytes("old.md", latin1, null, ACTOR) is WriteOutcome.Success)
        val pngRev = src.blobId(png)
        val mdRev = src.blobId(latin1)

        // content as a caller would pass it (the lossy decode) must be ignored for these files
        val lossy = String(png, Charsets.UTF_8)
        val r = CrossVaultMove.apply(src, dst, "work", "img/pic.png", "assets/pic.png", lossy, pngRev, ACTOR)
        assertTrue(r.outcome is WriteOutcome.Success, "got ${r.outcome}")
        assertEquals(pngRev, r.targetRevision)
        assertTrue(png.contentEquals(Files.readAllBytes(dstFx.root.resolve("assets/pic.png"))))
        assertTrue(png.contentEquals(Files.readAllBytes(srcFx.root.resolve(".trash/img/pic.png"))))

        val m = CrossVaultMove.apply(src, dst, "work", "old.md", "old.md", String(latin1, Charsets.UTF_8), mdRev, ACTOR)
        assertTrue(m.outcome is WriteOutcome.Success, "got ${m.outcome}")
        assertTrue(latin1.contentEquals(Files.readAllBytes(dstFx.root.resolve("old.md"))))
    }

    @Test
    fun `a caller cancelled during the target write still finishes the move`() = twoVaults { src, dst, _, dstFx ->
        src.write("n.md", "body", null, ACTOR)
        val rev = src.read("n.md")!!.revision
        // Stall the target's write actor: readAllNotes blocks reading a FIFO named *.md until it is fed.
        val fifo = dstFx.root.resolve("stall.md")
        assertEquals(0, ProcessBuilder("mkfifo", fifo.toString()).start().waitFor(), "mkfifo failed")
        val bg = CoroutineScope(Dispatchers.Default)
        try {
            val stall = bg.async { dst.readAllNotes() }
            withTimeout(10_000) { while (dst.queueDepth() < 1) delay(10) }
            val move = bg.launch { CrossVaultMove.apply(src, dst, "work", "n.md", "n.md", null, rev, ACTOR) }
            // wait until the target write is queued behind the stall, then drop the caller mid-await
            withTimeout(10_000) { while (dst.queueDepth() < 2) delay(10) }
            move.cancel()
            withContext(Dispatchers.IO) { Files.newOutputStream(fifo).use { it.write("x".toByteArray()) } }
            stall.await()
            move.join()
            Files.delete(fifo)
            // the write the actor committed anyway must be followed by the source step: never live in both vaults
            withTimeout(10_000) { while (dst.read("n.md") == null) delay(10) }
            assertEquals("body", dst.read("n.md")!!.text)
            assertNull(src.read("n.md"), "source must be trashed once the target copy landed")
        } finally {
            bg.cancel()
        }
    }

    @Test
    fun `missing source is not found`() = twoVaults { src, dst, _, _ ->
        val r = CrossVaultMove.apply(src, dst, "work", "nope.md", "nope.md", "x", null, ACTOR)
        assertTrue(r.outcome is WriteOutcome.NotFound, "got ${r.outcome}")
        assertNull(dst.read("nope.md"))
    }

    @Test
    fun `source changing mid-move rolls the target copy back into its trash`() = twoVaults { src, dst, _, dstFx ->
        src.write("n.md", "v1", null, ACTOR)
        val rev = src.read("n.md")!!.revision

        val r = CrossVaultMove.apply(src, dst, "work", "n.md", "moved.md", "v1", rev, ACTOR, afterTargetWrite = {
            src.write("n.md", "v2", rev, ACTOR)
        })
        assertTrue(r.outcome is WriteOutcome.Conflict, "got ${r.outcome}")
        assertEquals("v2", src.read("n.md")!!.text)
        assertNull(dst.read("moved.md"), "no live copy in the target")
        assertTrue(Files.isRegularFile(dstFx.root.resolve(".trash/moved.md")), "copy kept in the target's trash")
        assertFalse(dst.list().contains("moved.md"))
    }
}
