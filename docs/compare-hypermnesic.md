# Svod vs Hypermnesic

This page is for teams that want git-first, reviewable agent memory: Markdown files as the source of
truth, and every agent write as a commit you can read and revert. ⚠️ Hypermnesic (leonardsellem) is
reported (as of 2026-12-13) to keep Markdown as the source of truth with a disposable index that can
be rebuilt, and to make writes as reviewable git commits. Svod does the same: memory is Markdown in
a git repository, the search index is rebuildable, and agents write through MCP tools. Facts about
Svod come from this repository. The facts about Hypermnesic come from a research note dated
2026-12-13 and were not checked against its repository when this page was written (see
[Sources and date](#sources-and-date)), so every one of them is marked ⚠️ together with that date.
Where the research note says nothing about a control, this page says "not reported" rather than
claiming Hypermnesic lacks it.

## What both share

- **Markdown as the source of truth.** Svod keeps every note as a Markdown file in a git
  repository, and the vault opens in Obsidian ([Obsidian guide](obsidian.md)). ⚠️ Hypermnesic is
  reported to keep Markdown as its source of truth (as of 2026-12-13).
- **A rebuildable index.** Svod's search index is derived from the files and can be rebuilt from
  them. ⚠️ Hypermnesic is reported to keep a disposable index (as of 2026-12-13).
- **Writes as reviewable git commits.** Every Svod create, update, delete and move is a jgit commit
  authored by the agent (or the person bound to it), readable with `history` and `get_revision`.
  ⚠️ Hypermnesic is reported to make writes as reviewable commits (as of 2026-12-13).
- **MCP agent interface.** Agents use Svod through MCP tools over streamable HTTP, with `write` and
  `delete` for changes. ⚠️ Hypermnesic is reported to serve agents through MCP (as of 2026-12-13).

## Decision points side by side

| | Svod | Hypermnesic |
|---|---|---|
| **Store of record** | Markdown files in a git repository; the index is rebuilt from them | ⚠️ Markdown source of truth with a disposable index reported (as of 2026-12-13) |
| **Commit per memory change** | One jgit commit per create/update/delete/move, authored by the agent (or the person bound to it) | ⚠️ Writes as reviewable commits reported (as of 2026-12-13) |
| **Licence** | Apache-2.0 ([LICENSE](../LICENSE)) | ⚠️ AGPL reported (as of 2026-12-13) |
| **Embeddings** | `onnx-local` by default (multilingual-e5-small in the engine's own process, no API key); `local-ollama`, `remote-openai` and `none` are alternatives | ⚠️ OpenAI-only embeddings reported (as of 2026-12-13) |
| **Undo** | `delete` soft-deletes to `.trash/` and the MCP `restore` tool brings a note back; people can restore through the App API `file/restore` or the web viewer, and can revert one note to an earlier revision as a new commit through the App API `file/revert` or the web viewer's "Restore this version" button (no MCP tool does this); `svod-engine undo-agent` previews, then reverts, everything one agent changed since a commit or date | ⚠️ Single-file revert reported (as of 2026-12-13) |
| **Human approval** | With `agents[].requireReview` (agents without one follow `memory.requireReview`), an agent's fact, policy and procedure memories wait in the Memory review queue until a person approves them; memories from `extract_memories` always wait | ⚠️ Not reported (as of 2026-12-13) |
| **Obsidian** | The vault opens in Obsidian, but Svod has no Obsidian plugin | ⚠️ An Obsidian plugin reported (as of 2026-12-13) |
| **Authentication** | Personal keys for people and a bearer token per agent; no OAuth or SSO | ⚠️ Shared OAuth reported (as of 2026-12-13) |
| **Verifiable audit log** | A hash-chained `.svod/audit/audit.log` checked by `svod-engine audit-verify`, plus every change as a git commit | ⚠️ Not reported (as of 2026-12-13) |

## Where Hypermnesic is ahead

- ⚠️ **An Obsidian plugin.** Hypermnesic is reported to ship one (as of 2026-12-13). Svod has no
  Obsidian plugin; you open the same vault in Obsidian as plain files.
- ⚠️ **Shared OAuth.** Hypermnesic is reported to support a shared OAuth sign-in (as of
  2026-12-13). Svod has no OAuth or SSO; people use personal keys and agents use bearer tokens.

⚠️ The points that usually decide the choice are the licence (AGPL reported against Apache-2.0),
embeddings (OpenAI-only reported against a local `onnx-local` default), undo (a single-file revert
reported against Svod's `file/revert`, `restore` and `svod-engine undo-agent`) and human approval
(not reported against Svod's Memory review queue), all as of 2026-12-13.

## Where Svod has gaps

These come from [Known gaps](security-overview.md#known-gaps) in the security overview:

- **No SSO** (SAML, OIDC) and no SCIM provisioning. People authenticate with personal keys.
- **No key or token expiry.** Keys stay valid until revoked or rotated.
- **The audit hash chain has no outside anchor.** Someone with write access to the audit log can
  rewrite it in full, cut lines off the end, or add made-up hash-less lines at the start of the
  file, and `audit-verify` will not notice; copy the log or its last hash off the machine
  regularly.
- **No audit log rotation or retention.** The audit log files grow until the operator rotates them.
- **No encryption at rest** by Svod. Rely on full-disk or volume encryption on the host
  ([Encryption at rest](security-overview.md#encryption-at-rest)).
- **Purge does not rewrite git history.** A purged note stays in git history and in sync or backup
  remotes; erasing it fully means rewriting git history outside Svod.
- **The secret scan has exceptions.** Session transcripts stored through the memory capture API,
  and binary files, are committed without scanning, so credentials in them reach git history.
- **No SOC 2, ISO 27001 or HIPAA attestation.** Svod is software you run yourself.

Svod's agent interface is 24 MCP tools; none of them rolls a note back to an earlier version in
one call (people do that through the App API `file/revert` or the web viewer).

## Sources and date

Written 2026-12-13. Every Hypermnesic fact on this page (Markdown as truth, the disposable index,
reviewable commits, the AGPL licence, OpenAI-only embeddings, single-file revert, the Obsidian
plugin and shared OAuth) comes from a research note dated 2026-12-13 and was not confirmed against
Hypermnesic's own repository, so each one is marked ⚠️ and this page gives no repository link.
Confirm them on Hypermnesic's own pages before you rely on them.

- Svod security facts and known gaps: [security overview](security-overview.md)
- Single writer, atomic writes and git-backed history: [ADR-0001](adr/0001-integrity-core.md)
- Typed memory and review: [ADR-0018](adr/0018-memory-fact-classification.md)
- Svod facts in general: this repository's [README](../README.md) and its [LICENSE](../LICENSE)

Corrections are welcome.
