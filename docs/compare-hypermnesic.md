# Svod vs Hypermnesic

This page is for teams that want git-first, reviewable agent memory: Markdown notes as the source of
truth, an index you can rebuild, and agent writes that land as commits you can read. ⚠️ Hypermnesic
(leonardsellem) is reported (as of 2026-12-13) to keep Markdown as the truth with a disposable index
and to make writes reviewable commits. Svod keeps memory as Markdown in a git repository that people
and agents both read and edit, with agents writing through MCP tools. Facts about Svod come from this
repository. The facts about Hypermnesic come from a research note dated 2026-12-13 and were not
checked against its repository when this page was written (see [Sources and date](#sources-and-date)),
so every one of them is marked ⚠️ together with that date. Where the research note says nothing about
a control, this page says "not reported" rather than claiming Hypermnesic lacks it.

## What both share

- **Markdown as the source of truth.** Svod notes are plain Markdown files in a git repository.
  ⚠️ Hypermnesic is reported to keep Markdown as the source of truth (as of 2026-12-13).
- **A rebuildable index.** Svod's search index is derived from the files and can be rebuilt from
  them. ⚠️ Hypermnesic is reported to treat its index as disposable (as of 2026-12-13).
- **Writes as reviewable git commits.** Every Svod create, update, delete and move is a jgit commit
  authored by the agent (or the person bound to it). ⚠️ Hypermnesic is reported to make writes
  reviewable commits (as of 2026-12-13).

## Decision points side by side

| | Svod | Hypermnesic |
|---|---|---|
| **Store of record** | Markdown files in a git repository | ⚠️ Markdown reported (as of 2026-12-13) |
| **Licence** | Apache-2.0 ([LICENSE](../LICENSE)) | ⚠️ AGPL reported (as of 2026-12-13) |
| **Embeddings** | `onnx-local` by default (multilingual-e5-small, in-process); `local-ollama`, `remote-openai` and `none` as alternatives | ⚠️ OpenAI-only embeddings reported (as of 2026-12-13) |
| **Soft delete and restore** | `delete` soft-deletes to `.trash/` with a commit; the MCP `restore` tool takes that `.trash/` path and moves the note back in one commit credited to the agent; people can also restore through the App API `file/restore` or the web viewer | ⚠️ Not reported (as of 2026-12-13) |
| **History** | `history` lists a note's commits; `get_revision` reads the content at any of them | ⚠️ Not reported (as of 2026-12-13) |
| **Undo** | A person reverts one note to an earlier version as one new commit through the App API `file/revert` or the web viewer's "Restore this version" button; `svod-engine undo-agent` previews, then reverts, everything one agent changed since a commit or date, including bringing back files it deleted from `.trash/`; the Memory review queue holds memories before they count | ⚠️ Single-file revert reported (as of 2026-12-13) |
| **Human approval** | Per agent: with `agents[].requireReview` (agents without one follow `memory.requireReview`), an agent's fact, policy and procedure memories wait in the Memory review queue until a person approves them; memories from `extract_memories` always wait | ⚠️ Not reported (as of 2026-12-13) |
| **Verifiable audit log** | A hash-chained `.svod/audit/audit.log` checked by `svod-engine audit-verify`, plus every change as a git commit | ⚠️ Not reported (as of 2026-12-13) |
| **Obsidian** | The vault opens in Obsidian ([guide](obsidian.md)); an [example review plugin](../examples/obsidian-review-plugin/) can be installed by hand | ⚠️ Obsidian plugin reported (as of 2026-12-13) |
| **Shared sign-in** | No SAML; OIDC for people (App API), personal keys otherwise, and agents use bearer tokens | ⚠️ Shared OAuth reported (as of 2026-12-13) |

## Where Hypermnesic is ahead

- ⚠️ **An Obsidian plugin.** Hypermnesic is reported to ship an Obsidian plugin (as of 2026-12-13).
  Svod's vault opens in Obsidian as a folder of Markdown, and Svod has only an
  [example plugin](../examples/obsidian-review-plugin/) that is not in Obsidian's plugin directory
  and is limited to the review queue.
- ⚠️ **Shared OAuth.** Hypermnesic is reported to offer shared OAuth sign-in (as of 2026-12-13).
  Svod has no SAML; people can sign in with OIDC or personal keys, and agents use bearer tokens.

## Where Svod has gaps

These come from [Known gaps](security-overview.md#known-gaps) in the security overview:

- **No SAML SSO** and no SCIM provisioning; OIDC sign-in covers people on the App API only, not MCP agents.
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
- **The secret scan has exceptions.** Binary files are not scanned. Session transcripts stored
  through the memory capture API have only recognised patterns redacted, and only with the scan on;
  those captured earlier or with it off remain in git history, so rotate those credentials.
- **No SOC 2, ISO 27001 or HIPAA attestation.** Svod is software you run yourself.

Svod's agent interface is 24 MCP tools; none of them rolls a note back to an earlier version in
one call (an agent reads it with `get_revision` and writes it back; a person can use `file/revert`).

## Sources and date

Written 2026-12-13. Every Hypermnesic fact on this page (Markdown as truth, the disposable index,
commits per write, the AGPL licence, OpenAI-only embeddings, single-file revert, the Obsidian plugin
and shared OAuth) comes from a research note dated 2026-12-13 and was not confirmed against
Hypermnesic's own repository when this page was written, so each one is marked ⚠️ and this page
gives no repository link. Confirm them on Hypermnesic's own pages before you rely on them.

- Svod security facts and known gaps: [security overview](security-overview.md)
- Single writer, atomic writes and git-backed history: [ADR-0001](adr/0001-integrity-core.md)
- Typed memory and review: [ADR-0018](adr/0018-memory-fact-classification.md)
- Svod facts in general: this repository's [README](../README.md) and its [LICENSE](../LICENSE)

Corrections are welcome.
