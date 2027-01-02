# Changelog

All notable changes to the Svod engine. The App API contract (`contract/openapi.yaml`) is versioned
independently of the engine; each entry notes the contract version it ships.

## Unreleased (App API contract 0.50.0, additive)

### Changed

- With `secretScanning` on, `POST /api/v1/memory/capture` now replaces every secret the scanner recognises in a
  session transcript with `[redacted:‹rule-id›]` before the note is committed, and answers 422 if the finished note
  still holds one. Vaults that already have the scan on, including those created by `svod-engine init`, get this
  without a config change. Transcripts captured earlier or with the scan off remain in git history: rotate those
  credentials.
- With `requireReview` on, `remember` ignores a caller's `status` for a fact, policy or procedure: the memory is
  stored `provisional`, and the result has `ignoredStatus` and `statusNote` when another status was asked for.
- A `provisional` update (memory review, `extract_memories`, a content-rule or personal-data match, or
  `mayReplace: false`) no longer revokes the older memory at once. The result has `pendingSupersede` instead of
  `superseded`, and approving the new memory revokes the old one.
- New refusals: `bad_request` for a `supersedes` target of another type (when the new memory would wait, or the agent
  is under review and the target is a fact, policy or procedure), and `conflict` when an agent under review would
  overwrite a note that recall shows. Notes already stored or revoked are not changed.

### Added

- `svod-engine hook settings [--url <mcp-url>]` prints the Claude Code hook settings with the engine's path, to merge by
  hand; it edits nothing and prints no token. `svod-engine hook session-end --background` returns at once and logs to
  `SVOD_HOOK_LOG`, so `session-end.sh` is no longer needed; the script keeps working. The App API contract does not
  change.
- `svod-engine import-rules <config.json> <project-dir|rules-file> [into] [--dry-run]` imports CLAUDE.md, AGENTS.md and
  Cursor rule files, one `type: policy`, `status: provisional` note per level 1-2 section, so each rule waits in the
  review queue. The `export-rules` managed section is left out, and a note that differs in the vault is never
  overwritten. The App API contract does not change.
- `svod-engine service <config.json> [--install]` prints a launchd user agent (macOS) or systemd user unit (Linux) with
  the absolute launcher and config paths. `--install` writes it to the user-level location, never over an existing file,
  and prints the commands that enable it. It needs a release app image or native binary. The App API contract does not
  change.
- The MCP tool `recent_changes` marks a path a person reviewed with `decision` (approved, declined or reopened), the
  reviewer's `reason` when there is one, and `yourProposal` when the calling agent proposed the memory; the `recall`
  prompt tells the agent to act on it. Private notes and captured sessions get no mark. The App API contract does not
  change.
- The web viewer says why default recall leaves the open note out (private, captured session, `messy/` draft,
  revoked, superseded, expired, provisional) and links to the replacement when `superseded_by` names a note in the
  vault. The reasons come from a new optional field `recallExclusions` on `GET /api/v1/file` (contract 0.50.0). No
  message does not mean a search will return the note.
- `svod-engine review-digest` can send a short reminder from one cron line: `--links` (with `--url ‹base›` to set the
  viewer address) adds a viewer link per waiting memory, `--format chat` prints one `{"text": ...}` JSON object for a
  Slack-style webhook, and `--quiet-if-empty` prints nothing when the queue is empty. The default output and
  the App API contract do not change, and the engine makes no outbound connection.
- A test runs Svod's own memory-poisoning cases against the MCP tools under three configurations, and
  `docs/memory-poisoning-results.md` reports what is blocked, what waits for review and what gets through. The engine
  and the App API contract are unchanged.
- `svod-engine doctor <config.json> --connect [--agent ID]` logs in to the running engine's MCP endpoint with that
  agent's token and reports whether the login works (or why not), the tools offered, each vault reached and whether it
  can be written, and whether remembered memories wait for review. It changes no notes or config and never prints the
  token. It adds nothing to the audit log unless the agent is over its rate limit: the engine then records what it
  refused during the login or a vault check as `rate_limited`, as it does for any client.
- Reference web viewer: a link ending in `#note=‹path›&vault=‹id›` opens that note in that vault and says when the
  note or vault is not available. **Copy link** in the open note's header copies such a link; it holds no key or token.
- Four new secret scan rules: `sendgrid-api-key`, `slack-webhook`, `discord-webhook` and `curl-user-password` (a literal
  password given to `curl -u` or `--user`). They apply to the write check, sync quarantine, import, session transcript
  redaction and `svod-engine lint`. Notes that already hold such a value now give a `secret` lint error and, with
  `secretScanning` on, cannot be saved again until it is removed. The App API contract does not change.
- The README, the Zep comparison and the compliance use-case page now document the existing `asOf` parameter of
  `search` and `context_pack`, with its limits. The engine and the App API contract are unchanged.
- The web viewer can retire an active memory from its open note or its Rules row, with an optional reason (the
  existing decline action, so it can be reopened under Recently decided). The App API contract does not change.
- Opt-in Claude Code hooks: `svod-engine hook session-start` prints the vault's active policies, preferences and
  procedures (at most 6000 characters), and `svod-engine hook session-end` sends the newest part of the finished
  session to `extract_memories`, so every result waits for review. A session with a possible secret is not sent.
  Installing the plugin enables nothing; see `examples/claude-code-hooks`.
- Recall trail, **on by default**: each successful `context_pack` call records the paths of the notes it delivered,
  per agent, in the vault's hash-chained audit log (never the query or note text). The log grows with each
  `context_pack` call. Set `"memory": { "recallTrail": false }` to turn it off. Engine admins read it per note with
  `GET /api/v1/audit/recalls` or the web viewer's "Who received this" button; audit entries gain an optional `paths`.
  `read`, `search`, `grep` and MCP resources are not recorded. An older engine's `audit-verify` and `audit-rotate`
  report a log with these lines as broken: see the [upgrade guide](docs/upgrade.md#roll-back).
- `svod-engine rotate-token <config.json> <agentId>`: with the engine stopped, replaces one agent's token (a literal in
  the config, or the contents of its existing `file:` ref), keeps every other setting and prints the client setup.
  `env:` and `keychain:` tokens are refused, to be changed at their source. The App API contract does not change.
- The web viewer has a read-only **Browse** pane: a folder tree of the chosen vault with note counts, a memory type
  badge per note and a summary of types. A note opens on click; the pane follows the vault picker and commits.
- `GET /api/v1/tree` file nodes carry an optional `memoryType`, the note's frontmatter `type` from the search index
  (contract 0.49.0). Private notes have none.
- `svod-engine evidence-pack` also writes `reviews.json`: every approve, decline and reopen decision found in the git
  history of the default vault's current, non-private memories, with path, decision, reviewer (commit author), dates,
  commit and proposing agent. It is listed in `manifest.json` and `SHA256SUMS`, honours `--since` and holds no note text
  or review reason. It is a record based on unsigned git authorship, not cryptographic proof. The App API contract does
  not change.
- The web viewer has a read-only Vault health pane for engine admins: the findings of `GET /api/v1/lint`, each with
  its fix hint and opening its note. It follows the vault picker and loads on connect, vault switch and Refresh. The
  engine and the App API contract are unchanged by this.
- `svod-engine lint` and `GET /api/v1/lint` report `expiring-soon`: an active, non-private policy, preference or
  procedure note whose `expires_at` is within the next 14 days. It is a warning, so a run with only warnings still
  exits 0. The summary has a new `expiringSoon` count, and `GET /api/v1/lint` can now return level `warn`.
- A `defer` review action (**Later** in the web viewer) sets a waiting memory aside until a date. The memory keeps its
  status, stays listed and counted, and moves to the end of the review queue with its return date (`deferredUntil`).
  On that date (UTC) it goes back to its normal place. Defer never stamps `reviewed_at` or `reviewed_by`; approve,
  decline and reopen clear it.

### Fixed

- The example Obsidian review plugin shows loading and busy states, does not send a decision twice on a double click,
  and reports an unreachable engine. The App API contract is unchanged.

### Security

- Git settings stored in a vault or a `lint --code-root` folder no longer start programs through Svod. Behaviour
  changes: git hooks are no longer run, including those from a `core.hooksPath` in your user git config; filters
  defined in the vault's own git config are never run, so sync does not fast-forward while one is defined, a full-vault
  commit that needs one fails and a vault with a file that needs one no longer opens (move a trusted one to your user
  git config before you upgrade); `core.fsmonitor` is ignored; a remote's own `uploadpack`/`receivepack` program is not run;
  and missing history in a partial clone is not fetched, so `lint` needs a vault clone that is not treeless
  (`--filter=tree:0`). Unchanged, and now documented: single-note writes store the
  exact bytes and apply no filter, so a filter such as git-crypt does not encrypt them. See
  [Programs named in git config](docs/security-overview.md#programs-named-in-git-config).

## v1.42.0 — 2026-12-29 (App API contract 0.48.0, additive)

Libraries with known vulnerabilities are updated, the review queue says why each memory waits, and every import command can
show what it would do before it does it.

### Changed

- `svod-engine import`, `import-basic-memory` and `import-notion` now refuse unknown options and extra arguments with
  exit code 2, as the other import commands do. Before, a mistyped flag became the `into` folder and started a real
  import.

### Security

- Libraries with known vulnerabilities are updated: Netty 4.2.12 to 4.2.22 (the MCP server and the app API with TLS run on it), DJL 0.30.0 to
  0.31.1, JGit 6.7.0 to 6.10.1, logback 1.5.6 to 1.5.38. An OSV scan of the runtime libraries now finds nothing.
- `SECURITY.md` named a mail address that does not exist. Report through GitHub's private vulnerability reporting or
  svod@fleetq.net.

### Added

- `svod-engine review <config.json> list|show|approve|decline` clears the Memory review queue from a terminal through
  the running engine's App API; approve and decline need the revision `show` printed. The App API contract is unchanged.
- The web viewer's Sync conflicts pane marks the lines each side changed from base: added lines in ours and theirs, and
  removed lines in base, labelled with the side that removed them. Keep ours and Take theirs ask for confirmation
  before they discard a merge you typed.
- All seven import commands take `--dry-run`. It prints what would be imported, what is unchanged, what would be
  skipped and why, and which notes secret scanning would block. It takes no vault lock and writes nothing to the vault,
  so it works with the engine running. The App API contract does not change for it.
- The memory review queue says why each item waits. When the engine holds a note it records the cause in its
  `review_cause` frontmatter line: fixed codes plus rule names, never matched text. `GET /api/v1/memory/review` returns
  it as optional `reviewCauses` (contract 0.48.0) and the web viewer shows it in plain words. Approve and decline remove
  it. Notes that already wait get no cause. The `--review` imports record `import`, so re-running a `--review` import
  made by an older engine reports those notes as skipped instead of unchanged.
- The web viewer lists an open note's relations, the notes that name it, its links and its backlinks under the text, and
  a click opens the linked note. The App API contract is unchanged by this.

## v1.41.0 — 2026-12-28 (App API contract 0.47.0, additive)

Folders can name who approves their memories, the web viewer lists the rules agents follow, and an emoji on the edge of a
cut text no longer fails the review queue.

### Added

- The web viewer has a read-only Rules pane: the active policies, preferences and procedures, grouped by type, up to
  200, each opening its note. It follows the vault picker and reloads after commits, sync and index updates. The engine
  and the App API contract do not change for it.
- Opt-in `memory.approvers` (vault folder to user ids, empty by default): in a listed folder, only those users and
  engine admins can approve, decline or reopen a memory; others get 403 `not_approver`. The review queue carries
  `approvers` and `canReview`, and the web viewer shows who can decide. It covers review actions only, not direct
  frontmatter writes (additive; the App API contract version stays 0.47.0).

### Fixed

- Cut texts no longer end in half an emoji, which failed the answer: one such memory made the whole review queue, the
  recently decided list or the rule book return HTTP 500, and could fail MCP `search`, `grep`, `tree`,
  `context_pack` and error answers that repeat a long argument, and `POST /api/v1/memory/capture`.

## v1.40.0 — 2026-12-28 (App API contract 0.47.0, additive)

Notes say how they relate and keep that when one moves; reviewers get past decisions, a vault picker and per-agent stats.

### Added

- Opt-in `memory.separateReviewer` (off by default): a person cannot approve a memory that their own agent wrote or
  changed. Approve then returns 403 `own_agent_proposal`; decline and reopen are not limited (App API contract 0.46.0).
- `svod-engine review-stats <config.json> [--since <date|instant>] [--vault <id>] [--json]` prints, per proposing agent, how many memories are approved, declined and waiting, and the declined paths; read-only, works with the engine running.
- `graph_query` and `GET /api/v1/file/links` say how two notes are related (contract 0.47.0). `relations` lists the
  frontmatter fields of the note that name another: `contradicts`, `supersedes`, `superseded_by`, and any other field that
  holds a `[[link]]`, such as `blocked_by: "[[note]]"`. `relatedFrom` lists the notes whose fields name this one. A
  `private: true` note gives none. `outlinks` and `backlinks` are unchanged.
- MCP `tree` without a `pathPrefix` also returns `types`, the memory types in use with their counts, and `instructions`,
  the text of the vault's root `AGENTS.md` (up to 6000 characters, without frontmatter). The text is given only when
  git history shows a person wrote it, saved through the app or the App API or committed under their name; otherwise
  `tree` says it is withheld. An edit on disk has no author, so it is withheld too. A file a
  person moves in from another vault counts as written by that person. An agent that is no longer in the
  config and had its own `email` cannot be told from a person.
- `GET /api/v1/memory/review/decided` lists approved and declined memories, newest decision first (App API
  contract 0.46.0). The web viewer's Memory review pane shows them in a collapsed "Recently decided" section with a
  Reopen button that also works after a page reload.
- MCP `search` and `context_pack` take `folder`, matched on whole path segments.
- `context_pack` takes `indexRest`: the matching notes that did not fit are listed as path and title inside the same
  `tokenBudget`.
- `remember` takes `mayReplace` (default true). With false it never changes an existing note, and a classified UPDATE
  waits as `provisional` until a person's approval does the replacing (`supersede_on_approval` on facts and policies).
- New page `docs/project-notes-for-agents.md`.
- The web viewer has a vault picker, shown when the caller can read more than one vault, with each vault's number of
  memories waiting for review; search, history, review, conflicts, trash and audit follow the choice.
- The web viewer's search says how many matching notes are hidden (revoked, superseded, expired or provisional) and
  why, with a "Show hidden" button that repeats the search with them included.
- Opt-in `svod-engine lint --require-approved ‹folder›` fails, as `unapproved`, on every active, non-private note under
  the folder whose current approval and body git history does not trace to a commit by a person.
- `svod-engine agent-report`, `undo-agent`, `lint` and `review-digest` take an optional `--vault ‹id›` to act on any
  configured vault. An unknown id or a missing value exits 2. Without the flag, behaviour and output are unchanged.
- The web viewer's Agent activity feed starts with the latest 50 commits when it connects or switches vault, and
  after a reconnect adds those made meanwhile. The App API contract is unchanged by this.
- `remember` and `extract_memories` return `reviewUrl` for a memory that waits in the review queue: a
  `#review=<path>` link that opens its row in the web viewer. It is absent when no viewer is served, the bind
  address is a wildcard, `publicMcpUrl` is set, or the memory is not in the default vault. The App API contract is
  unchanged by this.
- New comparison page: [Svod vs Tolaria](docs/compare-tolaria.md).

### Changed

- The web viewer is built into the engine. A local engine now answers `/` (with `/index.html`, `/app.js` and
  `/style.css`) where it returned 404 before; no checkout or config key is needed. The new `webViewer` key turns it
  off (`false`) or on (`true`). A shared engine (`localAdmin: false`) behaves as before unless it sets
  `webViewer: true`. `webViewerPath` still serves your own folder instead. `init` prints the viewer URL.
- `svod-engine review-digest` no longer needs the engine stopped. It takes no vault lock, writes nothing and reports
  the last committed state only, so an edit not committed yet appears after the engine commits it. The App API
  contract is unchanged by this.

### Fixed

- The web viewer's review, conflicts and trash panes keep keyboard focus after an action or a list reload, moving to
  the next row when the row is gone. This includes the "Recently decided" list; when the engine refuses the API key,
  focus moves to that pane's "Enter API key" button.
- Moving a note now also updates `contradicts`, `supersedes` and `superseded_by` when they name it by plain path. Before,
  only `[[links]]` followed the note, so `lint` reported a missing target, and approving a new procedure version left the
  old one active if it had been moved while the new one waited.
- `lint`, memory clusters and the review queue read those fields the same way whether they hold `note.md`, `note` or
  `[[note]]`. Before, lint reported every `[[note]]` in `contradicts` as missing.
- A frontmatter field that holds itself or grows without end through YAML aliases is ignored; the other fields of the
  note are read as before. Before, such a field could stop indexing or `lint`.
- A missing or invalid config, a busy port or a locked vault at start prints one line with the next step on stderr
  and exits 2, without a Java stack trace.
- A mistyped command is reported as an unknown command, with a suggestion when one is close, instead of being read as
  a config path. A word with `/`, `\` or `.`, or one that exists on disk, is still a config path.
- Config parse errors no longer quote config text, in the engine start, `doctor` or any other command; neither does
  the error for a user `keyRef` that is not a reference, which now names the user.
- `svod-engine init` run from a release download (app-image or native binary) prints next-step commands and a Claude
  Desktop entry with the absolute path of the launcher, so they work as pasted. Paths in printed commands are quoted
  so that a POSIX shell takes them literally.

## v1.39.2 — 2026-12-25 (App API contract 0.45.0, unchanged)

Private note names stay out of generated logs, and three small defects are fixed.

### Fixed

- `digest` no longer names `private: true` notes in `log.md`. A commit that changed only private notes of the folder is
  left out; one that also changed other files keeps its line without the commit subject. A deleted note counts by its
  last content; a name a note had only while it was public stays. Run `digest` again to replace a `log.md` that already
  names one; git history keeps the old version.
- `Private: true` (any letter case) hides a note like `private: true` does, in valid and in unreadable frontmatter.
  Notes already in the index are checked once at the first start after the update. A thematic graph built before must be
  built again (it is off by default).
- A damaged `.svod/index/meta.json` no longer keeps the index from starting. The engine logs a warning and builds the
  index again from git, embeddings included, because the file is what says which model the vectors belong to.
- A sync merge no longer drops a `---` block that holds text but no keys (a plain line, a list, a heading) when both
  sides changed the note. `remember` with `supersedes` keeps such a block in the old note too.
- A sync merge that would make a private note public is now a conflict, also when the two sides spell the key differently.

## v1.39.1 — 2026-12-25 (App API contract 0.45.0, unchanged)

Two fixes that keep `private: true` notes out of places where they could still show up.

### Fixed

- `svod-engine digest` no longer writes the title of a `private: true` note, or `<private>` text of a title, into the
  generated `index.md`. Run it again to rewrite an existing one; the old text stays in the vault's git history.
- A note with `private: true` stays private when its frontmatter is not valid YAML. Before, one typo such as
  `title: a: b` made the engine ignore the whole block, so the note was searchable. On the first start each vault's index
  is checked once and such notes are removed from it; nothing is embedded again. If a vault had such
  notes and has a thematic graph, rebuild the graph: its groups and summaries can still name them. Sync, the personal-data
  and content-rule gates, superseding a memory and `import-claude-memory` no longer write a new header that drops the
  flag of such a note; a sync merge that would is reported as a conflict.

## v1.39.0 — 2026-12-25 (App API contract 0.45.0, additive)

A reviewer can correct a waiting memory and say why it was approved or declined, and an agent cannot store a declined
memory again in nearly the same words. A read-only report shows active memories that say nearly the same thing, and the
rule book can put one project's rules first.

### Added

- `GET /api/v1/memory/clusters` reports active memories of one type that say nearly the same thing, compared by the
  vectors already in the index or by word overlap. Read-only; no model call.
- `GET /api/v1/memory/rulebook` takes `project`: rules about the project come first, then those that mention it, then
  the rest, each newest first. The response has `total`, so a client can say how many rules it did not show.
- `remember` returns `similarSubjects` when a memory is stored under a subject no other memory of its type
  has, while close memories use another one.
- In the web viewer's Memory review pane a person can correct a waiting memory's text and press **Save and approve**.
  Only the text is editable, not the frontmatter; the save and the approval are two commits. **Approve** and
  **Approve selected** are held back while a correction is unsaved.
- A person can give an optional reason when approving, declining or reopening a memory (`reason` in
  `POST /api/v1/memory/review`, at most 500 characters; also in the web viewer and the example Obsidian plugin). It is
  stored as `review_reason` in the review commit. MCP `read`, an exact restatement through `remember` and the
  `protectReviewed` denial return it to the agent.
- `svod-engine add-agent <config.json> <agentId> [--role WRITE|READ_ONLY] [--name NAME] [--vault ID]... [--write-path FOLDER]...`
  adds one agent with a new random token to an existing config, with the engine stopped, and prints the same client
  setup as `init`. Other entries and unknown keys are kept. Printed client setup now honours `publicMcpUrl` and
  `mcpTls`.

### Changed

- `remember` and `extract_memories` no longer store a near-identical copy of a memory a person declined, with or
  without `requireReview`: nothing is written and the result says `declined: true`. A correction that changes or
  swaps numbers, or adds or removes a negation, and a revised procedure, are still written. Paraphrases below the
  duplicate thresholds are still stored. ADR-0018 lists the limits.

### Fixed

- Titles and subjects in the rule book and the review queue no longer show `<private>` text from frontmatter.

## v1.38.0 — 2026-12-24 (App API contract 0.43.0, additive)

Agents can record a failed or successful attempt and recall it by file path before they change that file. MCP refuses
requests from web pages of another origin, and an engine can protect the notes a person has reviewed from its agents.
New commands rehearse a restore from backup, list who can reach which vault, and report the review queue. Upgrade note:
see Security for the `Origin` check.

### Security

- MCP answers 403, before authentication, to a request whose `Origin` is neither the engine's own loopback origin nor
  the origin of `publicMcpUrl` (DNS rebinding). Requests without `Origin` are not affected. A browser client that reaches
  MCP through a reverse proxy now needs `publicMcpUrl` set to that address.
- Opt-in `memory.protectReviewed` (default `false`): an agent's MCP `write`, `edit`, `delete`, `move`, `promote` or
  `remember` cannot change, remove or retire a note a person approved or declined. The call is `denied` and audited.

### Added

- `remember` takes `outcome` (`failed` or `succeeded`, stored as an episode) and `files` (repo-relative paths);
  `context_pack` takes `file` to recall what was recorded about a file, or about a folder with a trailing `/`. An older
  note that already has `files` becomes filterable when it is next indexed.
- `svod-engine restore-check <config.json> [--vault <id>] [--json]` fetches each vault's backup into a temporary folder
  and checks that it opens. It works while the engine runs and exits 1 when a backup cannot be restored.
- `svod-engine agents <config.json> [--json]` lists each agent's role, vault grants, tools, `writePaths`, token expiry and
  last write, never a token. It works while the engine runs. `evidence-pack` includes it as `agents.json`.
- `svod-engine review-digest <config.json> [--since <date>] [--json]` lists the notes waiting for review, who proposed
  them and for how long, without note text. It needs the vault lock, so run it on a clone or with the engine stopped.
- `svod-engine lint --code-root` also warns (`changed-code-ref`) when a file a note names was committed more than a day
  after the note. The exit code does not change.
- `GET /api/v1/memory/review` items carry optional `agent`, `author`, `changedAt` and `waitDays` from each note's latest
  commit, by the same rules as `svod-engine review-digest`. The reference web viewer and the Obsidian review plugin show
  them on waiting rows; the web viewer now labels the note's `source` text as "source" instead of "by".
- `svod-engine init` ends with the next steps: the start and `doctor` commands with the real config path.
- The reference web viewer opens a waiting memory in full beside the note it supersedes or contradicts, with the changed
  lines marked; approval applies to the version shown. No App API or contract change.
- `svod-engine import-claude-memory --review`: imported notes are `status: provisional` with a reviewable `type`, wait
  in the Memory review queue and stay out of default search and `context_pack` until approved. Without the flag note
  text is unchanged. The command now refuses unknown options and extra arguments instead of ignoring them or taking
  an option as the `into` folder.
- The reference web viewer can approve or decline several waiting memories at once, each still its own review request
  and commit. No App API or contract change.

### Changed

- The macOS binaries are built on the project's own Mac. The native binary still runs on macOS 15 and later.

### Docs

- New guides: a docs map with a glossary, sizing and capacity, incident response for a leaked or misbehaving token,
  leaving Svod, a team adoption playbook, a demo script, and a comparison with Supermemory.
- New example: configuration and volume layout for a shared engine in a container (`examples/docker-compose`).

## v1.37.0 — 2026-12-20 (App API contract 0.43.0, additive)

A team can sign in to the App API through its OIDC identity provider, and agents can be limited to the folders they may
write in. Agent audit logs can be rotated without losing the hash chain, and `evidence-pack` collects the reports an
audit asks for. New importers cover ChatGPT and Claude.ai saved memory and JSON Lines, `init --demo` seeds a sample vault, and
any note can be reverted to an earlier version in one step. A large set of buyer, migration and operations guides
ships with it.

### Added

- OIDC sign-in for a shared team: an optional `oidc` config block (`issuer`, `clientId`, and optionally `jwksUri`,
  `emailClaim` and `requireEmailVerified`) makes the App API accept an RS256 ID token from the company identity
  provider as a bearer credential, matched to a configured user by email. Off unless `oidc` is set. See ADR-0022.
- Optional `agents[].writePaths` (vault folders such as `projects/x`): every mutating MCP tool refuses a path outside
  them. Reads are not limited and the list never widens the agent's role; unset means anywhere.
- `svod-engine import-chat-memory <config.json> <export> --from chatgpt|claude [into] [--review]` (engine stopped)
  imports saved memory from a ChatGPT or Claude.ai export as notes.
- `svod-engine import-jsonl <config.json> <file.jsonl> [into] [--review]` (engine stopped) imports a JSON Lines file,
  one note per line.
- `svod-engine init [dir] [--embedder none|onnx-local] --demo` also seeds the new vault with sample notes.
- `svod-engine lint --orphans` also reports active notes that no other note links to, as warnings that alone keep the
  exit code 0.
- `svod-engine doctor` warns when a vault holds an `.obsidian/` folder: Obsidian's own file changes get committed as
  `external`, so it suggests `.gitignore` entries and keeping Obsidian open on one machine at a time (docs/obsidian.md).
- Examples: an Obsidian review plugin (`examples/obsidian-review-plugin`), Prometheus alert rules and a Grafana
  dashboard (`examples/monitoring`), and a vault CI recipe with a GitHub workflow and a `pre-push` hook
  (`examples/vault-ci`).
- Reference web viewer: a back link in the one-column layout, a sticky section jump bar on phones and tablets, and
  landmarks, an `h1`, a skip link and live announcements for the feed. No App API or contract change.
- The reference web viewer shows the number of memory items waiting for review in the browser tab title as `(N) `,
  so a reviewer can notice them from a background tab or a phone. No App API or contract change.
- `svod-engine audit-rotate <config.json>` (engine stopped): moves each vault's agent audit log unchanged into
  `.svod/audit/archive/` and starts a new log whose first entry is a chained anchor carrying the archived file's last
  hash; nothing is deleted. `audit-verify` now follows the anchors and checks every archived segment, and prints the
  archived segment count.
- `svod-engine evidence-pack <config.json> --out <dir> [--since <date|instant>]` (engine stopped, read-only) writes a
  new dated folder with the `--json` output of `doctor`, `lint`, `audit-verify` and `agent-report`, a `manifest.json`
  (versions, vault ids, audit chain status and head hash, each report's exit code and SHA-256) and `SHA256SUMS`. It
  never writes into a vault or overwrites, and holds no note text. Exits 1 when any included report finds something.
  No App API or contract change.
- Optional `agents[].expiresAt` (ISO-8601 instant): MCP bearer auth refuses the agent's token from then on. It is
  shown in `GET /api/v1/agents`, set through `POST`/`PUT /api/v1/agents`, and cleared with `""` through `PUT`;
  `svod-engine doctor` has a warn-only `expiry` check. An additive App API field; the contract version is unchanged.
- `svod-engine doctor` has a warn-only `grants` check: it flags agents bound to a user that can write a vault the
  user only reads or has no grant on, unbound agents that can write a vault people only read, vaults no agent
  reaches, and agents with no vaults in a multi-vault config. It never changes the exit code.
- Per-vault `readOnly` config flag (default false) for publishing a vault read-only: MCP agents may only call reader
  tools on that vault, whatever their role or grant, including as the target of a cross-vault `move`. App API editors
  and admins, sync and source sync can still change the vault.
- `svod-engine agent-report <config.json> [--since <date|instant>] [--json]` (engine stopped, read-only) shows per
  agent its commits, notes created, changed, deleted, moved and restored, the notes it last changed that wait for
  review, and its audit-log outcomes; commits by people count as one "others" number.
- `POST /api/v1/file/revert` (`{path, revision, expectedRevision}`) writes a note's content at an earlier commit
  back as one new commit by the caller; history is not rewritten. Same 409, 422 and vault-grant rules as
  `PUT /file`. The reference web viewer's diff pane gets a "Restore this version" button.

### Docs

- New comparison pages: [Svod vs Engram](docs/compare-engram.md), [Palinode](docs/compare-palinode.md),
  [git-first memory servers](docs/compare-git-first-servers.md) and
  [small git-backed memory tools](docs/compare-small-git-memory.md); the README links them.
- New migration guides: from [Mem0](docs/migrate-from-mem0.md), [Letta](docs/migrate-from-letta.md),
  [Zep](docs/migrate-from-zep.md), [Markdown memory](docs/migrate-from-markdown-memory.md),
  [Claude Code memory](docs/migrate-from-claude-code-memory.md),
  [ChatGPT and Claude.ai memory](docs/migrate-from-chatgpt-claude-memory.md) and
  [JSON Lines](docs/migrate-from-jsonl.md).
- Buyer and pre-sales pages: [overview for buyers](docs/overview-for-buyers.md), [FAQ](docs/faq.md),
  [cost of ownership](docs/cost-of-ownership.md), [evaluating Svod](docs/evaluate-svod.md),
  [security questionnaire](docs/security-questionnaire.md), [compliance controls](docs/compliance-controls.md) and use
  cases for a [coding agent team](docs/use-case-coding-agent-team.md) and a
  [compliance audit](docs/use-case-compliance-audit.md).
- Operations guides: [connecting clients](docs/connect-clients.md),
  [reviewed-memory quickstart](docs/quickstart-reviewed-memory.md), [troubleshooting](docs/troubleshooting.md),
  [restore from backup](docs/restore-from-backup.md), [vault CI](docs/vault-ci.md),
  [offboarding agents](docs/offboarding-agents.md) and [erasure](docs/erasure-guide.md).
- Memory guides: [layered memory](docs/layered-memory.md), [memory hygiene](docs/memory-hygiene.md),
  [memory poisoning defense](docs/memory-poisoning-defense.md) and the
  [agent prompt playbook](docs/agent-prompt-playbook.md).
- New [upgrade guide](docs/upgrade.md): what to read in the CHANGELOG, what to back up, how to swap the release, check it with `doctor`, `lint` and `audit-verify`, and roll back; `UpgradeDocsConsistencyTest` keeps it tied to the CLI and its links.
- New [Svod vs Hypermnesic](docs/compare-hypermnesic.md) comparison page; every Hypermnesic fact is marked ⚠️ with
  its research date, and `CompareHypermnesicDocsConsistencyTest` keeps its Svod claims tied to `tools/list` and the CLI.

### Changed

- The watcher's path-scoped ingest now skips untracked files listed in `.gitignore` (for example Obsidian's
  `.obsidian/workspace*.json`), so they make no `external` commit, re-index or `commit.created` event. Tracked files
  and engine writes are unchanged. No App API contract change.

## v1.36.0 — 2026-12-13 (App API contract 0.43.0, additive)

Agents get narrower permissions (a READ_ONLY tool set and per-agent tool allowlists), and their actions go into a
hash-chained audit log that admins can read and verify. `svod-engine lint` and `GET /api/v1/lint` check a vault's
health; new installs cover Claude Desktop, Cursor, VS Code, Gemini CLI and Claude Code; and the reference web viewer
gains Sync conflicts, Trash and Audit log panes. Captured session transcripts are no longer embedded, and
`embedder.skipTypes` sets which note types stay keyword-only.

### Changed

- New config key `embedder.skipTypes` (default `["session"]`): notes whose frontmatter `type` is in the list
  are keyword-indexed but never embedded. Matching is case-insensitive; an empty list embeds every note. By
  default this covers captured session transcripts (`type: session`, under `messy/sessions/`): search and
  recall exclude them unconditionally, so their vectors were never read, yet every chunk went through the
  embedder. Skipped notes are not counted as missing vectors and are left out of the theme
  graph, which places notes by their vectors. Removing a type embeds its notes on the next start; adding one
  keeps the vectors already stored until the note changes or a forced re-embed (`reembed`, or a same-dimension
  model switch) drops them. Listing a memory type (`fact`, `policy`, ...) is allowed but takes those notes out
  of the semantic half of search; `remember` still embeds the new memory to classify it. The App API contract
  does not change.
- Procedures wait for review: an agent with `requireReview` (its own, else `memory.requireReview`) now has a
  remembered `type: procedure` stored `provisional`, like a fact or policy, so it shows up in the Memory review
  queue. A new version for a subject records `supersedes:` but leaves the active version live; `remember`
  returns it as `pendingSupersede` instead of `superseded`. Approving it through `POST /api/v1/memory/review`
  activates it and revokes the version it supersedes (setting its `superseded_by`) in one commit under the
  reviewer's name. Declining it leaves the old version active. Procedures from `extract_memories` now also name and,
  once approved, replace their subject's active procedure. Agents without review behave as before. The App
  API contract does not change.

### Added

- MCP `restore` tool (WRITER role): `restore(trashPath, to?, vault?)` brings a soft-deleted note back from
  `.trash/` (the path `delete` returned) to its original path, or to `to` when that path is taken; a taken
  target is a conflict. The restore is one commit credited to the agent and gets an audit entry. MCP now
  advertises 24 tools; READ_ONLY agents do not see it and READER grants are refused. The App API contract does
  not change.
- Claude Code plugin marketplace: `.claude-plugin/marketplace.json` and `.claude-plugin/plugin.json` at the
  repo root, so `/plugin marketplace add FleetQ/svod-engine` then `/plugin install svod@svod` connects Claude
  Code to the local MCP endpoint. The plugin declares the `svod-memory` HTTP server inline and reads its token
  from `SVOD_AGENT_TOKEN`; no token is stored in the repo and the plugin ships no hooks.
  `ClaudeCodePluginManifestTest` keeps its version, server name, URL and docs in line with the engine. The App
  API contract does not change.
- Moving a note between vaults: the MCP `move` tool and `POST /api/v1/file/move` take an optional `toVault`.
  The note is written to `to` in that vault (refused when a note is already there), then soft-deleted to
  `.trash/` in the source vault, checked against `expectedRevision`; links to it in the source vault become
  `[[toVault:to]]` in the same commit. Two commits attributed to the caller, not atomic across repos: if the
  source step fails, the new copy is soft-deleted again, so nothing is lost. Over MCP both vaults' audit logs
  get a `move` entry and the agent needs a writer grant on both. `MoveResult` gains optional `toVault` and
  `sourceTrashPath`; without `toVault` nothing changes. Attachments and other files that are not UTF-8
  Markdown are copied byte for byte.
- `svod-engine stdio [--url <mcp-url>]`: a built-in stdio bridge for MCP clients that only start local
  commands (Claude Desktop). It forwards newline-delimited JSON-RPC on stdin/stdout to a running engine's
  `/mcp` endpoint (`--url`, else `SVOD_MCP_URL`, else `http://127.0.0.1:7518/mcp`) with the bearer token from
  `SVOD_TOKEN`, keeps the `Mcp-Session-Id`, re-initializes and retries once when the engine answers 404, and
  turns a timeout (`SVOD_BRIDGE_TIMEOUT_MS`, default 60000) or an unreachable engine into a JSON-RPC error
  instead of a hang. No Node, npx or `mcp-remote` is needed. `svod-engine init` and the README now give
  Claude Desktop its own `command`/`args`/`env` block, separate from Cursor's `url` + `headers` block. The App
  API contract does not change.
- MCP prompts: the server advertises the `prompts` capability and serves `prompts/list` and `prompts/get` on
  both wire formats (2025-11-25 sessions and stateless 2026-07-28). `recall` is a session-start text: call
  `recent_changes` from `since`, load the rule book with `context_pack` enumerate=true type=policy and
  type=preference, and load `topic` with `context_pack` query=`topic` if given. `save` is a wrap-up text: turn what the session learned into
  `remember` calls, worded for the agent's `requireReview` setting. Both take optional `since` and `topic`.
  A prompt is offered only when every tool it names is offered to the agent (READ_ONLY role and `tools`
  allowlist), so a READ_ONLY agent gets `recall` only; a hidden prompt fails like an unknown one. Prompts are
  static text and never touch a vault. MCP only: the App API contract is unchanged.
- Gemini CLI extension: `gemini extensions install https://github.com/FleetQ/svod-engine`.
  `gemini-extension.json` points at the local engine (`http://127.0.0.1:7518/mcp`) and takes the agent
  token from the `SVOD_AGENT_TOKEN` environment variable, so no token is stored; `GEMINI.md` carries the
  ready-to-paste system prompt. `GeminiExtensionManifestTest` keeps both in line with the engine version,
  `server.json` and the system prompt. The App API contract does not change.
- Opt-in self-containment check for `remember` (`"memory": { "selfContainmentCheck": true }`, default off).
  A memory whose content only makes sense inside the conversation that wrote it is stored with
  `needs-review: true` (its status is kept) and the result lists `selfContainment` findings
  (`rule (line N): 'phrase'`) and a `hint` to rewrite it and `remember` the rewrite with `supersedes`. Rules,
  English and Bulgarian: `relative-time` (yesterday, today, днес, миналата седмица…; not on a line with an
  absolute date), `context-reference` (as discussed above, this session, по-горе…) and `leading-pronoun` (the
  content starts with it/they/he/she, this/that before a verb, то/той/тя/те/това). Fenced code, inline code and
  quoted text are skipped. Deterministic, no model call. The `remember` description now asks for memories that
  read on their own; the `search` description suggests searching each part of a multi-part question. Borrowed
  from MeMo (arXiv 2605.15156), see `docs/design-memo-borrow.md`. Contract: the `needs-review` description is widened (no schema change).
- A vault-wide change feed for agents and clients to catch up on what changed: MCP read tool `recent_changes`
  (`since`, `before`, `max`, `vault`) and App API `GET /api/v1/changes?since=&before=&max=&vault=`. Commits come
  newest first, from HEAD back to `since` (a commit id, e.g. the `head` of the previous call, or an ISO-8601
  instant or date). Each entry has commit, author, email, epochSeconds, message, the `Svod-Agent` agent and the
  changed paths marked `add`/`modify`/`delete`/`rename`/`restore`. A soft delete into `.trash/` is a `delete`, a
  move out of it a `restore`. At most 200 paths per commit (`pathCount`, `pathsTruncated`); page with
  `before` = `nextCursor`. Paths and metadata only; content stays behind `diff`/`get_revision`. The tool is in
  the reader set, so read-only agents and reader grants may call it; vault grants apply as for `history`. An
  unparsable `since` or unknown `before` is `bad_request` / 400. MCP now has 22 tools.
- Line-level blame: MCP read tool `blame` (`path`, `vault`) and App API `GET /api/v1/file/blame?path=&vault=`
  (schemas `FileBlame` / `BlameLine`). Each line of the note at HEAD comes with the commit that last changed it,
  author, email, epochSeconds and, when the commit has one, the `Svod-Agent` agent. Committed history only (not
  the working tree); renames are not followed. A note missing at HEAD is `not_found` / 404. The tool is in the
  reader set; vault grants apply as for `read`, and the App API hides an ungranted vault as 404. MCP now has
  23 tools.
- `svod-engine export-rules <config.json> <AGENTS.md|CLAUDE.md>` (engine stopped) writes the vault's active
  `policy`, `preference` and `procedure` notes into a managed section between `<!-- svod:rules:begin -->` and
  `<!-- svod:rules:end -->` of an agent instructions file outside the vault. Filtering matches context_pack:
  no revoked, provisional, superseded or expired notes, no `private: true` notes or `<private>` spans, nothing
  under `messy/` or a dot-folder. Each rule cites its vault path and last commit. The output carries no
  timestamp, the file is rewritten only when its content changes, text outside the markers is kept
  byte-for-byte, and malformed markers, a missing vault or a target inside any configured vault are refused.
  Markers quoted inside a note are HTML-escaped so they never break the section; titles come from
  private-stripped text too. The write is atomic, keeps the file's mode and goes through a symlinked target
  (also one that dangles because the file it names does not exist yet).
  No contract change.
- Sync merges notes section by section when the line merge conflicts: `FrontmatterMerge` retries a conflicting
  body split at ATX `#` headings (not inside fenced code). Two machines that add different new sections at the
  end of a note, or append to one section while the other inserts a section right after it, now merge cleanly
  instead of opening a sync conflict. A section changed on both sides is line-merged on its own; duplicate
  headings, a section deleted on one side and changed on the other, a base section missing from both sides
  (deleted on both, or its heading renamed or demoted on one side while the other side deleted it), sections
  reordered on the incoming side and overlapping edits inside one section are still conflicts. Merges that are
  clean today are unchanged, and a note whose frontmatter fails to parse on any side, or that was created on
  both machines with no common base (add/add), keeps the plain line merge. Engine only, no contract change.
- Per-agent tool visibility: a READ_ONLY agent is offered only read tools in `tools/list` and cannot reach a
  writing tool, and the optional `agents[].tools` allowlist narrows an agent to the named MCP tools within its
  role; tools outside the list fail like unknown tools.
- `search` and `context_pack` (and the App API search response) report a `withheld` count per reason
  (`revoked`, `superseded`, `expired`, `provisional`) when lifecycle hiding removed matching notes, plus a
  `hint` to retry with `includeAll=true`, so an agent knows a miss may be hidden memory rather than none.
- Agent audit log: agent actions are appended to `.svod/audit/audit.log` as hash-chained entries (each carries
  the previous entry's hash). Admin-only `GET /api/v1/audit` pages through it (filters `agent`, `outcome`,
  `since`, `before`, `limit`), `svod-engine audit-verify <config.json>` checks each vault's chain read-only and
  exits 1 at the first broken line, and the reference web viewer has an admin Audit log pane.
- `svod-engine lint <config.json> [--stale-days N] [--review-days N] [--code-root DIR]` (engine stopped, writes
  nothing) reports, by check name: `expired` notes, `dangling-contradicts` and unresolved `contradiction`,
  `stale` approved notes unchanged for N days (default 180), `pending-review` notes waiting in review longer
  than `--review-days` (default 7), `broken-link` wikilinks, `duplicate` active notes, with `--code-root`
  `missing-code-ref` (an active note naming a repo-relative file missing under DIR), and `secret` (leaked
  secrets already in the vault). It exits 1 when anything is found. Admin-only
  `GET /api/v1/lint[?vault=…&staleDays=…&reviewDays=…]` (all optional; `vault` defaults to the default vault)
  runs the same checks on a running engine, without the code-root and secret checks.
- `--json` on `lint`, `doctor` and `audit-verify` prints one JSON object
  `{command, exitCode, summary, findings:[{check, level, path, message, fix}]}` instead of text; exit codes stay
  the same.
- `svod-engine undo-agent <config.json> <agent> --since <commit|date> [--apply]` (engine stopped) puts every
  path an agent touched since that point back the way it was before the agent first touched it. Without
  `--apply` it only prints the plan; with it, one new commit. History is never rewritten and nothing is
  hard-deleted, and paths someone else changed afterwards are listed and skipped, not merged.
- `svod-engine import-mem0 <config.json> <export.json> [into] [--review]` (engine stopped) imports a Mem0 JSON
  export like `POST /api/v1/import` with `format=mem0`; `--review` stores each memory as a provisional fact that
  waits in the Memory review queue.
- `extract_memories` reads two more export formats: `github-pr` (the JSON of
  `gh pr view <n> --json number,title,body,author,comments,reviews`; bot, empty and template-only entries are
  dropped) and `claude-code` (a Claude Code session JSONL; only user prompts and assistant text are kept).
- MCP resources: the server serves `resources/list`, `resources/templates/list` and `resources/read`: `svod://rules`
  (the active policies and preferences) comes first, followed by one `svod://note/{path}` resource per note
  recall would show the agent in its main vault.
- One-click installs: `svod-engine init` also prints an Add to Cursor (`cursor://`) and an Install in VS Code
  (`vscode:mcp/install`) link. Both use the editor's own scheme, so the token never passes through a web redirect.
- Custom content rules (`contentRules`, off by default): operator regex rules, optionally limited to folders,
  checked on an agent's MCP write, edit and remember. A `reject` match that the call adds refuses the write; a
  `review` match stores the note `provisional` for a person's review.
- Reference web viewer: a Sync conflicts pane and a Trash pane (list and restore) next to Memory review.
- `llms.txt` at the repo root: a short map of the docs for LLM-based tools.

### Security

- Seven new pre-commit secret-scan rules (with `secretScanning` on, a note write containing one is blocked
  before commit): `openai-api-key`, `anthropic-api-key`, `stripe-live-key`, `github-fine-grained-token`,
  `gitlab-token`, `npm-token` and `huggingface-token`. Stripe test keys and publishable keys are not blocked.
  `docs/security-overview.md` now lists every rule id, kept in sync with the code by `SecurityOverviewDocsTest`.
  No contract change.
- Opt-in `personalDataScanning`: an agent write, edit or remember that adds an email address, a `+`-prefixed
  phone number, a valid IBAN or a card number that passes the Luhn check is stored `provisional` and waits in
  the Memory review queue. It reviews, it does not block: nothing is refused or redacted, and findings name the
  rule and line, never the value.

### Changed — reference web viewer usability and accessibility

- Loading and "API key needed" states instead of empty panes, and a Retry button when the engine is unreachable.
- Phones: the page scrolls and keeps focus where it should, and touch targets are at least 44px.
- Screen readers hear status changes, and row buttons name the note they act on (for example "Approve ‹path›").
- The note, diff and three-way merge panels are focusable, named regions, so they scroll from the keyboard and a
  screen reader announces which note or commit they show.
- Touch screens: the search form, the merge editor and the Retry button get 44px targets and 16px text, which also
  stops iOS Safari from zooming on focus.

### Docs — comparisons, guides and migration

- New comparison page `docs/compare-medha.md` (Svod vs Medha, formerly mimir-mcp), with every Medha cell dated and
  checked against the live MCP tool list by `CompareMedhaDocsConsistencyTest`.
- `glama.json` at the repository root (schema and maintainers only) so the Svod listing on glama.ai can be claimed.
- New comparison pages `docs/compare-zep.md`, `docs/compare-statewave.md` and `docs/compare-reviewed-memory.md`,
  and the decision guide `docs/choose-memory-tool.md`.
- New migration guides `docs/migrate-from-supermemory.md` and `docs/migrate-from-basic-memory.md`; the Basic
  Memory comparison and migration pages were refreshed against its v1.1.0 changelog.
- `docs/audit-fence-2026-12-06.md`: a read-only audit of the lifecycle and governance Svod already has and
  what is missing, with code references checked by `AuditFenceDocsConsistencyTest`.

### Docs — Svod vs agentmemory

- New `docs/compare-agentmemory.md` compares Svod with agentmemory by rohitg00 for teams choosing memory for coding
  agents: what both share, where Svod differs, where agentmemory is ahead, what Svod offers instead of hooks
  (`extract_memories` with `format: "claude-code"` and the `recall` MCP prompt), and dated sources. agentmemory facts
  come from research notes and are marked ⚠️ with their date. README '## How it compares', the decision guide
  `docs/choose-memory-tool.md` and `llms.txt` link to it. `CompareAgentmemoryDocsConsistencyTest` checks those links,
  that every Svod tool, extract format, MCP prompt and CLI subcommand it names exists, that it never claims Svod has
  hooks, its tool count, and that every agentmemory fact is marked ⚠️ with a date. The App API contract does not
  change.

### Docs — Svod vs Hindsight

- New `docs/compare-hindsight.md` compares Svod with Hindsight by Vectorize: what both share, where Svod differs,
  where Hindsight is ahead, and dated sources. Hindsight facts that were not confirmed from a primary source are
  marked ⚠️. README '## How it compares' links to it, and `CompareHindsightDocsConsistencyTest` checks its sections,
  its MCP tool count against the live tools/list, its dated sources, and that every Hindsight cell in its comparison
  table is marked ⚠️ with a date. No contract change.

## v1.35.0 — 2026-11-26 (App API contract 0.42.0, unchanged)

### Added

- `svod-engine import-claude-memory <config.json> <memory-dir> [into]` (engine stopped) imports a Claude Code
  auto-memory folder under `into` (default `claude-memory`), one note per memory file. Frontmatter is kept; when
  it has no `tags`/`tag` key, a `tags: [claude-memory, <type>]` line is added, the type taken from `metadata.type` or
  `type`. `[[name]]` links to another memory's frontmatter `name` become resolvable `[[path|name]]` wikilinks.
  The top-level `MEMORY.md` index is not imported. Same walk, batch commits, idempotency and no-overwrite rules
  as the other imports. No contract change.
- `svod-engine eval <config.json> <golden.jsonl>` (engine stopped) scores search on your own vault against a golden
  set: recall@1/5/10, nDCG@10 and MRR for HYBRID, KEYWORD and SEMANTIC (SEMANTIC skipped with embedder `none`), per
  `# Section` group, with the embedder and reranker from the config. It writes no notes and makes no commits; the
  index may catch up to HEAD as at engine start. Gains paths that are not notes at HEAD are warned about, and a
  held index gives "stop the engine first". `RetrievalEval` and `GoldenSetFile` are now also compiled into the engine
  (`src/main`, same package and API) so the CLI can use them. Sample file `examples/golden.sample.jsonl`; new page `docs/retrieval-quality.md` with the leg P baseline,
  kept in sync by `RetrievalQualityDocsTest`. No contract change.
- `svod-engine digest <config.json> [folder...]` (engine stopped) writes a generated `index.md` (the folder's notes
  as `[[wikilinks]]` grouped by subfolder, with title, last change date and author/agent) and `log.md` (the
  folder's commits from git, newest first: UTC date, author/agent, message) into each named folder, or every
  top-level folder with notes when none is named. Both files land in one guarded `digest: <folder>` commit by
  `svod`; the output depends only on git history, and digest commits and commits that changed only the digest
  files are left out of `log.md` (the newest 200 other commits are kept), so a re-run with nothing new makes no
  commit, however long the folder's history. A file without the `generated: svod-folder-digest` frontmatter marker is never
  overwritten (the folder is reported as skipped). No contract change.

### Docs — Svod vs Letta Context Repositories

- New page `docs/compare-letta.md`: what Svod and Letta's git-backed Context Repositories share, where Svod
  differs, where Letta is ahead, with dated sources and ⚠️ on unconfirmed facts. Linked from README
  "How it compares".
- README "How it compares": the Letta "Full version history / diff" cell said ❌ while the same column names
  git-backed Context Repositories; it now says ⚠️ via Context Repositories (newer, opt-in).
- `ReadmeConsistencyTest` checks the link to the new page, that the file exists, and the corrected Letta cell.

### Fixed

- MCP: a GET (the server-to-client SSE stream) on an unknown or evicted session now gets HTTP 404.
  Ktor's `sse {}` sent 200 `text/event-stream` before the session check ran, so the log said 404 while
  the client saw an empty stream that ended cleanly and reopened it about once a second, forever
  (two laptop clients from 24.11.2026). The session is now checked before the stream starts. No
  contract change.

## v1.34.3 — 2026-11-21 (App API contract 0.42.0, unchanged)

### Fixed

- **`user.home` in a native binary without a passwd entry.** A container run with `--user <uid>` (the hosted team
  engines) has no passwd entry for that uid; the JVM then takes `user.home` from `$HOME`, a native image sets it to
  `"?"`. That broke logback's rolling file (`PatternSyntaxException` on `?/.svod/logs/...`) and made JGit log
  `Cannot save config file '/?/.config/jgit/config'` on every start, and would have put every `~/.svod` default
  under `?/`. `main` now uses `$HOME` when `user.home` is missing or `"?"`, as the JVM does.
- `PrincipalAuthTest` (audit lines) failed now and then on CI: an API audit line is written when its request
  completes, after the response is sent, so two back-to-back requests can be logged in either order. The test now
  matches lines by content; the docs of `AppApiAuth` say the log follows completion order.
- CI: Gradle now resolves plugins from Maven Central first and the Gradle Plugin Portal second. The portal failed to
  resolve `org.graalvm.buildtools.native` twice on 2026-11-21.

## v1.34.2 — 2026-11-21 (App API contract 0.42.0, additive)

### Added — Notion export import

- `svod-engine import-notion <config.json> <notion-export-dir> [into]` (engine stopped) and `POST /api/v1/import`
  with `format: notion` (contract 0.42.0, additive: `notion` joins the `format` enum) import an unzipped Notion
  "Markdown & CSV" export under `into` (default `notion`). Same walk, batch commits, idempotency and
  no-overwrite rules as the Obsidian import, plus: the 32-hex page id is removed from every file and folder
  name (siblings whose cleaned names would collide keep their original names); relative links to exported
  pages (percent-encoded, `../` too) become `[[path|text]]` wikilinks, with any `#block` fragment dropped;
  links to attachments point at the renamed paths. Database CSV files are not imported and are listed in
  `skipped`. Not an MCP tool.

### Fixed — native binary: slow note reads, and SIGTERM killed it without a shutdown

- **Every child process cost ~7 ms in the native binary.** GraalVM CE 23 sets
  `jdk.lang.Process.launchMechanism=FORK` at startup (overwriting `-D`), because the JDK's `posix_spawn`
  path needs the `jspawnhelper` executable. A full `fork` copies the page tables of the whole engine
  (strace: `clone` 3.1 ms and the child's `execve` 4.8 ms, vs 0.5 ms and 0.07 ms on the JVM). A note read
  runs `git log` twice (author and last editor), so it took 13.4 ms against 7.6 ms on the JVM. On Linux the
  native binary now uses `VFORK` (the address space is shared until `exec`): note read 5.5 ms, file
  history 3.0 ms (JVM 7.6 / 4.0). macOS keeps `FORK`; JDK 23 rejects `VFORK` there. The JVM is unchanged.
- **SIGTERM killed the native binary at once.** A native image installs no SIGTERM/SIGINT handlers unless it
  is built with `--install-exit-handlers`, so `systemctl stop` and `docker stop` ended it with exit -15 and
  the shutdown hook (vault close, index flush, write queue) never ran. Now it exits 143 after the hook, as
  the JVM does.
- The native smoke test now fails when SIGTERM does not shut the engine down cleanly, and prints the cost of
  a `git` spawn.

### Changed — native binaries are built with Oracle GraalVM and Profile-Guided Optimization

- With the two fixes above, the rest of the native gap was compiled code quality without a JIT (tree 1.5×,
  write 1.3×, multi-word search 1.4× slower than the JVM on GraalVM CE). The release now builds the native
  binaries with **Oracle GraalVM 23**. On Linux it builds an instrumented binary, runs
  `.github/scripts/pgo-workload.py` on it to record a profile, and builds the shipped binary with `--pgo`.
  Windows gets `-O3`, because it has no SIGTERM to make the instrumented binary write its profile. macOS gets a
  plain build: the instrumented build ran out of the macOS CI runner's 7 GB memory in v1.34.2-rc1.
- Licence: Oracle GraalVM is under the GraalVM Free Terms and Conditions (free, production use allowed,
  redistribution allowed if not for a fee). The native binaries carry GFTC-licensed parts; the engine source stays
  Apache-2.0 and the app-image (GraalVM CE 21) is unchanged.
- `-Psvod.nativeArgs="..."` passes extra arguments to native-image.

Measured on Friday (5 000-note vault, `embedder: none`, p50 of 200 calls; JVM in brackets). VFORK alone (CE):
note read 5.5 ms (7.6), file history 3.0 (4.0). The shipped pipeline (profile from `pgo-workload.py`, measured
with a different workload): search 2.6–3.1 ms (4.0–4.3), note read 5.2 (7.6), tree 29.1 (24.6), write 20.9
(18.5), RSS 115 MB (352). One host, single runs; an independent re-run on a busier host saw the same direction
(PGO faster on search, reads and tree, slower on writes, about a third of the memory).

## v1.34.1 — 2026-11-20 (App API contract 0.42.0, unchanged)

### Fixed — the native binary starts and serves a vault

- The Linux native binary (`svod-engine-linux-x64`, built since v1.30.0) crashed at startup: Lucene's
  memory-segment `MMapDirectory` needs the Foreign Function API (`UnsupportedFeatureError ... ForeignAPISupport`);
  with FFM enabled it still failed on `Arena.ofShared not supported` (GR-52276) on GraalVM CE 23. The native
  binary now sets `org.apache.lucene.store.MMapDirectory.enableMemorySegments=false` at startup, so Lucene
  memory-maps its files through `MappedByteBuffer`. The JVM build and the app-image keep memory segments.
- Classes that are only loaded by name had no reflection metadata (`ConcurrentMergeScheduler`,
  `io.sentry.logback.SentryAppender`, Lucene codecs, jgit, logback). That part is committed as
  `META-INF/native-image/dev.svod/svod-engine/reachability-metadata.json`, recorded with the tracing agent
  over a start, search, write and MCP session on a JVM.
- Ktor and the MCP SDK look kotlinx.serialization serializers up reflectively, so every `@Serializable` DTO
  needs reflection metadata; the committed file covered 6 of them and most endpoints failed with
  `Serializer for class 'X' is not found`. The Gradle task `generateSerializationMetadata` now generates the
  entries from the compiled classes on every build: each `@Serializable` class in the engine, the MCP SDK and
  kotlinx-serialization-json, with its `Companion` and `$$serializer`. A new DTO needs no manual step.

### Added — a native smoke test that runs the built binary

- `.github/scripts/native-smoke.py` starts a native binary on a real vault (`embedder: none`), waits for
  `/ready`, then checks keyword search, write/read-back/search, 30 App API GET endpoints (including the
  reference viewer's first calls), a 404 error body, a 409 conflict body, a file move, memory capture,
  reindex, the `/api/v1/events` WebSocket upgrade and 13 MCP tool calls, and fails on `UnsupportedFeatureError`,
  `ClassNotFoundException` or `SerializationException` in the log. The release workflow runs it right after
  the native build and deletes a binary that fails it before the upload step; `ci.yml` has a `native-smoke`
  job that builds and runs it. Not yet checked on macOS and Windows binaries.

## v1.34.0 — unreleased (App API contract 0.42.0, additive)

### Added — `svod-engine doctor`

- `svod-engine doctor [config.json]` checks a setup without changing anything and prints one `ok` / `warn` /
  `FAIL` line per check, each warn or fail with a one-line fix; it exits 1 when any check fails. It covers a
  missing or malformed config, every validation error, no agents, secret refs (`env:`/`file:`/`keychain:`)
  that don't resolve, missing TLS keystores, vault folders that are missing, not writable or not yet git
  repos, busy App API / MCP ports and an engine that is already running, and an `onnx-local` model that is
  not downloaded yet. It never writes to the vault, the config, the discovery file or the model cache, and
  never prints a secret value. CLI only, no contract change.

### Added — the reference web viewer works against a shared engine

- `GET /api/v1/events` also takes the personal key as an offered WebSocket subprotocol,
  `["svod.events", "svod.key.<key>"]`, and answers with `svod.events` (contract 0.42.0, additive). A browser
  cannot set `Authorization` on a WebSocket, so before this the viewer could not follow a shared engine
  (`localAdmin: false`). Only on this route; a wrong key is 401 and audited like a wrong header.
- The viewer has an API key field (kept in `sessionStorage`, this tab only, per engine URL) and sends the key on every call. It
  says "API key needed" or "key rejected" instead of reconnecting forever. Its default engine URL keeps the
  page's path prefix, so a viewer served under `/t/<team>/` talks to that engine.
- The install (`installDist`, release archives) carries the viewer as `web-viewer/`, so a hosted engine can set
  `webViewerPath` to `<install>/web-viewer` without a checkout. svod-web serves it at `/t/<team>/`.

## v1.33.0 (App API contract 0.41.0, additive)

### Fixed — reference web viewer usability and accessibility

- While the engine is unreachable, the offline overlay now starts below the header, so the engine URL can be
  changed; before, a wrong URL left only Retry against the same URL.
- Feed rows, search results and note history commits can be reached with Tab and opened with Enter or Space,
  with a visible focus ring. The engine URL field has a label.
- Text, agent badges and input placeholders are at least 4.5:1 against their background in both themes
  (`--ink-faint` was 3.1-3.6:1, placeholders used the browser default, reviewed rows were faded with
  opacity), and a light theme follows `prefers-color-scheme`. The header fits at 390px width; the `⌘`
  mark next to the name is gone.
- A conflict row says "conflict" instead of relying on a red border; the "→ diff" hint stays on the row's
  line; an agent keeps the same badge colour across reloads (hash of the name); the row animation respects
  `prefers-reduced-motion`; the diff drops git's `diff --git`/`index` header lines.
- Viewer-only: the engine and the App API contract do not change.

### Added — `GET /api/v1/stats`

- Engine-admin-only, read-only counters for the platform owner (contract 0.41.0, additive): engine `version`,
  `contract`, `startedAt`, per vault `{id, notes, bytes, lastCommitAt}`, the number of configured `agents`, and
  `lastAgentRequestAt` (newest authenticated MCP request by any agent since process start, in memory; omitted
  until the first one). Counters and timestamps only: never note content, paths, titles, author names, emails or
  agent names/ids. A non-admin key is 403, no key on a shared engine is 401, the keyless loopback UI is allowed.
  `bytes` is the vault working tree without `.git/` and `.svod/`; `notes` counts `.md` files outside
  dot-directories (so `.trash/` is excluded). The walk does not go through the write actor.

### Added — Basic Memory project import (CLI)

- `svod-engine import-basic-memory <config.json> <basic-memory-dir> [into]` imports a Basic Memory project
  with the Obsidian import's walk, batch commits, idempotency and no-clobber rules. Frontmatter, observation
  lines and relation lines are copied verbatim; a `[[wikilink]]` that does not already resolve but matches the
  frontmatter `title` or `permalink` of exactly one imported note becomes `[[path/without-ext|Original]]`, so it
  resolves in the graph while reading the same. Ambiguous or unmatched links are left as-is. CLI only: no App
  API or contract change.

### Added — Mem0 export import

- `POST /api/v1/import` takes an optional `format` (`obsidian`, the default, or `mem0`; contract 0.41.0,
  additive). With `mem0`, `source` is a local Mem0 JSON export (a top-level array, or an object with a
  `results` or `memories` array, at most 64 MiB) and each memory becomes one note at `‹into›/‹mem0 id›.md`
  (`into` defaults to `mem0`) with `source`, `mem0_id`, `created`/`updated`, the user/agent/app/run ids,
  `tags` (`mem0` plus the categories) and `mem0_metadata` in the frontmatter. The path depends only on the
  id, so a re-run is idempotent and makes no commit; a note that differs locally is skipped, never
  overwritten. Malformed entries (no id, unsafe id, blank memory, duplicate id) are listed in `skipped` as
  `entry i: reason`. An invalid export or an unknown `format` is a 400. Still admin-only, not an MCP tool.

### Added — point-in-time recall (`asOf`)

- The MCP `search` and `context_pack` tools take an optional `asOf`: an ISO-8601 instant, or a date meaning the
  end of that UTC day. The engine answers from the last commit on HEAD's first-parent line at or before that
  time (a commit that came in through a merge counts from the merge): a temporary in-memory keyword (BM25) index
  of that commit's markdown, lifecycle filters (revoked / provisional / superseded / expired) judged at that
  time, and that commit's note text and provenance in `context_pack` blocks. Both results carry an `asOf`
  object `{requested, commit, commitEpochSeconds}`; `commit` is null when the vault had no commit yet.
- As-of recall is keyword-only (old text has no vectors), so a hybrid/semantic request reports `degraded:
  ["semantic"]` when the vault has an embedder. `asOf` with `graphExpand` is a bad request, and an unparsable
  `asOf` is too. The last snapshot is cached by commit id. Calls without `asOf` behave as before. The App
  API contract does not change.

## v1.32.0 — unreleased (App API contract 0.40.0, additive)

### Added — Memory review pane in the reference web viewer

- `examples/web-viewer` has a **Memory review** pane: it lists the queue from `GET /api/v1/memory/review`
  (title, path, excerpt, type/status, confidence, needs-review/contradicts badges, source) and approves or
  declines a memory through `POST /api/v1/memory/review` with its `expectedRevision`. A row acted on in
  this session offers Reopen. A stale revision (409) reloads the list; a 401/403 says a writer or admin
  is needed. The list reloads on review/remember commits and index updates. Viewer-only: the engine and
  the App API contract do not change.

### Added — `svod-engine init`

- `svod-engine init [dir] [--embedder none|onnx-local]` writes a new, valid `dir/config.json` (default
  `~/svod`): the vault in `dir/vault`, loopback ports 7517/7518, secret scanning on, and one `WRITE` agent
  with a random 256-bit token (`sva_…`). It never overwrites an existing config (the file is created
  with `CREATE_NEW`), and on POSIX the file is owner-only (`rw-------`). The default embedder is `none`.
- It then prints the start command, a ready-to-paste Claude Desktop / Cursor `mcpServers` entry, a
  `claude mcp add --transport http …` line and the system prompt, all filled in with the new token.
  The App API contract does not change.

### Added — `--help`, `--version` and a no-agents startup warning

- `svod-engine --help` (`-h`, `help`) prints usage for run, `import` and `clone`; `svod-engine --version`
  (`-V`, `version`) prints the engine and App API contract versions. Both exit before any config is read.
  An unknown option prints the usage to stderr and exits with status 2.
- The startup banner names the engine version, and warns (stdout and stderr) when the config has no
  agents: every MCP client is rejected until one is added to `agents[]` or from the app
  (`POST /api/v1/agents`). The engine still starts. The contract does not change.

### Added — sync through a plain git branch (`syncBranch`)

- Per-vault `syncBranch` (`PUT /api/v1/settings/backup`, returned by `GET /api/v1/sync/config`; also the
  `backup.syncBranch` config field). When set, two-way sync uses `refs/heads/<syncBranch>` on the remote
  as its canonical ref instead of `refs/svod/sync/<vaultId>`. Pushes are non-force; commits a person
  pushes to that branch with plain git are fetched and merged by the normal 3-way merge. The branch is
  created by the first push when the remote has none.
- With `syncBranch` set the engine never force-pushes the browsable `main` mirror (which would destroy the
  person's commits); the sync branch itself is the browsable branch. The one-way backup mirror is skipped too.
- Validation (422 `invalid_sync_branch` on the API, an error at config load): empty, a leading `-` or `+`,
  `HEAD`, `@`, a `refs/` prefix, non-ASCII, whitespace or control characters, `..`, `@{`, a trailing `/` or
  `.lock`, and anything `Repository.isValidRefName("refs/heads/<name>")` refuses.
- `svod-engine clone <remote> <dest> <vaultId> [--branch <name>]` clones that branch instead of the sync ref.
- Unset (the default) behaves exactly as before.

### Added — trash listing and purge

- `GET /api/v1/trash` lists everything under `.trash/` in the `/tree` shape, paths keep the `.trash/`
  prefix (contract 0.40.0, additive). Same access as `/tree`. File nodes also carry `originalPath` and
  `deletedAt` (ISO-8601), read from the soft-delete commit; both are omitted when history does not record them.
- `DELETE /api/v1/file?path=.trash/…` permanently removes a trashed file in one attributed commit
  (`purge: <path>`; history keeps it). Engine admins only (an editor gets 403); a path that leaves
  `.trash/` is 400. `expectedRevision` is optional for a purge (checked when given). Any other path
  soft-deletes exactly as before.

### Added — why a sync fails, and an SSRF guard for hosted engines

- `lastError` (nullable string) on `GET /api/v1/sync/status` and `GET /api/v1/sync/config` (contract 0.40.0):
  the last sync transport failure as `<phase> failed: <cause>` (for example `fetch failed: ...`), so an admin
  can tell a rejected token from a missing repository. Admins only (members get no field). Any URL in it is
  cut to host/path (no scheme, userinfo, query or fragment) and token-shaped values are masked. A cycle that
  ends in sync clears it.
- Config `denyPrivateRemotes` (default `false`), for hosted engines. When `true`:
  - A sync/backup remote (after `Secrets.resolve`) must be an `https` URL naming a DNS host. It is parsed with
    JGit's `URIish` and must give the same scheme and host to `java.net.URI` and `java.net.URL`. Refused: other
    schemes (`http`, `file:`, `ssh`, `git`, `git@host:path`, plain paths), IP literals in any spelling (dotted,
    decimal, octal, hex, bracketed), trailing-dot hosts, fragments, backslashes, userinfo holding `@ ? # /`.
  - The name must resolve only to public addresses. Refused: loopback, private (RFC1918), link-local
    (169.254/16, fe80::/10), unique-local (fc00::/7), CGNAT (100.64/10), benchmarking (198.18/15), reserved
    (240/4, incl. 255.255.255.255), multicast, unspecified, and IPv6 forms that carry an IPv4 address or one of
    these (IPv4-mapped, IPv4-compatible `::a.b.c.d`, NAT64, 6to4, Teredo). Cloud metadata endpoints fall in
    these ranges. The name is checked before every sync cycle and backup push.
  - The check above and the transport resolve the name separately, so a name can change answer in between
    (DNS rebinding). To close that, every HTTPS connection JGit opens checks the peer address it actually
    connected to, inside the TLS handshake and before any request or credential is sent. Plain http has no
    such hook, which is why `https` is required. Residual risk: with a JVM forward proxy the checked peer is the
    proxy, not the git host.
  - HTTP redirects are not followed (`http.followRedirects=false`).
  - The embedder endpoints (`PUT /embedder`, `POST /embedder/test`, `POST /embedder/models`, admin only) check
    an endpoint the request supplies with the same rules (422 when refused). Their HTTP client gives no hook
    for the connected address, so for embedders the check is at request time only.
  - A refused remote is an ordinary failed cycle: status `offline`, `lastError` = `remote check failed: remote
    host not allowed` (or `fetch failed: ... remote peer address not allowed` from the connect-time check).
- Embedder API keys: a request that names an endpoint other than the configured one never reuses the configured
  `apiKeyRef`; it sends its own ref or no key. With `denyPrivateRemotes` on, a request-supplied `apiKeyRef` must be
  a `file:` secret created by `POST /api/v1/secrets` under a name starting with `embedder-` (canonical path inside
  the engine's secrets directory, symlinks resolved); `env:`, `keychain:` and other paths are 422. In the same
  mode a sync/backup remote given as a Secrets ref must be a `git-remote-…` secret, so neither kind can stand in
  for the other.
- Embedder probe errors (the 409 of `PUT /embedder`, `error` of `POST /embedder/test`) carry the exception type
  and message with URLs cut to host/path and tokens masked, never the raw text.

### Fixed

- `PUT /api/v1/embedder` could answer 409 `JsonDecodingException` at random: the index meta file was rewritten in
  place (truncate, then write) by the background embedder swap while the request read it. It is now written
  atomically (temp file + rename).

### Upgrade and rollback

- Before rolling a vault that has `syncBranch` set back to an engine older than 1.32.0: turn sync off for that
  vault or clear `syncBranch` first. An older engine ignores the field, syncs through `refs/svod/sync/<vault>`
  and force-pushes its mirror to `main`, which overwrites commits people made on that branch.

## v1.31.0 — unreleased (App API contract 0.39.0, additive)

### Added — team sharing: people behind agents, roles on vault grants (ADR-0020)

- `agents[].user` binds an agent to a person in `users[]` (the ADR-0019 list). Validation refuses a
  binding to an unknown user.
- `agents[].vaults` entries may be `{vault, role}` with role `reader` | `writer` | `maintainer`; a bare
  vault id keeps working. A config that uses neither is read and written exactly as before.
- App API: `Agent`, `CreateAgentRequest`, `UpdateAgentRequest` carry `user` and `vaultRoles`
  (contract 0.39.0, additive). In an update, `user: ""` unbinds and dropping a vault drops its role.
- A bound agent's commits are authored by the person (`name <email>`) with a `Svod-Agent: <agentId>`
  trailer; unbound agents commit exactly as before. A person bound by an agent cannot be deleted;
  renaming a person updates their agents' author.
- Roles are enforced in the MCP grant resolver for agents that opt in (bound, or any `{vault, role}`):
  `reader` reads, `writer` also writes/edits/moves/deletes/remembers, `maintainer` also promotes. A bare
  vault id means `writer` for such an agent; global `READ_ONLY` caps every grant. Agents that do not opt
  in keep today's behaviour, `promote` included.
- MCP `read` and App API `GET /file` return `author` and `lastModifiedBy` (from git); history entries
  carry `agent` (contract 0.39.0, additive).
- `docs/runbook-central-instance.md` and `dist/central-docker/` (container + systemd + nginx vhost).
- `publicMcpUrl` (config): the URL `GET /agents` reports as `mcpUrl` when the engine sits behind a proxy.
- An admin user whose key file cannot be read is logged as `ADMIN user ... skipped`, so a provisioning mistake is visible.

### Fixed

- The `Svod-Agent` trailer is engine-owned: a path containing a line break can no longer put one in a
  commit message.
- An open MCP session is closed when its agent's identity changes (role, grant, person, deletion) and
  answers only to the agent that opened it; before, a revoked role lasted until the session went idle,
  and a leaked session id worked with another agent's token.

## v1.30.0 — 2026-11-10 (App API contract 0.38.0, additive)

### Changed — memory review is per agent and off by default

`memory.requireReview` was one switch for the whole engine and defaulted to `true`, so on a shared
engine every agent's fact/policy waited for a person, whoever wrote it.

- New `agents[].requireReview` (`true` | `false`, optional). An agent's own value wins; an agent
  without one follows `memory.requireReview`.
- **The default of `memory.requireReview` is now `false`.** An engine whose config does not set it
  stops queueing agent-written fact/policy. To keep the old behaviour, set
  `"memory": { "requireReview": true }`, or `requireReview: true` on the agents that should wait.
- With review off nothing waits any more: an `UNCERTAIN` memory is stored `active` with
  `needs-review: true` (still listed by `GET /memory/review`), and a `CONTRADICTION` is stored
  `active` with its `contradicts:` link. Before, both stayed `provisional`.
- The MCP instructions and the `remember`/`promote` descriptions are built per session from the
  agent's effective setting.
- App API: `Agent`, `CreateAgentRequest` and `UpdateAgentRequest` carry `requireReview`
  (contract 0.38.0, additive). In an update, omitted or null leaves it unchanged.

## v1.29.1 — 2026-10-28 (App API contract 0.37.0, unchanged)

### Fixed — sync no longer round-trips incoming files through text

A diverged 3-way merge read every incoming file from git as a UTF-8 string and wrote it back as
UTF-8 bytes. Markdown was unaffected, but an attachment (PNG, PDF, archive) taken from a peer had
every invalid byte sequence replaced by U+FFFD, so the image arrived corrupted. A fast-forward was
never affected; only a merge where both machines had changes of their own.

- The merge plan and `applyMerge` carry exact blob bytes (`SyncGit.readBytes`). The secret scanner
  still reads a text decoding of incoming content; what is written is always the original bytes.
- Covered by a test that adds and then changes a non-UTF-8 file on one machine while the other has
  its own edits, and checks the bytes on arrival.

## v1.29.0 — 2026-10-28 (App API contract 0.37.0, unchanged)

Three fixes for a two-way sync that stood still for 12 days and an MCP server that kept every
session it ever opened. No change to the App API contract, the vault format or existing configs.

### Fixed — a merge that carries a soft delete no longer fails, and a failed merge leaves no trace (#39)

Soft delete moves a note under `.trash/` and commits it, so a diverged merge legitimately contains
`.trash/` paths. `applyMerge` validated them with the user-write guard and threw
`IllegalArgumentException: reserved top-level path: '.trash'` on every poll, so the vault stayed
diverged. Worse, the files written before the throw stayed in the working tree and the next cycle
committed them as `external: ingest working-tree changes`, a plain commit with no merge parent.

- Merge paths come from git history and are checked with `VaultPath.ofHistory`: `.trash/` merges like
  any file; `.git` and `.svod/` stay refused. User writes keep the old guard.
- An incoming change under `.svod/` (git-ignored, per-machine engine state) is never taken from a
  peer: the local side is kept and a WARN names the paths.
- `applyMerge` validates every path before touching the tree, and if a write, delete or the commit
  fails part way, it puts back the files it already changed. Nothing is left for the next ingest.
- A vault that already has such a half-applied merge committed as `external` merges cleanly on its
  next cycle: hunks that are identical on both sides are not a conflict (covered by a test).

### Fixed — a sync held on conflicts, or unable to reach its remote, is no longer silent (#38)

- While open conflicts hold the sync, the engine log says so at WARN once an hour per vault, with
  the conflict count, how long it has been held and the first paths: `sync of '<vault>' is held on 2
  unresolved conflict(s) for 26h 4m (since …)`.
- A failed fetch or push is logged with its cause at once, then at most once an hour while it keeps
  failing (with how long the vault has been out of sync); a cycle that ends in sync again says so.
  Before, a failing fetch logged on every cycle and a push error was logged only inside the git layer.
- `/metrics` (Prometheus) has two new per-vault gauges for synced vaults:
  `svod_sync_held_seconds{vault}` (age of the conflict hold, 0 when none is open) and
  `svod_sync_out_of_sync_seconds{vault}` (time since the last cycle that ended in sync, 0 when in
  sync). Both count from the first such cycle since the engine started.

Sync behaviour is otherwise unchanged.

### Fixed — idle MCP sessions are evicted (#37)

A session-based (2025-11-25) MCP client that exits without `DELETE` (Ctrl+C, a closed terminal) left
its session in memory for the life of the process; one engine had 3344 after 12 days. Sessions with
no request for `mcp.sessionIdleMinutes` (default 30) are now closed and dropped by a sweep. A request
in progress keeps its session; an open SSE stream alone does not. A client that comes back gets 404
and re-initializes, as after a restart. `/metrics` reports `svod_mcp_live_sessions`. Stateless
(2026-07-28) requests keep no session and are not affected.

New engine config setting, read at startup (optional, existing configs need no edit):

```json
"mcp": { "sessionIdleMinutes": 30 }
```

## v1.28.0 — 2026-10-16 (App API contract 0.37.0)

### Added — memory review can be turned off (`memory.requireReview`)

`remember` stored every fact and policy as `provisional`. Search, `context_pack` and the rule book
hide a provisional memory until a person approves it in the Svod app, and there was no way to switch
that off.

New engine config setting, read at startup:

```json
"memory": { "requireReview": false }
```

- `true` (default, also when the key is missing): nothing changes. Fact/policy enter `provisional`.
- `false`: fact/policy enter `active` and are found by search at once. A memory classified
  `UNCERTAIN` (`needs-review: true`) or `CONTRADICTION` still enters `provisional` and waits in the
  review queue. DUPLICATE and UPDATE behave as before, and a `status` passed by the caller still wins.
- The MCP server instructions and the `remember`/`promote` tool descriptions follow the setting, so an
  agent is not told that its facts wait for a person when they do not.
- `GET /api/v1/settings` reports the value as `memory.requireReview` (contract 0.37.0, additive), so
  the app can show it.

## v1.27.1 — 2026-10-09 (App API contract 0.36.0, unchanged)

### Fixed — a sync no longer hangs forever on a remote that stops answering

A poll sync of the `personal` vault sat in phase `fetch` for about 19 hours (laptop, engine 1.27.0).
The thread was blocked in a TLS socket read inside jgit's HTTP fetch. No jgit network call had a
timeout, and jgit's default is to wait forever. Cancelling the coroutine does not interrupt a
blocking socket read, so the cycle never ended, and every later sync, including a manual
`sync/now`, stayed `pending` behind it. Only a restart of the engine got it moving again.

Every fetch and push of the sync (canonical ref, browsable `main` mirror, backup push) and the fetch
in `svod-engine clone` now time out after 120 seconds without data. For HTTP(S) jgit applies this to
both the connect and each read. A timed-out fetch or push ends the cycle as `offline`, the next cycle
runs normally, and the engine log now says why (`sync of '<vault>': fetch failed, remote marked
offline: SocketTimeoutException: Read timed out`) instead of nothing.

## v1.27.0 — 2026-10-08 (App API contract 0.36.0)

Fixes a two-way sync that sat in `conflicts` for four days (08.10.2026): a session note from the
other machine quoted the private-key header line in a code review, was quarantined, and could not be
resolved.

### Fixed — a quarantined conflict can now be resolved

`POST /conflicts/resolve` took only content, and that content went through the secret-scanned
write, so the incoming version could never be accepted. New `resolution` field (0.36.0, default
`content` = old behaviour): `keepMine` keeps the local side; `acceptIncoming` takes the incoming
version. For a quarantined version `acceptIncoming` needs `acknowledgeSecrets: true` (otherwise 422
`secrets_detected`). The override is written to the vault audit log (`secret-override`) and to the
merge commit message. GET /conflicts marks such entries `quarantined: true`.

### Fixed — a resolved conflict no longer comes back

The answer to a conflict lived only in memory, in the merge held open by the sync engine. A restart,
or a write that raced the finalizing merge, dropped it, and the next merge raised the same add/add
conflict again ("body has conflicting line edits"). Answers are now stored in
`.svod/sync-resolutions.json`, keyed by path and the incoming blob they answer. The next merge
applies them and commits with the incoming head as a parent. A new incoming version of the same file
is raised again as a new conflict.

### Fixed — an open conflict no longer stops the sync from fetching

While a conflict was open, the cycle returned before fetching, so the local copy of the remote ref
stayed old and a peer that moved on (or wrote the same content) was never seen. Every cycle now
fetches and re-plans. Conflicts that no longer exist are cleared, and the `conflict` event is
published only when the set of conflicted paths changes.

### Fixed — the `private-key` rule wants a key, not its header

The header line alone (quoted in prose) is no longer a finding. A key is the BEGIN line followed by
base64 that runs into the END line, by two or more full-width base64 lines (a paste cut before its
END), or by inline key material on the same line (inline PEM, or JSON with escaped `\n`).

## v1.26.0 — 2026-09-27 (App API contract 0.35.0)

### Changed — two-way sync reconciles a snapshot; at most one cycle per vault

A sync cycle now reconciles the local HEAD as it was when the cycle started planning. It pushes
exactly that commit, not whatever the branch points at by the time a slow push runs. Commits that
land during a cycle go to the next one. Both ref moves (fast-forward, merge commit) are
compare-and-swaps (JGit `RefUpdate` with the expected old id). If the branch moved, the step is
refused and the round re-plans, so a local commit is never lost.

Every trigger (startup, poll, on-change, manual) goes through one per-vault gate. At most one cycle
runs per vault. A manual "Sync now" or a poll joins a running cycle instead of queueing another.
Commits during a cycle mark the vault dirty, and exactly one trailing cycle follows. Only engine
shutdown cancels a cycle. The on-change debounce keeps its 5 s quiet period and gains a 60 s
max-wait (`maxWaitMillis`, next to `quietMillis`), so constant writes can no longer postpone sync
forever. Network fetch/push never held the write-actor, and a test now proves that a write during a
slow fetch completes at once.

### Added — non-blocking "Sync now" (contract 0.35.0, backward compatible)

- `POST /api/v1/sync/now?wait=false` (or header `Prefer: respond-async`) answers `202` with a
  `SyncRunStatus` at once. Without the opt-in, the request waits and answers `200 SyncAck` as before.
- `GET /api/v1/sync/status` returns `SyncRunStatus`: `vault, synced, running, trigger, startedAt,
  phase, pending, syncStatus, head, conflicts, lastSyncedAt`.
- New WebSocket events: `sync.started {vault, trigger}`, `sync.progress {vault, phase}`,
  `sync.finished {vault, trigger, status, head, conflicts, lastSyncedAt?, durationMs, pending}`.

### Fixed — a commit cancelled a running on-change backup or source write-back

`BackupScheduler` (on-change backup) and `SourceWatchManager` (write-back to external sources) had
the same defect that 1.25.5 fixed in the sync scheduler. Each new commit cancelled work that was
already running. Both now use the same per-key gate: a commit restarts only the pending delay, and
a commit during a run earns one trailing run.

### Fixed — removing a vault left grants that stopped the next start

`DELETE /api/v1/vaults/{id}` removed the vault from `vaults[]` but left it in the agents' `vaults`
and the users' `grants`. The next start then refused the config ("agent 'claude-desktop' is granted
unknown vault 'socialscore'"), and launchd kept restarting a dead engine after a self-update. The
delete now prunes the vault from every agent and user grant in the same config write and reloads
the live registries. It refuses (409) while an agent can reach only that vault: an empty grant list
means "the default vault", so pruning it would widen that agent's access.

A grant to a missing vault that is already in a config is now a WARN on a local (loopback) engine,
not a refusal to start. It opens nothing that exists. A shared engine (off loopback) still refuses
to start, because there the grants are the access control. `PUT /api/v1/embedder` follows the same
rule, so a leftover grant no longer blocks embedder changes.

## v1.25.5 — 2026-09-27 (App API contract 0.34.0, unchanged)

### Fixed — a new write no longer cancels an on-change sync that is already running

The on-change sync trigger ran the sync cycle inside the same job as its 5-second quiet-period
timer, and every new commit cancelled that job. On a large vault one cycle takes longer than the
gap between writes (agents writing over MCP, edits in the working tree), so each commit killed the
running sync and started it again. The log showed `auto-sync (on-change) of '<vault>' failed` with
`JobCancellationException` every ~15 s. A manual "Sync now" queued behind this until the macOS app's
request timed out and it reported "The Svod engine is not reachable", although the engine was up.

A commit now restarts only the pending delay. A commit that lands while a cycle runs marks the vault
dirty, and one follow-up cycle is scheduled after the current one finishes (several commits during
one cycle still produce one follow-up).

Checked at the same time: the sync's own writes into the working tree (fast-forward and merge) do not
come back through the file watcher as new commits, so they cannot re-trigger on-change sync. There
is now a test for this.

## v1.25.4 — 2026-09-22 (App API contract 0.34.0, unchanged)

### Fixed — update without a GitHub token: anonymous api.github.com is capped at 60/hour per IP

A shared NAT, office, VPN, or just other tools sharing the same public IP use up GitHub's 60
requests/hour anonymous limit, and both update paths (`self-update.sh` and the engine's "Update
engine" button) called `api.github.com` for the release JSON, so updating failed with HTTP 403
until the limit reset. Neither path calls the API anymore for a normal update:

- The latest tag comes from the redirect `github.com/<repo>/releases/latest` sends (not
  `api.github.com`, and not rate-limited).
- The asset checksum comes from a new `SHA256SUMS` asset the release workflow generates and
  uploads for every release from here on (standard `sha256sum` format).
- Asset URLs are built directly as `releases/download/<tag>/<asset>` — no API call needed to find
  them.

The API is now only a fallback: for a redirect that didn't resolve, or a release published before
`SHA256SUMS` existed. A 403 there now says it is GitHub's anonymous rate limit and when it resets,
instead of a generic "can't read the release". `GITHUB_TOKEN`/`GH_TOKEN`, if set, are sent to that
fallback to raise the limit, but are never required.

## v1.25.3 — 2026-09-22 (App API contract 0.34.0, unchanged)

### Fixed — self-update now refuses a Java too old for the release, before changing anything

A laptop whose launchd job runs the engine with Java 20 (`run-engine.sh` → `jdk-20/bin/java -cp …/lib/*`)
failed every update after 1.24.0: release jars are compiled with JDK 21 (class file 65), so the new
engine died on each start with `UnsupportedClassVersionError` and the script rolled back after 180 s.
For a lib-dir install the script now reads the running engine's Java version and the release jar's
class version first, and stops with "the engine runs on Java 20 … needs Java 21; nothing was changed".

## v1.25.2 — 2026-09-22 (App API contract 0.34.0, unchanged)

### Fixed — self-update broke installDist installs started through `bin/svod-engine`

On a Mac whose launchd job runs `…/install/svod-engine/bin/svod-engine` (installDist), updating
1.24.0 → 1.25.1 swapped the jars and the engine never came back; the script rolled back after 180 s.
Gradle's start script names every jar with its version (`CLASSPATH=$APP_HOME/lib/svod-engine-1.24.0.jar:…`),
so after the swap it pointed at files that were gone and the JVM stopped at "Could not find or load
main class dev.svod.engine.MainKt". The script now rewrites that line to `CLASSPATH="$APP_HOME/lib/*"`
(which also works for the old jars, so it stays on a rollback), refuses before touching anything when
the engine runs from a jar list it cannot fix, and after a rollback checks that the previous engine
answers again.

## v1.25.1 — 2026-09-22 (App API contract 0.34.0, unchanged)

### Fixed — "Update engine" in the app never worked

Pressing "Update engine" in the app answered 501 on every install, and the app showed it as "this
engine doesn't support self-update". Three things were wrong:

- The engine runs a script for the update, and found it only through `SVOD_SELF_UPDATE_SCRIPT`, which
  no install set. It now also uses `~/.config/svod/self-update.sh` when that file exists, looked up on
  every apply, so installing the script needs no restart. The 501 now says where to put it.
- The engine handed the script the native binary (`svod-engine-macos-arm64`, listed first in the
  release), while `dist/self-update.sh` could only unpack the `SvodEngine-*.tar.gz` app-image. The
  engine now picks the archive.
- The script assumed one layout (`~/svod-engine-v1/SvodEngine.app`, label `dev.svod.engine`). It now
  reads the running engine from `~/.config/svod/engine.json` and its command line, and handles an
  app-image, an installDist-style `lib/` directory of jars and a native binary. It downloads the asset
  for that layout (whatever URL an older engine passed), checks the sha256 from the release, restarts
  the launchd job, and puts the previous install back if the engine does not come up at the new
  version. It moves into its own process group first, since launchd kills the job's group on restart.

The script's output went to `DISCARD`; it now goes to `~/.config/svod/self-update.log`.
`self-update.sh` is attached to every release. To set up a machine that runs an older engine, once:

```bash
mkdir -p ~/.config/svod && curl -fsSL -o ~/.config/svod/self-update.sh \
  https://github.com/FleetQ/svod-engine/releases/latest/download/self-update.sh \
  && bash ~/.config/svod/self-update.sh
```

## v1.25.0 — 2026-09-22 (App API contract 0.34.0)

### Added — a search says when it had to go without semantic search or the reranker

When the query embed failed (a cold or stopped Ollama, a remote endpoint down), `IndexService` ran the
search on keywords only and wrote one line to stderr. When the reranker failed, the hits kept the fused
order and the failure went to the log. In both cases `/api/v1/search`, MCP `search` and MCP
`context_pack` returned a result that looked exactly like a complete one, so neither a person nor an
agent could tell that "no hits" meant "no keyword hits". The same happened while semantic search is
suppressed during an embedding-model rebuild.

Each result now carries `degraded`: `[]` when complete, `semantic` and/or `rerank` otherwise. With
`semantic` the result has no semantic part: any hits come from keyword search (a SEMANTIC search whose
query embed failed has none; during a model rebuild it falls back to keyword hits, as before). An embedder
configured as `none` is the vault's choice and is not reported. `across=true` reports the union over the
searched vaults. The MCP tool descriptions say what a non-empty list means. Idea borrowed from EverOS,
whose benchmark runner refuses to report a score from a run with a degraded step
(`docs/design-evermind-borrow.md`).

## v1.24.0 — 2026-09-17 (App API contract 0.33.0, unchanged)

### Added — the engine tells the app where it is

The macOS app looks for the engine at `127.0.0.1:7517` and starts it through the launchd label
`dev.svod.engine`. An engine configured with other ports or installed under another label was
reachable, but the app only showed "offline", and its Start and Stop buttons drove a label that did
not exist. On 2026-09-17 a fresh app install on a second Mac hit exactly that: the engine ran on
7619 under `com.katsarov.svod-engine`.

On every start the daemon now writes `~/.config/svod/engine.json` with its host, the ports it
actually bound (`appApiPort`, `mcpPort`), its pid and, when run by launchd, its label (from
`XPC_SERVICE_NAME`). The file holds no secrets. It is replaced atomically, and a failed write is
logged without stopping the engine. `SVOD_DISCOVERY_FILE` overrides the path. Only the daemon entry
point writes it, so tests and one-shot `import`/`clone` runs leave the file alone.

## v1.23.1 — 2026-09-17 (App API contract 0.33.0, unchanged)

### Fixed — review and rule-book titles picked a `#` comment from a code block

The title of a memory note without a frontmatter `title` was the first line that looked like a
heading anywhere in the body, code blocks included. On the live `personal` vault a deploy policy
whose body starts with a bold sentence and later shows a bash block got the shell comment
`# първо данните, без --build: нищо, ако вече вървят` as its title, and the rule book repeated the
real first sentence as the summary. Titles and summaries now skip fenced code blocks; the title is
the first line (its text if it is a heading, without `**`/`__` otherwise), and the summary is the
first non-heading line that differs from the title.

## v1.23.0 — 2026-09-17 (App API contract 0.33.0)

### Added — a review queue for agent-written memory

`remember` stores a fact or policy as `status: provisional`, and the default recall filter hides
provisional notes until a person confirms them. There was no way to confirm one short of editing the
file by hand: the MCP `promote` tool only moves a draft out of `messy/` and never touches `status`. On
the live `personal` vault on 2026-09-17 that left 98 provisional memory notes against 40 active ones.

- `GET /api/v1/memory/review` lists memories that are `provisional` or carry `needs-review: true`,
  without revoked, superseded or expired ones, captured sessions and `private: true` notes.
  `needs-review` and `contradicts` come first, then the newest `created`. Every listed file is
  re-read, so a note changed after indexing is judged by its current frontmatter. Excerpts have
  `<private>` spans removed. `total` counts the whole queue; `limit` defaults to 200, max 500.
- `POST /api/v1/memory/review` approves (`status: active`), declines (`status: revoked`) or reopens
  (`status: provisional`) a memory. It rewrites only the frontmatter, stamps `reviewed_at` and
  `reviewed_by`, and commits through the normal write path as the calling person. A stale
  `expectedRevision` is a 409 conflict; a superseded memory is a 409 `superseded`; a note with neither
  `status` nor `type` is a 400. Readers get 403 from the existing role check. The review queue has no
  MCP tool. That keeps review with a person for agents that follow the defaults, but it is not a
  security boundary: MCP `remember` still honors a caller's `status`, and `write`/`edit` can change
  frontmatter.
- `GET /api/v1/memory/rulebook` returns one line per active policy and preference (path, title, type,
  subject, first body line), sorted by type and title, plus the queue count. It is meant for a
  session-start hook; limit defaults to 40, max 200.
- `GET /api/v1/memory/dashboard` gains `awaitingReview`.

### Added — `needsReview` index term

The index now writes a `needsReview` term, so the queue also finds an UNCERTAIN memory that is not
provisional. There is no schema bump, because that would force a full re-embed; notes gain the term
the next time they are indexed. Both `needs-review` notes on the live vault are also provisional,
so the queue already finds them.

### Added — `remember` accepts `expiresAt`

An ISO-8601 instant or date (start of day UTC), stored as `expires_at`. The engine already read and
filtered `expires_at`, but nothing wrote it. A past or unparseable value is a bad request and writes
nothing.

### Changed — MCP server instructions and tool descriptions

The MCP server now sends `instructions` in the `initialize` result and in `server/discover`: which
tool fits which job, that a fact or policy defaults to provisional and stays hidden until a person
approves it, that agents should not pass `status: active` for a fact or policy, and that `promote`
does not change a memory's status. The `promote`, `remember`, `search` and `list` descriptions say
the same where it matters.

### Fixed — a sync merge no longer reorders frontmatter keys or rewrites unquoted dates

`FrontmatterMerge` sorted the merged keys alphabetically and loaded unquoted dates and instants as
timestamps, so `day: 2026-09-01` came back as `day: 2026-09-01T00:00:00Z`. Keys now keep the local
order, followed by keys only the other side added, and unquoted dates and instants are written back
as they were. Comments in a merged frontmatter block are still lost, and so is quoting: a quoted
date such as `created: '2026-09-17T08:00:00Z'` comes back unquoted. The value means the same to the
engine, which reads these keys as either a date or a string. Two spellings of the same instant
(`…Z` and `…+02:00`) no longer compare equal in a merge and are treated as a conflict.

## v1.22.1 — 2026-09-15 (App API contract 0.32.0, unchanged)

### Changed — the private-span regex is skipped for notes without an opening tag

`MarkdownChunker.stripPrivateSpans` and `maskPrivateSpans` ran a case-insensitive `<private>` regex
over every note. Kotlin compiles `IGNORE_CASE` with `UNICODE_CASE`, so the regex lowercased every
character, while only 3 of the 3,217 notes in the live `personal` vault (46.8 M characters) hold a
tag. On v1.22.0, measured by hand on the live engine, 3 of 6 whole-vault MCP `grep` calls returned
`timedOut: true`, and 59 of 95 grep samples in a JFR recording were in that scan. The regex now runs
only when `regionMatches(ignoreCase = true)` finds an opening tag, which accepts exactly the
characters the regex accepts at each tag position (checked for every code point). Masking all notes
went from ~300 ms to 8 ms in a test JVM, with identical output on every note. The index,
`context_pack` and graph summary prompts call the same functions.

### Changed — MCP `grep` no longer builds a String for every line

`grep` split each note with `lines()`, one String per line (1.1 M lines; one note alone is 22.4 MB),
which allocated 372 MB per whole-vault call. It now runs one `Matcher` per note and moves it line by
line with `region()`. The default anchoring and opaque bounds give each line the same `^`, `$`, `\A`,
`\z`, `\b` and lookaround behaviour as a separate String. Over the real vault, 9 patterns with hits
return identical hits (path, line, text) and a tenth matches nothing either way; a fuzz comparison of
112 patterns over 4,027 texts found no difference. Line breaks are split as `String.lines()` splits
them (CRLF, LF, lone CR). Allocation per scan dropped from 372 MB to under 1 MB and time from 90 to
64 ms (227 → 194 ms with `ignoreCase`) in one test-JVM run; a second run measured 390 MB and
107 → 61 ms. The read counter now runs across the whole note instead of restarting on every line, so
short lines count toward the clock check; a pattern that reads no characters (such as `\z`) still
only checks the budget between notes.

### Known limit — timeouts right after a restart

Measured by hand on the live engine after deploying both changes, on a machine with 7.4 of 8.2 GB of
swap in use: the first 3 whole-vault `grep` calls after a restart still returned `timedOut: true`;
the next 7 calls and 5 `ignoreCase` calls did not (1.4–2.8 s wall-clock). With only the first change
deployed, 4 of 5 `ignoreCase` calls had timed out. Machine load was not controlled, so these runs
show a direction, not the size of the effect. A timed-out call returns the hits found so far.

## v1.22.0 — 2026-09-15 (App API contract 0.32.0)

### Fixed — capture stored only the first turn of every session

`POST /api/v1/memory/capture` returned the existing note untouched for a known `sessionId`, while
the Claude Code hook posts after every response. So each session was stored as it looked after its
first response: the 8 live captured sessions were 965 B – 5.8 KB. Now a **larger** transcript
rewrites the note in place (same path, `startedAt` keeps the earliest value, `distilled` resets to
`false` because the new tail is undistilled) and answers `updated: true`; an equal or smaller one
writes nothing (`deduped: true`), so a late delivery can never shrink a stored session. Transcripts
only grow within a session — compaction keeps the earlier turns in the JSONL (checked on a 6.6 MB
transcript that was compacted once).

The hook side (in `svod-ui-macos/.claude/`) now posts on `PreCompact` and `SessionEnd`, and on
`Stop` only when the transcript has doubled since the last accepted capture — a handful of commits
per session instead of one per response.

### Security — an unclosed `<private>` tag failed open

The span regex required a closing `</private>`. An opening tag without one (a typo, a half-finished
edit) matched nothing, so the whole "private" tail went into the index, `context_pack` blocks, graph
summary prompts — and would have gone into the new `grep`. An unclosed tag now hides everything to
the end of the note. Found by the review of this release. Notes already indexed with such a tail
keep it in the index until the note changes or the vault is re-indexed.

The cost is a note that only *mentions* the tag, e.g. in inline code: its text after the mention
leaves recall too. Measured on the live vaults before choosing this: 2 of 3,906 notes have an
unclosed `<private>`, both mentions in code, both under `messy/` (already outside default recall);
none is a real typo.

### Added — MCP `tree` and `grep` (18 → 20 tools)

- **`tree(pathPrefix?, depth=2)`** — folders with recursive file counts. `list` on a real vault is
  thousands of paths; this is the cheap way to orient.
- **`grep(pattern, pathPrefix?, literal, ignoreCase, limit)`** — exact text or regex, line hits
  `{path, line, text}`. For what BM25 tokenises badly: versions, hosts, ports, identifiers. It follows
  recall's visibility, not `read`'s: `messy/sessions/` never, `messy/` only by explicit prefix (or the
  `includeMessyInRecall` toggle), `private: true` notes never, `<private>` spans masked with their
  newlines kept so line numbers match the file. A 2 s budget enforced inside the matcher stops a
  catastrophic regex from pinning a CPU (`timedOut: true`). A line the regex engine cannot search
  without overflowing the stack (`(a|b)*c` over a very long line) is counted in `unsearchableLines`
  instead of failing the call.

Contract 0.31.0 → **0.32.0** (additive: `CaptureResult.updated`; capture semantics documented).

## v1.21.0 — 2026-09-05 (App API contract 0.31.0)

### Security — the shared-vault review closed (`docs/security-shared-vault.md`)

- **Keyless loopback needs a loopback `Host` and no foreign `Origin`.** With `localAdmin: true`
  (every single-user Mac) a page whose DNS name is re-pointed at 127.0.0.1 was same-origin for
  the browser and reached the engine as the local admin; and a WebSocket opened from any site
  carries a legitimate loopback `Host` with no CORS in the way. The keyless path now accepts only
  `Host: 127.0.0.1|localhost|[::1]` (any port) and either no `Origin` (native clients) or an
  `Origin` equal to the request's own `host:port` (the engine's web viewer) — a page on another
  loopback port is another origin. Anything else is 401. Keyed requests are unaffected; the app
  and the MCP bridges send a loopback `Host` and no `Origin`.
- **Audit of people.** Every `/api` request (and `/metrics`) by a keyed principal is one JSON line
  in `<configDir>/audit-api.log` (0600): ts, userId, method, canonical path, `vault`, status, ip —
  including requests that throw (with the status Ktor sends for the request errors it maps —
  400, 404, 413, 415 — and 500 for anything else) and refused ones (`userId` `anonymous`; a keyed
  caller probing a non-canonical path is refused before it is identified, so it is `anonymous` too). No bodies, no query strings, no keys. The loopback UI is not audited (nobody to
  tell apart). The MCP agents' `.svod/audit/audit.log` is now 0600 too (was 0644).
- **Refusals are logged** (WARN, `AppApiAuth`): method, path, peer address and the reason —
  `key not accepted`, `no key`, `<user> is not an admin`, `… has no grant on vault …`. Never
  the key value.
- **`lastUsedAt` per person** in `GET /users` and `/me`: when the key last authenticated
  (exact in memory; the whole map is persisted to `<configDir>/user-activity.json` at most once a
  minute), so a leaver's quiet key is visible in Members instead of relying on someone
  remembering to revoke it.
- **A member sees no server paths.** For a non-admin `GET /settings` returns `vaultPath`,
  `host` and `embedder.endpoint` empty; `GET /sources` shows a source's basename only.
  (`/sync/config` already redacted credentials.)
- **`/metrics` needs a key when `localAdmin` is off** (vault ids, document counts, queue depth).
  `/health` and `/ready` stay open: they carry no vault data.
- **A vault without a grant is a 404**, the same body as an unknown vault id — no enumeration.
  A reader's write stays 403.

Contract 0.30.0 → **0.31.0** (additive: `User.lastUsedAt`, `Me.lastUsedAt`; 404 semantics and
the `/metrics` rule documented on the error responses).

## v1.20.0 — 2026-09-05 (App API contract 0.30.0)

### Added — people as App API principals (ADR-0019): a shared engine for a company vault

The App API now knows **who** is calling. A person presents a personal key (`Authorization:
Bearer svk_…`), resolves to a principal with an `admin` flag and per-vault `reader` / `editor`
grants, and becomes the **git author** of every change they make — a shared vault's history names
Мария, not `svod-ui`. One interceptor (`AppApiAuth`) does all of it: 401 without a key, 403 on
engine-admin routes without `admin`, 403 on a vault without a grant, 403 on a write with only a
`reader` grant. `GET /vaults` is filtered to the caller's grants (and says the role), federated
search and the WebSocket event stream drop what the caller may not read.

- `GET /api/v1/me` — who am I (the app's connection test for a central engine).
- `GET/POST /api/v1/users`, `PUT/DELETE /api/v1/users/{id}`, `POST /api/v1/users/{id}/key` — admin
  creates a person, the engine generates the key (stored `0600` next to the config, referenced as
  `file:`), the raw key is returned **once**; rotate/revoke take effect on the next call, no restart.
- `POST /api/v1/secrets` — upload a secret once to the engine host, get back a `file:` ref (the
  company GitHub token never travels twice and never appears in a response).
- `Vault.role` on every `/vaults` row.

**Nothing changes for a single-user install.** `localAdmin: true` (default) keeps a loopback request
without a key as the local UI — admin, author `svod-ui`, exactly as before. The whole existing suite
runs in that mode.

**Leaving loopback** (`host: "0.0.0.0"`) is allowed only with `appApiTls`, `mcpTls`, at least one
admin user and `localAdmin: false`; config validation refuses anything less. The App API serves HTTPS
through Netty when `appApiTls` is set (CIO cannot). `localAdmin: false` is also what a shared engine
on loopback behind a TLS-terminating reverse proxy needs — on a shared host every other shell
account is a loopback caller too.

**Hardening found by review before release** (all covered by tests in `PrincipalAuthTest`,
`SharedEngineConfigTest`, `UserAdminTest`):
- The auth interceptor matches the path Ktor's router will match — empty segments dropped, each
  segment percent-decoded — and answers 400 when the request path is not already canonical.
  Previously `//api/v1/users` skipped authentication and `/api/v1/%75sers` skipped the admin table.
- A route reached without a principal fails closed (500) instead of falling back to the local admin.
- `isLoopback` reads only the socket's peer address as an IP literal: no reverse/forward DNS on the
  request path, nothing a PTR record can influence.
- A move rewrites `[[vault:note]]` links only in vaults the mover can WRITE; `/file/links` returns
  cross-vault backlinks only from vaults the caller can READ.
- Every vault-scoped event is tagged (`data.vault`): MCP conflicts, watcher `file.changed` and
  `commit.created`. The `/events` filter no longer forwards vault content to the wrong reader.
- With `localAdmin: false` the last admin cannot be deleted or demoted (400); `email: ""` clears the
  email instead of persisting an empty git author; a user whose key file went missing is skipped
  with a warning instead of blocking every admin operation.
- `users[].keyRef` must be `env:`/`file:`/`keychain:` — a pasted key would have been echoed by
  `GET /users`. `dist/secrets/` is git-ignored: the live config lives in this repo, and so would
  every key file next to it.

Contract 0.29.0 → **0.30.0** (additive: five paths, `Vault.role`, 401/403, a bearer security scheme).

## v1.19.1 — 2026-08-27 (App API contract 0.29.0)

### Fixed — a vault created at runtime was only half-wired until the next restart

`POST /api/v1/vaults` hot-adds a vault to the `VaultManager`, so `GET /vaults` lists it and
`?vault=<id>` routes to it immediately. But three registries that keep their OWN per-vault state
were each built **once** at startup from `vaults.contexts()` and never updated:

| registry | symptom for a vault created at runtime |
|---|---|
| `BackupService.byId` | `PUT /settings/backup` answered **200** and silently discarded the config; `POST /backup/now` then 409'd `no_backup_remote` |
| MCP `toolsByVault` | every tool call answered `{"status":"not_found","message":"vault: <id>"}` — for a vault the same engine was listing |
| `SourceWatchManager.byId` | `autoSync` sources registered fine but were never actually watched |

All three now subscribe to a `VaultManager.Listener`, so create/delete keeps them in step with no
restart. Found while connecting a GitHub backup remote to a vault created from the app: the PUT
reported success three times in a row and nothing was ever saved.

The 200-on-a-silent-no-op is the part worth naming — the success code was measured on the wrong
subject (the request parsed fine; the write went nowhere). `BackupService.configure` now returns
whether it applied, and the route answers **409 `vault_not_bound`** rather than a reassuring 200.
That response is newly declared in the contract, hence 0.28.0 → **0.29.0** (additive).

### Fixed — `SourceWatchManager.kt` was not a text file

Its composite watcher key used **raw NUL bytes** as the separator, committed literally into the
source. `file(1)` reported the source as `data` and **`grep` silently matched nothing in it** — a
whole file invisible to text search, which cost real time during this fix. Now `\u0000` escapes:
byte-identical at runtime, plain UTF-8 on disk.

## v1.18.1 — 2026-08-18 (App API contract 0.27.0)

Cold start: **~52 s → 13.4 s** on the operator's 3,096-note vault. Contract unchanged, no reindex,
no behaviour change beyond speed.

v1.18.0 added per-phase boot timings precisely so this could be aimed rather than guessed. The first
reading named two phases and disproved the standing hypothesis on the way:

| phase (`personal`) | before | after |
|---|---|---|
| engine open | 15,340 ms | **1,044–1,128 ms** |
| file watcher start | 34,491 ms | **1,748–2,568 ms** |
| index start | 1 ms | 2 ms |
| graph start | 2,380 ms | 2,188–3,051 ms |
| **`/ready`** | **~52 s** | **13.4 s** |

### Fixed — the file watcher hashed 936 MB it never looks at

`DirectoryWatcher` was registered with its default **content** hasher, which reads every byte under
the watched root at registration. On this vault that is `.git` (97 MB) plus `.svod` (839 MB of Lucene
index) — neither of which the watcher ever acts on, since the listener discards both by path.

The tell was `work`: a **two-note** vault paid 4,717 ms, so the cost could not be about notes. Sizing
it directly: 839 MB / 34.5 s ≈ 25 MB/s, and the three vaults' times track their `.svod` size almost
exactly.

Measured A/B on the real vault before choosing (warm cache, `watchAsync` registration):

| | `personal` | `lukanet` | `work` |
|---|---|---|---|
| content hashing (was) | 6,395 ms | 393 ms | 810 ms |
| **`FileHasher.LAST_MODIFIED_TIME`** | **152 ms** | **16 ms** | ~1 ms |
| `fileHashing(false)` | 104 ms | 12 ms | 6 ms |

Now hashes on (mtime, size). Deliberately **not** `fileHashing(false)`, which is marginally faster:
hashing is what suppresses a duplicate event for a file that was touched but not changed, and the
stat-based hasher keeps that for the price of a stat the watcher already does. Also deliberately
still watching the vault ROOT rather than a hand-picked list of subdirectories — excluding
`.git`/`.svod` by watching specific children was 9× faster too, but silently stops watching new
top-level files and folders.

The trade is that two writes are told apart by timestamp and size rather than by content, so there is
a test pinning the case that would break first: a same-length rewrite immediately after the previous
one.

### Fixed — every boot ran a full-tree git commit to handle a rare crash

`recover()` called `commitAll` unconditionally. Its jgit `add`/`status` run a `FileTreeIterator` that
stats every tracked file — a cost this codebase had already documented and routed around for the
write path, but not for boot. Native `git status --porcelain` answers the same question in **20 ms**
against 15.3 s, so it is asked first and the walk is skipped when the tree is provably clean.

**Recovery is not narrowed.** An edit made while the engine was down is an uncommitted working-tree
change, `status` reports it, and the commit still happens. Only a definitively clean tree is skipped,
and any failure to answer — git missing, non-zero exit, timeout — falls through to the full path. The
fail-safe direction is "do more", never "skip". Guarded by `CrashRecoveryTest` plus a new
`ColdStartTest` asserting that a file written while the engine was down is committed at the next open;
both fail if the skip is made unconditional.

### Not fixed

`graph start` (~2–3 s) is now the largest remaining phase and was not touched.

Suite 357 → **361**, 0 failures, 2 pre-existing skips.

## v1.18.0 — 2026-08-17 (App API contract 0.27.0)

Hardening sprint, from an internal survey run against the live engine
(`claudedocs/research_svod-improvements_2026-08-17.md`). Nothing here was a bug report — the engine
carries **zero `TODO`/`FIXME` markers and zero open issues**. These are a defect, a missing mechanism,
and the quality lever the design named a sprint ago.

### Fixed — an unknown `/api` path answered `200 text/html`

Measured on the live engine: `/api/v1/does-not-exist`, `/api/v1/graph/nope` and `/api/v9/settings`
all returned **200 with the web viewer's index page**, because the SPA fallback caught everything the
explicit routes did not. A client could not tell "no such endpoint" from "endpoint returned a page",
and a typed client raised a *decoding* error rather than a not-found one — which is exactly how this
project twice ended up debugging the wrong thing.

Unmatched paths under `/api/` now return `404` with the standard `ErrorDto` body, regardless of
whether the viewer is configured. Real routes and the viewer's own client-side routes are unaffected
(Ktor scores explicit segments above a tailcard). The house rule stands — feature-detect on
`apiVersion`, never on a 404 — but the engine is no longer the reason it had to.

**Behaviour change on undefined paths.** The contract never specified them, so this is not a contract
break; it is called out here because a client relying on the old 200 would now see a 404.

### Added — `GraphScheduler`: the periodic rebuild the drift trade depends on

v1.17.0's incremental attachment explicitly bets that "a periodic full rebuild restores the truth".
Nothing performed one: `rebuildOnStartup` is off by default, there was no timer, and the only triggers
were a button and an endpoint. The bet had no counterparty.

`graph.rebuildAfterAttached` (attached-note threshold) and `graph.rebuildIntervalMinutes` (elapsed
time) — either fires a rebuild; both null (the default) and the scheduler never starts. Mirrors
`SourceScheduler` exactly, down to the "log the failure and keep ticking" behaviour. The threshold is
the honest trigger, since a rebuild costs minutes of local LLM time and firing it on a vault that has
not moved is waste; the interval is the safety net for slow, steady drift.

### Added — `driftRatio`, so "stale" is a quantity

`attachedCount` counts notes, not divergence. `GraphStatus.driftRatio` is the fraction of attached
notes whose placement vote no longer names the community they sit in, measured against the **finest**
level (coarse communities absorb almost anything) over a bounded sample of up to 50, taken evenly
across attachment history.

Explicitly a **proxy**, with two stated blind spots: `0.0` means no sampled attachment has drifted,
never that the partition is still what a fresh Louvain would produce; and a note whose neighbourhood
has thinned below the threshold casts no vote at all, so a corpus drifting by *losing* cohesion also
reads as `0.0`. The sampled note's own vector is re-read from the index rather than taken from the
cache — an edited note keeps its cached vector, and a note whose content moved to another topic is
precisely the drift this exists to catch.

The measure covers the attachments made by the pass computing it. An earlier cut read the *pre-pass*
`attachedPaths` and was therefore structurally blind to everything it had just attached — caught in
review, and the reason there is now a test pinning the denominator (one drifted note plus one
freshly attached note must read exactly 0.5, not 1.0).

Cost note: measuring drift after a restart materialises the note-vector cache (a few seconds on ~3k
notes) even when there is nothing to attach. It runs on the MIN_PRIORITY attach thread, once.

### Added — hierarchical summarisation (`graph.hierarchicalSummaries`, off by default)

Counted on the real 3,096-note vault:

| level | communities | with ≥3 members | median (≥3) | largest | **summarised** |
|---|---|---|---|---|---|
| 0 | 809 | **258** | **7** | 103 | **0** |
| 1 | 566 | 58 | 25 | 315 | **0** |
| 2 | 546 | 38 | 44 | **320** | **38** |

`summariseTopLevels: 1` summarises only the coarsest level — median 44 notes, largest 320 — while the
prompt budget fits under ten. Every one of those 38 summaries was therefore written from a sample,
honestly disclosed and thin. One level down, 258 communities have a median of **7** members, which fit
entirely, and none of them was summarised. **The flat path summarises the level where a summary is
least trustworthy and leaves unsummarised the level where it would be most accurate.**

With the flag on: level 0 is summarised from raw excerpts as before, and each coarser community is
summarised from its **children's titles and summaries** — a compressed view of its whole membership
instead of eight raw notes out of 320. Children are matched by membership subset rather than by
assuming Louvain nesting; an unresolvable child set falls back to the raw path. Composed prompts read
no note text at all, and the sample-disclosure footer is emitted only when children were actually cut
off — a footer that always claimed a sample would be a fabrication in the other direction.

Off by default because it takes the build from 38 calls to ~354 (2–4 hours on `qwen2.5:7b-instruct`).
`summariseTopLevels` does not apply when it is on: a coarse level with no summarised children has
nothing to compose from.

### Added — boot phases are timed

"Cold start is 25 s – 7.5 min" was a number with no breakdown behind it, and an optimisation without a
breakdown is a guess. `VaultContext.open` now logs the elapsed time of engine open, index start, file
watcher start and graph start, per vault.

### Contract

0.26.0 → **0.27.0**, additive: one new `GraphStatus` field (`driftRatio`), also on the `graph_status`
MCP tool.

## v1.17.0 — 2026-08-17 (App API contract 0.26.0)

The thematic map stops describing only the vault as it was at the last build.

### The gap, measured

The index is incremental; the graph was not. Verified live on a 3,096-note vault against a note
written after the build: **search found it within seconds, and it was in no community at any level**.
Nothing auto-rebuilt it — `rebuildOnStartup` is off, there is no timer and no commit hook — and a full
rebuild is **~15 minutes**, almost entirely the Ollama summary calls. So the honest statement was that
the thematic layer described the vault as of the last build, and the pane's only signal was a bare
"stale" badge.

### Added — incremental attachment, with no model call anywhere

`graph.incremental` (**off by default**). On each index sync, notes that appeared since the last full
build are placed into the communities that already exist:

- the note's vector is **already in Lucene** (`IndexService.noteVector` mean-pools stored chunk
  vectors) — no embedder call, and certainly no LLM call;
- its k nearest already-placed notes are found, and it joins whichever community **dominates among
  them, weighted by similarity** — at every level, since each level is a partition;
- a similarity floor applies, so a note with nothing close enough stays **pending** and is counted
  rather than filed into whichever community happened to be least far away;
- **Louvain is not re-run and no summary is regenerated.** The community records
  `addedSinceSummary`, so a reader can see that the summary describes slightly fewer notes than the
  size counts.

Runs on a MIN_PRIORITY daemon thread, writes only `communities.json` + `meta.json` (not the 12 MB
`graph.json`), and touches neither the Lucene index nor the vault. Every failure degrades to "not
attached", never to a broken build.

**`graph.attachThreshold` (default: reuse `simThreshold`).** The first cut reused the build's edge
threshold and was measured against the live vault: at the operator's tuned `simThreshold: 0.88` the
real new note had **no neighbour above the bar and never appeared** — attachment had inherited exactly
the 17% of notes a 0.88 build leaves uncovered. Bisected live, its nearest neighbour is in
**[0.70, 0.80)**, and at 0.70 it attaches to a coarse theme that does describe it. The two thresholds
answer different questions: `simThreshold` decides whether an edge is worth CLUSTERING on, where a
weak edge may not survive modularity optimisation anyway; attachment is classification against a
partition that already exists and changes no community. The live config now sets **0.75** — the value
the earlier sweep measured at 95% edge coverage.

**Accepted drift:** neighbour attachment does not recompute the partition, so after enough new notes
the structure diverges from what a full Louvain would produce. Incremental attachment keeps notes
reachable *between* builds; the periodic full rebuild restores the truth. A stated trade, not a defect
— which is exactly why the next item exists.

### Added — staleness you can act on

`GET /api/v1/graph/status` and the `graph_status` tool gain `incremental`, `attachedCount` and
`pendingCount`. `attachedCount + pendingCount` is how many notes arrived since the last full build,
split by whether they are on a theme yet — a client can now offer a rebuild against a number instead
of showing a badge. `incremental` must be read first: with the feature off the two counts are never
computed, and 0 would otherwise read as "nothing has changed".

The counts are computed on the attach thread and only read from `status()`; enumerating indexed paths
is a full stored-field sweep and this feature does not put one on a request path.

### Contract

0.25.0 → **0.26.0**, additive: three new `GraphStatus` fields and one new `GraphCommunity` field.

## v1.16.0 — 2026-08-17 (App API contract 0.25.0)

Makes the thematic graph usable by agents. The feature worked; the tool shape made it impractical to
call.

### Fixed — one listing cost more context than it returned

Measured on a 3,096-note vault: a default `graph_communities` call returned **≈44,300 tokens**, of
which **97% were member paths** and only ~1,200 were the titles and summaries a caller reasons over.
No amount of prompt guidance fixes a tool that expensive — an agent is right to avoid it.

- `graph_communities` now returns a **`sampleMembers` preview (5 paths) plus `moreMembers`**, never
  the full lists. `size` remains the true count, so a 588-note theme still reports 588.
- New **`graph_community(id)`** tool and `GET /api/v1/graph/community` route return the complete
  membership of one theme. `GraphService.community(id)` already existed but was unreachable — the
  targeted accessor was written and never exposed, which is why the bulk call had to carry everything.
- App API `GET /api/v1/graph/communities` gains `members=full|sample|none`, defaulting to **`full`**
  so app v0.2.16 in the field is unaffected. New callers should pass `sample`.

### Added — the tools now say when to use them

Guidance lives in the tool descriptions, so every agent gets it without per-project setup:
- **when to prefer this over `search`** — corpus-level questions ("what do I know about X", "what have
  I been working on") rather than finding one note;
- **what `level` means** — omit for a broad overview, pass `0` for the finest level, which measurably
  ranks a specific query better;
- **`NOT_BUILT` is not "no themes"** — the empty response now carries a `hint` saying so, because an
  agent that reads it as "this vault has no structure" reports a conclusion it has no basis for;
- **`stale` means usable but possibly missing the newest notes**;
- `levelCount` and the served `level` are returned, so a finer level can be requested deliberately.

`context_pack`'s `graphExpand` description now states when it earns its cost: when the *context around*
an answer matters, not when the matching text is enough.

### Contract

0.24.0 → **0.25.0**, additive: one new route, one new optional parameter, two new response fields.

## v1.15.1 — 2026-08-17 (App API contract 0.24.0)

Summary quality. Contract unchanged; the graph itself is unchanged. Only the wording of the summary
prompt and the parsing of the model's reply differ, so this needs no reindex and no graph schema
change — but it does need a `POST /api/v1/graph/rebuild` to take effect on an already-built sidecar.

Measured on the real vault with `qwen2.5:7b-instruct`: the first build produced **12 of 21 usable
summaries**. Two distinct causes, both fixed:

### Fixed — a bolded label was never parsed
The model answered `**TITLE: …**` for 2 of 21 communities. The matcher anchored on `^\s*TITLE:`, so it
missed them entirely: the label text leaked into the summary body and the title silently fell back to
a folder name. Labels now tolerate leading markdown/bullet/quote characters, and surrounding emphasis
is stripped from the captured value.

### Fixed — the model continued the documents instead of summarising them
6 of 21 summaries came back as a verbatim continuation of the pasted notes. The instruction was placed
**before** ~12,000 characters of source text, which a 7B model simply reads as more document. Now:
- the excerpts are fenced by explicit `=== НАЧАЛО/КРАЙ НА ИЗВАДКАТА ===` markers,
- the instruction is emitted **after** them, and
- the role instruction moves out of the prompt entirely into Ollama's `system` field, so it cannot be
  mistaken for input at all (`SummaryLlm.summarise` gained a `system` parameter).

### Fixed — the model answered in Chinese
Fixing the two above surfaced a third failure that had been hidden behind them: once the model was
actually generating rather than copying, `qwen2.5:7b` (a Chinese-origin model) answered in **Chinese
for 8 of 21** communities whose notes contain none. The instruction had asked it to "write in the
language predominant in the notes" — a judgement a 7B model does not make reliably.

The judgement now happens in code: `dominantLanguage()` counts Cyrillic against Latin in the excerpts
and emits one unambiguous instruction, carried identically by the prompt footer and the system clause.
`buildPrompt` returns the language alongside the prompt so the two cannot diverge — deriving it from
the assembled prompt instead would read this file's own Cyrillic instruction text as content and
classify every vault as Bulgarian.

### Measured end to end, on the real vault

| | usable summaries | build |
|---|---|---|
| v1.15.0 | 12 / 21 | 17 min |
| after the parsing + prompt-order fix | 13 / 21 (8 answered in Chinese) | 3.5 min |
| **v1.15.1** | **21 / 21** | **7.2 min** |

"Usable" means structurally parsed *and* in a language the operator reads — the first metric only
checked structure, which is why the middle row initially looked like 21/21.

Each fix is guarded by a test, including one that asserts the instruction's *position* relative to the
excerpts rather than merely its presence.

Suite: 313 tests, 311 passed, 2 skipped.

## v1.15.0 — 2026-08-17 (App API contract 0.24.0)

Graph-aware recall, in two layers. Deliberately **not** full GraphRAG: there is no LLM entity
extraction over chunks, and none is stubbed for.

### Added — Ниво 1: recall expansion
- `context_pack(graphExpand=true)` appends the 1-hop wikilink neighbourhood of the top ranked hits
  into whatever token budget is left over. Expanded blocks carry `viaGraph: true` and `viaPath`, so an
  agent can separate primary evidence from the context pulled in around it. Default off; a link-graph
  failure leaves the ranked blocks untouched.

### Added — Ниво 2: thematic communities
- A note-level graph built from resolved wikilinks **plus kNN similarity** over vectors already stored
  in Lucene, persisted to a sidecar at `.svod/graph/`, clustered by Louvain into a hierarchy.
  `IndexService.noteVector` mean-pools existing chunk vectors, so this costs **zero embedder calls and
  zero LLM calls**.
  Measured on a 3,096-note vault: wikilinks alone give 732 edges over 19% of notes; with similarity,
  **14,315 edges over 100%**.
- Optional per-community summaries via a pluggable `SummaryLlm` (`none` by default, Ollama
  implementation provided) — generated at **build time only**. Query time consults no model, so the
  engine remains fully functional with no LLM at all.
- New MCP tools `graph_communities` and `graph_status`; new App API routes
  `GET /api/v1/graph/communities`, `GET /api/v1/graph/status`, `POST /api/v1/graph/rebuild`. The
  existing `GET /api/v1/graph` is unchanged.
- New config block `graph` — **`enabled` is false and `summaryProvider` is "none" by default**, so a
  fresh install builds nothing and calls nothing.

### Safety
`search()` is untouched (asserted identical with the graph off vs. built), the Lucene index is never
written and needs no reindex, the vault is never written, and every failure path degrades: build
failure, corrupt sidecar, missing vectors, unreachable or throwing summariser.

### Known limitation
The coarsest hierarchy level can hold hundreds of notes while the summary prompt fits fewer than ten.
The prompt states explicitly that it is seeing N of M, so a summary cannot be silently fabricated from
a sample — but summarising a community that large properly needs hierarchical summarisation, which
this release does not implement.

Suite: 308 tests, 306 passed, 2 skipped (37 new).

## v1.14.1 — 2026-08-14 (App API contract 0.23.0)

Test-only. **No production code changed**, so this release is behaviourally identical to
v1.14.0 — it exists so the guard below is traceable to a version.

### Fixed — five agent-auth tests had never run
- `AgentAdminTest` declared 10 tests and ran **5**. A Kotlin `@Test` whose body is an expression
  returning something other than `Unit` compiles to a non-void method, and JUnit Jupiter does not
  collect it: no failure, no skip, no warning — it simply never runs while the suite reports green.
- All five silent ones ended in `assertFailsWith`, which returns the Throwable, so
  `= runBlocking { … }` returned `Throwable`. The collected five happened to end in
  `assertEquals`/`assertTrue`; that was the only thing separating them.
- All five were the **negative agent-auth cases** — duplicate agent id → `Conflict`, invalid id
  pattern → `InvalidRequest`, raw token instead of a Secrets ref → `NotARef`, double delete →
  `UnknownAgent`, update unknown agent → `UnknownAgent`. Exactly the assertions least safe to have
  quietly absent.
- Fixed with `(): Unit = runBlocking { … }`. All ten now run and **all ten pass** — the auth logic
  was correct, it had simply never been exercised.

### Added — a guard so it cannot recur silently
- `TestMethodCollectionTest` reflects over every compiled test class and fails on any `@Test`
  method with a non-void return type, naming the method and the type it returns. A class it cannot
  introspect is also a failure, since an unreadable class is a hole in the guard rather than a pass.
- Mutation-tested rather than merely observed green: reverting one call site drops `AgentAdminTest`
  from 10 collected to 9 and the guard fails by name.
- Repo-wide sweep: declared `@Test` count now equals collected count for every test class.
  `AgentAdminTest` was the only instance. Suite is **271 tests** (was 265: +5 restored, +1 guard).

## v1.14.0 — 2026-08-14 (App API contract 0.23.0)

Search-latency work. The contract is unchanged — this is all internal to the index and the
embedder clients, so no client change is needed to benefit.

The premise came from measuring rather than assuming: of a ~157 ms warm semantic search on a
79,178-chunk vault, **~112 ms was the Ollama query-embedding round-trip** and only ~45 ms the
HNSW lookup. The ANN index was never the bottleneck, so all three changes target the embed path.

### Added — query-embedding cache
- **`CachingEmbedder`**, a bounded LRU (256 entries) over `embedQuery`, applied in
  `Embedders.create()` for every active provider. A repeated semantic query drops **~157 ms →
  ~20 ms** while returning identical hits, measured end-to-end on the live vault. Ollama does not
  itself cache identical embed inputs, so this removes a genuinely repeated cost.
- Only **queries** are cached — `embedPassages` delegates straight through, since chunk texts are
  effectively unique and caching them would only grow the heap.
- Invalidation is structural, not explicit: a provider/model swap builds a fresh instance via
  `Embedders.create()`, so a vector from a previous model can never be served.
- The wrapper is `AutoCloseable` and closes its delegate — provider swaps dispose the previous
  embedder through `(previous as? AutoCloseable)`, so a non-closeable decorator would have
  stranded `OnnxLocalEmbedder`'s native ONNX session on every swap.

### Changed — the Ollama model stays resident
- `OllamaEmbedder` now sends **`keep_alive` (default `30m`)** on `/api/embed`. Ollama evicts a
  model 5 minutes after last use, so the first search of a session paid a full reload: 0.93–2.39 s,
  median ~1.5 s with the model file warm in the page cache (pooled n=9); one fully-cold observation
  reached 6.0 s. That is ~5x a normal semantic search at the low end. Residency costs ~0.6 GiB for
  bge-m3 (the larger `multilingual-e5-large` default would be ~2.1 GiB).
- Note that `keep_alive` and the cache fix **disjoint** paths and do not compound: a repeat query
  never touches Ollama at all, while a cache miss against an evicted model still pays the reload.

### Fixed — `truncate` was never actually sent
- `kotlinx.serialization` omits a property equal to its declared default, so `EmbedRequest`'s
  `truncate = true` had never reached the wire. Harmless in itself (Ollama also defaults it to
  `true`), but the same mechanism would have silently voided `keep_alive` and made this release a
  no-op. `EmbedRequest` now carries no defaults; both fields are regression-tested. Every other
  `@Serializable` request DTO in the repo was swept — no sibling has the same defect.

### Performance — cheaper embedding-backlog scan
- `LuceneIndex.pathsMissingVectors()` now finds the backlog by negating `FieldExistsQuery` over the
  kNN field instead of scanning every document and decompressing its stored fields. Stored fields
  are read only for chunks actually missing a vector — none once embedding has caught up, rather
  than all 79,178. This runs twice on the boot path.
- Equivalence with the old `vecBytes`-null scan was verified against Lucene 9.12.0 outside the
  repo, running both implementations on multi-segment indexes where a segment carries no `vec`
  FieldInfo at all, on indexes with deletes plus re-upsert without vectors, after `forceMerge(1)`,
  and on the `n == matches == numDocs` boundary. Identical counts throughout.
- The field name is now the constant `LuceneIndex.VEC_FIELD`, because this query detects work by
  **negation**: a rename missing one site would match nothing, the `MUST_NOT` would then match
  everything, and the engine would silently re-embed the whole vault on every boot with no error.

### Upgrade notes
- **No reindex.** `model` and `knownDim()` delegate unchanged, so `IndexMeta` identity is identical
  and no re-embed is triggered. Verified live: `docCount` unchanged, embedding idle after restart.
- Design and test plan: `docs/architecture-search-latency.md`, `docs/test-plan-search-latency.md`.
  The research that produced the premise: `claudedocs/research_hnsw-chromadb_2026-08-14.md`.

## v1.13.0 — 2026-08-13 (App API contract 0.23.0)

### Added — MCP spec 2026-07-28 served alongside 2025-11-25 on the same endpoint
- **The handshake is now optional (SEP-2575).** `initialize`/`initialized` were removed from the
  spec, so a 2026-07-28 client sends `protocolVersion`, `clientInfo` and `clientCapabilities` in
  `params._meta` (keys `io.modelcontextprotocol/protocolVersion`, `.../clientInfo`,
  `.../clientCapabilities`) on **every** request. `/mcp` reads them per request and answers the new
  `server/discover` method with the server's implementation info and capabilities.
- **Sessions are no longer required (SEP-2567).** A stateless request carries no `Mcp-Session-Id`
  and creates none; the bearer token alone resolves the agent, so identity — and therefore the git
  commit author, the role check, the vault grant and the rate limit — is unchanged. This also
  removes the failure mode logged in v1.11.x, where an engine restart invalidated in-memory session
  ids and clients got a 404 until they re-initialized.
- **Routing headers are validated, not trusted (SEP-2243).** `MCP-Protocol-Version`, `Mcp-Method`
  and `Mcp-Name` are optional, but a request whose headers disagree with its JSON body is rejected
  with `400` and JSON-RPC `-32600` rather than served from either half. The point of the headers is
  that a proxy can route without parsing the body, which only holds if they cannot lie.
- **`tools/list` carries cache hints (SEP-2549)**: `ttlMs` (24h) and `cacheScope: "server"`. Svod's
  15 tools are fixed at build time and identical for every agent, so a client can cache the
  catalogue and skip the call entirely.
- **Backward compatibility is per request, not per deployment.** The format is chosen from the
  request itself: a `Mcp-Session-Id` header or an `initialize` body takes the 2025-11-25 path
  through the SDK's streamable-HTTP transport; everything else is served statelessly. Both formats
  work against one running engine at the same instant — covered by a test that drives an SDK
  handshake client and a raw stateless client against a single server and has the second read what
  the first wrote.
- Internally the tool catalogue moved behind one `ToolDef` list that both paths render, so the two
  formats cannot drift into advertising or accepting different tools.

## v1.12.1 — 2026-08-01 (App API contract 0.23.0)

### Fixed — the contract version drifted between the gate and what clients are told
- **`AppApiServer.Config.apiVersion` was a second hardcoded copy of the contract version.** v1.12.0
  bumped `ApiCompatibility.CURRENT_CONTRACT_VERSION` to 0.23.0 (and `contract/openapi.yaml` with
  it), but `/api/v1/settings` kept advertising **0.22.0** — so the engine gated self-update on one
  version while telling the macOS app, which feature-detects on `apiVersion`, a different one. The
  same shape as the `currentAppVersion` drift fixed in v1.8.1 and v1.11.3: independent literals for
  one fact. `Config` now derives its value from `ApiCompatibility`, so there is one source.
- **`VersionConsistencyTest` extended to cover the contract**, comparing all three publication
  points — the self-update gate, `/settings`, and `contract/openapi.yaml` — so a one-sided contract
  bump fails the build instead of shipping.

## v1.12.0 — 2026-08-01 (App API contract 0.23.0)

### Added — fact classification on the `remember` promotion gate
- **`remember` now classifies an incoming memory against what is already stored** before persisting
  it, instead of only hashing for literal duplication. Candidates come from the existing hybrid
  path (BM25 + kNN + RRF) filtered to the same `type` with `includeAll=true` — `fact`/`policy`
  memories are `provisional` and hidden from ordinary recall, yet they are exactly what an incoming
  fact must be compared against — and are then scoped to the same `subject`. No new index.
- **Deterministic rules first, LLM only in the ambiguous middle band**: normalized-text equality →
  token overlap (Jaccard) → embedding cosine → optional adjudicator. The new `MemoryAdjudicator`
  interface has no implementation and is `null` by default, so the engine stays LLM-free and adds
  no dependency; absent, unreachable, or declining, the ambiguous band resolves to `UNCERTAIN`
  rather than guessing a confident class.
- **Behavior per class**: `NEW` writes as before; `DUPLICATE` is a no-op returning the existing
  note; `UPDATE` writes the successor with `supersedes:` and revokes + links the predecessor in the
  same commit (history preserved); `CONTRADICTION` persists **both** sides linked by `contradicts:`
  and never overwrites either; `UNCERTAIN` persists with `needs-review: true`.
- The MCP `remember` response gains `classification`, `relatedNote`, `confidence` (plus `rationale`
  and, where they apply, `contradicts` / `needsReview`). Every pre-existing field keeps its meaning
  and value — no breaking change for existing callers.

### Added — `SvodEngine.writeGuarded`, a guarded multi-file commit
- New write primitive: on the write-actor, re-validate a `path → expected revision` guard map
  against live blob ids, then write every file in **one** commit. A mismatch is
  `GuardedWrite.Stale` — nothing is written and the caller re-plans, never a silent clobber.
- This is what lets classification hold the single-writer invariant without stalling it. Planning
  is impure and slow (Lucene, a possibly-remote embed, possibly an LLM call), and ADR-0017
  established that writes never wait on embedding; so the plan is built **off** the actor and
  validated + applied **inside** it — the same shape as `writeBatch(expected=)` and
  `applyMerge(expectedHead=)`. Concurrent identical `remember` calls now provably collapse to one
  note: the losers hit the guard, re-plan, and dedup.

### Fixed — secret content could reach a remote embedder before being refused
- The secret scanner ran at write time, at the end of `remember`. With classification in front of
  the write, content would be sent to a **remote** embedder or an LLM and only then blocked from
  disk. `remember` now scans up front and refuses before any planning runs; the engine still
  re-scans on write. Regression-tested: the adjudicator never observes secret content.

### Contract
- App API contract **0.23.0** (additive): three new reserved frontmatter keys documented on
  `/search` — `contradicts`, `supersedes`, `needs-review`. All informational to that endpoint; they
  do not affect filtering or lifecycle visibility.

See `docs/adr/0018-memory-fact-classification.md` for the threshold choices and the explicit
non-goal (per-subject fact consistency only — not knowledge-graph entity resolution).

## v1.11.3 — 2026-07-25 (App API contract 0.22.0)

### Fixed — the self-reported engine version drifted again
- **`UpdateService.currentAppVersion` was left at `"1.11.1"` when v1.11.2 was cut**, so the running
  engine reported itself as 1.11.1 and advertised a phantom "1.11.2 available" update that could
  never clear — the same failure as v1.8.1, recurring because the constant in `SvodNode` and the
  Gradle `version` are two independent sources of truth with no consistency test. Both are now
  1.11.3.

### Fixed — release assets were all labelled 1.6.4
- **`release.yml` hardcoded `jpackage --app-version 1.6.4`**, so every app-image and installer
  published since v1.6.4 carried that version regardless of the release tag. It now derives from
  the pushed tag (`${GITHUB_REF_NAME#v}`, pre-release suffix stripped, since jpackage accepts only
  numeric `MAJOR[.MINOR[.PATCH]]`).
- **`dist/package.sh` carried the same stale `1.6.4`** and was broken by it: `MAIN_JAR` pointed at
  `svod-engine-1.6.4.jar`, which no longer exists, so the local packaging script failed its jar
  check before ever reaching jpackage. It now reads the Gradle `version` as the single source.

### Changed
- `CHANGELOG.md` backfilled for v1.7.0 → v1.11.2, which had been abandoned after v1.6.4.
- No engine behaviour or contract change; the App API stays at 0.22.0.

## v1.11.2 — 2026-07-25 (App API contract 0.22.0)

### Fixed — silent note corruption in the MCP `edit` tool
- **`edit` now refuses to persist a note when the post-edit length invariant fails or `newString`
  is missing** — what used to be silent corruption is a loud error. A malformed/partial edit is
  rejected before the write instead of being committed as truncated content. No contract change.

## v1.11.1 — 2026-07-15 (App API contract 0.22.0)

### Fixed — `GET /file/history` was ~12.7 s on a large vault
- **Native `git log` for path-scoped history (~12.7 s → <0.1 s** on the 77k-doc personal vault).
  Root cause: jgit's path-filtered `LogCommand` re-diffs every commit's tree along the path and
  cannot use commit-graph / changed-path bloom filters, so it walks the entire ancestry.
  `GitRepo.log()` now shells out to `git log -n <max> --format=… -- <path>` (the cap pushed down
  as `-n`), falling back to the jgit walk when the subprocess is unavailable. Renames are still
  not followed (unchanged behaviour).
- Default history cap raised 50 → 100, so an unset `max` never walks full history.
- No response-shape or contract change.

## v1.11.0 — 2026-07-15 (App API contract 0.22.0)

### Added — recall subsystem (session capture → distill → proposals)
- **Session capture.** `POST /api/v1/memory/capture` stores a raw transcript into
  `messy/sessions/`, idempotent on `sessionId` (written via `writeBytes`, bypassing the secret
  scan, so transcripts are kept verbatim).
- **Session inventory + distill marking.** `GET /api/v1/memory/sessions` (newest first,
  `?distilled` filter) and `POST /api/v1/memory/sessions/mark-distilled` (flips `distilled:true`
  and records `noteRefs`).
- **Proposals inbox.** `GET/POST /api/v1/memory/proposals` and `POST /…/proposals/{id}` — a
  suggestions queue with status transitions only; accepting a proposal never auto-creates a
  skill or tool.
- **Dashboard.** `GET /api/v1/memory/dashboard` — capture/distill counts plus byte-compression
  math.
- **Recall guard:** `messy/sessions/` is **unconditionally** excluded from recall in
  `LuceneIndex.buildFilter` — no `includeAll` / `includeMessy` / prefix-browse escape hatch, so
  raw transcripts stay out of recall the same way `<private>` does.

### Changed
- App API **contract 0.22.0** (additive): 7 new `/api/v1/memory/*` routes. Enum wire convention
  for `kind`/`scope`/`status` is **lowercase**.

### Out of scope
Distillation itself (LLM compression) is external — the engine only stores, serves, and marks.

## v1.10.0 — 2026-07-07 (App API contract 0.21.0)

### Added — retrieval cost + privacy controls
- **Token cost in search results** — `SearchHitDto.tokens`, so a client can show what a hit
  actually costs before packing it into a prompt.
- **`agentId` on MCP `commit.created` events** — writes are attributable to the agent that made
  them.
- **`<private>` index-exclusion** — content marked private is guarded out at prepare, plan-embed
  and `context_pack`, not just filtered at query time.
- **`messy/` recall quarantine** — drafts stay out of recall by default (`includeMessyInRecall`
  config to opt back in).

### Fixed — MCP sessions wedging after an engine restart
- **Own stdio↔HTTP MCP bridge replaces `mcp-remote` for Claude Desktop.** `mcp-remote` 0.1.38
  wedges permanently after an engine restart: SSE reconnect gives up after two attempts, then
  every POST hits a `404 Session not found` that it swallows without answering the client, so
  each tool call hangs until the 4-minute client timeout. The bridge caps every request (60 s
  default), returns structured JSON-RPC errors instead of hanging, re-initializes transparently
  on a 404 and retries once, and skips SSE entirely.
- **MCP session-lifecycle logging** — session create/close and unknown-session 404s are now
  logged; during the 2026-07-03 incident the engine-side view of the failure was invisible.

### Changed
- App API **contract 0.21.0** (additive).

## v1.9.0 — 2026-07-02 (App API contract 0.20.0)

### Added — partial edits, source conflict resolution, two-way write-back
- **MCP `edit` tool (partial edit).** Agents editing large notes had to resend the full content
  verbatim (transcription-error risk). `edit` replaces an exact substring: `oldString` must occur
  exactly once (`bad_request` when absent or ambiguous, `replaceAll` opt-in), with optimistic
  concurrency via `expectedRevision` or the revision read at edit time — a concurrent writer
  surfaces as the standard conflict shape, never a clobber. Tool count 14 → **15**.
- **Persisted source conflicts + resolve endpoint (contract 0.19.0).** A locally-edited synced
  file used to conflict forever with no way to see or settle it. `ExternalSource.conflicts` is
  persisted after each sync and exposed in `GET /sources`; `POST /api/v1/sources/{id}/resolve`
  takes `takeExternal` (external wins once) or `keepVault` (accept the local edit as the new
  baseline). The manifest was upgraded to a two-sided baseline (`SyncedState{ext,vault}`, legacy
  single-blob manifests load as `(v,v)`), which is what makes `keepVault` sound: the kept edit
  stays quiet while the external side is still, is never clobbered by the *old* external
  content, and a *new* external change re-surfaces as a conflict.
- **Opt-in two-way write-back (contract 0.20.0).** With `writeBack` on, a vault edit to an
  already-synced path flows *out* to the external file (atomic temp + rename) instead of
  conflicting, and is reported under `pushed`. Both-sides-changed stays a conflict — an external
  file that also changed is never clobbered. Vault-created files are not materialized
  externally; only tracked paths flow back. A debounced sync on `commit.created` lands the edit
  in the project file within ~a second, skipping the engine's own sync commits (no loops).
- **Browsable `main` mirror.** GitHub's web UI and desktop git clients list only heads + tags,
  never the `refs/svod/sync|backup` refs a vault rides on, so a fully backed-up vault looked
  empty in the browser. The canonical head is now best-effort force-pushed to `refs/heads/main`
  after sync and after a one-way backup push.

### Changed
- App API **contract 0.20.0** (additive): `writeBack` on `ExternalSource`, `pushed` on
  `SourceSyncResult`, `conflicts` + `POST /sources/{id}/resolve` (0.19.0).

## v1.8.1 — 2026-07-01 (App API contract 0.18.0)

### Fixed — phantom "update available" that never cleared
- The self-update check read `currentVersion` from a **hardcoded constant in `SvodNode`** that
  was left at `"1.7.0"` when v1.8.0 was cut, so the engine perpetually saw itself as 1.7.0 and
  advertised a 1.8.0 update that could never be satisfied. The constant and the Gradle version
  are now bumped together.

## v1.8.0 — 2026-06-29 (App API contract 0.18.0)

### Added — engine self-update
- **`GET /update/check` + `POST /update/apply`.** `UpdateService` checks GitHub
  `releases/latest` and gates on `ApiCompatibility` semver (`updateAvailable` = newer app
  version; `compatible` = same major). `apply()` spawns the detached `self-update.sh`
  (download → sha256 → atomic swap → `launchctl kickstart`) and is **opt-in**: 501 unless
  `SVOD_SELF_UPDATE_SCRIPT` is set, 409 when there is no compatible update. A failed GitHub
  fetch returns `200 updateAvailable=false` — never a 500.
- Pairs with the macOS Settings → Updates panel.

### Changed
- App API **contract 0.18.0** (additive): `/update/check`, `/update/apply`.

## v1.7.0 — 2026-06-29 (App API contract 0.17.0)

### Added — runtime vault CRUD + LLM-access (agent) management
- **Create/delete vaults at runtime** — `POST /api/v1/vaults` (contract 0.15.0) and
  `DELETE /api/v1/vaults/{id}` (contract 0.16.0), no restart required.
- **Manage MCP agents at runtime** — `GET/POST/PUT/DELETE /api/v1/agents` (contract 0.17.0).
  `AgentController` mutates the persistent config through `ConfigStore` and hot-reloads
  `AgentRegistry` atomically (build-then-swap), so granting or revoking an LLM's access takes
  effect on its next MCP call with no restart. Raw tokens are rejected — a secret must be given
  as a `Secrets` reference. `AgentsDto` carries `mcpPort` + `mcpUrl`.
- Pairs with the macOS Settings → LLM Access panel.

### Changed
- App API **contract 0.17.0** (additive, via 0.15.0 → 0.16.0 → 0.17.0).

## v1.6.4 — 2026-06-17 (App API contract 0.14.0)

### Fixed — Windows release no longer drops all its assets when MSVC setup breaks
- The release's Windows job died at `Set up MSVC` (`ilammy/msvc-dev-cmd`) after the GitHub runner
  shipped a new Visual Studio (VS 18 moved `vcvarsall.bat` to a path the action doesn't probe),
  which failed the whole job and dropped *both* Windows assets — including the app-image `.zip`
  that had already built. Marked the MSVC step `continue-on-error` (the native binary was always
  best-effort): the reliable Windows app-image now ships even when the native build can't link.
  Engine code unchanged from v1.6.3; this is a CI/release-workflow fix only.

## v1.6.3 — 2026-06-17 (App API contract 0.14.0)

### Fixed — O(vault) git operations made every write multi-second on large vaults
On a large vault (~10k+ tracked files) external-source auto-sync appeared not to run at all. The
watcher, debounce and worker were fine (confirmed by DEBUG logs) — the cost was **two O(working-tree)
git operations** on the single write-actor, each walking/statting *every* tracked file (~3–4 ms/file,
i.e. tens of seconds), so every change blocked the actor and the synced file only appeared much later.
Two fixes, both making the cost **O(changed paths)** instead of O(working tree):

- **Path-scoped commits.** Writes committed via `git add .` + a full `git status()`. New
  `GitRepo.commitPaths(paths, …)` edits the index (DirCache) directly — reads only the changed files,
  splices their blobs, writes the tree, moves HEAD — no working-tree walk. All path-aware write paths
  (single write, batch/source-sync, delete, move, move-with-backlinks, restore) use it; `.gitignore`
  handling and no-op detection are unchanged. Full-tree `commitAll` is kept only where semantically
  required (post-sync merge ingest, crash recovery, vault init).
- **Path-scoped external-change ingest.** The vault `FileWatcher` ran a full-tree `commitAll` on
  *every* change — including the engine's own writes — finding nothing new to commit (so no duplicate
  commit) but still burning the full-tree walk on the actor, blocking the next read/write. It now
  ingests only the paths its FS events actually touched (`ingestExternalChanges(paths)`), so an
  engine-written path is a cheap no-op and a genuine external edit still commits.
- **Measured on the live vault: steady-state auto-sync dropped from ~8–37 s to ~0.55 s (median);** a
  burst and a series of spaced edits converge in <1 s.
- Added DEBUG logging for external-source auto-sync (`fs event` / `auto-sync starting|done`) under the
  `dev.svod.engine.sources` logger, so event delivery and sync runs are visible in the log.

## v1.6.2 — 2026-06-17 (App API contract 0.14.0)

### Fixed — external-source auto-sync reliability under load
- **Auto-sync no longer stalls or cancels itself.** The per-source sync worker is now **decoupled from
  the watch lifecycle**. Previously the sync coroutine ran on the watcher's own scope, so when the
  native FSEvents watch died under load (its future completes) the 30s supervisor tore the whole
  watcher down and **cancelled the in-flight sync** (`WARN ... auto-sync ... failed: Job was
  cancelled`), and while dead it missed events — a series of edits could never converge.
- **Self-healing watch + trailing debounce (single-pending).** The DirectoryWatcher now re-arms
  itself (with backoff, plus a catch-up sync) without touching the worker; a running sync is **never
  cancelled** by a restart. The worker coalesces a burst into one sync `debounceMs` after the *last*
  event, and an edit arriving during a sync schedules exactly one follow-up — so every burst yields a
  completed sync, never a cancel-chain.
- **Expected cancellation is no longer logged as an error** — `CancellationException` is propagated
  (DEBUG), and the manager no longer tears a watcher down for a transient `!isAlive`. Real IO/scan
  failures still WARN. No API/contract change.

## v1.6.1 — 2026-06-17 (App API contract 0.14.0)

### Changed — external-source auto-sync latency
- **Sub-second auto-sync.** Lowered the per-source watcher debounce from 700 ms to 250 ms, cutting the
  measured edit→vault-update latency from ~757 ms to ~285 ms median (5 runs) — comfortably under 1 s
  even against FSEvents' 0.5 s worst-case coalescing window. The watcher already used the native
  FSEvents-backed `io.methvin:directory-watcher` (not the JDK `WatchService` polling fallback), so
  detection was never the bottleneck — the debounce was. Atomic-save (temp+rename) coalescing and the
  burst→single-sync behavior are unchanged (the existing coalescing test already ran at 250 ms).
  No API/contract change.

## v1.6.0 — 2026-06-17 (App API contract 0.14.0)

### Added — memory-system primitives (borrowed from "RAG → Memory Systems")
- **Memory typing** — a reserved frontmatter `type` (`policy|preference|fact|episode|note`, free-form)
  is indexed and filterable (`GET /search?type=`, MCP `search`/`context_pack` `type`), so the vault is
  no longer one undifferentiated corpus.
- **Lifecycle hiding** — frontmatter `status` (`active|provisional|revoked`), `superseded_by`, and
  `expires_at` are honored as retrieval filters: recall excludes revoked / provisional / superseded /
  past-expiry memories by default (`includeAll=true` to see them, or filter `status=` explicitly).
  Notes without these keys are **completely unaffected** (backward compatible).
- **Path A enumeration** — `context_pack` with `enumerate=true` returns *every* note matching a
  `type`/`tags` filter **in full, unranked, deterministic** (capped at 500), ignoring the token budget:
  the "rule book" (all active policies/preferences) loaded verbatim every turn, vs. ranked semantic
  recall (Path B).
- **`remember` MCP tool (promotion gate)** — turns an observation into a durable typed memory note:
  classify + scope (to the vault), dedup by normalized content hash (`memory/<type>/<hash>.md`), set
  `status` by type (fact/policy → `provisional`, preference/episode → `active`), and optionally
  `supersedes` a prior memory (revoke + link). Keeps an agent-written KB from poisoning its own recall.
  MCP tool count 13 → **14**.

### Changed
- App API **contract 0.14.0** (additive): `/search` gains `type`, `status`, `includeAll` query params
  and documents the reserved frontmatter keys + default lifecycle visibility.

### Not adopted / deferred
Episodic distillation (consolidation/summarization) deferred. Did **not** adopt the article's SQL
backend, multi-tenant row scoping (vault = scope), or its linear 0.4/0.6 fusion (Svod's RRF+reranker
stands). All new behavior is frontmatter conventions + Lucene filters — no datastore change.

## v1.5.0 — 2026-06-16 (App API contract 0.13.0)

### Added — per-source filesystem auto-sync
- **Auto-sync external sources on change.** A registered source can now opt into `autoSync`: a native
  FSEvents-backed filesystem watcher re-syncs it into the vault ~1s after its files settle, so an
  external project's docs flow in automatically without a manual sync. Events are debounced/coalesced
  (an editor's atomic temp-file-then-rename becomes a single sync) and noisy temp/dot files are
  ignored. Sync semantics are unchanged (it reuses `SourceSync`): external-wins-unless-locally-edited,
  conflict-preserve, prune soft-delete, secret-scanner skip, incremental reindex.
- **Runtime control, no restart**: `autoSync` on `POST /api/v1/sources` (idempotent by path) and a new
  **`PATCH /api/v1/sources/{id}`** `{ autoSync?, followSymlinks?, prune? }` that starts/stops the
  watcher immediately. Each source response carries `autoSync` and a live read-only `watching` flag.
- **`source.synced` event** (`{ vault, sourceId, created, updated, conflicts, deleted }`) emitted on
  each auto-sync, for the UI to reflect.
- The existing global scheduled `sourceSync` (config polling) stays as a coarse safety-net for hosts
  where native watching doesn't fire. A vanished source path stops its watcher (logged, no crash) and
  is re-watched when it reappears.

### Changed
- App API **contract 0.13.0** (additive): `autoSync`/`watching` on `ExternalSource`, `autoSync` on
  `RegisterSourceRequest`, new `PATCH /sources/{id}` + `PatchSourceRequest`, `source.synced` event.

### Out of scope (documented)
Watching remote/network paths; two-way (vault → source) flow — sources stay input-only.

## v1.4.0 — 2026-06-16 (App API contract 0.12.0)

### Added — two-way multi-machine sync
- **Multi-machine sync** over git as a bidirectional bus. A single user's machines edit the same
  vault and converge with no manual git. Symmetric topology (no authority/replica): one shared
  canonical ref `refs/svod/sync/<vaultId>` on the same remote used for backup. The sync cycle —
  commit pending → fetch → fast-forward / 3-way merge → non-force push (bounded retry on a
  non-fast-forward) — runs on a background poll (`syncIntervalMinutes`, default 3), on
  `POST /api/v1/sync/now`, and debounced after local writes settle.
- **Conflict handling**: a clean merge (structural YAML frontmatter + git line-level body, via
  `FrontmatterMerge`) commits automatically; a real overlap (or modify/delete) aborts the merge,
  leaves the local tree untouched, and records base/ours/theirs in the conflict queue. The user
  resolves via `POST /api/v1/conflicts/resolve`, which finalizes the merge commit. Nothing is lost.
- **Defense-in-depth**: an incoming file that trips the secret scanner is quarantined as a conflict,
  never written into the vault.
- **Persistent host identity** at `~/.config/svod/host-id`, recorded as the git committer (author
  stays the agent/UI) so history and the conflict UI can show "edited on machineA vs machineB".
- **`svod-engine clone <remote> <dest> <vaultId>`** CLI subcommand to bootstrap a new machine into an
  existing synced vault.
- **Scheduled auto-backup** (UI-controllable): `backupOnStartup` / `backupIntervalMinutes` /
  `backupOnChange`, with observable `lastBackupAt` / `lastBackupHead`.

### Changed
- Sync subsumes one-way backup: when a vault is synced, the one-way `refs/svod/backup/<vaultId>`
  push is retired (the canonical sync ref is the off-site disaster-recovery copy).
- `POST /api/v1/backup/now` reports "nothing to push / already up to date" as success
  (`ok:true`, `noChange:true`); `ok:false` is reserved for real failures.
- App API **contract 0.12.0** (additive, same major — compatible with existing clients): `syncEnabled`,
  `syncIntervalMinutes`, `syncStatus` (`inSync|syncing|conflicts|offline|error`), `lastSyncedAt`, and
  role `synced` on the sync config / status surface; `POST /sync/now` runs the real cycle.

### Out of scope (documented)
Real-time collaboration, multi-user permissions, a central server, P2P/LAN discovery, CRDTs, and Git
LFS / large binaries (a binary changed on both machines surfaces as a conflict).

## v1.3.0 — App API contract 0.10.0
Embedding ETA/rate, incremental link/tag index, `context_pack` MCP tool, reranker in `/settings`,
filter-only tag browse.

## v1.2.x — App API contract 0.8.0–0.9.0
Non-blocking keyword-first indexing + pluggable embedders, remote-embedder boot robustness,
`POST /embedder/models`, link-graph perf/parse fixes, oversized-chunk fault tolerance.

## v1.1.0 — App API contract 0.7.0
External sources (symlink import, prune, auto-sync).

## v1.0.0 / v1.0.1
First production release; GraalVM `native-image` binaries.
