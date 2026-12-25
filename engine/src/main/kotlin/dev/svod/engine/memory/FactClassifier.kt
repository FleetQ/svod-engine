package dev.svod.engine.memory

import dev.svod.engine.core.Revision
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.SearchFilters
import dev.svod.engine.index.SearchQuery
import org.apache.lucene.analysis.standard.StandardAnalyzer
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute
import org.apache.lucene.queryparser.classic.QueryParser

/**
 * How an incoming memory relates to what is already stored.
 *
 * [UNCERTAIN] is a first-class answer, not a failure: when the evidence does not settle the
 * question the memory is still persisted, flagged for review, rather than guessed into one of the
 * confident classes.
 */
enum class Classification { NEW, DUPLICATE, CONTRADICTION, UPDATE, UNCERTAIN }

/**
 * Optional LLM adjudicator for the ambiguous middle band — the only place a model is consulted.
 *
 * Implementations are free to return null (unreachable, unparseable, or genuinely unsure); the
 * classifier then reports [Classification.UNCERTAIN]. No adjudicator configured ⇒ every ambiguous
 * case is UNCERTAIN, so the engine is fully functional with no LLM at all.
 */
interface MemoryAdjudicator {
    fun adjudicate(incoming: String, candidate: String, type: String): Verdict?

    data class Verdict(val classification: Classification, val confidence: Double, val rationale: String)
}

/** A stored memory considered as a comparison target, read at a specific [revision]. */
data class MemoryCandidate(
    val path: String,
    val revision: Revision,
    val body: String,
    val subject: String?,
    /** The candidate's frontmatter `status` when it was read; null when unknown. */
    val status: String? = null,
)

/** A declined memory that an incoming one restates or nearly copies. */
data class DeclinedMatch(val candidate: MemoryCandidate, val score: Double, val rationale: String)

/**
 * A classification decision plus everything needed to apply it safely later.
 *
 * [guards] is the exact state the verdict was computed against (path → revision). The apply step
 * re-checks it on the write-actor, so a candidate that changed in the meantime invalidates the plan
 * instead of producing a decision based on stale evidence.
 */
data class ClassificationPlan(
    val classification: Classification,
    val related: MemoryCandidate?,
    val confidence: Double,
    val rationale: String,
    val guards: Map<String, Revision>,
    /** For a [Classification.NEW] memory whose subject no live memory of its type has: close memories under another one. */
    val similarSubjects: List<MemoryCandidate> = emptyList(),
)

/**
 * Classifies an incoming memory against what is already stored, per-subject.
 *
 * Deliberately ordered cheapest-and-most-certain first:
 *  1. **normalized-text equality** — an exact restatement is a [Classification.DUPLICATE] with no
 *     model of any kind;
 *  2. **token overlap** (Jaccard) — a deterministic lexical signal that works with no embedder,
 *     which is the engine's guaranteed baseline;
 *  3. **embedding cosine** — used only when the configured [dev.svod.engine.index.Embedder] is
 *     active, and only to place the pair in a band;
 *  4. **LLM adjudication** — consulted ONLY for the ambiguous middle band, and only if configured.
 *
 * Everything here is impure and potentially slow (Lucene, a remote embedding call, an LLM call), so
 * it runs OFF the write-actor. The plan it returns is applied inside the actor by the caller.
 *
 * Scope is per-subject fact consistency, NOT entity resolution: candidates are restricted to the
 * same memory `type`, and to the same `subject` when the incoming memory declares one. Two facts
 * about different subjects are never compared, and no attempt is made to decide that two differently
 * spelled subjects denote the same entity.
 *
 * Procedures ([PROCEDURE_TYPE]) are versioned by subject, not judged by similarity: a procedure
 * with a subject that is not an exact restatement is an [Classification.UPDATE] of the active
 * procedure for that subject found among the retrieved candidates (for a `provisional` incoming
 * version, a reviewed candidate is preferred over a pending one). That holds for a `provisional`
 * (unreviewed) version too: it names the version it would replace, and the caller defers the revoke
 * until a person approves it. A procedure without a subject takes the generic path above.
 */
class FactClassifier(
    private val engine: SvodEngine,
    private val index: IndexService,
    private val adjudicator: MemoryAdjudicator? = null,
    /** How many retrieved candidates to consider (top-k over the existing hybrid RRF path). */
    private val topK: Int = 5,
) {

    /**
     * [provisional] says the incoming memory will be stored unreviewed. An unreviewed procedure is still
     * an UPDATE of its subject's live version (SvodTools leaves that version active until a person
     * approves the new one); it only prefers a reviewed candidate over a pending one as that version.
     */
    suspend fun plan(
        content: String, type: String, subject: String?, targetPath: String, provisional: Boolean = false,
        outcome: String? = null, files: List<String> = emptyList(),
    ): ClassificationPlan {
        val (candidates, otherSubjects) = retrieve(content, type, subject, targetPath, outcome, files)
        val guards = candidates.associate { it.path to it.revision }
        if (candidates.isEmpty()) {
            return ClassificationPlan(
                Classification.NEW, null, 1.0, "no comparable memory of this type/subject", guards,
                similarSubjects(content, subject, otherSubjects)
                    .takeUnless { it.isNotEmpty() && subjectInUse(type, subject!!, targetPath) }.orEmpty(),
            )
        }

        // 1. Deterministic: an exact restatement (modulo whitespace/case/punctuation) is a duplicate.
        val incomingNorm = normalize(content)
        candidates.firstOrNull { normalize(it.body) == incomingNorm }?.let {
            return ClassificationPlan(Classification.DUPLICATE, it, 1.0, "normalized text is identical", guards)
        }

        // 2. Deterministic: token overlap. Available with every provider, including none at all.
        val incomingTokens = tokenize(content)
        val byOverlap = candidates.maxByOrNull { jaccard(incomingTokens, tokenize(it.body)) }!!
        val overlap = jaccard(incomingTokens, tokenize(byOverlap.body))

        // Procedures are versioned by subject: a new one for a subject replaces the active one.
        // An unreviewed version names a reviewed one when there is one, not another pending version.
        // An active write keeps picking by overlap among every live candidate, as before.
        if (type == PROCEDURE_TYPE && subject != null) {
            val replaced = if (!provisional) byOverlap else candidates.filter { it.status != "provisional" }
                .maxByOrNull { jaccard(incomingTokens, tokenize(it.body)) } ?: byOverlap
            return ClassificationPlan(
                Classification.UPDATE, replaced, 1.0,
                "procedure: a new version for subject '$subject' replaces the previous one", guards,
            )
        }

        // 3. Embedding cosine, when (and only when) the configured embedder actually produces vectors.
        val embedder = index.activeEmbedder()
        val cosine: Pair<MemoryCandidate, Double>? = if (embedder.isActive) {
            runCatching {
                val vectors = embedder.embedPassages(listOf(content) + candidates.map { it.body })
                val incomingVec = vectors.first()
                candidates.zip(vectors.drop(1))
                    .map { (c, v) -> c to cosine(incomingVec, v) }
                    .maxByOrNull { it.second }
            }.getOrNull()
        } else null

        if (cosine != null) {
            val (candidate, score) = cosine
            return when {
                score >= DUPLICATE_COSINE ->
                    ClassificationPlan(Classification.DUPLICATE, candidate, score, "embedding cosine %.3f ≥ %.2f".format(score, DUPLICATE_COSINE), guards)
                score >= AMBIGUOUS_COSINE ->
                    adjudicated(content, candidate, type, guards, "embedding cosine %.3f in the ambiguous band".format(score))
                else ->
                    ClassificationPlan(Classification.NEW, null, 1.0 - score, "embedding cosine %.3f < %.2f — unrelated".format(score, AMBIGUOUS_COSINE), guards)
            }
        }

        // 4. No vectors available: fall back to the lexical signal alone.
        return when {
            overlap >= DUPLICATE_OVERLAP ->
                ClassificationPlan(Classification.DUPLICATE, byOverlap, overlap, "token overlap %.2f ≥ %.2f (no embedder)".format(overlap, DUPLICATE_OVERLAP), guards)
            overlap >= AMBIGUOUS_OVERLAP ->
                adjudicated(content, byOverlap, type, guards, "token overlap %.2f in the ambiguous band (no embedder)".format(overlap))
            else ->
                ClassificationPlan(Classification.NEW, null, 1.0 - overlap, "token overlap %.2f < %.2f — unrelated".format(overlap, AMBIGUOUS_OVERLAP), guards)
        }
    }

    /**
     * A memory a person declined that [content] restates or nearly copies, else null. Stricter than [plan]'s
     * duplicate bands, so a correction still goes through: unless the normalized text is equal, a procedure never
     * matches, and other types need the same numbers and negations. An incoming [outcome] or [files] scopes the
     * check as in [retrieve]: the same text with the other outcome, or about other files, is another memory.
     * No LLM is consulted. [relatedPath] is the note the incoming memory replaces or relates to: when it is live, a
     * declined copy of its text was an extra copy, not a refusal of what it says, and does not count.
     */
    suspend fun findDeclined(
        content: String, type: String, subject: String?, outcome: String? = null, files: List<String> = emptyList(),
        relatedPath: String? = null,
    ): DeclinedMatch? {
        val declared = subject?.takeIf { it.isNotBlank() }
        val incomingNorm = normalize(content)
        val kept = relatedPath?.let { engine.read(it) }?.let { MarkdownChunker.parse(it.text) }
            ?.takeIf { it.status != "revoked" && it.status != "provisional" && it.supersededBy == null }
            ?.let { normalize(it.body) }
        // The query may be embedded or reranked by a remote provider, so private spans stay out of it.
        val visible = MarkdownChunker.stripPrivateSpans(content)
        val hits = index.search(
            SearchQuery(
                // Not the raw text: the index parses it as query syntax, where `NOT push` or `-force` excludes the very
                // note it restates. Capped, because a query with too many terms throws.
                text = queryTerms(visible),
                filters = SearchFilters(type = type, status = "revoked", includeAll = true),
                limit = DECLINED_HITS,
            ),
        ).hits
        val candidates = ArrayList<MemoryCandidate>()
        for (path in hits.map { it.path }.distinct()) {
            if (candidates.size >= DECLINED_LIMIT) break
            val file = engine.read(path) ?: continue
            // The index can lag a file that was just written; the file decides.
            val doc = MarkdownChunker.parse(file.text)
            if (!MemoryReview.isDeclined(doc) || doc.type != type || doc.private) continue
            if (kept != null && normalize(doc.body) == kept) continue
            val other = doc.frontmatter["subject"]?.toString()?.takeIf { it.isNotBlank() }
            if (declared != null && other != null && !other.equals(declared, ignoreCase = true)) continue
            if ((outcome != null || files.isNotEmpty()) &&
                (doc.frontmatter["outcome"]?.toString() != outcome || !doc.files.containsAll(files))
            ) continue
            candidates += MemoryCandidate(path, file.revision, doc.body.trim(), other, doc.status)
        }

        candidates.firstOrNull { normalize(it.body) == incomingNorm }?.let {
            return DeclinedMatch(it, 1.0, "normalized text is identical to a declined memory")
        }
        if (type == PROCEDURE_TYPE) return null

        val tokens = tokenize(content)
        val numbers = numbers(content)
        val negated = negations(content)
        val comparable = candidates
            .filter { numbers(it.body) == numbers && negations(it.body) == negated }
            .map { it to tokenize(it.body) }
        comparable.map { (c, other) -> c to jaccard(tokens, other) }.maxByOrNull { it.second }
            ?.takeIf { it.second >= DUPLICATE_OVERLAP }
            ?.let { (c, score) ->
                return DeclinedMatch(c, score, "token overlap %.2f ≥ %.2f with a declined memory".format(score, DUPLICATE_OVERLAP))
            }

        val embedder = index.activeEmbedder()
        // A text with a private span is compared by its words only: the span must not reach the embedder, and
        // without it two texts that differ only inside their spans would look the same.
        if (!embedder.isActive || visible != content) return null
        val embeddable = comparable.map { it.first }.filter { MarkdownChunker.stripPrivateSpans(it.body) == it.body }
        if (embeddable.isEmpty()) return null
        val (candidate, score) = runCatching {
            val vectors = embedder.embedPassages(listOf(content) + embeddable.map { it.body })
            embeddable.zip(vectors.drop(1))
                .map { (c, v) -> c to cosine(vectors.first(), v) }
                .maxByOrNull { it.second }
        }.getOrNull() ?: return null
        if (score < DUPLICATE_COSINE) return null
        return DeclinedMatch(candidate, score, "embedding cosine %.3f ≥ %.2f with a declined memory".format(score, DUPLICATE_COSINE))
    }

    /** The ambiguous band: ask the LLM if there is one, otherwise say so honestly. */
    private fun adjudicated(
        content: String,
        candidate: MemoryCandidate,
        type: String,
        guards: Map<String, Revision>,
        signal: String,
    ): ClassificationPlan {
        val verdict = adjudicator?.let { runCatching { it.adjudicate(content, candidate.body, type) }.getOrNull() }
            ?: return ClassificationPlan(
                Classification.UNCERTAIN, candidate, 0.0,
                "$signal; no LLM adjudicator available", guards,
            )
        // An adjudicator may itself decline to commit — that stays UNCERTAIN.
        return ClassificationPlan(verdict.classification, candidate, verdict.confidence, "$signal; ${verdict.rationale}", guards)
    }

    /**
     * Top-k comparable memories via the EXISTING hybrid path (BM25 + kNN + RRF) — no new index.
     *
     * `includeAll` is required: memory facts enter `provisional` and are hidden from normal recall,
     * yet they are exactly what an incoming fact must be checked against. Retired memories (revoked
     * or already superseded) are dropped — they cannot be contradicted. Subject scoping is applied
     * here, after retrieval, because `subject` is note frontmatter and is not an indexed field.
     * An incoming memory with an outcome or files is scoped the same way: a candidate must have the same
     * outcome and list all of those files.
     */
    private suspend fun retrieve(
        content: String, type: String, subject: String?, targetPath: String, outcome: String?, files: List<String>,
    ): Retrieved {
        val hits = index.search(
            SearchQuery(
                text = content,
                filters = SearchFilters(type = type, includeAll = true),
                limit = topK,
            ),
        ).hits
        val out = LinkedHashMap<String, MemoryCandidate>()
        val others = ArrayList<MemoryCandidate>()
        for (path in hits.map { it.path }.distinct()) {
            if (path == targetPath || out.size >= topK) continue
            val file = engine.read(path) ?: continue
            val parsed = MarkdownChunker.parse(file.text)
            if (parsed.status == "revoked" || parsed.supersededBy != null) continue
            val candidateSubject = parsed.frontmatter["subject"]?.toString()
            if (subject != null && !candidateSubject.equals(subject, ignoreCase = true)) {
                val shown = MemoryReview.subjectOf(parsed)
                if (shown != null && !parsed.private) {
                    others += MemoryCandidate(path, file.revision, MarkdownChunker.stripPrivateSpans(parsed.body).trim(), shown, parsed.status)
                }
                continue
            }
            if ((outcome != null || files.isNotEmpty()) &&
                (parsed.frontmatter["outcome"]?.toString() != outcome || !parsed.files.containsAll(files))
            ) continue
            out[path] = MemoryCandidate(path, file.revision, parsed.body.trim(), candidateSubject, parsed.status)
        }
        return Retrieved(out.values.toList(), others)
    }

    /** [otherSubjects]: left out of [candidates] for their subject alone. */
    private data class Retrieved(val candidates: List<MemoryCandidate>, val otherSubjects: List<MemoryCandidate>)

    /** Reads the memories of [type] one by one (`subject` is not indexed), so call it only before showing a hint. */
    private suspend fun subjectInUse(type: String, subject: String, targetPath: String): Boolean {
        val shown = MarkdownChunker.stripPrivateSpans(subject).trim()
        return index.enumerate(SearchFilters(type = type, includeAll = true), ENUMERATE_CAP).any { path ->
            if (path == targetPath) return@any false
            val doc = MarkdownChunker.parse(engine.read(path)?.text ?: return@any false)
            doc.status != "revoked" && doc.supersededBy == null &&
                MemoryReview.subjectOf(doc).equals(shown, ignoreCase = true)
        }
    }

    /**
     * One memory per subject among [others], in retrieval order, whose subject shares at least half of its
     * words with [subject] or whose text overlaps [content] in the ambiguous band. Only a hint for the
     * caller: whether two subjects are the same thing is never decided here (ADR-0018).
     */
    private fun similarSubjects(content: String, subject: String?, others: List<MemoryCandidate>): List<MemoryCandidate> {
        if (subject == null) return emptyList()
        val words = tokenize(subject)
        val text = tokenize(content)
        return others.filter { c ->
            val theirs = tokenize(c.subject!!)
            val shared = words.count { it in theirs }
            (shared > 0 && shared * 2 >= minOf(words.size, theirs.size)) || jaccard(text, tokenize(c.body)) >= AMBIGUOUS_OVERLAP
        }.distinctBy { it.subject!!.lowercase() }.take(MAX_SIMILAR_SUBJECTS)
    }

    companion object {
        private const val MAX_SIMILAR_SUBJECTS = 3
        private const val ENUMERATE_CAP = 10_000

        /** Ordered how-to steps; a new version for a subject replaces the previous one. */
        const val PROCEDURE_TYPE = "procedure"

        /** At or above this cosine, two memories are treated as the same statement. */
        const val DUPLICATE_COSINE = 0.97

        /** Below this cosine the memories are unrelated; between the two is the ambiguous band. */
        const val AMBIGUOUS_COSINE = 0.82

        /** Lexical equivalents of the cosine bands, used when no embedder is active. */
        const val DUPLICATE_OVERLAP = 0.90
        const val AMBIGUOUS_OVERLAP = 0.35

        /** How many declined memories [findDeclined] compares; its own search, so live notes cannot crowd them out. */
        private const val DECLINED_LIMIT = 20

        /** Search hits [findDeclined] looks through for them: superseded notes are `revoked` too, and a long note has several. */
        private const val DECLINED_HITS = 100

        /** Terms of the incoming text [findDeclined] searches with; two fields each, well under Lucene's 1024 clauses. */
        private const val DECLINED_QUERY_TERMS = 256

        /**
         * The first [DECLINED_QUERY_TERMS] terms of [text] as the index splits it, lowercased and escaped, so none is
         * read as query syntax. Not words between spaces: every Chinese character, for one, is a term of its own.
         */
        private fun queryTerms(text: String): String {
            val terms = ArrayList<String>()
            StandardAnalyzer().use { analyzer ->
                analyzer.tokenStream("text", text).use { stream ->
                    val term = stream.addAttribute(CharTermAttribute::class.java)
                    stream.reset()
                    while (terms.size < DECLINED_QUERY_TERMS && stream.incrementToken()) terms += QueryParser.escape(term.toString())
                }
            }
            return terms.joinToString(" ")
        }

        private val NEGATIONS = setOf(
            "no", "not", "never", "without", "none", "nothing", "neither", "nor",
            "не", "без", "няма", "нито", "никога",
        )

        /** `don't`, `can't`, … with a straight or a typographic apostrophe; [normalize] would split them. */
        private val CONTRACTED_NOT = Regex("(?<=\\p{L})n['’‘ʼ]t(?!\\p{L})")

        /** One-word spellings of a negated verb, counted as `not`. */
        private val NOT_FORMS = setOf(
            "cannot", "cant", "dont", "doesnt", "didnt", "wont", "isnt", "arent", "wasnt", "werent",
            "hasnt", "havent", "hadnt", "shouldnt", "couldnt", "wouldnt", "mustnt",
        )

        /** The words of [text] that hold a digit, in order: swapping two numbers is a correction too. */
        private fun numbers(text: String): List<String> = normalize(text).split(' ').filter { t -> t.any { it.isDigit() } }

        /** The negations in [text], repeats kept: `not A and B` and `not A and not B` differ, `don't` and `do not` do not. */
        private fun negations(text: String): List<String> =
            normalize(text.lowercase().replace(CONTRACTED_NOT, " not")).split(' ')
                .map { if (it in NOT_FORMS) "not" else it }
                .filter { it in NEGATIONS }.sorted()

        /** Case-folded, punctuation-stripped, whitespace-collapsed form used for exact-duplicate equality. */
        internal fun normalize(text: String): String =
            text.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

        internal fun tokenize(text: String): Set<String> =
            normalize(text).split(' ').filter { it.isNotEmpty() }.toSet()

        internal fun jaccard(a: Set<String>, b: Set<String>): Double {
            if (a.isEmpty() && b.isEmpty()) return 1.0
            val union = a.size + b.size - a.count { it in b }
            return if (union == 0) 0.0 else a.count { it in b }.toDouble() / union
        }

        internal fun cosine(a: FloatArray, b: FloatArray): Double {
            if (a.size != b.size || a.isEmpty()) return 0.0
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            for (i in a.indices) {
                dot += a[i].toDouble() * b[i]
                na += a[i].toDouble() * a[i]
                nb += b[i].toDouble() * b[i]
            }
            return if (na == 0.0 || nb == 0.0) 0.0 else dot / (Math.sqrt(na) * Math.sqrt(nb))
        }
    }
}
