package dev.svod.engine.index

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

/**
 * Versioned index metadata, persisted as JSON beside the Lucene index.
 *
 * Drives two reconciliation triggers:
 *  - [schemaVersion]/[embeddingModel]/[embeddingDim]/[passagePrefix] mismatch ⇒ full reindex (migration)
 *  - [headCommit] vs git HEAD divergence ⇒ incremental sync / self-heal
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
     * [PRIVACY_RULE] the index was last checked against. An unchanged file is never read again, so a
     * note that a newer rule calls private would stay searchable; an older value makes boot check
     * every indexed note once. Not part of [compatibleWith]: no vector becomes wrong.
     */
    val privacyRule: Int = 1,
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

        /** Raise when [MarkdownChunker.isPrivateNote] starts to hide notes it did not hide before. */
        const val PRIVACY_RULE = 3
        private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

        /** Null when [file] is missing or its content is not index metadata (see [isDamaged]). */
        fun load(file: Path): IndexMeta? {
            if (!Files.isRegularFile(file)) return null
            return try {
                json.decodeFromString(serializer(), String(Files.readAllBytes(file), Charsets.UTF_8))
            } catch (_: IllegalArgumentException) { // SerializationException included
                null
            }
        }

        /** The file is there but says nothing about which model and prefix built the vectors beside it. */
        fun isDamaged(file: Path): Boolean = Files.isRegularFile(file) && load(file) == null

        // Atomic (temp file + rename): the background embedder swap rewrites this file while API requests read
        // it (indexedDim), and a truncate-then-write let a reader see an empty file (JsonDecodingException).
        fun save(file: Path, meta: IndexMeta) {
            dev.svod.engine.core.AtomicFile.write(file, json.encodeToString(serializer(), meta).toByteArray(Charsets.UTF_8))
        }
    }
}
