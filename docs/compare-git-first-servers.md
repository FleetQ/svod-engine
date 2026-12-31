# Svod vs mnemonic and memory-mcp

This page is for teams choosing between Markdown memory servers built on plain files. It compares Svod with
mnemonic (danielmarbach) and memory-mcp, also called pali (butterflyskies). Svod keeps memory as
Markdown in a git repository that people and agents both read and edit, with agents writing through
MCP tools. ⚠️ mnemonic and memory-mcp are both reported (as of 2026-12-13) to keep memories as
Markdown with YAML frontmatter. Facts about Svod come from this repository. The facts about mnemonic
and memory-mcp come from a research note dated 2026-12-13 and were not checked against their
repositories when this page was written (see [Sources and date](#sources-and-date)), so every one
of them is marked ⚠️ together with that date. Where the research note says nothing about a control,
this page says "not reported" rather than claiming the tool lacks it. memory-mcp is not
agent-memory-mcp, which is covered in [Svod vs Memmo and agent-memory-mcp](compare-reviewed-memory.md).

## What the three share

- **Markdown in git as memory.** Svod notes are plain Markdown files in a git repository, and every
  create, update, delete and move is a commit. ⚠️ mnemonic is reported to keep memories as Markdown
  with YAML frontmatter, in a git project (as of 2026-12-13).
- **The same file format.** ⚠️ memory-mcp is reported to keep memories as Markdown with YAML
  frontmatter (as of 2026-12-13); whether it keeps them in git is not reported. Notes from either
  tool can be moved over; see
  [Moving from a Markdown memory server](migrate-from-markdown-memory.md).

## Decision points side by side

| | Svod | mnemonic | memory-mcp |
|---|---|---|---|
| **Store of record** | Markdown files in a git repository | ⚠️ Markdown with YAML frontmatter in git reported (as of 2026-12-13) | ⚠️ Markdown with YAML frontmatter reported (as of 2026-12-13) |
| **Licence** | Apache-2.0 ([LICENSE](../LICENSE)) | ⚠️ Not reported (as of 2026-12-13) | ⚠️ Not reported (as of 2026-12-13) |
| **Embeddings** | `onnx-local` by default (multilingual-e5-small, in-process); `local-ollama`, `remote-openai` and `none` as alternatives | ⚠️ Not reported (as of 2026-12-13) | ⚠️ Hybrid search reported, embeddings not reported (as of 2026-12-13) |
| **Soft delete and restore** | `delete` soft-deletes to `.trash/` with a commit; the MCP `restore` tool takes that `.trash/` path and moves the note back in one commit credited to the agent; people can also restore through the App API `file/restore` or the web viewer | ⚠️ Not reported (as of 2026-12-13) | ⚠️ Not reported (as of 2026-12-13) |
| **History** | `history` lists a note's commits; `get_revision` reads the content at any of them | ⚠️ Not reported (as of 2026-12-13) | ⚠️ Not reported (as of 2026-12-13) |
| **Undo** | A person reverts one note to an earlier version as one new commit through the App API `file/revert` or the web viewer's "Restore this version" button; `svod-engine undo-agent` previews, then reverts, everything one agent changed since a commit or date, including bringing back files it deleted from `.trash/`; the Memory review queue holds memories before they count | ⚠️ Not reported (as of 2026-12-13) | ⚠️ Not reported (as of 2026-12-13) |
| **Human approval** | Per agent: with `agents[].requireReview` (agents without one follow `memory.requireReview`), an agent's fact, policy and procedure memories wait in the Memory review queue until a person approves them; memories from `extract_memories` always wait | ⚠️ Not reported (as of 2026-12-13) | ⚠️ Not reported (as of 2026-12-13) |
| **Verifiable audit log** | A hash-chained `.svod/audit/audit.log` checked by `svod-engine audit-verify`, plus every change as a git commit | ⚠️ Not reported (as of 2026-12-13) | ⚠️ Not reported (as of 2026-12-13) |
| **Access control** | Agents bound to people, with reader, writer or maintainer roles per vault ([ADR-0020](adr/0020-team-sharing-users-and-roles.md)) | ⚠️ Not reported (as of 2026-12-13) | ⚠️ Not reported (as of 2026-12-13) |

## When mnemonic or memory-mcp fits better

- ⚠️ **Rust with hybrid search.** memory-mcp is reported to be written in Rust and to offer hybrid
  search (as of 2026-12-13). Svod's default build is a bundled JVM app; its native single executable
  needs no JVM but has no in-process `onnx-local` semantic search.
- ⚠️ **An active git and Markdown project.** If a long, active commit record matters to you, mnemonic
  is reported to be an active git and Markdown project with about 895 commits (as of 2026-12-13).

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

Written 2026-12-16. Every mnemonic and memory-mcp fact on this page (Markdown with YAML frontmatter,
Rust and hybrid search, the commit count) comes from a research note dated 2026-12-13 and was not
confirmed against either project's own repository when this page was written, so each one is marked
⚠️ and this page gives no repository link. Confirm them on the projects' own pages before you rely
on them.

- Svod security facts and known gaps: [security overview](security-overview.md)
- Single writer, atomic writes and git-backed history: [ADR-0001](adr/0001-integrity-core.md)
- Typed memory and review: [ADR-0018](adr/0018-memory-fact-classification.md)
- Agents bound to people, roles per vault: [ADR-0020](adr/0020-team-sharing-users-and-roles.md)
- Svod facts in general: this repository's [README](../README.md) and its [LICENSE](../LICENSE)
- Moving notes over: [Moving from a Markdown memory server](migrate-from-markdown-memory.md)

Corrections are welcome.
