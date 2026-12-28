package dev.svod.engine.memory

import dev.svod.engine.core.Author
import dev.svod.engine.api.ApiFixture
import dev.svod.engine.index.BagOfWordsEmbedder
import dev.svod.engine.index.Embedder
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `GET /api/v1/memory/clusters`: which active memories say nearly the same thing. */
class MemoryClustersTest {

    private val ui = Author("ui", "ui@svod.local")

    private suspend fun seed(fx: ApiFixture, path: String, frontmatter: String, body: String) {
        fx.engine.write(path, "---\n$frontmatter\n---\n$body", null, ui)
    }

    private fun find(embedder: Embedder, min: Double = 0.85, seed: suspend (ApiFixture) -> Unit): MemoryClusters.Report = runBlocking {
        ApiFixture(embedder).use { fx ->
            seed(fx)
            fx.index.waitIdle()
            MemoryClusters.find(fx.engine, fx.index, min)
        }
    }

    private val a = "The production database runs on the Frankfurt host with nightly backups."
    private val b = "The production database runs on the Frankfurt host with hourly backups."

    @Test
    fun `close memories of one type form a cluster, with vectors and without`() {
        for (embedder in listOf(BagOfWordsEmbedder(), NoneEmbedder)) {
            val report = find(embedder) { fx ->
                seed(fx, "memory/fact/a.md", "type: fact\nstatus: active\nsubject: db", a)
                seed(fx, "memory/fact/b.md", "type: fact\nstatus: active\nsubject: database\ncontradicts: memory/fact/a.md", b)
                seed(fx, "memory/fact/c.md", "type: fact\nstatus: active", "Invoices are sent on Mondays by email.")
            }
            assertEquals(3, report.scanned)
            val cluster = report.clusters.single()
            assertEquals(setOf("memory/fact/a.md", "memory/fact/b.md"), cluster.members.map { it.path }.toSet())
            assertEquals(setOf("db", "database"), cluster.members.map { it.subject }.toSet())
            assertTrue(cluster.contradiction)
        }
    }

    @Test
    fun `other types, hidden and private memories and notes outside memory are left out`() {
        val report = find(NoneEmbedder) { fx ->
            seed(fx, "memory/fact/a.md", "type: fact\nstatus: active", a)
            seed(fx, "memory/policy/b.md", "type: policy\nstatus: active", b)
            seed(fx, "memory/fact/revoked.md", "type: fact\nstatus: revoked", b)
            seed(fx, "memory/fact/waiting.md", "type: fact\nstatus: provisional", b)
            seed(fx, "memory/fact/private.md", "type: fact\nstatus: active\nprivate: true", b)
            seed(fx, "projects/copy.md", "type: fact\nstatus: active", b)
        }
        assertEquals(2, report.scanned)
        assertEquals(emptyList(), report.clusters)
    }

    /** Fixed vectors by first word, so wording and vector similarity can disagree. */
    private class ByFirstWord : Embedder by BagOfWordsEmbedder(2) {
        override fun embedPassages(texts: List<String>) = texts.map { t ->
            when {
                "alpha" in t -> floatArrayOf(1f, 0f)
                "beta" in t -> floatArrayOf(0.9f, 0.43589f)
                else -> floatArrayOf(0f, 1f)
            }
        }
    }

    @Test
    fun `vectors decide when both notes have one, at the asked threshold`() {
        val notes: suspend (ApiFixture) -> Unit = { fx ->
            seed(fx, "memory/fact/a.md", "type: fact\nstatus: active", "alpha the server is in Frankfurt with backups")
            seed(fx, "memory/fact/b.md", "type: fact\nstatus: active", "beta entirely different wording here")
            seed(fx, "memory/fact/c.md", "type: fact\nstatus: active", "gamma the server is in Frankfurt with backups")
        }
        val report = find(ByFirstWord(), 0.85, notes)
        assertEquals(setOf("memory/fact/a.md", "memory/fact/b.md"), report.clusters.single().members.map { it.path }.toSet())
        assertEquals(0.9, report.clusters.single().similarity, 0.001)
        assertEquals(emptyList(), find(ByFirstWord(), 0.95, notes).clusters)
    }

    @Test
    fun `private text in a title or subject is not shown`() {
        val report = find(NoneEmbedder) { fx ->
            for (n in listOf("a", "b")) seed(
                fx, "memory/fact/$n.md",
                "type: fact\nstatus: active\ntitle: \"Plan <private>HIDDEN</private>\"\nsubject: \"db <private>HIDDEN</private>\"", "$a $n",
            )
        }
        assertEquals(listOf("Plan" to "db", "Plan" to "db"), report.clusters.single().members.map { it.title to it.subject })
    }

    @Test
    fun `private spans and empty notes make nothing close`() {
        val secret = "<private>one two three four five six seven eight nine ten</private>"
        val report = find(NoneEmbedder) { fx ->
            seed(fx, "memory/fact/a.md", "type: fact\nstatus: active", "Invoices on Mondays. $secret")
            seed(fx, "memory/fact/b.md", "type: fact\nstatus: active", "Printer toner. $secret")
            seed(fx, "memory/fact/c.md", "type: fact\nstatus: active", "Visible title $secret")
            seed(fx, "memory/fact/d.md", "type: fact\nstatus: active", "...")
            seed(fx, "memory/fact/e.md", "type: fact\nstatus: active", "!!!")
        }
        assertEquals(emptyList(), report.clusters)
    }

    @Test
    fun `a chain of neighbours is not one cluster`() {
        // x~y and y~z are close, x and z are not.
        val report = find(NoneEmbedder) { fx ->
            seed(fx, "memory/fact/x.md", "type: fact\nstatus: active", "one two three four")
            seed(fx, "memory/fact/y.md", "type: fact\nstatus: active", "two three four five")
            seed(fx, "memory/fact/z.md", "type: fact\nstatus: active", "three four five six")
            seed(fx, "memory/fact/w.md", "type: fact\nstatus: active", "four five six seven")
        }
        // The first member is close to every other one, so x and w can never share a cluster.
        for (c in report.clusters) {
            val paths = c.members.map { it.path }.toSet()
            assertTrue(!(paths.contains("memory/fact/x.md") && paths.contains("memory/fact/w.md")), "$paths")
        }
        assertEquals(1, report.clusters.count { it.members.size == 3 })
    }

    @Test
    fun `a contradiction counts in every link form, and only when it names a member`() {
        fun contradicts(value: String): Boolean = find(NoneEmbedder) { fx ->
            seed(fx, "memory/fact/a.md", "type: fact\nstatus: active", a)
            seed(fx, "memory/fact/b.md", "type: fact\nstatus: active\ncontradicts: $value", b)
            seed(fx, "x/c.md", "type: fact\nstatus: active", "Invoices are sent on Mondays by email.")
        }.clusters.single().contradiction
        for (v in listOf("\"[[memory/fact/a]]\"", "[[a]]", "a", "[x/c.md, a]")) assertTrue(contradicts(v), v)
        assertEquals(false, contradicts("c"))
    }
}
