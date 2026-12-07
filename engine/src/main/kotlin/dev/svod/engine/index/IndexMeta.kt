package dev.svod.engine.index

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

/**
 * Versioned index metadata, persisted as JSON beside the Lucene index.
 *
 * Drives three reconciliation triggers:
 *  - [schemaVersion]/[embeddingModel]/[embeddingDim]/[passagePrefix] mismatch ⇒ full reindex (migration)
 *  - [headCommit] vs git HEAD divergence ⇒ incremental sync / self-heal
 *  - [analyzerVersion] other than [ANALYZER_VERSION] ⇒ one keyword-only rewrite of every file, reusing the
 *    stored vectors (never a wipe or a re-embed, so it is not part of [compatibleWith])
 */
@Serializable
data class IndexMeta(
    val schemaVersion: Int,
    val embeddingModel: String,
    val embeddingDim: Int,
    val headCommit: String? = null,
    /**
     * The prefix the indexed passages were embedded with. Part of the compatibility key because it
     * changes the vectors: an index built with "passage: " cannot be searched by queries embedded
     * without it, and that mismatch is silent — retrieval simply gets worse.
     *
     * Defaults to e5's "passage: " on purpose. Every index written before this field existed was
     * built by an embedder that hardcoded it, so the default states what those indexes actually
     * contain rather than what a fresh one would. That makes the migration precise: an e5 vault
     * keeps its vectors, and only a vault whose model does not want the prefix (bge-m3 via Ollama)
     * re-embeds.
     */
    val passagePrefix: String = ModelPrefixes.E5_PASSAGE,
    /**
     * Version of the keyword analyzer the text fields were written with. Defaults to 1 because every
     * index written before this field existed was built with StandardAnalyzer.
     */
    val analyzerVersion: Int = 1,
) {
    /**
     * True if the index is compatible (no reindex needed) with the active embedder. A [dim] of 0 is
     * a wildcard — a remote embedder whose dimension hasn't been probed yet resumes against its
     * existing index (same model) rather than forcing a wipe; the real dim is recorded after the
     * first successful embed.
     */
    fun compatibleWith(schemaVersion: Int, model: String, dim: Int, passagePrefix: String): Boolean =
        this.schemaVersion == schemaVersion && embeddingModel == model &&
            // Skip the prefix check ONLY for a genuinely vector-less index, so upgrading a
            // lexical-only vault does not re-index it for a difference its data cannot contain.
            //
            // The test is the MODEL, not the dimension. A stored dim of 0 does not mean "no
            // vectors": a remote embedder reports 0 until its first successful embed, so a fully
            // populated Ollama vault persists dim 0 on any boot that had nothing to embed. Reading
            // that as "no vectors" skipped the migration for two live vaults and then recorded a
            // prefix they were not built with — leaving passages prefixed, queries not, and no way
            // back, which is the exact silent mismatch this field exists to prevent.
            (embeddingModel == NoneEmbedder.model || this.passagePrefix == passagePrefix) &&
            (embeddingDim == dim || dim == 0 || embeddingDim == 0)

    companion object {
        const val SCHEMA_VERSION = 1

        /** 1 = StandardAnalyzer; 2 = [CjkAwareAnalyzer] (CJK character pairs). */
        const val ANALYZER_VERSION = 2
        private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

        fun load(file: Path): IndexMeta? =
            if (Files.isRegularFile(file)) json.decodeFromString(serializer(), Files.readString(file)) else null

        // Atomic (temp file + rename): the background embedder swap rewrites this file while API requests read
        // it (indexedDim), and a truncate-then-write let a reader see an empty file (JsonDecodingException).
        fun save(file: Path, meta: IndexMeta) {
            dev.svod.engine.core.AtomicFile.write(file, json.encodeToString(serializer(), meta).toByteArray(Charsets.UTF_8))
        }
    }
}
