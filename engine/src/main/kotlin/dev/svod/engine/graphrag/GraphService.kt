package dev.svod.engine.graphrag

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.takeWhole
import dev.svod.engine.graph.LinkIndex
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/** Runtime configuration for the graph sidecar, resolved from `SvodConfig.GraphSettings`. */
data class GraphConfig(
    val enabled: Boolean = false,
    val simEdgesPerNote: Int = 6,
    val simThreshold: Double = 0.75,
    val minCommunitySize: Int = 3,
    /** How many of the COARSEST levels get LLM summaries. Bounds the call count (see [summarise]). */
    val summariseTopLevels: Int = 1,
    val summaryInputChars: Int = 12_000,
    val rebuildOnStartup: Boolean = false,
    /**
     * Attach notes that appear after a build to the communities that already exist, on every index
     * sync. Off by default, like every other part of this feature. See [GraphService.attachPass].
     */
    val incremental: Boolean = false,
    /**
     * Minimum cosine for incremental attachment; null ⇒ reuse [simThreshold].
     *
     * A separate knob because the two thresholds answer different questions. [simThreshold] governs
     * whether an edge is created for CLUSTERING, where a high bar buys sharper communities and a weak
     * edge might not survive modularity optimisation anyway. Attachment is not clustering — the
     * partition already exists and the question is only "which of these is the closest home", which
     * is a classification bar, not a structure-forming one.
     *
     * Measured, which is why the knob exists: at the operator's tuned `simThreshold: 0.88` a real new
     * note (a dense `memory/policy` note) had NO neighbour above the bar and stayed off the map
     * entirely — the same 17% of notes the 0.88 build leaves uncovered. Its nearest neighbour was in
     * [0.70, 0.80), and at 0.70 it attached to a coarse theme that does describe it.
     */
    val attachThreshold: Double? = null,
    /**
     * Compose a coarse level's summary from its CHILD communities' summaries rather than from raw
     * note excerpts. See [GraphService.summarise].
     */
    val hierarchicalSummaries: Boolean = false,
    val summary: SummaryLlmConfig = SummaryLlmConfig(),
) {
    /** The bar attachment actually applies. */
    val effectiveAttachThreshold: Double get() = attachThreshold ?: simThreshold
}

/**
 * Owns the derived graph for one vault: background build, sidecar persistence, status, and the
 * LLM-free query surface.
 *
 * **Isolation is the design constraint.** Nothing here may make `search` or `context_pack` fail, slow
 * down, or change results (tests A2/A3/A5). The build runs on its own MIN_PRIORITY daemon thread —
 * mirroring `svod-index-boot` — reads the Lucene index but never writes it, and every public method
 * returns a value rather than throwing.
 */
class GraphService(
    dir: Path,
    private val engine: SvodEngine,
    private val index: IndexService,
    private val summaryLlm: SummaryLlm,
    private val config: GraphConfig,
    private val detector: CommunityDetector = LouvainDetector(),
) : AutoCloseable {

    private val store = GraphStore(dir)

    @Volatile private var state: GraphState = GraphState.NOT_BUILT
    @Volatile private var loaded: GraphStore.Loaded? = null
    @Volatile private var errorMessage: String? = null
    @Volatile private var progress: String? = null
    @Volatile private var buildThread: Thread? = null
    @Volatile private var cancelled = false

    // ---- incremental attachment (see [attachPass]) ----

    /**
     * Note vectors for the nodes of the loaded graph, kept for the kNN placement of new notes.
     *
     * Held in memory rather than persisted: at 1,024 dims a 3,096-note vault is ~12.7 MB of floats,
     * which is cheap to hold but would be ~38 MB of JSON to store and would force a sidecar layout
     * bump — and a layout bump invalidates the sidecar, costing the operator a ~15-minute rebuild for
     * a derived cache. A full build hands its vectors over for free; otherwise the first pass after a
     * restart reads them back from Lucene (no embedder call — `IndexService.noteVector`).
     */
    @Volatile private var noteVectors: Map<String, FloatArray>? = null
    @Volatile private var pendingCount: Int = 0
    @Volatile private var driftRatio: Double = 0.0
    private val passQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private val attachExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "svod-graph-attach").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    /** Loads any existing sidecar and, if configured, kicks off a background build. Never blocks. */
    fun start(): GraphService {
        if (!config.enabled) return this
        loaded = store.load()?.also { state = GraphState.READY }
        if (config.rebuildOnStartup && (loaded == null || isStale())) rebuild()
        // A vault almost always moved on while the engine was down, and nothing else would notice
        // until the next commit — without this the pane would report "0 new notes" next to a stale
        // badge for as long as the operator did not write anything.
        else if (loaded != null && isStale()) onIndexSynced()
        return this
    }

    /**
     * Called after the index catches up to a commit. Never blocks the caller: the indexer's own
     * thread invokes this, and it must not wait on a Lucene sweep.
     */
    fun onIndexSynced() {
        if (!config.enabled || !config.incremental) return
        // At most one pass queued behind the running one. Clearing the flag when the task STARTS (not
        // when it finishes) means a commit arriving mid-pass still schedules a follow-up, so no
        // change is missed; clearing it at the end would drop it.
        if (!passQueued.compareAndSet(false, true)) return
        runCatching {
            attachExec.submit {
                passQueued.set(false)
                runCatching { attachPass() }
                    .onFailure { System.err.println("graph attach failed: ${it.message}") }
            }
        }.onFailure { passQueued.set(false) } // executor shut down (close) — nothing to do
    }

    /** Starts a background rebuild. No-op when disabled or already building. */
    fun rebuild(): Boolean {
        if (!config.enabled) return false
        synchronized(this) {
            if (buildThread?.isAlive == true) return false
            cancelled = false
            state = GraphState.BUILDING
            errorMessage = null
            progress = "starting"
            buildThread = Thread({
                // The terminal state is assigned in exactly ONE place, structurally. runBuild has
                // several `if (cancelled) return` checkpoints; if any of them could skip the state
                // assignment the status would wedge at BUILDING for the life of the service — a
                // permanently spinning UI and a `rebuild()` that keeps refusing.
                val terminal = try {
                    if (runBuild()) GraphState.READY else settledState()
                } catch (t: Throwable) {
                    // Contained: a graph build failure must never surface as a broken engine (test A5).
                    errorMessage = t.message ?: t::class.simpleName
                    System.err.println("graph build failed: ${t.message}")
                    GraphState.ERROR
                }
                progress = null
                state = terminal
            }, "svod-graph-build").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
            buildThread?.start()
        }
        return true
    }

    /** What to report when a build ended without completing: whatever we can still serve. */
    private fun settledState(): GraphState =
        if (loaded != null) GraphState.READY else GraphState.NOT_BUILT

    /**
     * Cancels an in-flight build WITHOUT interrupting its thread.
     *
     * Separate from [close] so the cooperative-cancellation path (the `if (cancelled) return`
     * checkpoints) is reachable deterministically — interrupting instead raises through the catch,
     * which is a different path and would leave the early-return checkpoints untested.
     */
    internal fun cancelBuild() {
        cancelled = true
    }

    /** @return true when the build ran to completion; false when it was cancelled part-way. */
    private fun runBuild(): Boolean {
        // The index head, not `engine.head()`: the graph is a function of the INDEX (its paths and
        // its vectors), so that is the head staleness must be measured against. It is also a plain
        // file read, which keeps `status()` off the write actor and off any blocking call — see
        // [currentHead].
        val head = index.headCommitIndexed()
        val paths = index.embeddablePaths()

        progress = "link graph"
        val linkGraph = LinkIndex(engine.root).use { it.graph() }

        val built = NoteGraphBuilder(index, config.simEdgesPerNote, config.simThreshold)
            .build(linkGraph, paths, onProgress = { progress = it }, isCancelled = { cancelled })
        if (cancelled) return false

        progress = "communities"
        val partitions = detector.detect(built.graph)
        if (cancelled) return false

        val centroids = HashMap<String, FloatArray>()
        val levels = partitions.mapIndexed { levelIdx, partition ->
            CommunityLevel(
                level = levelIdx,
                communities = disambiguate(
                    partition.mapIndexed { i, members ->
                        val id = "L$levelIdx-$i"
                        centroid(members, built.vectors)?.let { centroids[id] = it }
                        Community(id = id, level = levelIdx, members = members, title = fallbackTitle(members))
                    },
                ),
            )
        }

        val summarised = summarise(levels)
        if (cancelled) return false

        val meta = GraphMeta(
            head = head,
            builtAt = System.currentTimeMillis(),
            noteCount = built.graph.nodes.size,
            edgeCount = built.graph.edges.size,
            linkEdgeCount = built.graph.linkEdgeCount,
            simEdgeCount = built.graph.simEdgeCount,
            vectorCoverage = built.vectorCoverage,
            summaryProvider = summaryLlm.provider,
            summarisedCount = summarised.sumOf { lvl -> lvl.communities.count { it.summary != null } },
        )
        store.save(meta, built.graph, summarised, centroids)
        loaded = GraphStore.Loaded(meta, built.graph, summarised, centroids)
        // A full build absorbs every note properly, so the incremental bookkeeping starts over:
        // `meta.attachedPaths` is empty by construction and nothing is outstanding.
        pendingCount = 0
        driftRatio = 0.0
        // The builder already pooled these; keeping them saves the next pass a Lucene sweep. Only
        // when the feature is on, so an operator who never enabled it pays no memory for it.
        noteVectors = if (config.incremental) built.vectors else null
        return true
    }

    /**
     * Attaches LLM summaries to the coarsest [GraphConfig.summariseTopLevels] levels only.
     *
     * This is what keeps the call count in the tens rather than the thousands: summarising every
     * community at every level of a 5-level hierarchy would be an order of magnitude more calls for
     * levels a user rarely opens. Finer levels keep their machine-derived titles.
     */
    private fun summarise(levels: List<CommunityLevel>): List<CommunityLevel> {
        if (!summaryLlm.isActive || levels.isEmpty()) return levels
        return if (config.hierarchicalSummaries) summariseHierarchical(levels) else summariseFlat(levels)
    }

    /**
     * Summarises every level from the finest upward, composing each coarse level from the level below.
     *
     * **The problem it solves, measured on the real vault.** The flat path summarises only the
     * coarsest level, where the median community holds 44 notes and the largest holds 320 — while the
     * prompt budget fits under ten. Every one of those 38 summaries was therefore written from a
     * sample, honestly disclosed but thin. One level down there are 258 communities with a median of
     * **7** members: small enough to summarise in full. So the flat path summarises exactly the level
     * where a summary is least trustworthy, and leaves unsummarised the level where it would be most
     * accurate.
     *
     * Here, level 0 is summarised from raw excerpts as before, and each coarser community is
     * summarised from its CHILDREN'S titles and summaries — a compressed representation of its whole
     * membership rather than eight raw notes out of 320.
     *
     * The cost is the reason this is off by default: 38 calls become ~354 on `personal`.
     * [GraphConfig.summariseTopLevels] does not apply — every level must be summarised, because a
     * coarse level with no summarised children has nothing to compose from.
     */
    private fun summariseHierarchical(levels: List<CommunityLevel>): List<CommunityLevel> {
        var done = 0
        val out = ArrayList<CommunityLevel>(levels.size)
        var previous: List<Community>? = null
        for (lvl in levels) {
            val communities = ArrayList<Community>(lvl.communities.size)
            for (c in lvl.communities) {
                if (cancelled || c.size < config.minCommunitySize) {
                    communities.add(c)
                    continue
                }
                progress = "summarising ${++done}"
                // Level 0 has no children; so does any level whose children all failed to resolve.
                // Both fall back to the raw-excerpt prompt — degrade, never fail.
                val built = previous?.let { childPrompt(c, it) } ?: buildPrompt(c)
                val raw = runCatching {
                    runBlocking { summaryLlm.summarise(built.prompt, systemPrompt(built.language)) }
                }
                    .onFailure { System.err.println("graph summary: provider threw: ${it.message}") }
                    .getOrNull()
                if (raw.isNullOrBlank()) {
                    communities.add(c)
                } else {
                    val (title, body) = parseSummary(raw)
                    communities.add(c.copy(title = title ?: c.title, summary = body, model = summaryLlm.model))
                }
            }
            out.add(lvl.copy(communities = communities))
            previous = communities
        }
        return out
    }

    /**
     * A prompt built from [c]'s child communities instead of from note text.
     *
     * A child is a community of the level below whose members are a subset of [c]'s. Louvain levels
     * are nested by construction, but this does not assume it — a community that is not fully
     * contained is skipped rather than mis-attributed. Returns null when nothing resolves, so the
     * caller can fall back to the raw path.
     *
     * Reads no note content at all, which is both cheaper and a stronger privacy position than the
     * raw path: the only text that reaches the model is text the model itself produced one level down.
     */
    private fun childPrompt(c: Community, candidates: List<Community>): BuiltPrompt? {
        val members = c.members.toHashSet()
        val children = candidates.filter { it.members.isNotEmpty() && members.containsAll(it.members) }
        if (children.isEmpty()) return null

        val body = StringBuilder()
        var included = 0
        for (child in children.sortedByDescending { it.size }) {
            if (body.length >= config.summaryInputChars) break
            body.append("--- ").append(child.title).append(" (").append(child.size).append(" бележки)\n")
            child.summary?.let { body.append(it.takeWhole(PER_CHILD_CHARS)).append('\n') }
            body.append('\n')
            included++
        }
        if (included == 0) return null

        val covered = children.take(included).sumOf { it.size }
        val header = StringBuilder()
            .append("Група от ${c.size} бележки, разделена на ${children.size} подгрупи.\n\n")
            .append("=== НАЧАЛО НА ПОДГРУПИТЕ ===\n")
        val footer = StringBuilder("=== КРАЙ НА ПОДГРУПИТЕ ===\n\n")
        // Only when the budget actually cut children off. The flat path must disclose a sample every
        // time it truncates; here the whole point is that it usually does not have to, and a footer
        // claiming otherwise would be a fabrication in the opposite direction.
        if (included < children.size) {
            footer.append(
                "Видя $included от общо ${children.size} подгрупи ($covered от ${c.size} бележки). " +
                    "Обобщи какво личи от тях и не твърди, че описваш всички.\n",
            )
        }
        val language = dominantLanguage(body)
        footer.append(
            "Горното са ОБОБЩЕНИЯ на подгрупи, които трябва да обобщиш на по-високо ниво. Не ги " +
                "преразказвай едно по едно и не продължавай текста им.\n" +
                "Отговори с точно два реда и нищо друго, без форматиране, без звездички:\n" +
                "TITLE: <кратко заглавие до 6 думи>\n" +
                "SUMMARY: <2-4 изречения какво обединява тези подгрупи>\n" +
                language.instruction + " Не измисляй факти.",
        )
        return BuiltPrompt(header.toString() + body + footer, language)
    }

    /** The original path: summarise the coarsest levels only, each from raw member excerpts. */
    private fun summariseFlat(levels: List<CommunityLevel>): List<CommunityLevel> {
        val firstSummarised = (levels.size - config.summariseTopLevels).coerceAtLeast(0)
        var done = 0
        val out = ArrayList<CommunityLevel>(levels.size)
        for (lvl in levels) {
            if (lvl.level < firstSummarised) {
                out.add(lvl)
                continue
            }
            val communities = ArrayList<Community>(lvl.communities.size)
            for (c in lvl.communities) {
                if (cancelled || c.size < config.minCommunitySize) {
                    communities.add(c)
                    continue
                }
                progress = "summarising ${++done}"
                // [SummaryLlm] documents that summarise must not throw, but it is a pluggable
                // interface — trusting that would let one bad implementation fail a whole build for
                // an optional embellishment. Contain it here (test D5).
                // buildPrompt returns the language it decided, so the system clause carries the SAME
                // decision. Re-deriving it from the assembled prompt would read this file's own
                // Cyrillic instruction text as content and classify everything as Bulgarian.
                val built = buildPrompt(c)
                val raw = runCatching {
                    runBlocking { summaryLlm.summarise(built.prompt, systemPrompt(built.language)) }
                }
                    .onFailure { System.err.println("graph summary: provider threw: ${it.message}") }
                    .getOrNull()
                if (raw.isNullOrBlank()) {
                    communities.add(c)
                } else {
                    val (title, body) = parseSummary(raw)
                    communities.add(c.copy(title = title ?: c.title, summary = body, model = summaryLlm.model))
                }
            }
            out.add(lvl.copy(communities = communities))
        }
        return out
    }

    /**
     * Builds the summary prompt from member notes.
     *
     * **Binding privacy constraint:** content is read through [MarkdownChunker.stripPrivateSpans],
     * exactly as `context_pack` does, and only for paths that are in the index — a `private: true`
     * note is never indexed, so it can never become a graph node and can never reach a model
     * (test D2). Input is capped so a large community cannot overrun the model's context (test D4).
     */
    /** A prompt plus the language decision that produced it, so both travel together. */
    internal data class BuiltPrompt(val prompt: String, val language: SummaryLanguage)

    private fun buildPrompt(c: Community): BuiltPrompt {
        val sb = StringBuilder()
        val header = StringBuilder()
        val body = StringBuilder()
        val budget = config.summaryInputChars

        var included = 0
        for (p in c.members) {
            if (body.length >= budget) break
            val text = runCatching {
                runBlocking { engine.read(p) }?.text?.let(MarkdownChunker::stripPrivateSpans)
            }.getOrNull() ?: continue
            val remaining = (budget - body.length).coerceAtLeast(0)
            if (remaining < 80) break
            body.append("--- ").append(p).append('\n')
            body.append(text.takeWhole(remaining.coerceAtMost(PER_NOTE_CHARS))).append("\n\n")
            included++
        }

        header.append("Групa от ${c.size} бележки. Пътища: ")
            .append(c.members.take(PATH_LIST_CAP).joinToString(", "))
            .append(if (c.size > PATH_LIST_CAP) ", …\n\n" else "\n\n")
            .append("=== НАЧАЛО НА ИЗВАДКАТА ===\n")

        val footer = StringBuilder("=== КРАЙ НА ИЗВАДКАТА ===\n\n")
        // Real communities reach hundreds of notes while the prompt budget fits under ten, so the
        // model MUST be told it is seeing a sample. Without this it confidently describes 588 notes
        // from 8 — a fabrication the operator has no way to detect.
        if (included < c.size) {
            footer.append(
                "Видя само $included от общо ${c.size} бележки. Обобщи какво личи от извадката и не " +
                    "твърди, че описваш всички.\n",
            )
        }
        // The instruction goes AFTER the excerpts, not before them. Measured on the real vault with
        // qwen2.5:7b: with the instruction first, 6 of 21 communities came back as a verbatim
        // continuation of the pasted documents — 12k characters of source text drowned a leading
        // instruction and the model simply kept writing the document. Recency fixes that.
        val language = dominantLanguage(body)
        footer.append(
            "Горното са ИЗВАДКИ, които трябва да обобщиш. Не ги преразказвай дословно и не " +
                "продължавай текста им.\n" +
                "Отговори с точно два реда и нищо друго, без форматиране, без звездички:\n" +
                "TITLE: <кратко заглавие до 6 думи>\n" +
                "SUMMARY: <2-4 изречения какво обединява тези бележки>\n" +
                language.instruction + " Не измисляй факти.",
        )

        sb.append(header).append(body).append(footer)
        return BuiltPrompt(sb.toString(), language)
    }

    /**
     * The language the answer must be written in, decided HERE rather than by the model.
     *
     * "Write in the language predominant in the notes" asks a 7B model to make a judgement it does
     * not make reliably: with that instruction, `qwen2.5:7b` (a Chinese-origin model) answered in
     * Chinese for **8 of 21** real communities whose notes contain no Chinese at all. Counting the
     * scripts ourselves and issuing one unambiguous instruction removes the judgement entirely.
     */
    internal fun dominantLanguage(text: CharSequence): SummaryLanguage {
        var cyrillic = 0
        var latin = 0
        for (ch in text) {
            when {
                ch in 'Ѐ'..'ӿ' -> cyrillic++
                ch in 'a'..'z' || ch in 'A'..'Z' -> latin++
            }
        }
        return if (cyrillic > latin) SummaryLanguage.BULGARIAN else SummaryLanguage.ENGLISH
    }

    /** System instruction, kept out of the prompt so it cannot be mistaken for input. */
    private fun systemPrompt(language: SummaryLanguage): String =
        "You summarise groups of notes. Always answer with exactly two lines, 'TITLE: ...' and " +
            "'SUMMARY: ...'. Never copy or continue the supplied text. ${language.systemClause}"

    /**
     * Parses the `TITLE:` / `SUMMARY:` shape, tolerating a model that decorates it.
     *
     * The first version anchored on `^\s*TITLE:` and missed every response that came back as
     * `**TITLE: …**`, which qwen2.5:7b produced for 2 of 21 real communities — the label then leaked
     * into the summary text and the title silently fell back to a folder name. Markdown emphasis,
     * list bullets and quote markers are all stripped before matching, and the trailing emphasis is
     * removed from the captured value.
     */
    private fun parseSummary(raw: String): Pair<String?, String> {
        val title = LABEL_TITLE.find(raw)?.groupValues?.get(1)?.let(::cleanLabelValue)?.takeIf { it.isNotEmpty() }
        val body = LABEL_SUMMARY.find(raw)?.groupValues?.get(1)?.let(::cleanLabelValue)?.takeIf { it.isNotEmpty() }
        return title to (body ?: raw.trim())
    }

    /** Strips the markdown decoration a model wraps around a labelled value. */
    private fun cleanLabelValue(v: String): String =
        v.trim().trim('*', '_', '`', '"', '\'', ' ').trim()

    /**
     * Machine label used when there is no summary: the most specific directory prefix that still
     * covers at least half the members.
     *
     * The naive version (immediate parent, else the first member's basename) produced labels like
     * "SKILL" and "b42bbb8d6b01" on the real vault — the first member's filename, which says nothing
     * about the other 587. Scoring by depth × coverage instead yields "ai-prompts/03-custom-skills",
     * which is an actual description of the group.
     */
    private fun fallbackTitle(members: List<String>): String {
        val counts = HashMap<String, Int>()
        for (m in members) {
            val parts = m.split('/').dropLast(1)
            var prefix = ""
            for (p in parts) {
                prefix = if (prefix.isEmpty()) p else "$prefix/$p"
                counts.merge(prefix, 1, Int::plus)
            }
        }
        val half = (members.size + 1) / 2
        val best = counts.entries
            .filter { it.value >= half }
            // Deepest wins; ties by coverage, then lexicographically so the label is deterministic.
            .maxWithOrNull(
                compareBy<Map.Entry<String, Int>> { it.key.count { c -> c == '/' } }
                    .thenBy { it.value }
                    .thenByDescending { it.key },
            )
        if (best != null) return best.key
        // Nothing shared by half the members: name it after the biggest single folder present.
        val topDir = members.mapNotNull { it.substringBeforeLast('/', "").takeIf { d -> d.isNotEmpty() } }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        return topDir ?: members.first().substringAfterLast('/').removeSuffix(".md")
    }

    /**
     * Makes labels unique within a level.
     *
     * On the real vault, four separate communities all fell back to "projects" — a list of identical
     * rows the operator cannot choose between. Since the default config has NO summary provider, this
     * is the DEFAULT rendering, not an edge case, so the fallback has to be usable on its own.
     * Colliding titles are extended by the most common next path segment, then by size rank if that
     * still is not enough.
     */
    private fun disambiguate(communities: List<Community>): List<Community> {
        val byTitle = communities.groupBy { it.title }
        if (byTitle.values.all { it.size == 1 }) return communities

        // Pass 1: extend a colliding label with its own most common next path segments.
        val extended = communities.map { c ->
            if (byTitle.getValue(c.title).size == 1) return@map c
            val depth = c.title.count { it == '/' } + 1
            val segments = c.members
                .mapNotNull { it.split('/').getOrNull(depth)?.removeSuffix(".md") }
                .groupingBy { it }.eachCount()
                .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .take(2).map { it.key }
            if (segments.isEmpty()) c else c.copy(title = "${c.title}/${segments.joinToString(", ")}…")
        }

        // Pass 2: two communities can still share their top segments (seen on the real vault — two
        // groups both dominated by `projects/skb2`). The id is unique and deterministic, so it is the
        // safe last resort; a duplicated row in the UI would be worse than an opaque suffix.
        val byExtended = extended.groupBy { it.title }
        return extended.map { c -> if (byExtended.getValue(c.title).size == 1) c else c.copy(title = "${c.title} (${c.id})") }
    }

    private fun centroid(members: List<String>, vectors: Map<String, FloatArray>): FloatArray? {
        val vs = members.mapNotNull { vectors[it] }
        if (vs.isEmpty()) return null
        val dim = vs.first().size
        val sum = DoubleArray(dim)
        for (v in vs) if (v.size == dim) for (i in 0 until dim) sum[i] += v[i]
        var norm = 0.0
        for (x in sum) norm += x * x
        norm = kotlin.math.sqrt(norm)
        if (norm == 0.0) return null
        return FloatArray(dim) { (sum[it] / norm).toFloat() }
    }

    // ---- incremental attachment ----

    /** What one pass did. Returned for tests; production reads the counters through [status]. */
    internal data class AttachResult(val attached: Int, val pending: Int, val skipped: Boolean = false)

    /**
     * Folds notes that appeared after the last full build into the communities that already exist.
     *
     * **The whole point is what it does NOT do:** no LLM call, no re-run of Louvain, no re-embedding,
     * no summary regeneration, and no write to the Lucene index or the vault. A new note takes its
     * stored vector, finds its nearest already-placed neighbours, and joins whichever community
     * dominates among them — at every level, because each level is a partition of the corpus and a
     * note missing from level 0 is still missing from the map.
     *
     * **Accepted drift** (`design-graphrag.md` §8): neighbour attachment does not recompute the
     * partition, so after enough new notes the structure diverges from what a full Louvain would
     * produce. That is why this and the periodic full rebuild belong together — this keeps notes
     * reachable between builds; the build restores the truth. It is a stated trade, not a defect.
     */
    internal fun attachPass(): AttachResult {
        val snapshot = loaded ?: return AttachResult(0, 0, skipped = true)
        // A full build is authoritative and is about to replace everything here; racing it would only
        // write a partition that is thrown away moments later.
        if (buildThread?.isAlive == true) return AttachResult(0, 0, skipped = true)

        val known = HashSet<String>(snapshot.graph.nodes.size + snapshot.meta.attachedPaths.size)
        known.addAll(snapshot.graph.nodes)
        known.addAll(snapshot.meta.attachedPaths)
        // Skipped types (`embedder.skipTypes`) never get a vector, so they would sit in `fresh` as pending forever.
        val fresh = index.embeddablePaths().asSequence().filter { it !in known }.sorted().toList()
        if (fresh.isEmpty()) {
            pendingCount = 0
            // Nothing new, but the notes attached earlier may have drifted — that is precisely the
            // steady state this measure exists for, so it must not be skipped just because the pass
            // has no work.
            if (snapshot.meta.attachedPaths.isNotEmpty()) {
                driftRatio = measureDrift(snapshot.meta.attachedPaths, noteVectorsFor(snapshot), snapshot.levels)
            }
            return AttachResult(0, 0)
        }

        val vectors = noteVectorsFor(snapshot)
        // memberOf per level: which community currently holds each placed note.
        val memberOf = snapshot.levels.map { lvl ->
            val m = HashMap<String, String>(lvl.communities.sumOf { it.members.size })
            for (c in lvl.communities) for (p in c.members) m[p] = c.id
            m
        }

        val additions = HashMap<String, MutableList<String>>() // community id -> new members
        val attachedNow = ArrayList<String>()
        val freshVectors = HashMap<String, FloatArray>()
        var pending = 0
        // Bounded so one pass cannot monopolise the thread after a bulk import; the remainder is
        // reported as pending and picked up by the next pass, never silently dropped.
        val batch = fresh.take(MAX_ATTACH_PER_PASS)
        for (path in batch) {
            if (cancelled) break
            val v = index.noteVector(path)
            // No vector yet (embedding backlog, or a BM25-only vault) ⇒ nothing to place it by.
            if (v == null) { pending++; continue }
            val neighbours =
                Attachment.nearest(v, vectors, config.simEdgesPerNote, config.effectiveAttachThreshold)
            val placed = memberOf.mapIndexedNotNull { lvl, m ->
                Attachment.dominantCommunity(neighbours, m)?.let { lvl to it }
            }
            if (placed.isEmpty()) { pending++; continue }
            for ((_, id) in placed) additions.getOrPut(id) { ArrayList() }.add(path)
            attachedNow.add(path)
            freshVectors[path] = v
        }
        pending += fresh.size - batch.size

        if (attachedNow.isEmpty()) {
            pendingCount = pending
            if (snapshot.meta.attachedPaths.isNotEmpty()) {
                driftRatio = measureDrift(snapshot.meta.attachedPaths, vectors, snapshot.levels)
            }
            return AttachResult(0, pending)
        }

        val levels = snapshot.levels.map { lvl ->
            lvl.copy(
                communities = lvl.communities.map { c ->
                    val add = additions[c.id] ?: return@map c
                    // Re-check membership: the crash window in saveIncremental (communities written,
                    // meta not) can leave a path present here but absent from attachedPaths, and a
                    // duplicated member would inflate size and show the note twice.
                    val incoming = add.filter { it !in c.members }
                    if (incoming.isEmpty()) c
                    else c.copy(
                        members = (c.members + incoming).sorted(),
                        addedSinceSummary = c.addedSinceSummary + incoming.size,
                    )
                },
            )
        }
        val meta = snapshot.meta.copy(attachedPaths = snapshot.meta.attachedPaths + attachedNow)

        synchronized(this) {
            // Only commit against the snapshot this pass read. A full build that finished meanwhile
            // has already absorbed these notes properly, and overwriting it would resurrect the old
            // partition.
            if (loaded !== snapshot) return AttachResult(0, pending, skipped = true)
            runCatching { store.saveIncremental(meta, levels) }
                .onFailure { System.err.println("graph attach: sidecar write failed: ${it.message}") }
            loaded = GraphStore.Loaded(meta, snapshot.graph, levels, snapshot.centroids)
            // New notes become candidates for the next arrival's neighbours, as they would have been
            // in a full build.
            noteVectors = vectors + freshVectors
            pendingCount = pending
            // Measured against the levels this pass just wrote and the NEW attachedPaths, so the
            // notes placed a moment ago are inside the sample rather than structurally excluded from
            // it — and written inside the lock, or a rebuild finishing in this window would reset it
            // to 0.0 and then be overwritten by a figure computed from the partition it replaced.
            driftRatio = measureDrift(meta.attachedPaths, vectors + freshVectors, levels)
        }
        return AttachResult(attachedNow.size, pending)
    }

    /**
     * How many attached notes would no longer be placed where they sit.
     *
     * Re-runs the placement vote for a bounded sample of already-attached notes against the FINEST
     * level — the level where a wrong home is actually visible, since coarse communities absorb
     * almost anything — and returns the fraction that now name a different community.
     *
     * **Bounded on purpose, and the bound is not silent:** at most [DRIFT_SAMPLE] notes are checked,
     * taken evenly across attachment history rather than from the end, so the figure covers old and
     * new attachments alike. Checking every attached note would be O(attached × corpus) dot products
     * on a path that runs after every commit.
     *
     * **What it cannot see.** A note whose neighbourhood has thinned out until nothing clears the
     * threshold produces no vote at all; it is counted as neither checked nor drifted, so a corpus
     * drifting by *losing* cohesion reads as 0.0. That is a second reason the field is a proxy — the
     * first being that it compares votes, not partitions (see [GraphStatus.driftRatio]).
     */
    private fun measureDrift(
        attached: List<String>,
        vectors: Map<String, FloatArray>,
        levels: List<CommunityLevel>,
    ): Double {
        val finest = levels.firstOrNull() ?: return 0.0
        if (attached.isEmpty()) return 0.0
        val memberOf = HashMap<String, String>(finest.communities.sumOf { it.members.size })
        for (c in finest.communities) for (p in c.members) memberOf[p] = c.id

        val step = ((attached.size + DRIFT_SAMPLE - 1) / DRIFT_SAMPLE).coerceAtLeast(1)
        var checked = 0
        var drifted = 0
        for ((i, path) in attached.withIndex()) {
            if (i % step != 0) continue
            if (checked >= DRIFT_SAMPLE || cancelled) break
            val home = memberOf[path] ?: continue
            // The note's OWN vector is re-read from the index rather than taken from the cache: an
            // edited note keeps its cached vector (only newly attached notes refresh it), and a note
            // whose content moved to another topic is exactly the drift this is meant to catch. The
            // candidate set stays cached — that is the documented approximation.
            val v = index.noteVector(path) ?: vectors[path] ?: continue
            val neighbours = Attachment.nearest(
                v, vectors, config.simEdgesPerNote, config.effectiveAttachThreshold, exclude = path,
            )
            val now = Attachment.dominantCommunity(neighbours, memberOf) ?: continue
            checked++
            if (now != home) drifted++
        }
        return if (checked == 0) 0.0 else drifted.toDouble() / checked
    }

    /**
     * Note vectors for the placed nodes, materialised at most once per loaded graph.
     *
     * Reads stored chunk vectors back out of Lucene and mean-pools them — the same zero-embedder-call
     * path the full build uses. Measured cost is a few seconds for ~3k notes, which is why it happens
     * on the attach thread and only when there is actually something to place.
     */
    private fun noteVectorsFor(snapshot: GraphStore.Loaded): Map<String, FloatArray> {
        noteVectors?.let { return it }
        val out = HashMap<String, FloatArray>(snapshot.graph.nodes.size)
        for (p in snapshot.graph.nodes) {
            if (cancelled) break
            index.noteVector(p)?.let { out[p] = it }
        }
        for (p in snapshot.meta.attachedPaths) index.noteVector(p)?.let { out[p] = it }
        noteVectors = out
        return out
    }

    // ---- query surface (NO LLM — guarded by test D1) ----

    /**
     * Communities at [level] (default coarsest). With a [query], ranked by cosine between the query
     * embedding and each community centroid; without one, deterministic by size then id.
     *
     * Returns evidence, never a synthesised answer — the caller does the reasoning. That is what keeps
     * query time free of any model call beyond the embedding the search path already makes.
     */
    fun communities(query: String? = null, level: Int? = null, limit: Int = 20): List<Community> {
        val snapshot = loaded ?: return emptyList()
        if (snapshot.levels.isEmpty()) return emptyList()
        val idx = (level ?: snapshot.levels.lastIndex).coerceIn(0, snapshot.levels.lastIndex)
        val all = snapshot.levels[idx].communities

        if (query.isNullOrBlank()) return all.take(limit)

        val embedder = index.activeEmbedder()
        if (!embedder.isActive) return all.take(limit)
        val qv = runCatching { embedder.embedQuery(query) }.getOrNull() ?: return all.take(limit)

        return all.mapNotNull { c ->
            val centroid = snapshot.centroids[c.id] ?: return@mapNotNull null
            if (centroid.size != qv.size) return@mapNotNull null
            var dot = 0.0
            for (i in qv.indices) dot += qv[i] * centroid[i]
            c to dot
        }.sortedByDescending { it.second }.take(limit).map { it.first }
    }

    /** Members of one community, for the UI's "open a note from this theme" path. */
    fun community(id: String): Community? =
        loaded?.levels?.firstNotNullOfOrNull { lvl -> lvl.communities.firstOrNull { it.id == id } }

    /**
     * The head to compare against. Deliberately [IndexService.headCommitIndexed] rather than
     * `engine.head()`: the latter is a suspend call onto the write actor, and [status] is invoked
     * from App API request handlers — wrapping it in `runBlocking` would be the only blocking call
     * this feature puts on the request path, which is exactly what this sprint promised not to do.
     */
    private fun currentHead(): String? = runCatching { index.headCommitIndexed() }.getOrNull()

    fun status(): GraphStatus {
        val snapshot = loaded
        val currentHead = currentHead()
        return GraphStatus(
            state = state.name,
            enabled = config.enabled,
            head = snapshot?.meta?.head,
            currentHead = currentHead,
            stale = snapshot != null && currentHead != null && snapshot.meta.head != currentHead,
            builtAt = snapshot?.meta?.builtAt,
            noteCount = snapshot?.meta?.noteCount ?: 0,
            edgeCount = snapshot?.meta?.edgeCount ?: 0,
            linkEdgeCount = snapshot?.meta?.linkEdgeCount ?: 0,
            simEdgeCount = snapshot?.meta?.simEdgeCount ?: 0,
            communityCount = snapshot?.levels?.sumOf { it.communities.size } ?: 0,
            levelCount = snapshot?.levels?.size ?: 0,
            vectorCoverage = snapshot?.meta?.vectorCoverage ?: 0.0,
            summaryProvider = summaryLlm.provider,
            summarisedCount = snapshot?.meta?.summarisedCount ?: 0,
            incremental = config.incremental,
            attachedCount = snapshot?.meta?.attachedPaths?.size ?: 0,
            // Read from the last pass, never computed here: the only way to count unplaced notes is
            // to enumerate every indexed path, and `status()` is served from App API request handlers
            // — the one place this feature promised never to put a Lucene sweep.
            pendingCount = pendingCount,
            driftRatio = driftRatio,
            error = errorMessage,
            progress = progress,
        )
    }

    private fun isStale(): Boolean {
        val snapshot = loaded ?: return true
        val current = currentHead() ?: return false
        return snapshot.meta.head != current
    }

    override fun close() {
        cancelled = true
        buildThread?.interrupt()
        attachExec.shutdownNow()
    }

    private companion object {
        /**
         * Notes placed in one pass. A bulk import (a first sync, a restored vault) can add thousands
         * at once; the rest are reported as pending and taken by the following pass rather than
         * holding the thread — and at that scale a full rebuild is the right answer anyway, which is
         * what the pane's count now tells the operator.
         */
        const val MAX_ATTACH_PER_PASS = 500

        /**
         * Attached notes re-checked per pass for [measureDrift]. Sampled evenly across attachment
         * history, so the ratio is an estimate over the whole set rather than a reading of the tail.
         */
        const val DRIFT_SAMPLE = 50

        /** Per-note excerpt cap, so one long note cannot consume a whole community's prompt budget. */
        const val PER_NOTE_CHARS = 1_500

        /**
         * How many member paths are listed verbatim in the prompt. Paths are cheap and carry real
         * signal about a group's shape, so a large community still gets a usable outline even when
         * only a handful of bodies fit.
         */
        const val PATH_LIST_CAP = 60

        /** Per-child summary cap in the hierarchical prompt, so one verbose child cannot fill it. */
        const val PER_CHILD_CHARS = 600

        /**
         * Label matchers. `[^\p{L}\p{N}]{0,4}` absorbs the `**`, `- `, `> ` and `#` a model puts in
         * front of a label; without it a bolded `**TITLE:` never matches at all.
         */
        val LABEL_TITLE = Regex("(?im)^[^\\p{L}\\p{N}]{0,4}TITLE\\s*:\\s*(.+)$")
        val LABEL_SUMMARY = Regex("(?ims)^[^\\p{L}\\p{N}]{0,4}SUMMARY\\s*:\\s*(.+)$")
    }
}
