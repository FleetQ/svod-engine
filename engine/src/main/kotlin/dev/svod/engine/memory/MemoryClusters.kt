package dev.svod.engine.memory

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.graph.LinkResolver
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.ParsedDoc
import dev.svod.engine.index.SearchFilters
import java.util.BitSet

/**
 * Groups of active memories that say nearly the same thing, for a person or an outside agent to
 * consolidate (`GET /api/v1/memory/clusters`). A report: it writes nothing and calls no model, it only
 * compares the vectors the index already holds, or word overlap where a note has none.
 *
 * Two memories are close when their type is the same and their similarity reaches the threshold. A
 * cluster is one memory and everything close to IT, not a chain of neighbours, so no member is
 * further from the first one than the threshold.
 */
object MemoryClusters {

    /** Cosine of the note vectors (word overlap needs [MIN_OVERLAP]). */
    const val DEFAULT_MIN_SIMILARITY = 0.85

    /** Word overlap that counts as close when a note has no vector; it is on another scale than cosine. */
    private const val MIN_OVERLAP = 0.5

    /** Pairs grow with the square of this; the newest memories win when a vault has more. */
    private const val SCAN_CAP = 2_000

    /** Upper bound on notes read per call. */
    private const val ENUMERATE_CAP = 10_000

    private const val MEMORY_PREFIX = "memory/"

    data class Member(val path: String, val title: String, val subject: String?)

    data class Cluster(val type: String, val similarity: Double, val contradiction: Boolean, val members: List<Member>)

    data class Report(val scanned: Int, val clusters: List<Cluster>)

    private class Note(val path: String, val doc: ParsedDoc, val vector: FloatArray?) {
        val tokens: Set<String> by lazy { FactClassifier.tokenize(MarkdownChunker.stripPrivateSpans(doc.body)) }
    }

    suspend fun find(engine: SvodEngine, index: IndexService, minSimilarity: Double = DEFAULT_MIN_SIMILARITY): Report {
        val now = System.currentTimeMillis() / 1000
        val notes = index.enumerate(SearchFilters(pathPrefix = MEMORY_PREFIX), ENUMERATE_CAP)
            .mapNotNull { path ->
                val doc = engine.read(path)?.let { MarkdownChunker.parse(it.text) } ?: return@mapNotNull null
                if (doc.type == null || doc.private || !MemoryReview.recallVisible(doc, now)) null else path to doc
            }
            .sortedWith(compareByDescending<Pair<String, ParsedDoc>> { it.second.created ?: 0L }.thenBy { it.first })
            .take(SCAN_CAP)
            .map { (path, doc) -> Note(path, doc, index.noteVector(path)) }

        val resolver = LinkResolver(engine.list().toSet())
        val clusters = notes.groupBy { it.doc.type!! }.flatMap { (type, group) -> clustersOf(type, group, minSimilarity, resolver) }
        return Report(
            notes.size,
            clusters.sortedWith(compareByDescending<Cluster> { it.members.size }.thenByDescending { it.similarity }.thenBy { it.members.first().path }),
        )
    }

    /** Greedy: the memory with the most close ones takes them all, then again among what is left. */
    private fun clustersOf(type: String, notes: List<Note>, min: Double, resolver: LinkResolver): List<Cluster> {
        // Bit sets, not maps: at a low threshold nearly every pair is close.
        val close = Array(notes.size) { BitSet(notes.size) }
        for (i in notes.indices) for (j in 0 until i) {
            if (similarity(notes[i], notes[j], min) == null) continue
            close[i].set(j)
            close[j].set(i)
        }
        val out = ArrayList<Cluster>()
        while (true) {
            val seed = notes.indices.maxByOrNull { close[it].cardinality() } ?: break
            if (close[seed].isEmpty) break
            val members = close[seed].stream().toArray().associateWith { similarity(notes[seed], notes[it], min)!! }
            val all = listOf(seed) + members.entries.sortedByDescending { it.value }.map { it.key }
            val taken = BitSet().apply { all.forEach(::set) }
            for (i in notes.indices) if (taken[i]) close[i].clear() else close[i].andNot(taken)
            val paths = all.map { notes[it].path }.toSet()
            out += Cluster(
                type,
                members.values.min(),
                all.any { i -> VaultLint.contradictsTargets(notes[i].doc).any { resolver.resolveRelation(it) in paths } },
                all.map { i -> notes[i].let { Member(it.path, MemoryReview.titleOf(it.path, it.doc), MemoryReview.subjectOf(it.doc)) } },
            )
        }
        return out
    }

    /** The pair's similarity when it is close, else null. */
    private fun similarity(a: Note, b: Note, min: Double): Double? {
        if (a.vector != null && b.vector != null && a.vector.size == b.vector.size) {
            // Note vectors are normalised, so the dot product is the cosine; rounding can put it just above 1.
            var dot = 0.0
            for (i in a.vector.indices) dot += a.vector[i] * b.vector[i]
            return dot.coerceAtMost(1.0).takeIf { it >= min }
        }
        if (a.tokens.isEmpty() || b.tokens.isEmpty()) return null
        return FactClassifier.jaccard(a.tokens, b.tokens).takeIf { it >= MIN_OVERLAP }
    }
}
