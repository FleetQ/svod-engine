package dev.svod.engine.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.MergeCommand
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The uncapped, rename-following history reader behind `memory.separateReviewer`. */
class PathContributorsTest {

    private val person = Author("Maria", "maria@co")
    private val bot = Author("Maria", "maria@co", agent = "bot")

    private fun withEngine(block: suspend (SvodEngine, Path) -> Unit) {
        val root = Files.createTempDirectory("svod-contrib-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            SvodEngine.open(root, scope).use { runBlocking { block(it, root) } }
        } finally {
            scope.cancel()
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun SvodEngine.put(path: String, text: String, author: Author) {
        val o = write(path, text, read(path)?.revision, author)
        assertTrue(o is WriteOutcome.Success, "$o")
    }

    private val body = (1..20).joinToString("\n") { "line $it of the note" }

    private fun List<CommitInfo>.agents() = mapNotNull { it.agent }.toSet()

    @Test
    fun `every commit of a path is returned past 100`() = withEngine { e, _ ->
        e.put("a.md", "$body\nfirst", bot)
        repeat(105) { e.put("a.md", "$body\nrev $it", person) }
        val all = e.contributors("a.md")
        assertEquals(106, all.size)
        assertEquals(setOf("bot"), all.agents())
        assertEquals(all.size, all.map { it.commit }.toSet().size, "no commit twice")
    }

    @Test
    fun `a move made by a person is followed back to the agent commit`() = withEngine { e, _ ->
        e.put("old.md", body, bot)
        val moved = e.move("old.md", "dir/new.md", e.read("old.md")!!.revision, person)
        assertTrue(moved is WriteOutcome.Success, "$moved")
        assertEquals(setOf("bot"), e.contributors("dir/new.md").agents())
    }

    @Test
    fun `two moves are followed, and a later note at the old path does not count`() = withEngine { e, _ ->
        e.put("стар.md", body, bot)
        assertTrue(e.move("стар.md", "b.md", e.read("стар.md")!!.revision, person) is WriteOutcome.Success)
        assertTrue(e.move("b.md", "c.md", e.read("b.md")!!.revision, person) is WriteOutcome.Success)
        e.put("b.md", "Something else.", person.copy(agent = "other-bot"))
        assertEquals(setOf("bot"), e.contributors("c.md").agents())
    }

    @Test
    fun `a new note like an existing one does not inherit its commits`() = withEngine { e, _ ->
        e.put("a.md", body, bot)
        e.put("b.md", "$body\nmore", person)
        assertEquals(emptySet(), e.contributors("b.md").agents())
    }

    @Test
    fun `soft delete and restore keep the agent commit`() = withEngine { e, _ ->
        e.put("a.md", body, bot)
        assertTrue(e.delete("a.md", e.read("a.md")!!.revision, person) is WriteOutcome.Success)
        val trashed = e.listTrash().single().path
        assertTrue(e.restore(trashed, null, person) is WriteOutcome.Success)
        assertEquals(setOf("bot"), e.contributors("a.md").agents())
    }

    @Test
    fun `an agent commit on a merged side branch is seen`() {
        val root = Files.createTempDirectory("svod-contrib-merge-")
        try {
            GitRepo.openOrInit(root).use { repo ->
                fun commit(text: String, author: Author) {
                    Files.writeString(root.resolve("a.md"), text)
                    repo.commitAll("write: a.md", author)
                }
                commit("$body\nbase", person)
                Git.open(root.toFile()).use { git ->
                    val main = git.repository.branch
                    git.checkout().setCreateBranch(true).setName("side").call()
                    commit("agent line\n$body\nbase", bot)
                    git.checkout().setName(main).call()
                    Files.writeString(root.resolve("other.md"), "x")
                    repo.commitAll("write: other.md", person)
                    git.merge().include(git.repository.resolve("side"))
                        .setFastForward(MergeCommand.FastForwardMode.NO_FF).call()
                }
                assertEquals(setOf("bot"), repo.contributors("a.md").agents())
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a separator byte in the path does not hide the agent`() = withEngine { e, _ ->
        val path = "a\u001fb.md"
        e.put(path, body, bot)
        assertEquals("bot", assertNotNull(e.contributors(path).singleOrNull()).agent)
    }

    @Test
    fun `no history gives an empty list`() {
        val root = Files.createTempDirectory("svod-contrib-empty-")
        try {
            Git.init().setDirectory(root.toFile()).call().close()
            GitRepo.openExisting(root).use { assertTrue(it.contributors("a.md").isEmpty()) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
