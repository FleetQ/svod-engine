package dev.svod.engine.core

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [SvodEngine.latestCommits]: the batched form of `history(path, 1)`. */
class LatestCommitsTest {

    private val ANN = Author("Ann", "ann@example.com")
    private val BOB = Author("Bob", "bob@example.com")

    /** The repository of the merge tests; JUnit makes a new instance per test. */
    private val root by lazy { Files.createTempDirectory("svod-latest-merge-") }

    private suspend fun assertSameAsHistory(engine: SvodEngine, paths: List<String>) {
        val latest = engine.latestCommits(paths)
        assertEquals(paths.toSet(), latest.keys)
        for (p in paths) assertEquals(engine.history(p, 1).first(), latest[p], p)
    }

    @Test
    fun `matches single-path history for every path`(): Unit = runBlocking {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            engine.write("twice.md", "one", null, ANN)
            engine.write("twice.md", "two", engine.read("twice.md")!!.revision, BOB)
            val files = linkedMapOf("pair/a.md" to "a", "pair/b.md" to "b")
            assertTrue(engine.writeGuarded(files, files.keys.associateWith { null }, ANN, "two notes\n\nwith a body") is GuardedWrite.Applied)
            engine.write("agent.md", "by an agent", null, Author("Pat", "pat@example.com", agent = "helper"))
            val odd = listOf("бележки/първа бележка.md", "quote \"q\" [1] *.md")
            for (p in odd) engine.write(p, p, null, BOB)
            engine.write("later.md", "unrelated, newest", null, ANN)

            val paths = listOf("twice.md", "pair/a.md", "pair/b.md", "agent.md") + odd
            assertSameAsHistory(engine, paths)

            val latest = engine.latestCommits(paths)
            assertEquals("Bob", latest["twice.md"]!!.authorName)
            assertEquals("helper", latest["agent.md"]!!.agent)
            assertEquals(latest["pair/a.md"], latest["pair/b.md"])
        }
    }

    /**
     * Two machines diverge after `base`: Ann (ours) edits both.md and mine.md, then Bob (theirs), later, edits the
     * same two and theirs.md. The merge combines both.md, keeps Ann's mine.md and takes Bob's theirs.md.
     */
    private fun withMergedHistory(check: (repo: GitRepo, ours: String, theirs: String, merge: String) -> Unit) {
        fun git(vararg args: String) = GitCli.run(root, *args).let { (code, out) -> assertEquals(0, code, out) }
        fun GitRepo.commit(author: Author, vararg files: Pair<String, String>): String {
            for ((path, text) in files) Files.writeString(root.resolve(path), text)
            return commitPaths(files.map { it.first }, "edit by ${author.name}", author)!!
        }
        GitRepo.openOrInit(root).use { repo ->
            val names = listOf("both.md", "mine.md", "theirs.md", "same.md")
            repo.commit(ANN, *names.map { it to "base" }.toTypedArray())
            val branch = repo.branch()
            git("branch", "peer")
            val ours = repo.commit(ANN, "both.md" to "ours both", "mine.md" to "ours kept")
            Thread.sleep(1100) // Bob's discarded edit must be the newer one
            git("checkout", "-q", "peer")
            val theirs = repo.commit(BOB, "both.md" to "theirs, both", "mine.md" to "theirs, dropped", "theirs.md" to "theirs, taken")
            git("checkout", "-q", branch)
            Files.writeString(root.resolve("both.md"), "ours both + theirs, both")
            Files.writeString(root.resolve("theirs.md"), "theirs, taken")
            val merge = repo.commitMerge("sync: merge", Author("sync", "sync@example.com"), theirs, ours)!!
            check(repo, ours, theirs, merge)
        }
    }

    @Test
    fun `a merge is followed for each path on its own, as single-path history does`() {
        withMergedHistory { repo, ours, theirs, merge ->
            val paths = listOf("both.md", "mine.md", "theirs.md", "same.md")
            val latest = repo.latestCommits(paths)
            assertEquals(merge, latest["both.md"]!!.commit, "both sides combined: the merge itself")
            assertEquals("sync", latest["both.md"]!!.authorName)
            assertEquals(ours, latest["mine.md"]!!.commit, "keep mine: not the newer, discarded edit")
            assertEquals(theirs, latest["theirs.md"]!!.commit)
            for (p in paths) assertEquals(repo.log(p, 1).first(), latest[p], p)
            assertEquals(latest, repo.latestCommits(paths, useNative = false), "without the git subprocess")
        }
    }

    @Test
    fun `separator bytes in a commit message neither hide nor fake a change`() {
        GitRepo.openOrInit(root).use { repo ->
            fun commit(message: String, author: Author, vararg files: Pair<String, String>): String {
                for ((path, text) in files) Files.writeString(root.resolve(path), text)
                return repo.commitPaths(files.map { it.first }, message, author)!!
            }
            val agent = Author("Pat", "pat@example.com", agent = "helper")
            commit("base", ANN, "a.md" to "a", "b.md" to "b", "c.md" to "c")
            val b = commit("b", BOB, "b.md" to "b2")
            // The message names b.md as if it were in the list of changed paths; only a.md and c.md change.
            val latest1 = commit("move: x -> \u001fb.md\u001f", agent, "a.md" to "a2")
            val latest2 = commit("write: \u001e.md", agent, "c.md" to "c2")

            for (native in listOf(true, false)) {
                val latest = repo.latestCommits(listOf("a.md", "b.md", "c.md"), native)
                assertEquals(mapOf("a.md" to latest1, "b.md" to b, "c.md" to latest2), latest.mapValues { it.value.commit })
                assertEquals("helper", latest["a.md"]!!.agent)
                assertEquals("helper", latest["c.md"]!!.agent)
            }
        }
    }

    @Test
    fun `history with a missing object leaves its paths absent instead of failing`() {
        GitRepo.openOrInit(root).use { repo ->
            val (old, _, new) = listOf("old.md", "mid.md", "new.md").map { path ->
                Files.writeString(root.resolve(path), path)
                repo.commitPaths(listOf(path), "write: $path", ANN)!!
            }
            Files.delete(root.resolve(".git/objects/${old.take(2)}/${old.drop(2)}"))
            for (native in listOf(true, false)) {
                val latest = repo.latestCommits(listOf("old.md", "new.md"), native)
                assertEquals(mapOf("new.md" to new), latest.mapValues { it.value.commit })
            }
        }
    }

    @Test
    fun `an edit after a merge is found first, and the merge still decides the other paths`() {
        withMergedHistory { repo, ours, theirs, merge ->
            Files.writeString(root.resolve("same.md"),"edited after the merge")
            val after = repo.commitPaths(listOf("same.md"), "after", BOB)!!
            val expected = mapOf("same.md" to after, "both.md" to merge, "mine.md" to ours, "theirs.md" to theirs)
            val latest = repo.latestCommits(expected.keys + "never.md")
            assertEquals(expected, latest.mapValues { it.value.commit })
            for (p in expected.keys) assertEquals(repo.log(p, 1).first(), latest[p], p)
        }
    }

    @Test
    fun `paths without a commit are absent, and no paths give an empty map`(): Unit = runBlocking {
        VaultFixture.create().use { fx ->
            val engine = fx.open()
            assertEquals(emptyMap(), engine.latestCommits(listOf("nothing.md")), "no commit yet")
            engine.write("known.md", "k", null, ANN)
            Files.writeString(fx.root.resolve("loose.md"), "never committed")

            assertEquals(emptyMap(), engine.latestCommits(emptyList()))
            assertEquals(setOf("known.md"), engine.latestCommits(listOf("known.md", "loose.md", "gone.md")).keys)
        }
    }
}
