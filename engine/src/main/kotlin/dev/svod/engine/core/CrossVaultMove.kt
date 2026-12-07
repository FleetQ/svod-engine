package dev.svod.engine.core

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Move a note from one vault ([source]) into another ([target]).
 *
 * This is TWO commits in two git repositories, not one atomic step: first the note is written to
 * [to] in the target vault (refused when a note already exists there), then [SvodEngine.moveOut]
 * soft-deletes [from] into the source vault's `.trash/` (checked against [expectedRevision]) and
 * rewrites the source vault's links to `[[targetVaultId:to]]` in one commit. If the source step
 * fails, the new target copy is soft-deleted again. No step ever hard-deletes, so nothing is lost:
 * at worst a copy sits in a `.trash/` folder, restorable through [SvodEngine.restore].
 *
 * Only a `.md` source that is valid UTF-8 is moved as text ([content], which a caller may have
 * marked provisional; secret-scanned like any write; null = the source's own text as checked here).
 * Anything else (attachments, non-UTF-8 bytes) is copied byte for byte from the source and [content]
 * is ignored, so a binary is never mangled.
 */
object CrossVaultMove {

    /** Whether a move of [path] with these [bytes] goes through the text path (and its gates). */
    fun copiesAsText(path: String, bytes: ByteArray): Boolean =
        path.lowercase().endsWith(".md") && isUtf8(bytes)

    private fun isUtf8(bytes: ByteArray): Boolean = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
        true
    } catch (_: CharacterCodingException) {
        false
    }

    suspend fun apply(
        source: SvodEngine,
        target: SvodEngine,
        targetVaultId: String,
        from: String,
        to: String,
        content: String?,
        expectedRevision: Revision?,
        author: Author,
        /** Test hook run between the target write and the source step. */
        afterTargetWrite: suspend () -> Unit = {},
    ): CrossVaultMoveResult {
        // Cheap pre-check so a missing or stale source never touches the target; moveOut re-checks on the actor.
        val fromPath = VaultPath.of(from).value
        val bytes = source.readBytes(from) ?: return CrossVaultMoveResult(WriteOutcome.NotFound(fromPath))
        val current = source.blobId(bytes)
        val asText = copiesAsText(fromPath, bytes)
        if (current != expectedRevision) {
            return CrossVaultMoveResult(WriteOutcome.Conflict(fromPath, expectedRevision, current, if (asText) String(bytes, Charsets.UTF_8) else null))
        }
        // From the target write on, nothing is cancellable: the write actor commits a submitted write even when
        // its caller stops waiting, so a cancelled await here would skip the source step (or the undo) and leave
        // the note live in both vaults. Finishing the move once begun keeps the two vaults consistent.
        return withContext(NonCancellable) {
            val written = if (asText) target.write(to, content ?: String(bytes, Charsets.UTF_8), null, author) else target.writeBytes(to, bytes, null, author)
            if (written !is WriteOutcome.Success) return@withContext CrossVaultMoveResult(written, failedInTarget = true)
            val out = try {
                afterTargetWrite()
                source.moveOut(from, expectedRevision, targetVaultId, to, author)
            } catch (e: Exception) {
                runCatching { target.delete(written.path, written.revision, author) }
                throw e
            }
            val o = out.outcome
            if (o is WriteOutcome.Success) {
                return@withContext CrossVaultMoveResult(written, written.revision, o.path, out.rewrittenBacklinks, o.commit)
            }
            // Compensate: soft-delete the copy we just added. A conflict here (someone edited it in the
            // meantime) leaves it in place, which still loses nothing.
            target.delete(written.path, written.revision, author)
            CrossVaultMoveResult(o)
        }
    }
}
