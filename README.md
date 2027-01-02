# Svod

**Auditable, git-backed memory for AI agents — memory you can read, `git diff`, and restore.**

Svod is a local, headless knowledge base that gives one or many AI agents a shared, durable
memory and **never loses a file**. Every change an agent makes is an atomic, attributed git
commit over plain Markdown + YAML. An agent's memory stops being an opaque vector blob you
have to trust and becomes something you can open in any editor, search, diff, blame, branch,
and roll back — by hand or by tool.

It speaks **MCP** to agents (the same protocol Claude, Cursor, and the rest already use),
exposes a **local HTTP/WebSocket API** to UIs, and indexes everything for **hybrid search**
(keyword BM25 + semantic vectors, fused with RRF). One serialized writer guarantees no two
agents ever corrupt each other's work; optimistic concurrency means a stale write is rejected
with a conflict, never silently overwritten.

> **Positioning:** Svod is an alternative to opaque agent-memory stores (Mem0 / Letta / Zep),
> not a note-taking app and not a vector database you bolt on. The store of record *is* a git
> repo of Markdown — zero lock-in, full provenance.

**Jump to:**
[Why Svod](#why-svod-exists) ·
[Feature tour](#what-it-does-feature-tour) ·
[Architecture](#how-it-works-90-second-architecture) ·
[Agent interface (24 MCP tools)](#the-agent-interface--24-mcp-tools) ·
[Connecting an LLM agent](#connecting-an-llm-agent) ·
[App API for UIs](#the-ui-interface--local-app-api) ·
[Download & install](#download--install) ·
[Quickstart](#quickstart) ·
[Example scenarios](#example-scenarios) ·
[How it compares](#how-it-compares) ·
[Svod in 5 minutes](docs/overview-for-buyers.md) ·
[Status](#status)

---

## Why Svod exists

Agent memory today is usually one of two bad options:

1. **An opaque vector store.** Fast to write, impossible to audit. You can't see *what* the
   agent "remembered," you can't correct it without surgery, you can't diff it, and when it's
   wrong you can't tell *when* or *why* it went wrong. Recovery is "hope you have a backup."
2. **A pile of files an agent edits directly.** No concurrency control (two agents racing =
   lost writes), no history beyond the last save, no atomicity (a crash mid-write truncates a
   note), no search, no provenance.

Svod takes the auditable, durable substrate that already won for *code* — **git** — and makes
it a first-class memory backend for *agents*, behind a single safe writer and a real search
index. The result:

- **Nothing is ever lost.** Every mutation is a commit. A "deleted" file is a soft-delete to
  `.trash/` plus a commit — recoverable forever. Crash mid-write? Startup recovery completes
  or rolls back the partial write and cleans orphan temp files. `git fsck` stays clean.
- **Everything is attributable.** Each commit is authored by the specific agent (or the UI, or
  an external editor) that made it. "Which agent wrote this, and when?" is `git log`.
- **Wrong memory is fixable.** Bad note? `git revert`, restore a prior revision (`POST /api/v1/file/revert`, or the
  viewer's "Restore this version" button), or edit it in Obsidian. A misbehaving agent? `svod-engine undo-agent` reverts everything it changed since a
  point in one new commit. The agent sees the corrected state next read.
- **You are never locked in.** Export is the git tree. Import is a copy through the writer.
  The data is Markdown you already know how to read.

---

## What it does (feature tour)

| Capability | What it means in practice |
|---|---|
| **Single-writer integrity** | All writes funnel through one serialized actor (a coroutine + channel). No path bypasses it, so concurrent agents can never interleave a corrupt write. |
| **Atomic writes only** | tmp → fsync → rename → fsync dir. Never truncate-in-place, never hard `rm`. A power cut can't leave a half-written note. |
| **Git as durable history** | Every create/update/delete/move is a commit (via jgit). Full `log`, `diff`, `blame`, `restore`. The vault is a normal git repo you can clone. |
| **Optimistic concurrency** | Revision = git blob hash. Write with a stale revision → structured `conflict` + current content for a 3-way merge. **Never a silent overwrite.** |
| **Crash recovery** | On startup the engine reconciles the working tree against git, completes/rolls back partial writes, and removes orphan `.tmp` files. |
| **Hybrid search** | Lucene BM25 (lexical) + optional HNSW kNN vectors (semantic), fused with Reciprocal Rank Fusion. Heading-aware chunking. Filters by tag / path / date; fuzzy / prefix / phrase / field-scoped queries. |
| **Pluggable embeddings** | Default `onnx-local` runs `multilingual-e5-small` (MIT) in-process via ONNX Runtime — no server, no Python, no network at query time. Or `local-ollama` (a local Ollama server), `remote-openai` (any OpenAI-compatible `/v1/embeddings` endpoint, API key as a Secrets ref), or `none` for a guaranteed BM25-only baseline. Switchable at runtime via `PUT /api/v1/embedder`; `POST /api/v1/embedder/models` lists what a provider can serve. |
| **Optional reranking** | A second-stage cross-encoder re-scores the fused candidates for a relevance lift — opt-in, default off, degrades to the fused order on any failure. Configured under `reranker` and reported in `GET /settings`. |
| **MCP server for agents** | 24 tools over streamable HTTP, per-agent bearer tokens → git author (or the bound person, see team sharing), read-only/write roles, token-bucket rate limiting, append-only audit log, optional TLS. Memory review is chosen per agent (`requireReview`). |
| **Typed memory + review** | `remember` turns an observation into a typed memory note (policy / preference / fact / episode / procedure) with a lifecycle; `context_pack` recalls it (ranked, or the whole rule book with `enumerate=true`). A failed or successful attempt is an episode with `outcome` and `files`, recalled by path with the `context_pack` `file` filter. Review is per agent via `agents[].requireReview` (agents without one follow `memory.requireReview`) and **off by default since 1.30.0**; an agent that opts in has its fact/policy/procedure wait `provisional` in the review queue (`GET`/`POST /api/v1/memory/review`, the viewer's Memory review pane) until a person approves it; approving a procedure revokes and links the version it supersedes in the reviewer's commit. Opt-in `memory.selfContainmentCheck` flags a remembered memory that only makes sense inside its conversation (relative time, "as discussed above", a leading pronoun) with `needs-review: true` and returns the findings so the agent can rewrite it. Opt-in `memory.protectReviewed` refuses an agent's change to a note a person approved or declined. Opt-in [`memory.separateReviewer`](docs/security-overview.md#separate-reviewer) refuses a person's approval of what their own agent wrote. Opt-in [`memory.approvers`](docs/security-overview.md#folder-approvers) limits who can review a folder's memories. See [ADR-0018](docs/adr/0018-memory-fact-classification.md). |
| **Local App API + WebSocket** | An HTTP/JSON API for UIs (loopback by default; a shared engine serves it over TLS with personal keys), plus a live `/api/v1/events` stream (agent activity, commits, index updates, conflicts) so a UI feels alive. |
| **Wikilink graph + thematic graph** | `[[wikilinks]]` parsed into a backlink/outlink graph. Moving or renaming a note **rewrites every backlink in a single commit** — link integrity for free. Optionally (`graph.enabled`), a derived note graph (wikilinks + kNN similarity over the stored vectors) is clustered by Louvain into thematic communities, with optional build-time summaries: MCP `graph_communities` / `graph_community` / `graph_status`, App API `graph/communities` / `graph/community` / `graph/status` / `graph/rebuild`. |
| **Team vault sharing** | People are App API principals with personal keys, an `admin` flag and per-vault grants ([ADR-0019](docs/adr/0019-app-api-principals.md)). An agent can be bound to a person (`agents[].user`) and get a role per vault (`reader` / `writer` / `maintainer`); a bound agent's commits are authored by the person with a `Svod-Agent:` trailer, so history shows who stands behind each change. See [ADR-0020](docs/adr/0020-team-sharing-users-and-roles.md). |
| **Multiple vaults** | Run N vaults in one engine (e.g. `personal` + `work`), each its own git repo, lock, index, and sync remote. Routes select a vault via `?vault=`; agents are scoped to their granted vault. Cross-vault `[[vault:note]]` links resolve and surface as backlinks. |
| **Multi-host sync** | Replicate the vault across machines over git transport. Frontmatter-aware structured merge (YAML keys union, body via git 3-way). A designated merge authority keeps history deterministic; real conflicts are *surfaced*, never auto-resolved. |
| **Hardening** | Opt-in pre-commit secret scanning of note writes (`secretScanning`; with it on, recognised secrets in captured transcripts are redacted; binary files are not scanned, see [`docs/security-overview.md`](docs/security-overview.md)), opt-in personal-data review (`personalDataScanning`: agent writes that add emails, phone numbers, IBANs or card numbers wait in the Memory review queue), opt-in operator regex rules (`contentRules`: an agent write that adds a match is refused or waits for review), live metrics (write latency, queue depth, index lag, conflicts, sync status), secret refs (`env:` / `file:` / macOS `keychain:`) instead of plaintext tokens. |
| **Memory-poisoning cases** | Svod's own cases (not the OWASP ones), 25 attack cases run against the MCP tools by the test suite. Totals by configuration (defaults: 25 get through, 0 wait for review, 0 are blocked; hardened: 7 get through, 9 wait for review, 9 are blocked). See [the measured results and gaps](docs/memory-poisoning-results.md). |
| **Obsidian import, zero lock-in** | One-shot migration of an existing Obsidian vault — markdown + **attachments** (images/PDF) preserved, frontmatter + wikilinks intact, `.obsidian/` skipped. Idempotent (re-run reconciles, never clobbers). Symlinks are skipped by default or, with `followSymlinks`, materialized (file + whole directory links copied in). `--dry-run` previews the CLI import without writing. Leaving is just `git clone`. See [Using a Svod vault with Obsidian](docs/obsidian.md). |
| **Basic Memory import** | `svod-engine import-basic-memory <config.json> <dir> [into] [--dry-run]` (engine stopped) imports a Basic Memory project the same way: observations, relations and frontmatter kept verbatim, and relations that point at a note's `title` or `permalink` turned into resolvable `[[path\|Original]]` wikilinks. Idempotent, never clobbers. See [Moving from Basic Memory](docs/migrate-from-basic-memory.md). |
| **Claude Code memory import** | `svod-engine import-claude-memory <config.json> <memory-dir> [into] [--review] [--dry-run]` (engine stopped) imports a Claude Code auto-memory folder (`~/.claude/projects/*/memory/`) under `into` (default `claude-memory`), one note per memory: frontmatter and body kept, the memory's type (`metadata.type` or `type`) added as a tag next to `claude-memory`, and `[[name]]` links to another memory's `name` turned into resolvable `[[path\|name]]` wikilinks. The top-level `MEMORY.md` index is skipped. Idempotent, never clobbers. `--review` marks the notes `status: provisional`, so they wait in the review queue and stay out of recall until approved. See [Moving from Claude Code memory](docs/migrate-from-claude-code-memory.md). |
| **Rules file import** | `svod-engine import-rules <config.json> <project-dir\|rules-file> [into] [--dry-run]` (engine stopped) imports `CLAUDE.md`, `.claude/CLAUDE.md`, `AGENTS.md`, `.cursorrules` and `.cursor/rules` from a project folder, or one file you name, under `into` (default `rules`): one `type: policy` note per level 1-2 heading section. The notes always wait in the review queue. The `export-rules` managed section and `<private>` text are left out, and a re-run is idempotent. Give a second project its own `into` (for example `rules/shop-api`), or sections with the same file and heading names are skipped as different. A section you later edit in the source file is reported, not updated. Before `export-rules` writes to the same file, remove the originals you approved from it, or each rule appears twice. |
| **Mem0 import** | `svod-engine import-mem0 <config.json> <export.json> [into] [--review] [--dry-run]` (engine stopped) or `POST /api/v1/import` with `format: mem0` and a local JSON export file: one note per memory, idempotent by Mem0 id, through the single writer; categories become tags, a locally edited note is never overwritten. `--review` marks the memories `type: fact`, `status: provisional`, so they wait in the review queue until approved. |
| **ChatGPT / Claude.ai memory import** | `svod-engine import-chat-memory <config.json> <export> --from chatgpt\|claude [into] [--review] [--dry-run]` (engine stopped) imports saved memories copied from ChatGPT or Claude.ai (a text list, one memory per line or bullet, or a simple JSON file): one note per memory, idempotent by a hash of the text, a locally edited note is never overwritten. `--review` marks them `type: fact`, `status: provisional` for the review queue. See [Moving from ChatGPT or Claude.ai memory](docs/migrate-from-chatgpt-claude-memory.md). |
| **JSONL import** | `svod-engine import-jsonl <config.json> <file.jsonl> [into] [--review] [--dry-run]` (engine stopped) imports a JSON Lines file, one memory per line (`text`, optional `id`, `title`, `tags`, `created`, `type`): one note per line, idempotent by `id` or a hash of the text, a locally edited note is never overwritten. `--review` marks them `status: provisional` for the review queue. See [Moving from any JSON-exporting store](docs/migrate-from-jsonl.md). |
| **Notion import** | `svod-engine import-notion <config.json> <notion-export-dir> [into] [--dry-run]` (engine stopped) or `POST /api/v1/import` with `format: notion` imports an unzipped Notion "Markdown & CSV" export under `notion/`: page ids are removed from file and folder names, links between pages become `[[wikilinks]]`, attachment links follow the renamed files, and database CSVs are skipped (listed in `skipped`). Idempotent, never overwrites a local edit. |
| **External sources (re-syncable)** | Register a file/dir living *outside* the vault and re-sync its content in — the git-friendly answer to Obsidian's symlinked notes. *external-wins-unless-locally-edited*: external edits flow in, a vault copy you edited is a conflict (never clobbered). Optional `prune` soft-deletes files gone from the source (an edited copy is still protected); optional auto-sync on startup + interval. See [ADR-0016](docs/adr/0016-external-sources-and-symlink-import.md). |
| **UTF-8 / Cyrillic everywhere** | Filenames and content in any script. `core.quotepath=false`, tested with Cyrillic paths + YAML. |

---

## How it works (90-second architecture)

```
        AI agents (remote)            UI / scripts (local)            you (anytime)
              │                              │                            │
        MCP over HTTPS                 HTTP + WebSocket               git / editor /
        token + role                  loopback default                Obsidian
              │                              │                            │
              ▼                              ▼                            ▼
        ┌──────────────────────────────────────────────────────┐
        │                     Svod engine                        │
        │   ┌────────────────────────────────────────────────┐  │
        │   │      SINGLE WRITER (serialized actor)           │  │   atomic write,
        │   │   optimistic revision · soft-delete · commit    │  │   one commit per
        │   └────────────────────────────────────────────────┘  │   mutation
        │        │                    │                  │       │
        │   jgit (history)     Lucene (BM25+kNN)   wikilink graph │
        │        │                    ▲                          │
        │   file watcher  ───►  index off the write path         │
        └──────────────────────────────────────────────────────┘
                     │
              vault = a normal git repo of Markdown + YAML
                     │
              git transport ──► other Svod hosts (sync)
```

Reads fan out (search, history, graph — concurrent and cheap). **Writes are serialized**
through one actor, so integrity is structural, not best-effort. Indexing runs *off* the write
path, so a slow embed never blocks a write, and the index self-heals against git `HEAD` after
any wipe. The App API is **loopback by default**; remote agents come in through MCP with
TLS + per-agent tokens (architecture invariant #7). A shared engine may expose both ports off
loopback only with TLS on each, personal keys and `localAdmin` off (ADR-0019). Keyless App API
calls need a loopback `Host` and no foreign `Origin`, and MCP refuses a foreign `Origin`
([`docs/security-overview.md`](docs/security-overview.md)).

Full detail: [`docs/architecture.md`](docs/architecture.md) and the ADRs in
[`docs/adr/`](docs/adr/).

---

## The agent interface — 24 MCP tools

Per-agent bearer token authenticates and **becomes the git commit author**. Roles are
enforced *before* the engine is touched.

**Read (any role):** `read` · `list` · `tree` · `grep` · `search` · `context_pack` · `history` ·
`recent_changes` · `diff` · `get_revision` · `blame` · `link` · `graph_query` · `graph_communities` · `graph_community` · `graph_status`
**Write (WRITE role):** `write` · `edit` · `delete` · `restore` · `move` · `promote` · `remember` · `extract_memories`

**Prompts:** `recall` · `save`

**Resources:** `svod://rules` · `svod://note/{path}`

- `restore` undoes a soft delete: it takes the `.trash/` path that `delete` returned and moves the note back
  (or to `to` when its old path is taken) in one commit credited to the agent.
- The MCP prompts are ready-made session texts; clients show them as e.g. `/mcp__svod__recall`.
  `recall` starts a session: `recent_changes` from `since` (acting on the review decisions in it), then the
  rule book (`context_pack` enumerate=true for type=policy and type=preference), then `topic` if given. `save` wraps one up by
  turning what was learned into `remember` calls; its wording follows the agent's `requireReview`.
  Both take optional `since` and `topic`. A prompt is offered only when the agent may call every tool
  it names, so a READ_ONLY agent gets `recall` only, and a `tools` allowlist hides prompts the same way.
- The MCP resources are read-only: `svod://rules` is the rule book (every active policy and
  preference), and `svod://note/{path}` is one note in the agent's main vault, so Claude Code and
  Claude Desktop can @-attach them. They follow recall's visibility: no captured sessions, no
  `private: true` notes, no `messy/` drafts unless the vault includes them in recall, no revoked,
  provisional, superseded or expired memories, and `<private>` spans are removed. An agent sees them
  only if it may call `read` (role, `tools` allowlist, vault grant); a hidden note reads as not found.

- `tree` shows the folder structure with recursive file counts, and at the vault root the memory types in use and the
  vault's `AGENTS.md` when git history shows a person wrote it or moved it in from another vault (an edit on disk has no author); `grep` finds exact text or a regex
  and returns line hits. `grep` obeys recall's visibility: captured sessions never, `messy/` drafts
  only with a `messy/` prefix, `<private>` content never.
- `recent_changes` is the vault-wide change feed for catching up at session start: commits newest
  first back to `since` (a commit id such as the `head` of your last call, or an ISO date), each with
  author, agent and changed paths marked add/modify/delete/rename/restore. Page with
  `before` = `nextCursor`. It does not include note content; `diff`/`get_revision` give it. A path a person reviewed
  in that commit also has `decision` (approved, declined or reopened), the reviewer's `reason` when there is one, and
  `yourProposal` when the calling agent proposed the memory. Only decisions by a person are marked, the note must still
  be at the same path, and private notes and captured sessions get no mark. Nor does a decision in a commit of more
  than two paths or one written by sync. The last agent that changed the note before the decision counts as its
  proposer, also when it only moved the note or one it links to.
- `blame` attributes each line of a note at HEAD to the commit that last changed it, with author,
  date and the `Svod-Agent` when present. Committed history only; renames are not followed.

- `search` runs hybrid retrieval (BM25 + vectors, RRF-fused, plus any reranker) with `mode`
  (`keyword`/`semantic`/`hybrid`) and filters; `context_pack` goes one step further — it assembles
  the top hits into a single **token-budgeted, deduped, cited** context block (each block carries the
  note's latest commit + author), the one-call "recall my memory about X" primitive for an agent.
- **Typed memory + two retrieval paths.** A note's frontmatter `type` (policy/preference/fact/
  episode/procedure) classifies it; `status` (`active`/`provisional`/`revoked`), `superseded_by` and `expires_at`
  give it a lifecycle (recall hides revoked/provisional/superseded/expired by default; `search` and
  `context_pack` report the hidden matches per reason in `withheld`, with a hint to retry with
  `includeAll=true`). `context_pack`
  with `enumerate=true` returns *every* note matching a `type`/`tags` filter **in full, unranked** —
  the "rule book" (all active policies/preferences) loaded verbatim, vs. the ranked semantic recall.
- **What was in force on a date.** `search` and `context_pack` take `asOf` (an ISO-8601 instant, or a date meaning
  the end of that UTC day). The answer uses the notes, provenance and lifecycle of the last commit at or before that
  time, and names the commit it used: `context_pack` `enumerate=true` `type=policy` `asOf=2026-03-01`. A change that
  came in through a sync merge counts from the merge, not from its own commit time. An `asOf` query is keyword-only
  and cannot be combined with `graphExpand`.
- **Procedures.** `type: procedure` holds ordered how-to steps (one per line) for a `subject`. A new
  `active` version for a subject is an attributed git commit that revokes and links the previous one
  when the similarity search for the new text finds it (no model judges it; a full rewrite may not
  be found, so pass `supersedes` then). A `provisional` version (from an agent with `requireReview`,
  whatever `status` it passes, or from `extract_memories`) records `supersedes:` and `remember` returns it as `pendingSupersede`,
  but the approved version stays active: approving the new version in the review queue revokes the
  version it supersedes and sets its `superseded_by` in the same commit, under the reviewer's name.
  Declining it leaves the old one active. Load them all with
  `context_pack` `enumerate=true` `type=procedure`.
- **Project notes for coding agents.** `search` and `context_pack` take `folder`, matched on whole path
  segments; `context_pack` `indexRest=true` also lists the matching notes that did not fit, as path and title,
  inside the same token budget. `remember` with `mayReplace=false` never changes an existing note: an update
  waits `provisional` until a person approves it. See [the flow](docs/project-notes-for-agents.md).
- **Attempts by file.** `remember` with `outcome` (`failed` or `succeeded`) stores an episode, and `files`
  (up to 50 repo-relative paths, on any type) ties a memory to the code it is about. Before changing a file,
  an agent calls `context_pack` with `file` and no query to get what was recorded about it; a path ending in
  `/` means a folder. Matching is case-sensitive and does not follow renames. A note that already had `files`
  in its frontmatter becomes filterable when it is next indexed.
- `remember` is the **promotion gate**: it turns an observation into a durable typed memory note —
  dedups by content, sets `status` by type (fact/policy/procedure enter `provisional` under review, and a `status`
  the caller passes is ignored there), and `supersedes` an older memory of the same type by revoking + linking it,
  for a `provisional` update only once a person approves it — so an agent-written KB doesn't poison its own recall.
  When the memory waits in the review queue (`provisional`, or `needs-review`), the result also carries
  `reviewUrl`, a link ending in `#review=<path>` that opens its row in the web viewer's Memory review pane.
  The field is absent when no viewer is served, the engine binds a wildcard address, `publicMcpUrl` is set,
  or the memory is not in the default vault.
  Review of agent-written memory is chosen per agent. By default (since 1.30.0) there is none: every
  memory enters `active` at once, an `UNCERTAIN` one with `needs-review: true` so a person can still
  look at it, and a `CONTRADICTION` with its `contradicts:` link to the other side. A memory that became active
  without review can be retired from its open note or its Rules row in the web viewer; this is the decline action.
  An agent with
  `"requireReview": true` in its `agents[]` entry (or set via `PUT /api/v1/agents/{id}`) has its
  fact/policy/procedure stored `provisional`, waiting in the review queue until a person approves it in the
  reference web viewer's Memory review pane (`examples/web-viewer`), with `svod-engine review` in a terminal, or through
  `POST /api/v1/memory/review`. Under review, an update of a fact, policy or procedure through `remember` leaves the
  old memory in recall until the new one is approved; `write`, `edit`, `move` and `delete` are not held by
  `requireReview`. Agents without their own setting follow `"memory": { "requireReview": … }` (default
  `false`). Each agent's MCP instructions and tool descriptions say what applies to it, and
  `GET /api/v1/settings` reports the engine-wide default as `memory.requireReview`.
  A note the engine holds records why in its `review_cause` frontmatter line (fixed codes and rule names only; the
  queue and the viewer show it, approve and decline remove it). It is information, not a security boundary: an
  agent's `write` or `edit` can change frontmatter.
- **Subjects.** When `remember` stores a memory under a subject no other memory of its type has, and close ones use
  another subject, it returns them as `similarSubjects` with a `subjectHint`. The agent decides; nothing is merged.
- **Close memories.** `GET /api/v1/memory/clusters` lists active memories of one type that say nearly the same thing,
  as a starting point for consolidating them by hand. It writes nothing and calls no model.
- `"memory": { "recallTrail": false }` (default `true`) stops recording which notes each successful
  `context_pack` call delivered to which agent. While on, the paths (never the query or note text) go to the
  vault's agent audit log, which grows with each call; an engine admin reads them per note with
  `GET /api/v1/audit/recalls?path=…` or the web viewer's "Who received this" button. `read`, `search`, `grep`
  and MCP resources are not recorded.
- `"memory": { "selfContainmentCheck": true }` (default `false`) stores a remembered memory that only makes
  sense inside its conversation (relative time, "as discussed above", a leading pronoun) with
  `needs-review: true` and returns `selfContainment` findings plus a `hint` to rewrite it.
- `"memory": { "protectReviewed": true }` (default `false`) stops an agent from changing, removing or
  retiring a note a person has approved or declined: its MCP `write`, `edit`, `delete`, `move`, `promote`
  or `remember` on that note returns `denied`, is audited, and commits nothing. People are not affected.
  See [Reviewed notes](docs/security-overview.md#reviewed-notes) for the limits.
- `"memory": { "separateReviewer": true }` (default `false`) stops a person from approving a memory that an
  agent bound to them wrote or changed: another person has to. Declining and reopening still work.
  See [Separate reviewer](docs/security-overview.md#separate-reviewer) for the limits.
- `"memory": { "approvers": { "security": ["maria"] } }` (empty by default) lets only the named users and engine
  admins approve, decline, reopen or defer memories in that folder. It covers review actions only, not direct file writes.
  See [Folder approvers](docs/security-overview.md#folder-approvers).
- `extract_memories` is **opt-in**: given a finished conversation transcript, a configured local
  model (`"memory": { "extractionProvider": "ollama", "extractionModel": … }`, endpoint defaulting to
  the embedder's Ollama endpoint) proposes candidate memories, and each goes through the `remember`
  gate. Its output is **always `provisional`**, whatever `requireReview` says, so it waits in the
  Memory review queue and stays out of recall until a person approves it. Each such entry in `memories`
  has its own `reviewUrl` (`#review=<path>`), absent in the same cases as for `remember`. A transcript with secrets
  is refused before any model sees it. With no provider configured (the default) the tool answers
  "not configured" and writes nothing. Pass `format: "langsmith"` or `format: "braintrust"` to hand
  it a run export (JSON object, array or JSONL) instead of a plain transcript: it is converted to a
  `role: text` transcript first, which gets the same secret check and provisional review.
  `format: "github-pr"` takes the JSON of `gh pr view 123 --json number,title,body,author,comments,reviews`
  as the `transcript` and turns the PR's title, description, comments and reviews into a transcript
  labelled with each author's login and role. Svod makes no network call and needs no GitHub token;
  bot, empty and minimized entries are dropped, and the results are still provisional and wait in
  the Memory review queue. `format: "claude-code"` takes the contents of a Claude Code session file
  (`~/.claude/projects/<project>/<session>.jsonl`) as the `transcript` and keeps only the user's
  prompts and the assistant's text: tool calls, tool results, thinking, subagent (sidechain),
  `/compact` summary, local command output and summary lines are dropped. Svod reads no files itself and makes no network call; the results stay
  provisional in the Memory review queue. To send a finished Claude Code session automatically, add the
  opt-in [Claude Code hooks](examples/claude-code-hooks/README.md).
- `write` / `delete` / `move` take an optional `expectedRevision` for optimistic concurrency —
  a mismatch returns a structured `conflict` (with current content), not a protocol error.
- `move` rewrites all backlinks atomically.
- `move` with `toVault` moves a note into another vault: it is added there and soft-deleted to
  `.trash/` here, and links to it here become `[[toVault:to]]`. Two attributed commits (one per vault,
  each with a `move` audit entry); the agent needs a writer grant on both vaults. Attachments are
  copied byte for byte.
- A session-based (2025-11-25) MCP client that goes away without closing its session is dropped
  after `"mcp": { "sessionIdleMinutes": 30 }` (default 30) without a request; when it comes back it
  gets 404 and re-initializes. Stateless (2026-07-28) requests keep no session.
- `promote` moves a note from a scratch `messy/` namespace into the curated `vault/` (a
  revision-checked move) — the "draft → publish" path for agents.
- A `READ_ONLY` token is not offered write tools, and calling one fails as an unknown tool; an over-quota agent gets `rate_limited`;
  every action (including denials and conflicts) lands in an append-only audit log.

### Connecting an LLM agent

Point any MCP-capable client (Claude Desktop/Code, Cursor, OpenAI Codex CLI, VS Code/GitHub Copilot,
Windsurf, Gemini CLI, or an agent framework such as LangGraph,
the OpenAI Agents SDK, the Vercel AI SDK or Mastra) at the engine's **MCP endpoint** and authenticate
with one of the bearer tokens from your config's `agents` list. For copy-paste framework setups, see
[Use Svod from your agent framework](docs/integrations-agent-frameworks.md). For every MCP client on one
page, with a check-it-works step, see [Connect your MCP client](docs/connect-clients.md).

- **URL:** `http://127.0.0.1:7518/mcp` (streamable HTTP; HTTPS when `mcpTls` is configured — required
  for any non-loopback access).
- **Auth:** header `Authorization: Bearer <token>`, where `<token>` is an agent's `token` from the
  config (a literal value or a `env:` / `file:` / `keychain:` Secrets ref). The token *is* the
  identity — its `agentId` becomes the git commit author and its `role` (`WRITE` / `READ_ONLY`) gates
  every call. An agent may also set an optional `"tools": ["search", "context_pack", ...]` allowlist:
  `tools/list` then offers only those tools (within its role), and any other tool fails as unknown.
  An optional `"writePaths": ["projects/x"]` limits where the agent may write: a mutating tool aimed
  at a path outside those folders is denied. Reads are not limited, the list never widens the role,
  and a bad entry stops the engine from starting.
  An optional `"expiresAt": "2027-03-31T00:00:00Z"` makes MCP refuse the agent's token from that instant.

`svod-engine init` (see [Quickstart](#quickstart)) prints every one of the blocks below, filled in with your
own endpoint and the new agent's token (shown here as `friday-write-token`).

Claude Desktop — add to `claude_desktop_config.json`:

```json
{
    "mcpServers": {
        "svod-memory": {
            "command": "svod-engine",
            "args": [
                "stdio"
            ],
            "env": {
                "SVOD_TOKEN": "friday-write-token",
                "SVOD_MCP_URL": "http://127.0.0.1:7518/mcp"
            }
        }
    }
}
```

Claude Desktop starts local commands, so this entry runs `svod-engine stdio`, a small bridge that forwards
its stdin/stdout to the engine's MCP endpoint (no Node or `mcp-remote` needed). The engine must already be
running; the token stays in `env`, off the command line. If the engine restarts, the bridge opens a new
session and retries once; a request the engine does not answer becomes an error instead of a hang. If
Claude Desktop cannot find `svod-engine`, put its absolute path in `command`.

Cursor — add to `~/.cursor/mcp.json`:

```json
{
    "mcpServers": {
        "svod-memory": {
            "url": "http://127.0.0.1:7518/mcp",
            "headers": {
                "Authorization": "Bearer friday-write-token"
            }
        }
    }
}
```

Claude Code — run:

```sh
claude mcp add --transport http svod-memory http://127.0.0.1:7518/mcp --header "Authorization: Bearer friday-write-token"
```

Or install the Claude Code plugin (`/plugin install svod@svod`, see [Find Svod in MCP directories](#find-svod-in-mcp-directories)),
which reads the token from `SVOD_AGENT_TOKEN`.

The plugin enables no hooks. The opt-in [Claude Code hooks](examples/claude-code-hooks/README.md) print the
vault's active rules at session start and send the finished session to `extract_memories`, where every
result waits for review.

Codex CLI — add to `~/.codex/config.toml`:

```toml
[mcp_servers.svod-memory]
url = "http://127.0.0.1:7518/mcp"
http_headers = { "Authorization" = "Bearer friday-write-token" }
```

VS Code / GitHub Copilot — add to `.vscode/mcp.json` or the user-level MCP config:

```json
{
    "servers": {
        "svod-memory": {
            "type": "http",
            "url": "http://127.0.0.1:7518/mcp",
            "headers": {
                "Authorization": "Bearer friday-write-token"
            }
        }
    }
}
```

Windsurf — add to `~/.codeium/windsurf/mcp_config.json`:

```json
{
    "mcpServers": {
        "svod-memory": {
            "serverUrl": "http://127.0.0.1:7518/mcp",
            "headers": {
                "Authorization": "Bearer friday-write-token"
            }
        }
    }
}
```

For Gemini CLI there is also a one-command extension install; see "Find Svod in MCP directories" below.

Gemini CLI — add to `~/.gemini/settings.json`:

```json
{
    "mcpServers": {
        "svod-memory": {
            "httpUrl": "http://127.0.0.1:7518/mcp",
            "headers": {
                "Authorization": "Bearer friday-write-token"
            }
        }
    }
}
```

`init` also prints one-click install links for Cursor and VS Code, filled in with your real token.
Hand one to the IDE with your OS link opener, quoted (`open '<link>'` on macOS, `xdg-open '<link>'` on Linux):
unquoted, a shell cuts the Cursor link at `&`, and a browser address bar may send the token to its search provider.

```text
Cursor: cursor://anysphere.cursor-deeplink/mcp/install?name=svod-memory&config=eyJ1cmwiOiJodHRwOi8vMTI3LjAuMC4xOjc1MTgvbWNwIiwiaGVhZGVycyI6eyJBdXRob3JpemF0aW9uIjoiQmVhcmVyIGZyaWRheS13cml0ZS10b2tlbiJ9fQ%3D%3D
VS Code: vscode:mcp/install?%7B%22name%22%3A%22svod-memory%22%2C%22type%22%3A%22http%22%2C%22url%22%3A%22http%3A%2F%2F127.0.0.1%3A7518%2Fmcp%22%2C%22headers%22%3A%7B%22Authorization%22%3A%22Bearer%20friday-write-token%22%7D%7D
```

The links carry the token, so do not paste them anywhere public.

#### Ready-to-paste system prompt

Drop this into your agent's system prompt so it actually *uses* the memory well:

```text
You have a persistent, git-backed memory called Svod, reached through its MCP tools. It is your
durable long-term memory across sessions — auditable Markdown notes, not a black box.

Recall first, then answer:
- Before answering anything that might rely on earlier knowledge, call `context_pack` with a short
  query and a token budget (e.g. 1500) to pull the relevant notes assembled into one cited block.
  Use `search` (mode=hybrid) when you want raw hits to inspect, or filter-only (tags/pathPrefix) to
  browse. Use `link` / `graph_query` to follow connections between notes; `graph_query` also
  names them (`contradicts`, `supersedes` or any frontmatter field that holds a `[[link]]`).

Write durable facts as you learn them:
- Use `write` to save a note as Markdown. Put it under a clear path (e.g. `projects/<x>/decisions.md`).
  Add YAML frontmatter `tags: [..]` for retrieval, and link related notes with `[[wikilinks]]`.
- To UPDATE an existing note safely, first `read` it to get its `revision`, then `write` with
  `expectedRevision` set to that value. If you get a `conflict`, someone changed it meanwhile — re-read,
  merge, and retry. Never blindly overwrite.
- Draft uncertain material under `messy/` and `promote` it into `vault/` once confirmed.
- Deletes are soft (recoverable); use `delete` rather than overwriting with empty content.

Principles:
- Prefer small, well-titled, linked notes over one giant note. One fact per note where it helps recall.
- Everything you write is attributed to you and versioned — write as if a human will read the diff.
- If a tool returns `rate_limited` or `denied`, stop and report it; do not retry in a loop.
```

For read-only, reviewed-write and multi-vault variants and where to put them (AGENTS.md, CLAUDE.md), see [Agent memory prompt playbook](docs/agent-prompt-playbook.md).

## The UI interface — local App API

Loopback HTTP/JSON, validated against [`contract/openapi.yaml`](contract/openapi.yaml) (the
versioned single source of truth for every client — currently **0.50.0**):

- **Health:** `/health` · `/ready`
- **Content:** `/api/v1/` `tree` · `file` (GET/PUT/DELETE; DELETE under `.trash/` purges, admin only) ·
  `file/move` (`toVault` moves a note into another vault) · `file/restore` · `file/revert` (writes an earlier revision back as a new commit) · `file/history` · `file/diff` · `file/revision` · `file/blame` · `file/links` ·
  `trash` (list soft-deleted files) · `changes` (vault-wide change feed, paged)
- **Discovery:** `search` (filter-only "browse by tag" when `q` is omitted) · `graph` · `tags`
- **Graph (thematic):** `graph/communities` · `graph/community` · `graph/status` · `graph/rebuild`
- **People & agents** ([ADR-0019](docs/adr/0019-app-api-principals.md),
  [ADR-0020](docs/adr/0020-team-sharing-users-and-roles.md)): `me` · `users` · `users/{id}` ·
  `users/{id}/key` · `agents` · `agents/{id}` · `stats` (engine admin only) ·
  `audit` (agent audit trail, engine admin only) ·
  `audit/recalls` (which agents `context_pack` delivered a note to, engine admin only) · `lint` (vault health report, engine admin only)
- **Memory:** `memory/review` (GET queue / POST approve, decline, reopen, defer until a date) ·
  `memory/review/decided` (approved and declined memories) · `memory/rulebook` ·
  `memory/clusters` ·
  `memory/capture` · `memory/sessions` · `memory/sessions/mark-distilled` · `memory/proposals` ·
  `memory/proposals/{id}` · `memory/dashboard`
- **Updates & secrets:** `update/check` · `update/apply` · `secrets` (upload once, get a `file:` ref)
- **Index & embedder:** `index/status` · `index/reembed` · `index/pause` · `index/resume` ·
  `embedder` (PUT, switch provider) · `embedder/test` · `embedder/models` · `settings`
- **Conflicts & sync:** `conflicts` · `conflicts/resolve` · `sync/config` · `sync/status` ·
  `sync/now` · `backup/now` · `settings/backup` · `maintenance/reindex`
- **Import & external sources:** `import` · `sources` (GET/POST) · `sources/{id}` (PATCH/DELETE) ·
  `sources/{id}/sync` · `sources/{id}/resolve` · `sources/sync`
- **Multi-vault:** `vaults` · `vaults/{id}`; every per-vault route takes `?vault=<id>`. The reference web
  viewer shows a vault picker with waiting counts when the caller can read more than one vault; search, history,
  review, conflicts, trash and audit follow the choice
- **Live + metrics:** `events` (WebSocket) · `/api/v1/metrics` (JSON) · **`/metrics`** (Prometheus
  text exposition, for scrapers — at the root, outside the versioned contract)
  — incl. `svod_conflicts`, `svod_sync_held_seconds` / `svod_sync_out_of_sync_seconds` per synced
  vault and `svod_mcp_live_sessions`

The `conflicts` endpoint carries each conflict's `base`/`ours`/`theirs` so a client can render a
3-way merge; `conflicts/resolve` commits the merged content through the single writer and clears
it. The reference web viewer's **Sync conflicts** pane (`examples/web-viewer`) is a ready-made
client: it shows base / ours / theirs side by side and resolves with keep ours (`keepMine`), take
theirs (`acceptIncoming`) or an edited merge (`content`).

The WebSocket streams `agent.activity` / `commit.created` / `index.updated` / `index.progress` /
`file.changed` / `conflict` / `engine.status` live — what powers the "watch your agents think" feed.

---

## Download & install

Prebuilt, self-contained app-images for every release are on the
**[Releases page](https://github.com/FleetQ/svod-engine/releases/latest)** — a bundled trimmed JVM,
no Java needed, every embedder including in-process `onnx-local` semantic search:

#### Install with one command (macOS and Linux)

On macOS (Apple Silicon) and Linux (x64):

```sh
curl -fsSL https://raw.githubusercontent.com/FleetQ/svod-engine/main/dist/install.sh | sh
```

Or download the script, read it, then run it:

```sh
curl -fsSL -o install.sh https://raw.githubusercontent.com/FleetQ/svod-engine/main/dist/install.sh
sh install.sh
```

[`dist/install.sh`](dist/install.sh) downloads the latest release and checks the archive against the release's
`SHA256SUMS` (this catches a corrupted or mismatched file; it is not a signature). It unpacks it into
`~/.local/share/svod-engine/<version>` and creates the command `~/.local/bin/svod-engine`. It overwrites no existing
install, command or config, starts nothing and edits no shell profile; if `~/.local/bin` is not on your `PATH`, it
prints the line to add. To install a particular release, set `SVOD_VERSION` for the shell that runs the script
(`curl … | SVOD_VERSION=<version> sh`).

To uninstall, stop the engine and disable its service if you set one up, then delete `~/.local/bin/svod-engine`
and `~/.local/share/svod-engine`. Your vault and config are not in either.

Or download a release by hand:

| OS | Download | Run |
|---|---|---|
| **macOS** (Apple Silicon) | `SvodEngine-macos-arm64.tar.gz` | `./SvodEngine.app/Contents/MacOS/SvodEngine config.json` |
| **Linux** (x64) | `SvodEngine-linux-x64.tar.gz` | `./SvodEngine/bin/SvodEngine config.json` |
| **Windows** (x64) | `SvodEngine-windows-x64.zip` | `SvodEngine\SvodEngine.exe config.json` |

Every OS follows the same three steps: **(1)** unpack the download, **(2)** create a `config.json` —
fastest is `init ~/svod` (e.g. `./SvodEngine/bin/SvodEngine init ~/svod`), which writes
`~/svod/config.json` with a random agent token and prints how to connect your agent; or write one by
hand (see [Quickstart](#quickstart) for a minimal one, or copy
[`dist/config.sample.json`](dist/config.sample.json)), **(3)** run the engine with that config as its
only argument. It binds `127.0.0.1:7517` (App API) + `127.0.0.1:7518` (MCP) by default.
To move a running engine to a newer release without losing memory, see the
[upgrade guide](docs/upgrade.md).

#### macOS (Apple Silicon)

```sh
tar xzf SvodEngine-macos-arm64.tar.gz                       # → SvodEngine.app
xattr -dr com.apple.quarantine SvodEngine.app              # only if the build is unsigned (see note)
./SvodEngine.app/Contents/MacOS/SvodEngine ~/svod/config.json
```

> Gatekeeper: release binaries are signed + notarized when a signing identity is configured. For an
> unsigned build, run the `xattr` line above once (or right-click the app → **Open**).

#### Linux (x64)

```sh
tar xzf SvodEngine-linux-x64.tar.gz                         # → SvodEngine/
./SvodEngine/bin/SvodEngine ~/svod/config.json
```

#### Windows (x64)

```powershell
Expand-Archive SvodEngine-windows-x64.zip -DestinationPath .   # → SvodEngine\
.\SvodEngine\SvodEngine.exe C:\svod\config.json
```

Verify it's up (any OS): `curl http://127.0.0.1:7517/ready` → `{"ready":true,...}`, and open
`http://127.0.0.1:7517/` for the web viewer, which is built into the engine.

The viewer is on when `localAdmin` is `true` (the default). A shared engine (`localAdmin: false`) serves it only with
`"webViewer": true` or a `webViewerPath`. `"webViewer": false` turns it off. `webViewerPath` serves your own folder
instead of the built-in files. When you can read more than one vault, the viewer shows a vault picker with the number of
memories waiting in each; search, history, review, conflicts, trash and audit follow the choice.

#### Run it as a background service (always-on)

So the engine survives logout/reboot and the UI's "Start Svod" can wake it. On macOS and Linux, a release build
writes the service file itself, with the absolute paths of its launcher and your config (keep both where they are):

```sh
./SvodEngine.app/Contents/MacOS/SvodEngine service ~/svod/config.json --install   # macOS
./SvodEngine/bin/SvodEngine service ~/svod/config.json --install                  # Linux
```

Without `--install` it only prints the file. With it, it writes `~/Library/LaunchAgents/dev.svod.engine.plist` or
`~/.config/systemd/user/svod.service`, never over an existing file, and prints the commands below. Stop an engine you
started by hand first, then:

- **macOS — launchd.** It starts at login.
  ```sh
  launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/dev.svod.engine.plist
  ```
- **Linux — `systemd --user`.**
  ```sh
  systemctl --user daemon-reload
  systemctl --user enable --now svod
  loginctl enable-linger        # start at boot, without a login
  ```

A source build (`installDist`, plain JVM) has to be set up by hand:

- **macOS.** Edit the sample [`dist/launchd/dev.svod.engine.plist`](dist/launchd/dev.svod.engine.plist) (set the binary +
  config paths), then:
  ```sh
  cp dist/launchd/dev.svod.engine.plist ~/Library/LaunchAgents/
  launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/dev.svod.engine.plist
  launchctl kickstart -k gui/$(id -u)/dev.svod.engine     # start (or restart) now
  ```
- **Linux.** Create `~/.config/systemd/user/svod.service` with
  `ExecStart=/path/to/bin/svod-engine /path/to/config.json` and `Environment=JAVA_HOME=/path/to/jdk-20` (a service
  does not get your shell's `JAVA_HOME` or `PATH`), then
  `systemctl --user enable --now svod` (add `loginctl enable-linger $USER` to keep it running after logout).
- **Windows — Task Scheduler.** Create a task triggered **At log on** running
  `SvodEngine.exe C:\svod\config.json`, or wrap the `.exe` as a Windows service with a tool like NSSM.

### Native binary (single executable, no JVM)

Each release also ships a GraalVM `native-image` build — one self-contained executable with instant
startup and no bundled runtime. It serves the `none` (BM25) and `ollama` embedders; it does **not**
include in-process `onnx-local` semantic search (DJL/ONNX are JVM-only — use the app-image above for that).

| OS | Download | Run |
|---|---|---|
| **macOS** (Apple Silicon) | `svod-engine-macos-arm64` | `chmod +x svod-engine-macos-arm64 && ./svod-engine-macos-arm64 config.json` |
| **Linux** (x64) | `svod-engine-linux-x64` | `chmod +x svod-engine-linux-x64 && ./svod-engine-linux-x64 config.json` |
| **Windows** (x64) | `svod-engine-windows-x64.exe` | `svod-engine-windows-x64.exe config.json` |

Built on **Oracle GraalVM** for JDK 23: with Profile-Guided Optimization on Linux, `-O3` on Windows, a plain
build on macOS (the PGO build does not fit the macOS CI runner's memory);
the app-images stay on GraalVM CE / JDK 21. Oracle GraalVM is licensed under the
[GraalVM Free Terms and Conditions](https://www.oracle.com/downloads/licenses/graal-free-license.html)
(free, production use allowed); the parts of it inside the native binaries are under that licence, the engine
code stays Apache-2.0. Redistributors must keep these binaries free of charge: GFTC allows redistribution only under its own terms and with no fee for products or services that include or use them (the Apache-2.0 source and the app-images have no such condition). See [ADR-0015](docs/adr/0015-native-image-and-cross-platform-releases.md).

Build from source instead? Read on.

## Quickstart

Requires a JDK (20 used here; the Gradle wrapper is committed).

Want agent writes to wait for a person first? Follow [Agent memory with human review in 10 minutes](docs/quickstart-reviewed-memory.md).

Just you, on one machine? Follow [Svod for one developer in 5 minutes](docs/solo-local-quickstart.md).

Fastest start: let the engine write the config for you, then run with it. The web viewer is built into the engine and opens at `http://127.0.0.1:7517/`. `init` ends with a "Next steps" summary: the start command, the viewer URL, `svod-engine doctor` with your config path, a link to docs/connect-clients.md and a `--demo` hint.

```sh
svod-engine init ~/svod                    # writes ~/svod/config.json (never overwrites); add --embedder onnx-local for semantic search
svod-engine add-agent ~/svod/config.json scribe # add another agent with its own token and print its client setup (engine stopped)
svod-engine rotate-token ~/svod/config.json scribe # give that agent a new token and print its client setup (engine stopped)
svod-engine ~/svod/config.json             # start the engine with it
svod-engine doctor ~/svod/config.json      # check the setup without changing anything (exits 1 on a failure)
svod-engine service ~/svod/config.json     # print a launchd/systemd service file; --install writes it (release builds)
svod-engine eval ~/svod/config.json golden.jsonl # score search quality on your own notes (engine stopped)
svod-engine digest ~/svod/config.json proj # write proj/index.md + proj/log.md from git history (engine stopped)
svod-engine export-rules ~/svod/config.json AGENTS.md # copy active policies/preferences/procedures into a managed section (engine stopped)
svod-engine import-rules ~/svod/config.json ~/code/shop-api rules/shop-api # CLAUDE.md, AGENTS.md and Cursor rules as policies waiting for review (engine stopped)
svod-engine audit-verify ~/svod/config.json # check the agent audit log's hash chain (exits 1 on tampering)
svod-engine review ~/svod/config.json list # memories waiting for review; then show, approve or decline them (engine running)
svod-engine lint ~/svod/config.json # list expired notes, rules expiring within 14 days (warn), open contradictions, stale approved notes, memories stuck in review, broken wikilinks, duplicate notes, leaked secrets and, with --code-root, missing code paths (and warn about files changed after the note) and, with --orphans, notes nothing links to and, with --require-approved FOLDER, notes there that no person approved (engine stopped)
svod-engine undo-agent ~/svod/config.json scribe --since 2026-01-01 # preview reverting one agent's changes; add --apply to make them (engine stopped)
svod-engine agent-report ~/svod/config.json --since 2026-12-07 # who wrote, changed, or got held for review, per agent (engine stopped)
svod-engine agents ~/svod/config.json  # who can reach which vault with which role, tools, writePaths, token expiry and last write; never prints tokens (works with the engine running)
svod-engine evidence-pack ~/svod/config.json --out ~/evidence # dated read-only bundle of doctor, lint, audit-verify, agent-report, agents (agents.json) and review decisions (reviews.json) JSON with manifest and SHA256SUMS (engine stopped)
svod-engine restore-check ~/svod/config.json # fetch each vault's backup into a temp folder and check it opens (exits 1 when a backup cannot be restored)
```

`undo-agent <config.json> <agent> --since <commit|date> [--vault <id>]` finds every commit since that commit (or the start of
that UTC day) made by the agent: its `Svod-Agent` trailer, or for an unbound agent its author email. By default it
only prints what it would do per path: put back the earlier content, move a file the agent created into `.trash/`,
or bring back a file the agent deleted from `.trash/`. Paths that someone else changed after the agent are skipped
and listed. `--apply` makes all of it in ONE new commit authored `svod-undo`; history is never rewritten and nothing
is hard-deleted. Stop the engine first; the search index catches up on the next start.

`agent-report <config.json> [--since <date|instant>] [--vault <id>] [--json]` prints, per agent, its commits, the notes it created,
changed, deleted, moved and restored, and how many of its tool calls the audit log records as ok, blocked, denied,
conflict or rate_limited. Commits are matched to agents like `undo-agent` does (trailer, or the author email of an
unbound agent); commits by people or anyone else are counted as one "others" number. "Held" lists the notes whose
last change in the window was by that agent and that now wait for review. Nothing is written; stop the engine first.

`review <config.json> list|show|approve|decline` works the Memory review queue from a terminal through the running
engine's App API. `show <path>` prints the whole note and its revision; `approve` and `decline` need that
`--revision`, so a note changed since is refused. A shared engine needs your personal key in `SVOD_API_KEY`; `--url`
and `--vault` pick the engine address and the vault. See
[Approve or decline](docs/quickstart-reviewed-memory.md#6-approve-or-decline).

`agents <config.json> [--json]` lists, per configured agent, its global role, bound user, vault grants, tools
allowlist, writePaths, token expiry (the configured value and never, ok, expiring within 7 days, expired or invalid),
token source (env, file, keychain or inline) and `lastWriteAt`. A vault granted without a role shows as `writer`; the
global role still caps it, and an agent with no user and no `{vault, role}` grant has no per-vault limit.
`lastWriteAt` comes from the vaults' audit logs, not git; archives made by `audit-rotate` are not read. A vault whose
audit log cannot be read is named in a warning (`summary.unreadableVaults` with `--json`). It never prints a token value or ref and takes no vault lock, so it runs while the engine is up.

`eval` reports recall@k, nDCG@10 and MRR per search mode for a golden set you write; see
[Retrieval quality](docs/retrieval-quality.md) for the file format and the baseline numbers.

`digest` writes a generated `index.md` (each note's title, last change and author/agent, without `private: true` notes
and `<private>` text) and `log.md` (the
folder's commits, newest first, leaving out commits that changed only
`private: true` notes) into each named folder, or every top-level folder when none is given, in one
commit per folder; a re-run with nothing new makes no commit, and a file without the
`generated: svod-folder-digest` frontmatter marker is never overwritten.

`export-rules` copies the vault's active `policy`, `preference` and `procedure` notes into an agent
instructions file outside the vault (AGENTS.md, CLAUDE.md), between `<!-- svod:rules:begin -->` and
`<!-- svod:rules:end -->`. It filters like context_pack (no revoked, provisional, superseded, expired or private
notes, nothing from `messy/`), cites each rule's path and last commit, and adds no timestamp: a re-run with
nothing new leaves the file untouched, and text outside the markers is never changed.

`undo-agent`, `agent-report` and `lint` use the default vault unless `--vault <id>` picks another; `review-digest`
takes the same flag. An unknown id exits 2, and the flag covers one vault per run.

`lint` checks the default vault (`--vault <id>` picks another) without changing it and prints one line per finding: notes whose `expires_at`
has passed, `contradicts` links whose target is missing or whose two notes are both still active, `status: active`
notes whose file has had no commit for `--stale-days N` days (default 180), provisional or needs-review notes with
no commit for `--review-days N` days (default 7; the Memory review queue's rule, but `messy/` drafts are not linted), and broken
`[[wikilinks]]`. Active notes that are not `private: true` and whose text is the same after ignoring case, punctuation, whitespace and `<private>`
spans are reported as duplicates once per group, with the other paths listed. Any linted note whose current text
matches a pre-commit secret-scan rule is a `secret` finding, even with `secretScanning` off (keys written before the
scan was on, imported, or edited in Obsidian); only the rule id and line are printed, `messy/` drafts are not
checked, and removing the key from the note does not remove it from git history, so rotate it. It prints
only paths, link targets, dates and rule ids, never note text; links inside `<private>` spans or in `private: true` notes
are not checked, so they never reach the output. An active `policy`, `preference` or `procedure` note that is not
`private: true` and whose `expires_at` is within the next 14 days is an `expiring-soon` warning, so you can renew it
or let it lapse on purpose before recall hides it. It exits 0 when the vault is clean or has only warnings, 1 when
there are failing findings and 2 on a usage or config error. On a running engine an admin can call
`GET /api/v1/lint?vault=<id>` instead, which returns the same findings as `lint --json` for any vault, except
that it does not run the secret scan: it returns no `secret` findings and no `secrets` count, so use the CLI for that.

`lint --code-root DIR` (opt-in) also checks for code drift: for each active note that is not `private: true`, every
repo-relative file path written in inline backticks, with a `/` and a file extension (such as `` `src/app/Main.kt` ``
or `` `src/app/Main.kt:42` ``), must still exist under `DIR`; a missing one is a `missing-code-ref` finding. Paths in
fenced code blocks, URLs and other text with a `:` (beyond a `:42` line suffix), absolute, `~` and `..` paths and text in `<private>` spans are ignored, and only the note
path and the named path are printed. No model is used and nothing is written. With `--json` the summary counts
these as `missingCodeRefs` and adds `codeRoot`.

A named file that still exists is a `changed-code-ref` warning (exit code unchanged) when its last git commit is
more than one day newer than the note's last commit; the finding prints the note path, the named path and both dates
(UTC). The one-day margin covers writing a note and committing the code in the same session. Any commit to the note
clears the warning, and uncommitted code changes are not seen. The check needs a full git history: when `DIR` is not
in a git repository, or `DIR` or the vault is a shallow clone, it is skipped and the report says so (in CI use full
clones, for example `fetch-depth: 0`). With `--json` the summary adds `changedCodeRefs` and, with `--code-root`, `codeHistoryChecked`,
which is `false` when the check was skipped or `git log` failed part-way (the text report says that too).

`lint --orphans` (opt-in) also reports orphan notes: an active note with no incoming `[[wikilink]]` from any other
note. Links from the generated folder-digest `index.md` count, so a note listed in a digest is not an orphan. Notes with
`private: true`, `messy/` drafts, the digest files themselves and notes that are not active are never reported, and
links from `messy/`, from `private: true` notes or from `<private>` text do not count. Only paths are printed. Orphan findings have level `warn`
and alone do not change the exit code (0). With `--json` the summary adds `orphans`.

`lint --require-approved FOLDER` (opt-in) checks that the notes under one folder, for example your rules, were approved
by a person. It covers every active note under `FOLDER` that is not `private: true`, whatever its type. The current
`reviewed_at` and the current body must both be traced in git history to a commit made by a person: one without a
`Svod-Agent` trailer whose author email is not an agent's or the engine's own. A note that fails is an `unapproved`
finding (level `fail`) with its path and one of these reasons, never note text or names: there is no approval record;
the approval was not made by a person, or the last review did not approve the note; the approval cannot be traced,
because the note was moved or created with the review fields; the approval had ended and was restored, not by a person
(the note was declined, reopened, revoked, superseded, removed, expired or reviewed again, and then something other than
a person put the approved state back); or the text changed after approval, not by a person.
A moved note, and a sync merge that changes the text, need a new approval. An agent putting back an earlier text that a
person approved or wrote under the same approval is not reported. Renaming a note rewrites the links to it in other
notes, in other vaults too: a person's commit that changes only link targets does not approve the text around them;
when an agent renames a note, an approved note
with such a link is reported until it is approved again. Opt-in `memory.protectReviewed` stops
agents from editing reviewed notes in the first place. A folder that is not in the vault, `messy/`, a dot-folder or a
shallow vault clone exits 2, so a mistyped folder never passes as clean. With `--json` the summary adds `unapproved`
and `requireApproved`.

From source, the same is `cd engine && ./gradlew run --args="init $HOME/svod"`.

`init` creates one `WRITE` agent with a random token (kept in the owner-only config file) and prints a
ready-to-paste MCP setup for Claude Desktop (through `svod-engine stdio`), Cursor, Claude Code (`claude mcp add`), Codex CLI,
VS Code / GitHub Copilot, Windsurf and Gemini CLI, plus the system prompt.

`add-agent <config.json> <agentId> [--role WRITE|READ_ONLY] [--name NAME] [--vault ID]... [--write-path FOLDER]...`
adds one more agent to an existing config and prints the same setup. Without options the agent is `WRITE`, reaches
the default vault only and may write anywhere in it. Stop the engine first. The new token is printed once, by this
command, and stored in the config file.

`rotate-token <config.json> <agentId>` replaces one agent's token and prints the same setup. A literal token is
replaced in the config file; for a `file:` ref the existing token file gets the new value. `env:` and `keychain:`
tokens are changed at their source. Stop the engine first; the old token stops working when it starts again.

Or write the config by hand:

```sh
# 1. write a config (or copy dist/config.sample.json)
cat > /tmp/svod.json <<'JSON'
{
  "vaultPath": "/tmp/svod-vault",
  "host": "127.0.0.1",
  "appApiPort": 7517,
  "mcpPort": 7518,
  "embedder": { "provider": "none" },
  "agents": [
    { "token": "friday-write-token", "agentId": "friday", "role": "WRITE", "name": "Friday" },
    { "token": "reader-token",        "agentId": "reader", "role": "READ_ONLY" }
  ],
  "secretScanning": true
}
JSON

# 2. run the engine  ("none" embedder = BM25-only, instant start, no model download)
cd engine
JAVA_HOME=$(/usr/libexec/java_home -v 20) ./gradlew run --args=/tmp/svod.json

# 3. it's up
curl -s http://127.0.0.1:7517/ready                 # {"ready":true,...}
open  http://127.0.0.1:7517/                         # the built-in web viewer
```

Write a note through the loopback API (agents do the same over MCP):

```sh
curl -X PUT 'http://127.0.0.1:7517/api/v1/file?path=notes/first.md' \
  -H 'Content-Type: application/json' \
  -d '{"content":"# First note\n\nHello from Svod. [[second]]\n"}'
# → {"path":"notes/first.md","revision":"<blob>","commit":"<sha>"}

git -C /tmp/svod-vault log --oneline      # your agents' memory, as history
```

Switch `"embedder"` to `{ "provider": "onnx-local" }` for semantic search (downloads
`multilingual-e5-small`, ~120 MB, once, checksum-pinned). Package a self-contained
`SvodEngine.app` with [`dist/package.sh`](dist/package.sh). Run it under launchd with the
plist in [`dist/`](dist/). Build & test:
`cd engine && JAVA_HOME=$(/usr/libexec/java_home -v 20) ./gradlew test`.

### Troubleshooting

For symptom-first fixes (client does not connect, search returns nothing, note stuck in review), see
[docs/troubleshooting.md](docs/troubleshooting.md).

Run `svod-engine doctor <config.json>` (no argument checks the default `~/svod-vault` setup) and paste its
output when you ask for help. It only reads: it never writes to the vault, the config, the discovery file or
the model cache, and it never prints a secret, only the ref and who owns it. Each line is `ok`, `warn` or
`FAIL`, a warn or fail with a one-line fix, and it exits 1 when any check fails. It checks:

- **config**: the file exists and parses, and every validation error (all of them, not only the first).
- **agents**: at least one agent, or every MCP client is rejected.
- **secrets / tls**: `env:`, `file:` and `keychain:` refs for agent tokens, user keys, embedder/reranker API
  keys and TLS passwords resolve (`keychain:` is macOS only), and TLS keystores exist.
- **vault**: each vault folder is writable; a missing folder or one that is not yet a git repo is a warn, as
  the engine creates both on first start.
- **obsidian**: a vault folder with an `.obsidian/` directory is a warn, as Obsidian's settings changes are
  committed as `external` unless `.gitignore` lists them and git does not track them yet (see
  [docs/obsidian.md](docs/obsidian.md)).
- **engine / ports**: `appApiPort` and `mcpPort` are free, and whether an engine is already running.
- **embedder**: with `onnx-local`, whether the model is already downloaded (it is fetched on first start).
- **connect**: only with `--connect [--agent ID]`, with the engine running: logs in with that agent's token and
  reports its tools, vaults and whether remembered memories wait for review. The port checks are left out then.
  Only `--connect` opens a connection.

For scripts and scheduled checks, add `--json` to `doctor`, `lint` or `audit-verify`. Instead of the text
report they print one JSON object on one line (`agent-report` also accepts `--json`, but prints its own report shape, not a findings list):

```json
{"command":"lint","exitCode":1,"summary":{"total":1,"expired":0,"expiringSoon":0,"contradictions":0,"stale":0,"pendingReview":0,"brokenLinks":1,"duplicates":0,"secrets":0,"missingCodeRefs":0,"changedCodeRefs":0,"orphans":0,"staleDays":180,"reviewDays":7},
 "findings":[{"check":"broken-link","level":"fail","path":"old.md","message":"[[missing-note]]","fix":"create the target note or fix the wikilink"}]}
```

Every report has `command`, `exitCode`, `summary` and `findings[]` with `check`, `level` (`ok`, `warn` or
`fail`), `path` (the note for `lint`, the audit log for `audit-verify`, always null for `doctor`), `message`
and `fix` (null when there is nothing to fix); `audit-verify` findings also have `vault`. The exit codes do
not change: 0 clean, 1 findings or failures, 2 usage or read errors, which stay text on stderr with no JSON.
The one exception is `audit-verify` when a vault's audit log cannot be read: it still prints the JSON report
(that vault's finding is `fail`) and exits 2. For example, in a nightly job:

```bash
svod-engine lint ~/svod/config.json --json | jq -r '.findings[] | "\(.check) \(.path): \(.fix)"'
```

To run lint on every push of a vault kept in a git remote, and `audit-verify` on the engine host, see the [Vault CI recipe](docs/vault-ci.md). For a weekly human routine around lint, see the [Memory hygiene routine](docs/memory-hygiene.md).

---

## Run one shared engine for a team

Several people and their agents can share one engine on a server you already have, with no new hosting and
no image. Work through this checklist; the details are in the
[central-instance runbook](docs/runbook-central-instance.md) (also see the older
[Debian deploy doc](docs/deploy-central-engine-debian.md)).

- [ ] Install the engine and run it under systemd, as in the runbook or the Debian deploy doc.
- [ ] A non-loopback `host` needs `appApiTls` and `mcpTls`, a non-empty `users` list and `localAdmin` set to `false`.
- [ ] One `users` entry per person, each with `grants` (`reader` or `editor` per vault), and at least one `admin`.
- [ ] One agent token per person's agent, kept in a `file:` ref, bound to the person with `agents[].user`, with a per-vault role of `reader`, `writer` or `maintainer`.
- [ ] Optionally set `requireReview` to `true` on agents whose memories a person must approve in `/api/v1/memory/review` or the viewer's Memory review pane.
- [ ] Colleagues paste the `claude mcp add` command from runbook section 8.
- [ ] Run the runbook's section 9 gate and check that `git log` shows the person as author.
- [ ] Set up per-vault backup and rehearse a restore, as in [Restore a vault from its backup](docs/restore-from-backup.md) (`svod-engine restore-check` rehearses it).

Roles and binding are described in [ADR-0020](docs/adr/0020-team-sharing-users-and-roles.md).
For org / team / personal layers, see [Layered memory](docs/layered-memory.md).

---

## Example scenarios

**1. A multi-agent crew with shared, non-colliding memory.**
A research agent, a writer agent, and a reviewer all hold the same Svod vault over MCP. They
write concurrently; the single writer serializes them so nothing is lost, and each note's
`git log` shows exactly which agent contributed what. The reviewer searches (`search`), reads
the writer's draft (`read`), and the writer `promote`s it from `messy/` to `vault/` only once
it's reviewed.

**2. "The agent remembered something wrong."**
You spot a bad fact in the agent's memory. Instead of black-box surgery, you open the note in
Obsidian (or `git revert` the offending commit). The file watcher ingests your edit as an
`external`-authored commit, re-indexes it, and the agent reads the corrected memory next time.
No special tooling, no migration. (See [Using a Svod vault with Obsidian](docs/obsidian.md).)

**3. Long-running project knowledge that compounds.**
Over months, agents accumulate decisions, ADRs, and findings as linked notes. `[[wikilinks]]`
build a navigable graph; moving a note keeps every backlink intact. Hybrid search finds the
right note by meaning *or* keyword, in any language. Six months in, you can still answer "when
did we decide X, and which agent proposed it?" with `git log`.

**4. Two machines, one brain.**
Your laptop and a server both run Svod over the same git remote. Edits on either replicate;
YAML frontmatter merges key-by-key, note bodies merge via git's 3-way, and a genuine conflict
is surfaced at `/api/v1/conflicts` (both versions preserved) rather than silently picking a
winner; the reference web viewer's Sync conflicts pane lets you settle it side by side. Each
host holds the full history — lose a machine, lose nothing.

**5. A custom dashboard / second-brain UI.**
Point any client at the loopback API and subscribe to `/api/v1/events`. You get a live feed of
every agent action, jump-to-diff, search, graph, and one-click restore — without writing a
line of engine code, because the contract is versioned and stable. (`examples/web-viewer/` is
a working, dependency-free reference you can crib from.)

Starting from a problem? See [Shared memory for a coding-agent team](docs/use-case-coding-agent-team.md) and [Auditable agent memory for compliance](docs/use-case-compliance-audit.md).

---

## How it compares

| | **Svod** | Mem0 | Letta / MemGPT | Basic Memory | Zep | Plain Obsidian | Vector DB + RAG |
|---|---|---|---|---|---|---|---|
| **Store of record** | Git repo of Markdown | Vector + KV store | DB + vector store; ⚠️ git-backed Context Repositories (newer) | Markdown files + SQLite index | ⚠️ temporal knowledge graph (Graphiti) + vector search | Markdown files | Embeddings |
| **Human-readable / editable** | ✅ any editor | ❌ opaque | ⚠️ via API | ✅ any editor | ❌ opaque | ✅ | ❌ |
| **Full version history / diff** | ✅ git | ❌ | ⚠️ via git-backed Context Repositories (newer, opt-in) | ⚠️ DIY (your own git/sync) | ⚠️ partial | ❌ (last save) | ❌ |
| **Per-change provenance (who/when)** | ✅ commit author | ⚠️ | ⚠️ | ⚠️ author stamps (v1.1, 2026-12-06) | ⚠️ | ❌ | ❌ |
| **Human approval before agents use a memory** | ✅ per-agent `requireReview` → Memory review queue | ⚠️ not checked | ⚠️ not checked | ⚠️ beta review queue, own agents only (v1.1, 2026-12-06) | ⚠️ Agent Skills approval in dashboard (2026-11-30) | n/a | n/a |
| **Never-lose-files guarantee** | ✅ atomic + soft-delete + recovery | ❌ | ❌ | ⚠️ | ❌ | ❌ | ❌ |
| **Concurrency control** | ✅ single writer + optimistic revision | ⚠️ | ⚠️ | ⚠️ expected_checksum on writes (v1.0, 2026-10-29) | ⚠️ | ❌ | ⚠️ |
| **Conflict surfaced, not auto-merged** | ✅ | ❌ | ❌ | ⚠️ checksum conflict reported (v1.0, 2026-10-29) | ❌ | n/a | ❌ |
| **Hybrid search (BM25 + vectors)** | ✅ RRF | ⚠️ vector-first | ⚠️ | ⚠️ full-text first | ✅ | ⚠️ plugins | ⚠️ vector-only |
| **Runs fully local, no Python/server** | ✅ single JVM, in-proc embeddings | ⚠️ | ⚠️ | ⚠️ local, needs Python | ⚠️ | ✅ | ⚠️ |
| **Agent protocol** | ✅ MCP (24 tools) | SDK | SDK | ✅ MCP | SDK | ❌ | ❌ (DIY) |
| **Multi-host replication** | ✅ git transport | ⚠️ hosted | ⚠️ | ⚠️ cloud sync | ⚠️ hosted | ⚠️ sync apps | ⚠️ |
| **Lock-in** | None (git clone) | High | Medium | Low | High | None | High |
| **Licence** | Apache-2.0 | Apache-2.0 | Apache-2.0 | AGPL-3.0 | — | Proprietary (free app) | Varies |
| **Hosted tier** | ❌ self-host only (no hosted product yet) | ✅ hosted platform | ✅ cloud | ✅ cloud (paid) | ✅ cloud | ⚠️ paid Sync/Publish add-ons | Varies |

**Where Svod wins:** auditability, durability, and provenance — memory as a *substrate you own
and can inspect*, not a service you query and trust. **Where the others may fit better:** if
you want a fully-hosted SaaS memory with zero ops and don't care that it's opaque, a managed
store is less setup. Svod's bet is that for serious, long-lived agent memory, "you can read and
restore it" beats "it's someone else's database."

*(Comparison reflects each tool's typical/default posture; specific configurations vary.)*

Choosing between Markdown + MCP memory tools? See [Svod vs Basic Memory](docs/compare-basic-memory.md). Moving over? See [Moving from Basic Memory](docs/migrate-from-basic-memory.md).

Coming from a Markdown memory server (Engram, mnemonic, memory-mcp, smriti-mcp)? See [Moving from a Markdown memory server](docs/migrate-from-markdown-memory.md).

Moving off a hosted memory store? See [Svod vs Mem0](docs/compare-mem0.md), [Moving from Mem0](docs/migrate-from-mem0.md), [Svod vs Supermemory](docs/compare-supermemory.md) and [Moving off Supermemory](docs/migrate-from-supermemory.md).

Moving from ChatGPT or Claude.ai memory? See [Moving from ChatGPT or Claude.ai memory](docs/migrate-from-chatgpt-claude-memory.md).

Weighing git-backed agent memory? See [Svod vs Letta Context Repositories](docs/compare-letta.md). Moving off Letta? See [Moving from Letta](docs/migrate-from-letta.md).

Moving from Hindsight, agentmemory, Statewave or a custom store? See [Moving from any JSON-exporting store](docs/migrate-from-jsonl.md).

Want LLM-extracted facts vs memory you can read? See [Svod vs Hindsight](docs/compare-hindsight.md).

Picking memory for coding agents (Claude Code, Codex, Cursor)? See [Svod vs agentmemory](docs/compare-agentmemory.md).

Want a person to approve what agents remember? See [Svod vs Memmo and agent-memory-mcp](docs/compare-reviewed-memory.md).

Comparing procedural memory with human approval? See [Svod vs Zep](docs/compare-zep.md). Moving off Zep? See [Moving from Zep](docs/migrate-from-zep.md).

Buying on governance (access policies, audit receipts, tenant isolation)? See [Svod vs Statewave](docs/compare-statewave.md).

Want correctable, git-versioned Markdown memory with diff/blame/rollback? See [Svod vs Palinode](docs/compare-palinode.md).

Looking at a Markdown and git notes app with an MCP server? See [Svod vs Tolaria](docs/compare-tolaria.md).

Sharing one memory vault between several agents or people? See [Svod vs Engram](docs/compare-engram.md).

Want git-audited shared memory with one commit per change? See [Svod vs Medha](docs/compare-medha.md).

Want git-first memory where writes are reviewable commits? See [Svod vs Hypermnesic](docs/compare-hypermnesic.md).

Comparing Markdown memory servers such as mnemonic and memory-mcp? See [Svod vs mnemonic and memory-mcp](docs/compare-git-first-servers.md).

Looking at small git/Markdown memory projects (saga, memgit, DiffMem, zircote/mnemonic, Krimto, OpenContext)? See [Svod vs saga, memgit, DiffMem, zircote/mnemonic, Krimto and OpenContext](docs/compare-small-git-memory.md).

Not sure which fits? Start with [Which agent memory tool fits you?](docs/choose-memory-tool.md).

Evaluating Svod for a team? Start with [Svod in 5 minutes](docs/overview-for-buyers.md).

---

## Products & repos

| Repo | What |
|---|---|
| **`FleetQ/svod-engine`** (this repo, OSS) | The product: headless engine (Kotlin/JVM), the OpenAPI contract, packaging, docs, examples. OS-agnostic. |
| `FleetQ/svod-ui-macos` (separate, personal) | A personal SwiftUI client built against the published contract. **Not a supported product surface.** |

FleetQ is **one MCP client** — a first-party reference integration, not an embedded
dependency. The engine stays vendor-agnostic (see
[ADR-0002](docs/adr/0002-repo-split-and-license.md)).

## Find Svod in MCP directories

[`server.json`](server.json) at the repo root is the manifest for the official
[MCP Registry](https://registry.modelcontextprotocol.io). Publishing is a manual step for the
maintainer: install `mcp-publisher`, run `mcp-publisher login github`, then `mcp-publisher publish`
from the repo root.

[`glama.json`](glama.json) at the repo root lets the listed maintainers claim the Svod listing on
glama.ai: sign in to glama.ai with a GitHub account named in `maintainers`, then claim the server. Once
claimed, check the listing's title, description and links against `server.json`.

For mcpservers.org and mcp.directory, the title, description and links in `server.json` are still
reused by hand.

`server.json` describes the local endpoint `http://127.0.0.1:7518/mcp` (streamable HTTP) with an
`Authorization: Bearer <agent token>` header; tokens come from the `agents` list in your svod config
and are never stored in the manifest. Binaries are on the
[Releases page](https://github.com/FleetQ/svod-engine/releases/latest).

**Gemini CLI extension.** [`gemini-extension.json`](gemini-extension.json) at the repo root makes
the repo installable as a Gemini CLI extension:

```sh
export SVOD_AGENT_TOKEN=<agent token>
gemini extensions install https://github.com/FleetQ/svod-engine
```

The extension connects to `http://127.0.0.1:7518/mcp` and loads [`GEMINI.md`](GEMINI.md) (the
ready-to-paste system prompt) as context. The `Authorization` header is `Bearer ${SVOD_AGENT_TOKEN}`:
the token is read from the environment and never stored in the extension, so `SVOD_AGENT_TOKEN` must be
set in every shell that runs `gemini` (e.g. export it from your shell profile), not only at install time.
If your Gemini CLI does not fill in the variable, use the `~/.gemini/settings.json` snippet under
"Connecting an LLM agent" instead.

**Claude Code plugin.** [`.claude-plugin/plugin.json`](.claude-plugin/plugin.json) and
[`.claude-plugin/marketplace.json`](.claude-plugin/marketplace.json) make the repo a Claude Code
plugin marketplace with one plugin, `svod`. Set the token in your shell, start `claude`, then type
inside Claude Code:

```sh
export SVOD_AGENT_TOKEN=<agent token>
```

```text
/plugin marketplace add FleetQ/svod-engine
/plugin install svod@svod
```

The plugin adds the `svod-memory` HTTP server at `http://127.0.0.1:7518/mcp` with the header
`Authorization: Bearer ${SVOD_AGENT_TOKEN}`: the token is read from the environment and never stored
in the plugin, so `SVOD_AGENT_TOKEN` must be set in every shell that starts `claude`. If your Claude
Code does not fill in the variable, use the `claude mcp add` line under "Connecting an LLM agent"
instead.

[`llms.txt`](llms.txt) at the repo root is a short summary for AI assistants and crawlers: what
Svod is, the MCP tools, how to install and connect, and links to the comparison and security pages.

The engine version is written in `engine/build.gradle.kts` (`SvodNode.ENGINE_VERSION` is generated from it). When
bumping it, bump `version` in `server.json`, in `gemini-extension.json`, in `.claude-plugin/plugin.json` and in
`.claude-plugin/marketplace.json` too — `McpDirectoryManifestTest`, `GeminiExtensionManifestTest` and
`ClaudeCodePluginManifestTest` fail until they match. `llms.txt` and this README state no version number, which
`LlmsTxtConsistencyTest` and `ReadmeConsistencyTest` check. These five files are `version_files` in `.harness/release.json`.
`gemini-extension.json`, `.claude-plugin/plugin.json` and `.claude-plugin/marketplace.json` carry the same
description as `server.json`; `McpDirectoryManifestTest` fails if one drifts, so edit all four together. Glama and
other directories copy that text.
`glama.json` has no version: `GlamaManifestTest` checks its schema, its `maintainers`, that it holds no other
fields (no token or endpoint), and that this README and `llms.txt` link it.

## Layout

| Dir | What |
|---|---|
| `engine/` | Kotlin + Gradle engine. |
| `contract/` | OpenAPI spec — single source of truth for all clients. |
| `dist/` | launchd plist, jpackage/jlink packaging, install + secrets docs. |
| `examples/` | Reference integrations — start with `examples/web-viewer/`. For a shared engine in a container, see [`examples/docker-compose/README.md`](examples/docker-compose/README.md). |
| `docs/` | Start at the [docs map](docs/README.md) (by role, plus glossary). Architecture + ADRs: [`docs/architecture.md`](docs/architecture.md) and [`docs/build-order.md`](docs/build-order.md). |

For security reviews and questionnaires, see [`docs/security-overview.md`](docs/security-overview.md) and [`docs/security-questionnaire.md`](docs/security-questionnaire.md). For a reviewer question to command map, see [`docs/compliance-controls.md`](docs/compliance-controls.md). To erase a person's data, follow [`docs/erasure-guide.md`](docs/erasure-guide.md). For memory poisoning and prompt-injection threats, see [`docs/memory-poisoning-defense.md`](docs/memory-poisoning-defense.md), and for what Svod's own poisoning cases get through, [`docs/memory-poisoning-results.md`](docs/memory-poisoning-results.md). When a person or agent leaves, follow [`docs/offboarding-agents.md`](docs/offboarding-agents.md). If an agent token leaks or an agent misbehaves, follow [`docs/incident-response.md`](docs/incident-response.md). Short answers to common buyer questions: [`docs/faq.md`](docs/faq.md). For procurement and cost questions, see [`docs/cost-of-ownership.md`](docs/cost-of-ownership.md). To size a shared engine, see [Sizing a shared engine](docs/sizing.md). To run a time-boxed proof of concept, follow [Evaluate Svod in one day](docs/evaluate-svod.md). For a live 10-minute demo, follow the [Sales demo script](docs/demo-script.md). After a passed proof of concept, follow the [Adoption playbook](docs/adoption-playbook.md). To leave Svod and take your data with you, see [Leaving Svod](docs/exit-guide.md).

## Status

**Stable, production.** The current version is the [latest release](https://github.com/FleetQ/svod-engine/releases/latest). Integrity core → hybrid index → MCP → App API/contract/graph/
watcher → lifecycle → reference viewer → multi-host sync → hardening → multi-vault + Obsidian
import → backup/DR + ops surface → external sources (prune + auto-sync) → non-blocking keyword-first
indexing + pluggable embedders (local-onnx / local-ollama / remote-openai) → restart robustness
(stale-lock self-heal, observable resume), Prometheus `/metrics`, opt-in reranking, oversized-chunk
fault tolerance → embedder model enumeration (`POST /embedder/models`) → embedding ETA, incremental
link/tag index, `context_pack` agent-memory recall, reranker in `/settings`, filter-only tag browse →
scheduled auto-backup → two-way multi-machine sync (canonical `refs/svod/sync/<vault>`, or a plain branch via `syncBranch`, 3-way merge,
conflict surface/resolve, `clone` bootstrap) → per-source filesystem auto-sync (FSEvents watcher,
debounced; `autoSync` toggle via PATCH) → thematic graph (Louvain communities over wikilinks + kNN
similarity, `graph_communities` / `graph_community` / `graph_status`) → typed memory (`remember`,
rule-book recall) and the review queue (per agent, off by default since 1.30.0) → people as App API
principals (personal keys, per-vault grants) → team sharing (agents bound to people, per-vault roles,
person-authored commits) → trash listing/purge → SSRF
guard for hosted engines (`denyPrivateRemotes`) → admin-only `GET /stats` counters.
Full suite green;
CI gates every change; packaged as self-contained app-images **and** GraalVM `native-image` single
binaries for macOS / Linux / Windows (see **Download & install**). App API **contract 0.50.0**
(versioned independently of the engine). See [`docs/adr/`](docs/adr/) (ADR-0001 through 0022) for the decision record.

Deferred (documented, not hidden): encryption built into the engine. Encryption at rest is handled by host volume encryption with a key the customer holds ([ADR-0021](docs/adr/0021-encryption-at-rest.md), [paths to put on the volume](docs/security-overview.md#encryption-at-rest)).
The GraalVM `native-image` binary now ships for all three OSes (built on Oracle GraalVM/JDK 23; serves
BM25/Ollama, not in-process onnx-local — see
[ADR-0015](docs/adr/0015-native-image-and-cross-platform-releases.md)).

## License

Licensed under the **Apache License 2.0** — see [LICENSE](LICENSE). Copyright 2026 FleetQ.
