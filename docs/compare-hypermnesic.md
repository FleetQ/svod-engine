# Svod vs Hypermnesic

This page is for teams that want git-first, reviewable agent memory: Markdown you can read, with
every agent write landing as a commit. ⚠️ Hypermnesic (leonardsellem) is reported (as of 2026-12-13)
to keep Markdown as the source of truth, with a disposable index and writes as reviewable git
commits. Svod keeps memory as Markdown in a git repository that people and agents both read and
edit, with agents writing through MCP tools. Facts about Svod come from this repository. The facts
about Hypermnesic come from a research note dated 2026-12-13 and were not checked against its
repository when this page was written (see [Sources and date](#sources-and-date)), so every one of
them is marked ⚠️ together with that date. Where the research note says nothing about a control,
this page says "not reported" rather than claiming Hypermnesic lacks it.

## What both share

- **Markdown as the source of truth.** Svod's notes are plain Markdown files in a git repository.
  ⚠️ Hypermnesic is reported to keep Markdown as its source of truth (as of 2026-12-13).
- **A rebuildable index.** Svod's search index is derived from the notes and can be rebuilt from
  them. ⚠️ Hypermnesic is reported to treat its index as disposable (as of 2026-12-13).
- **Writes as reviewable git commits.** Every Svod create, update, delete and move is a jgit commit
  authored by the agent (or the person bound to it) through the `write`, `delete` and `move` tools;
  a move between vaults is one commit in each vault. ⚠️ Hypermnesic is reported to record writes as
  reviewable git commits (as of 2026-12-13).

## Decision points side by side

| | Svod | Hypermnesic |
|---|---|---|
| **Store of record** | Markdown files in a git repository | ⚠️ Markdown reported (as of 2026-12-13) |
| **Commit per memory change** | One jgit commit per create/update/delete/move (a move between vaults makes one in each vault), authored by the agent (or the person bound to it); `history` lists a note's commits and `get_revision` reads it at any of them | ⚠️ Writes as reviewable commits reported (as of 2026-12-13) |
| **License** | Apache-2.0 ([LICENSE](../LICENSE)) | ⚠️ AGPL reported (as of 2026-12-13) |
| **Embeddings** | `onnx-local` by default (multilingual-e5-small, in-process); `local-ollama`, `remote-openai` and `none` are alternatives | ⚠️ OpenAI-only reported (as of 2026-12-13) |
| **Undo** | `delete` moves a note to `.trash/` and the MCP `restore` tool brings it back; people can also restore through the web viewer; `restore` only undoes a soft delete, so going back to an earlier version means reading it with `get_revision` and writing it back with `write`; `svod-engine undo-agent` (CLI only, engine stopped) previews, then reverts, what one agent changed in the default vault since a commit or date, skipping paths someone else changed later | ⚠️ Single-file revert reported (as of 2026-12-13) |
| **Human approval** | With `agents[].requireReview` (or `memory.requireReview`), an agent's fact, policy and procedure memories wait in the Memory review queue until a person approves them; memories from `extract_memories` always wait | ⚠️ Not reported (as of 2026-12-13) |
| **Obsidian** | The vault opens in Obsidian ([Obsidian guide](obsidian.md)); Svod has no Obsidian plugin | ⚠️ Obsidian plugin reported (as of 2026-12-13) |
| **Authentication** | Personal keys for people and a bearer token per agent; no OAuth or SSO | ⚠️ Shared OAuth reported (as of 2026-12-13) |

## Where Hypermnesic is ahead

- ⚠️ **An Obsidian plugin.** Hypermnesic is reported to ship one (as of 2026-12-13). Svod's vault
  opens in Obsidian as plain files, but Svod has no plugin.
- ⚠️ **Shared OAuth.** Hypermnesic is reported to support OAuth shared across users (as of
  2026-12-13). Svod has no OAuth or SSO; people authenticate with personal keys and agents with
  bearer tokens.
- ⚠️ **Possibly a one-call single-file revert.** Hypermnesic is reported to revert a single file
  (as of 2026-12-13). Svod has no tool that rolls a note back to an earlier version in one call:
  an agent reads the old version with `get_revision` and writes it back with `write`.

## Where Svod has gaps

These come from [Known gaps](security-overview.md#known-gaps) in the security overview:

- **No SSO** (SAML, OIDC) and no SCIM provisioning. People authenticate with personal keys.
- **No key or token expiry.** Keys stay valid until revoked or rotated.
- **The audit hash chain has no outside anchor.** Someone with write access to the audit log can
  rewrite it in full, cut lines off the end, or add made-up hash-less lines at the start of the
  file, and `svod-engine audit-verify` will not notice; copy the log or its last hash off the
  machine regularly.
- **No audit log rotation or retention.** The audit log files grow until the operator rotates them.
- **No encryption at rest** by Svod. Rely on full-disk or volume encryption on the host
  ([Encryption at rest](security-overview.md#encryption-at-rest)).
- **Purge does not rewrite git history.** A purged note stays in git history and in sync or backup
  remotes; erasing it fully means rewriting git history outside Svod.
- **The secret scan has exceptions.** Session transcripts stored through the memory capture API,
  and binary files, are committed without scanning, so credentials in them reach git history.
- **No SOC 2, ISO 27001 or HIPAA attestation.** Svod is software you run yourself.

Svod's agent interface is 24 MCP tools; none of them rolls a note back to an earlier version in
one call.

## Sources and date

Written 2026-12-13. Every Hypermnesic fact on this page (Markdown as truth, the disposable index,
writes as commits, the AGPL licence, OpenAI-only embeddings, single-file revert, the Obsidian plugin
and shared OAuth) comes from a research note dated 2026-12-13 and was not confirmed against
Hypermnesic's own repository, so each one is marked ⚠️ and this page gives no repository link.
Confirm them on Hypermnesic's own pages before you rely on them.

- Svod security facts and known gaps: [security overview](security-overview.md)
- Single writer, atomic writes and git-backed history: [ADR-0001](adr/0001-integrity-core.md)
- Typed memory and review: [ADR-0018](adr/0018-memory-fact-classification.md)
- Svod facts in general: this repository's [README](../README.md) and its [LICENSE](../LICENSE)

Corrections are welcome.
