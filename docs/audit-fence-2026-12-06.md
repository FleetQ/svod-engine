# Fence audit, Part 0 (2026-12-06)

Scope: a read-only audit for issue #124, Part 0. No code, frontmatter or status was changed to write it. It answers
three questions: what lifecycle and governance Svod already has (F1), how the counts Part 1 needs could be taken (F2),
and what is missing (F3). A reference names a file and a piece of its code; `AuditFenceDocsConsistencyTest` checks
that the piece is on exactly one line of that file.

One premise of the idea needs correcting first: a `promote` MCP tool **already exists**
(SvodMcpServer.kt: `tool("promote"`, SvodTools.kt: `fun promote(`; MAINTAINER-only in
GrantResolver.kt: `put("promote", GrantRole.MAINTAINER)`, but only for an agent that opts in to per-grant roles,
GrantResolver.kt: `if (!optedIn(agent)) return null`). It is a file move from `messy/` into the curated vault
(SvodEngine.kt: `fun promote(`), not a status change. And `remember` already stores a `source` frontmatter field
(SvodTools.kt: `fm["source"] = it`, read back by MemoryReview.kt: `source = stringOf(doc, "source")`), but that is
free text, not a typed link from a memory to its source.

## F1: what already exists

**(a) Review queue and `needs-review`.**

- `MemoryReview.list` (MemoryReview.kt: `suspend fun list(`) lists every note that awaits review; `awaitsReview`
  (MemoryReview.kt: `fun awaitsReview(`) takes any non-session, non-private note whose status is `provisional` or that
  has `needs-review`, unless it is revoked, superseded or expired.
- `MemoryReview.apply` (MemoryReview.kt: `suspend fun apply(engine`) approves (`active`), declines (`revoked`) or
  reopens (`provisional`) (MemoryReview.kt: `enum class Action(`). Approve and decline drop `needs-review`
  (MemoryReview.kt: `setOf("needs-review", "needsReview")`); every review writes `reviewed_at` and `reviewed_by`
  (MemoryReview.kt: `"reviewed_by" to author.name`). A note that already has `superseded_by` is refused with
  `ReviewOutcome.Superseded` (MemoryReview.kt: `data class Superseded(`,
  MemoryReview.kt: `return ReviewOutcome.Superseded(path, it)`).
- Approval has no MCP tool; it happens in the App API and the Svod app (MemoryReview.kt: `Approval has no MCP tool`).
  That is not a security boundary: `remember` honors a caller's `status`, and `write`/`edit` can change frontmatter
  (MemoryReview.kt: `honors a caller's`).

**(b) Expiry.**

- `remember` takes `expiresAt` and stores it as `expires_at` (SvodMcpServer.kt: `tool("remember"`,
  SvodTools.kt: `fm["expires_at"] = it.toString()`).
- Recall visibility hides an expired note (MemoryReview.kt: `fun recallVisible(`); lint uses the same rule
  (VaultLint.kt: `private fun active(`).
- `svod-engine lint` reports an `EXPIRED` finding for an expired note that is not already revoked or superseded
  (VaultLint.kt: `Finding(Kind.EXPIRED`).

**(c) Supersede chains and contradictions.**

- On approval, a provisional procedure revokes the live procedure its `supersedes` names, setting `status: revoked`
  and `superseded_by` in the same commit (MemoryReview.kt: `val live = if (action == Action.APPROVE`,
  MemoryReview.kt: `suspend fun liveProcedure(`).
- `remember` classifies each new memory as NEW, DUPLICATE, UPDATE, CONTRADICTION or UNCERTAIN
  (SvodTools.kt: `the incoming memory is CLASSIFIED`). A caller-declared `supersedes` is an UPDATE
  (SvodTools.kt: `The caller already declared the relationship`); UPDATE links its predecessor and revokes it with
  `superseded_by` (SvodTools.kt: `private fun revoke(`), except that a provisional procedure only names it until
  approval (SvodTools.kt: `target is revoked and linked, except by a`), and CONTRADICTION keeps both notes linked by
  `contradicts` (SvodTools.kt: `plan.classification == Classification.CONTRADICTION }`,
  SvodTools.kt: `fm["contradicts"] = it`).
- Lint reports `DANGLING_CONTRADICTS` and `UNRESOLVED_CONTRADICTION`
  (VaultLint.kt: `for (raw in contradictsTargets(doc))`).

**(d) Recall hides retired notes.**

- `search` and `context_pack` hide provisional, revoked, superseded and expired memories by default and report a
  `withheld` count per reason (SvodMcpServer.kt: `tool("search"`, SvodMcpServer.kt: `tool("context_pack"`,
  IndexService.kt: `index.withheldCounts(`).
- Point-in-time queries apply the same lifecycle filter at the `asOf` commit: `searchAsOf`
  (IndexService.kt: `fun searchAsOf(`) and `enumerateAsOf` (IndexService.kt: `fun enumerateAsOf(`); `readAt` and
  `provenanceAt` (IndexService.kt: `fun readAt(`, IndexService.kt: `fun provenanceAt(`) then read a note and its last
  commit at that point without filtering. An `asOf` search reports no `withheld` counts
  (IndexService.kt: `SearchResult(hits, SearchMode.KEYWORD`).

**(e) Lint.** `VaultLint` is read-only and has fourteen finding kinds: `EXPIRED`, `EXPIRING_SOON`, `DANGLING_CONTRADICTS`,
`UNRESOLVED_CONTRADICTION`, `STALE`, `PENDING_REVIEW`, `BROKEN_LINK`, `DUPLICATE`, `MISSING_CODE_REF`,
`CHANGED_CODE_REF`, `SECRET`, `ORPHAN` and `UNAPPROVED` (VaultLint.kt: `enum class Kind`). `STALE` flags an `active` note with no
commit for a number of days (VaultLint.kt: `staleDays.toLong()`). `PENDING_REVIEW` was added after the audit date: it
flags a note still awaiting review (provisional or needs-review) with no commit for `--review-days` days
(VaultLint.kt: `reviewDays.toLong()`). `DUPLICATE`, also added later, groups active, non-private notes whose body is
the same after dropping private spans and normalizing case, punctuation and whitespace, and lists only paths
(VaultLint.kt: `whose body matches after dropping private spans`). `MISSING_CODE_REF`, also added after the audit
date, only runs with `--code-root`: it flags an active, non-private note whose inline code names a repo-relative file
that is missing under that directory, and prints only the note path and the named path
(VaultLint.kt: `if (codeRoot != null)`). `CHANGED_CODE_REF`, added after the audit date, also runs only with
`--code-root` and is a warning: the named file exists but was committed more than a day after the note
(VaultLint.kt: `else if (codeHistory != null`). `SECRET`, also added after the audit date, runs `SecretScanner` over
the raw text of every linted note whatever the `secretScanning` setting is, and reports only the rule id and line
number, never the matched value (VaultLint.kt: `Finding(Kind.SECRET`). It runs only from the CLI (`scanSecrets`); the
`GET /api/v1/lint` route does not scan for secrets. `ORPHAN` was added after the audit date, is opt-in (`--orphans`,
CLI only) and prints only paths (VaultLint.kt: `if (orphans)`). `UNAPPROVED`, also added after the audit date, is
opt-in (`--require-approved`, CLI only): it flags an active, non-private note under one folder whose approval or current
text git history does not trace to a person, and prints only the path and a fixed reason
(VaultLint.kt: `if (requireApproved != null)`). `EXPIRING_SOON`, also added after the audit date, is a warning for an
active, non-private policy, preference or procedure note whose `expires_at` is within the next 14 days
(VaultLint.kt: `Finding(Kind.EXPIRING_SOON`). `UNRECALLED`, also added after the audit date, is a warning, opt-in
(`--unrecalled`, CLI only): it flags an active, non-private typed memory with no commit and no recorded `context_pack`
delivery for the given days (VaultLint.kt: `if (unrecalled != null)`).

**(f) Rules export.** `svod-engine export-rules` writes active `policy`, `preference` and `procedure` notes into a
managed section of an instructions file outside the vault
(RulesExport.kt: `writes the vault's active policy, preference and procedure notes`). It skips `messy/`, dot-folders,
private notes, and revoked, provisional, superseded or expired notes (RulesExport.kt: `type !in RULE_TYPES`), and
cites each rule's path and commit (RulesExport.kt: `_Source: `).

**(g) `promote`.** Moves a note from `messy/` to a path outside it, and nothing else (SvodEngine.kt: `fun promote(`).
Its tool description says it does not change `status` (SvodMcpServer.kt: `tool("promote"`). It needs the MAINTAINER
role (GrantResolver.kt: `put("promote", GrantRole.MAINTAINER)`) only from an agent bound to a user or holding an
explicit grant; any other agent with write access can call it (GrantResolver.kt: `fun optedIn(`,
GrantResolver.kt: `if (!optedIn(agent)) return null`).

## F2: counts

There is no vault data in this checkout, so **every vault count below is not checked: no vault data in the
checkout**. Each row gives the read-only way to take the count on a real vault (run from the vault root; grep counts
are files, one per match).

| Count Part 1 needs | Read-only way to take it | Value |
|---|---|---|
| provisional notes | `grep -rlE '^status: *provisional' --include='*.md' .` | not checked: no vault data in the checkout |
| notes with needs-review | `grep -rlE '^needs-?[rR]eview: *true' --include='*.md' .`, or `MemoryReview.list` (App API review queue total) | not checked: no vault data in the checkout |
| expired notes | `svod-engine lint` `EXPIRED` findings (VaultLint.kt: `Finding(Kind.EXPIRED`) | not checked: no vault data in the checkout |
| revoked notes | `grep -rlE '^status: *revoked' --include='*.md' .` | not checked: no vault data in the checkout |
| superseded notes | `grep -rlE '^superseded_by:' --include='*.md' .` | not checked: no vault data in the checkout |
| notes with contradicts | `grep -rlE '^contradicts:' --include='*.md' .`; lint `UNRESOLVED_CONTRADICTION` for live pairs | not checked: no vault data in the checkout |
| notes with a source value | `grep -rlE '^source:' --include='*.md' .` | not checked: no vault data in the checkout |

The grep rows read frontmatter lines only roughly (a body line can match, a quoted value such as
`status: "provisional"` does not) and count every folder, `messy/` included; lint and the review queue parse the
frontmatter properly. Lint skips `messy/` and dot-folders and does not report an expired note that is already revoked
or superseded (VaultLint.kt: `val notes = all.filterKeys`, VaultLint.kt: `Finding(Kind.EXPIRED`), so its `EXPIRED`
count is not on the same base as the grep rows. The review queue total saturates at 10,000 notes
(MemoryReview.kt: `const val SCAN_CAP`).

Repo-side counts measured on 2026-12-06:

- VaultLint finding kinds: 14 (VaultLint.kt: `enum class Kind`; 5 on the audit date, `PENDING_REVIEW`, `DUPLICATE`,
  `MISSING_CODE_REF`, `CHANGED_CODE_REF`, `SECRET`, `ORPHAN`, `UNAPPROVED`, `EXPIRING_SOON` and `UNRECALLED` were
  added later).
- `grep -rlE "source_ref|sourceRef|derived_from|derivedFrom" engine/src/main/kotlin | wc -l` → 0.
- `grep -rnE 'tool\("(verify|synthesize)' engine/src/main/kotlin | wc -l` → 0.
- `grep -rnE '"(verify|synthesize)"' engine/src/main/kotlin | wc -l` → 0.

## F3: what is missing

- **No `verify` or `synthesize` tool.** Both greps above return 0, and neither name is in the advertised tools/list
  (the test checks this).
- **No typed memory-to-source link.** No `source_ref` or `derived_from` field exists (0 hits). The only link is the
  free-text `source` frontmatter value that `remember` stores (SvodTools.kt: `fm["source"] = it`) and the review queue
  shows (MemoryReview.kt: `source = stringOf(doc, "source")`). Nothing checks that it names a note, a commit or a URL.
- **`promote` is taken.** It is a file move, not a verdict (SvodEngine.kt: `fun promote(`). A Part 1 "promote" verdict
  needs another name or must extend `promote`; that is a decision for the owner.

What Part 1 can reuse:

- the `status`, `needs-review`, `expires_at`, `superseded_by` and `contradicts` frontmatter and their recall rule
  (MemoryReview.kt: `fun recallVisible(`);
- the review queue and its approve, decline and reopen actions (MemoryReview.kt: `suspend fun apply(engine`);
- `VaultLint` as a read-only report to extend with new kinds (VaultLint.kt: `enum class Kind`);
- the `withheld` counts in search and context_pack (IndexService.kt: `index.withheldCounts(`).

What Part 1 must build:

- `verify` and `synthesize` (or whatever the owner names them);
- a typed source link and a check that it resolves;
- the active, fence and fossil verdicts themselves, and a name for the verdict that `promote` does not cover.

## Method and date

- Date: 2026-12-06. Base: commit ce733f7 on main (the plan named 7a17791; the cited lines were read at ce733f7).
- Read-only only: the source files cited above were read; the counts come from the `grep` commands listed in F2.
  No engine was started against a vault, and nothing was written to one.
- The references named line numbers until 2026-12-25; they now name code, which does not move with unrelated edits.
