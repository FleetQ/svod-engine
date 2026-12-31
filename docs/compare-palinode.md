# Svod vs Palinode

This page is for teams who want agent memory they can inspect and correct: memory kept as files a
person can read, versioned in git, with diff, blame and rollback when an agent gets something
wrong. ⚠️ Palinode is reported (as of 2026-12-09) to be an agent memory by phasespace-labs that keeps
memory as Markdown in a git repository and gives agents tools to diff, blame and roll back that
memory. Svod keeps memory as Markdown in a git repository that people and agents both read and
edit, with agents writing through MCP tools. Facts about Svod come from this repository. The facts
about Palinode come from a research note dated 2026-12-09 and were not confirmed against Palinode's
own docs or repository when this page was written (see [Sources and date](#sources-and-date)), so
every one of them is marked ⚠️ together with that date.

## What both share

- **Markdown as the store.** Svod notes are plain Markdown files you can open in any editor. ⚠️
  Palinode is reported to keep memory as Markdown files (as of 2026-12-09).
- **Git versioning.** In Svod every create, update, delete and move is a git commit, and the vault
  is a normal git repository you can clone. ⚠️ Palinode is reported to version memory in git (as of
  2026-12-09).
- **Diff, blame and rollback for agents.** Svod agents get `history`, `get_revision`, `diff` and
  `blame` over MCP. ⚠️ Palinode is reported to give agents diff, blame and rollback tools (as of
  2026-12-09; the exact tool names were not checked).

## Side by side

| | Svod | Palinode |
|---|---|---|
| **Store of record** | Markdown files in a git repository, written through a single writer with atomic writes | ⚠️ Markdown in git reported (as of 2026-12-09) |
| **Version history and diff** | `history` lists a note's commits, `get_revision` reads it at any commit, `diff` compares revisions | ⚠️ Diff tools for agents reported (as of 2026-12-09) |
| **Line attribution** | `blame` attributes each line at HEAD to the commit that last changed it, with author, date and the `Svod-Agent` when present | ⚠️ Blame reported (as of 2026-12-09) |
| **Rollback** | No one-call rollback tool: an agent reads an earlier version with `get_revision` and writes it back with `write`, and `restore` brings back a soft-deleted note; `svod-engine undo-agent` previews, then reverts, everything one agent changed since a commit or date | ⚠️ Rollback tools for agents reported (as of 2026-12-09) |
| **Human approval** | Per agent: with `agents[].requireReview`, an agent's fact, policy and procedure memories wait in the Memory review queue until a person approves them | ⚠️ Not checked (as of 2026-12-09) |
| **Access control** | A bearer token per agent, read-only or write roles, and per-vault grants with `reader` / `writer` / `maintainer` roles | ⚠️ Not checked (as of 2026-12-09) |
| **Content and secret rules** | Opt-in `secretScanning`, `personalDataScanning` and `contentRules` refuse an agent write or send it to review | ⚠️ Not checked (as of 2026-12-09) |
| **Multi-host sync** | Symmetric replication over git transport with a frontmatter-aware structured merge; real conflicts are surfaced, never auto-resolved | ⚠️ Not checked (as of 2026-12-09) |
| **Licence** | Apache-2.0 | ⚠️ Not checked (as of 2026-12-09) |

## Where Palinode is ahead

- ⚠️ **Rollback as an agent tool.** Palinode is reported to let an agent roll back memory itself
  (as of 2026-12-09). Svod has no rollback tool: an agent rolls a note back by reading an earlier
  version with `get_revision` and writing it again, or uses `restore` for a soft-deleted note;
  reverting everything one agent changed is a person running `svod-engine undo-agent`.
- ⚠️ **Ships often.** Palinode is reported to release frequently (as of 2026-12-09), so new
  features may arrive faster.

## Where Svod differs

- **Memory review queue.** An agent that opts in with `requireReview` has its facts, policies and
  procedures wait `provisional` until a person approves them in the Memory review queue
  ([ADR-0018](adr/0018-memory-fact-classification.md)).
- **Per-vault grants.** People and the agents bound to them get a role per vault, and a bound
  agent's commits are authored by the person with a `Svod-Agent:` trailer
  ([ADR-0020](adr/0020-team-sharing-users-and-roles.md)).
- **Undo one agent.** `svod-engine undo-agent` previews, then reverts, everything one agent changed
  since a commit or date; `svod-engine audit-verify` checks the hash-chained audit log.
- **Content and secret rules.** Opt-in `secretScanning` checks note writes for secrets before
  commit, `personalDataScanning` sends writes that add personal data to review, and `contentRules`
  refuse a matching write or send it to review.
- **Multi-host sync.** Vaults replicate across machines over git with a structured merge (YAML keys
  union, body via git 3-way); every engine reconciles the shared sync ref itself, and real conflicts
  are surfaced, never auto-resolved.

Svod's agent interface is 24 MCP tools.

## Where Svod has gaps

These come from the security overview, mostly its [Known gaps](security-overview.md#known-gaps):

- **No encryption at rest** by Svod. Rely on full-disk or volume encryption on the host
  ([Encryption at rest](security-overview.md#encryption-at-rest)).
- **The audit hash chain has no outside anchor.** Someone with write access to the audit log can
  rewrite it or cut lines off the end and `audit-verify` will not notice, and made-up
  hash-less lines at the start of the file are not detected either; copy the log or its last hash
  off the machine.
- **No audit log rotation or retention.** The audit log files grow until the operator rotates them.
- **Purge does not rewrite git history.** A purged note stays in git history and in sync or backup
  remotes.
- **The secret scan has exceptions.** Binary files are not scanned. Session transcripts stored
  through memory capture have only recognised patterns redacted, and only with `secretScanning` on;
  those captured earlier or with it off remain in git history, so rotate those credentials.
- **No SAML SSO** and no SCIM provisioning; OIDC sign-in covers people on the App API only, not MCP agents.
- **No key or token expiry.** Keys stay valid until revoked or rotated.
- **Personal-data scanning and content rules are review aids**, not a security boundary.
- **No SOC 2, ISO 27001 or HIPAA attestation.** Svod is software you run yourself.

## Sources and date

Written 2026-12-12. Every Palinode fact on this page (maker, Markdown store, git versioning, diff,
blame and rollback tools, and release pace) comes from a research note dated 2026-12-09 and
was not confirmed against Palinode's own docs or repository when this page was written, so each one
is marked ⚠️ and this page gives no repository link. Its licence, hosting model and the exact names
of its tools are unconfirmed. Confirm them on Palinode's own pages before you rely on them.

- Svod security facts and known gaps: [security overview](security-overview.md)
- Typed memory and review: [ADR-0018](adr/0018-memory-fact-classification.md)
- Users, roles and vault grants: [ADR-0020](adr/0020-team-sharing-users-and-roles.md)
- Svod facts in general: this repository's [README](../README.md) and its [LICENSE](../LICENSE)

Corrections are welcome.
