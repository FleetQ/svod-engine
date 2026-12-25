# Fence audit, Part 0 (2026-12-06)

Scope: a read-only audit for issue #124, Part 0. No code, frontmatter or status was changed to write it. It answers
three questions: what lifecycle and governance Svod already has (F1), how the counts Part 1 needs could be taken (F2),
and what is missing (F3). Every `File.kt:line` reference below is checked by `AuditFenceDocsConsistencyTest`.

One premise of the idea needs correcting first: a `promote` MCP tool **already exists**
(SvodMcpServer.kt:458, SvodTools.kt:831; MAINTAINER-only in GrantResolver.kt:15, but only for an agent that opts in
to per-grant roles, GrantResolver.kt:34). It is a file move from `messy/`
into the curated vault (SvodEngine.kt:257-261), not a status change. And `remember` already stores a `source`
frontmatter field (SvodTools.kt:1168, read back by MemoryReview.kt:327), but that is free text, not a typed link
from a memory to its source.

## F1: what already exists

**(a) Review queue and `needs-review`.**

- `MemoryReview.list` (MemoryReview.kt:136) lists every note that awaits review; `awaitsReview`
  (MemoryReview.kt:303-306) takes any non-session, non-private note whose status is `provisional` or that has
  `needs-review`, unless it is revoked, superseded or expired.
- `MemoryReview.apply` (MemoryReview.kt:184) approves (`active`), declines (`revoked`) or reopens (`provisional`)
  (MemoryReview.kt:98-101). Approve and decline drop `needs-review` (MemoryReview.kt:198); every review writes
  `reviewed_at` and `reviewed_by` (MemoryReview.kt:197). A note that already has `superseded_by` is refused with
  `ReviewOutcome.Superseded` (MemoryReview.kt:113, MemoryReview.kt:195).
- Approval has no MCP tool; it happens in the App API and the Svod app (MemoryReview.kt:65-69). That is not a
  security boundary: `remember` honors a caller's `status`, and `write`/`edit` can change frontmatter
  (MemoryReview.kt:67-68).

**(b) Expiry.**

- `remember` takes `expiresAt` and stores it as `expires_at` (SvodMcpServer.kt:475, SvodTools.kt:864).
- Recall visibility hides an expired note (MemoryReview.kt:308-311); lint uses the same rule (VaultLint.kt:179-182).
- `svod-engine lint` reports an `EXPIRED` finding for an expired note that is not already revoked or superseded
  (VaultLint.kt:40-41).

**(c) Supersede chains and contradictions.**

- On approval, a provisional procedure revokes the live procedure its `supersedes` names, setting `status: revoked`
  and `superseded_by` in the same commit (MemoryReview.kt:204-224, MemoryReview.kt:237-253).
- `remember` classifies each new memory as NEW, DUPLICATE, UPDATE, CONTRADICTION or UNCERTAIN
  (SvodTools.kt:853-858). A caller-declared `supersedes` is an UPDATE (SvodTools.kt:1015-1022); UPDATE links its
  predecessor and revokes it with `superseded_by` (SvodTools.kt:1136-1142), except that a provisional procedure
  only names it until approval (SvodTools.kt:849-850), and CONTRADICTION keeps both notes linked by `contradicts`
  (SvodTools.kt:1044-1045, SvodTools.kt:1169-1170).
- Lint reports `DANGLING_CONTRADICTS` and `UNRESOLVED_CONTRADICTION` (VaultLint.kt:45-62).

**(d) Recall hides retired notes.**

- `search` and `context_pack` hide provisional, revoked, superseded and expired memories by default and report a
  `withheld` count per reason (SvodMcpServer.kt:463, SvodMcpServer.kt:466, IndexService.kt:662-665).
- Point-in-time queries apply the same lifecycle filter at the `asOf` commit: `searchAsOf` (IndexService.kt:553)
  and `enumerateAsOf` (IndexService.kt:581); `readAt` and `provenanceAt` (IndexService.kt:591, IndexService.kt:594)
  then read a note and its last commit at that point without filtering. An `asOf` search reports no `withheld`
  counts (IndexService.kt:574).

**(e) Lint.** `VaultLint` is read-only and has eleven finding kinds: `EXPIRED`, `DANGLING_CONTRADICTS`,
`UNRESOLVED_CONTRADICTION`, `STALE`, `PENDING_REVIEW`, `BROKEN_LINK`, `DUPLICATE`, `MISSING_CODE_REF`,
`CHANGED_CODE_REF`, `SECRET` and `ORPHAN` (VaultLint.kt:19). `STALE` flags an
`active` note with no commit for a number of days (VaultLint.kt:64-71). `PENDING_REVIEW` was added after the audit
date: it flags a note still awaiting review (provisional or needs-review) with no commit for `--review-days` days
(VaultLint.kt:73-80). `DUPLICATE`, also added later, groups active, non-private notes whose body is the same after
dropping private spans and normalizing case, punctuation and whitespace, and lists only paths (VaultLint.kt:97-110).
`MISSING_CODE_REF`, also added after the audit date, only runs with `--code-root`: it flags an active, non-private
note whose inline code names a repo-relative file that is missing under that directory, and prints only the note
path and the named path (VaultLint.kt:112-145). `CHANGED_CODE_REF`, added after the audit date, also runs only with
`--code-root` and is a warning: the named file exists but was committed more than a day after the note
(VaultLint.kt:129-141). `SECRET`, also added after the audit date, runs `SecretScanner` over
the raw text of every linted note whatever the `secretScanning` setting is, and reports only the rule id and line
number, never the matched value (VaultLint.kt:147-151). It runs only from the CLI (`scanSecrets`); the
`GET /api/v1/lint` route does not scan for secrets. `ORPHAN` was added after the audit date, is opt-in (`--orphans`,
CLI only) and prints only paths (VaultLint.kt:153-161).

**(f) Rules export.** `svod-engine export-rules` writes active `policy`, `preference` and `procedure` notes into a
managed section of an instructions file outside the vault (RulesExport.kt:12-25). It skips `messy/`, dot-folders,
private notes, and revoked, provisional, superseded or expired notes (RulesExport.kt:36-42), and cites each rule's
path and commit (RulesExport.kt:83).

**(g) `promote`.** Moves a note from `messy/` to a path outside it, and nothing else (SvodEngine.kt:257-261). Its
tool description says it does not change `status` (SvodMcpServer.kt:458-460). It needs the MAINTAINER role
(GrantResolver.kt:15) only from an agent bound to a user or holding an explicit grant; any other agent with write
access can call it (GrantResolver.kt:18-19, GrantResolver.kt:34).

## F2: counts

There is no vault data in this checkout, so **every vault count below is not checked: no vault data in the
checkout**. Each row gives the read-only way to take the count on a real vault (run from the vault root; grep counts
are files, one per match).

| Count Part 1 needs | Read-only way to take it | Value |
|---|---|---|
| provisional notes | `grep -rlE '^status: *provisional' --include='*.md' .` | not checked: no vault data in the checkout |
| notes with needs-review | `grep -rlE '^needs-?[rR]eview: *true' --include='*.md' .`, or `MemoryReview.list` (App API review queue total) | not checked: no vault data in the checkout |
| expired notes | `svod-engine lint` `EXPIRED` findings (VaultLint.kt:40-41) | not checked: no vault data in the checkout |
| revoked notes | `grep -rlE '^status: *revoked' --include='*.md' .` | not checked: no vault data in the checkout |
| superseded notes | `grep -rlE '^superseded_by:' --include='*.md' .` | not checked: no vault data in the checkout |
| notes with contradicts | `grep -rlE '^contradicts:' --include='*.md' .`; lint `UNRESOLVED_CONTRADICTION` for live pairs | not checked: no vault data in the checkout |
| notes with a source value | `grep -rlE '^source:' --include='*.md' .` | not checked: no vault data in the checkout |

The grep rows read frontmatter lines only roughly (a body line can match, a quoted value such as
`status: "provisional"` does not) and count every folder, `messy/` included; lint and the review queue parse the
frontmatter properly. Lint skips `messy/` and dot-folders and does not report an expired note that is already
revoked or superseded (VaultLint.kt:35, VaultLint.kt:40), so its `EXPIRED` count is not on the same base as the grep
rows. The review queue total saturates at 10,000 notes (MemoryReview.kt:126-127).

Repo-side counts measured on 2026-12-06:

- VaultLint finding kinds: 11 (VaultLint.kt:19; 5 on the audit date, `PENDING_REVIEW`, `DUPLICATE`,
  `MISSING_CODE_REF`, `CHANGED_CODE_REF`, `SECRET` and `ORPHAN` were added later).
- `grep -rlE "source_ref|sourceRef|derived_from|derivedFrom" engine/src/main/kotlin | wc -l` → 0.
- `grep -rnE 'tool\("(verify|synthesize)' engine/src/main/kotlin | wc -l` → 0.
- `grep -rnE '"(verify|synthesize)"' engine/src/main/kotlin | wc -l` → 0.

## F3: what is missing

- **No `verify` or `synthesize` tool.** Both greps above return 0, and neither name is in the advertised tools/list
  (the test checks this).
- **No typed memory-to-source link.** No `source_ref` or `derived_from` field exists (0 hits). The only link is the
  free-text `source` frontmatter value that `remember` stores (SvodTools.kt:1168) and the review queue shows
  (MemoryReview.kt:327). Nothing checks that it names a note, a commit or a URL.
- **`promote` is taken.** It is a file move, not a verdict (SvodEngine.kt:257-261). A Part 1 "promote" verdict needs
  another name or must extend `promote`; that is a decision for the owner.

What Part 1 can reuse:

- the `status`, `needs-review`, `expires_at`, `superseded_by` and `contradicts` frontmatter and their recall rule
  (MemoryReview.kt:308-311);
- the review queue and its approve, decline and reopen actions (MemoryReview.kt:184);
- `VaultLint` as a read-only report to extend with new kinds (VaultLint.kt:19);
- the `withheld` counts in search and context_pack (IndexService.kt:662-665).

What Part 1 must build:

- `verify` and `synthesize` (or whatever the owner names them);
- a typed source link and a check that it resolves;
- the active, fence and fossil verdicts themselves, and a name for the verdict that `promote` does not cover.

## Method and date

- Date: 2026-12-06. Base: commit ce733f7 on main (the plan named 7a17791; the cited lines were read at ce733f7).
- Read-only only: the source files cited above were read; the counts come from the `grep` commands listed in F2.
  No engine was started against a vault, and nothing was written to one.
- The `MemoryReview.kt` and `SvodEngine.kt` line numbers were updated on 2026-12-24, after later changes moved them.
