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
