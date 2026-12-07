package dev.svod.engine.core

/**
 * Move a note from one vault ([source]) into another ([target]).
 *
 * This is TWO commits in two git repositories, not one atomic step: first the note is written to
 * [to] in the target vault (refused when a note already exists there), then [SvodEngine.moveOut]
 * soft-deletes [from] into the source vault's `.trash/` (checked against [expectedRevision]) and
 * rewrites the source vault's links to `[[targetVaultId:to]]` in one commit. If the source step
 * fails, the new target copy is soft-deleted again. No step ever hard-deletes, so nothing is lost:
 * at worst a copy sits in a `.trash/` folder, restorable through [SvodEngine.restore].
 */
object CrossVaultMove {

    suspend fun apply(
        source: SvodEngine,
        target: SvodEngine,
        targetVaultId: String,
        from: String,
        to: String,
        content: String,
        expectedRevision: Revision?,
        author: Author,
        /** Test hook run between the target write and the source step. */
        afterTargetWrite: suspend () -> Unit = {},
    ): CrossVaultMoveResult {
        // Cheap pre-check so a missing or stale source never touches the target; moveOut re-checks on the actor.
        val cur = source.read(from) ?: return CrossVaultMoveResult(WriteOutcome.NotFound(VaultPath.of(from).value))
        if (cur.revision != expectedRevision) {
            return CrossVaultMoveResult(WriteOutcome.Conflict(cur.path, expectedRevision, cur.revision, cur.text))
        }
        val written = target.write(to, content, null, author)
        if (written !is WriteOutcome.Success) return CrossVaultMoveResult(written)
        afterTargetWrite()
        val out = source.moveOut(from, expectedRevision, targetVaultId, to, author)
        val o = out.outcome
        if (o is WriteOutcome.Success) {
            return CrossVaultMoveResult(written, written.revision, o.path, out.rewrittenBacklinks, o.commit)
        }
        // Compensate: soft-delete the copy we just added. A conflict here (someone edited it in the
        // meantime) leaves it in place, which still loses nothing.
        target.delete(written.path, written.revision, author)
        return CrossVaultMoveResult(o)
    }
}
