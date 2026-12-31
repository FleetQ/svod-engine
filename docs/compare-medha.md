# Svod vs Medha

This page is for teams that want git-audited shared agent memory: every change an agent makes to
memory lands as a commit you can read, diff and revert. ⚠️ Medha is reported (as of 2026-12-07) to
be an MCP server (tejzpr/medha-mcp, formerly mimir-mcp) that makes one git commit per memory
change, with soft deletes, history and restore tools, optimistic locking and SAML single sign-on.
Svod keeps memory as Markdown in a git repository that people and agents both read and edit, with
agents writing through MCP tools. Facts about Svod come from this repository. The facts about Medha
come from a research note dated 2026-12-07 and were not checked against Medha's own repository when
this page was written (see [Sources and date](#sources-and-date)), so every one of them is marked
⚠️ together with that date. Where the research note says nothing about a control, this page says
"not reported" rather than claiming Medha lacks it.

## What both share

- **One git commit per memory change.** Every Svod create, update, delete and move is a commit
  (via jgit) whose author is the agent (or the person bound to it); a move between vaults is one
  commit in each vault. ⚠️ Medha is reported to commit each memory change to git (as of
  2026-12-07).
- **Soft delete and restore.** Svod's `delete` moves the note to `.trash/` plus a commit, and the
  agent can bring it back with `restore`. ⚠️ Medha is reported to soft-delete memories and to have
  restore tools (as of 2026-12-07).
- **History.** Svod's `history` lists the commits that touched a note and `get_revision` reads it
  at any of them. ⚠️ Medha is reported to have history tools (as of 2026-12-07).
- **Optimistic locking.** Svod's `write` takes an optional `expectedRevision`; a stale revision
  returns a structured conflict with the current content instead of overwriting. ⚠️ Medha is
  reported to use optimistic locking (as of 2026-12-07).
- **MCP agent interface.** Agents use Svod through MCP tools over streamable HTTP. ⚠️ Medha is
  reported to be an MCP server (as of 2026-12-07).

## Governance controls side by side

| | Svod | Medha |
|---|---|---|
| **Store of record** | Markdown files in a git repository | ⚠️ Git repository reported (as of 2026-12-07) |
| **Commit per memory change** | One jgit commit per create/update/delete/move (a move between vaults makes one in each vault), authored by the agent (or the person bound to it) | ⚠️ One commit per memory change reported (as of 2026-12-07) |
| **Soft delete and restore** | `delete` soft-deletes to `.trash/` with a commit; the MCP `restore` tool takes that `.trash/` path and moves the note back in one commit credited to the agent; people can also restore through the App API `file/restore` or the web viewer | ⚠️ Soft delete and a restore tool reported (as of 2026-12-07) |
| **History** | `history` lists a note's commits; `get_revision` reads the content at any of them | ⚠️ History tools reported (as of 2026-12-07) |
| **Optimistic locking** | An optional revision (the git blob hash) on `write`; a stale one is refused with a structured conflict, never a silent overwrite | ⚠️ Optimistic locking reported (as of 2026-12-07) |
| **Human approval** | Per agent: with `agents[].requireReview` (agents without one follow `memory.requireReview`), an agent's fact, policy and procedure memories wait in the Memory review queue until a person approves them; memories from `extract_memories` always wait | ⚠️ Not reported (as of 2026-12-07) |
| **Per-agent grants** | A bearer token per agent, roles per vault, and `agents[].tools` to narrow an agent to a named tool list; a READ_ONLY agent is never offered write tools | ⚠️ Not reported (as of 2026-12-07) |
| **Verifiable audit log** | A hash-chained `.svod/audit/audit.log` checked by `svod-engine audit-verify`, plus every change as a git commit | ⚠️ Not reported (as of 2026-12-07) |
| **SSO** | No SAML; OIDC for people (App API), otherwise personal keys | ⚠️ SAML reported (as of 2026-12-07) |
| **Incident recovery** | `svod-engine undo-agent` previews, then reverts, everything one agent changed since a commit or date, including bringing back files it deleted from `.trash/` | ⚠️ Not reported (as of 2026-12-07) |

## Where Medha is ahead

- ⚠️ **SSO via SAML.** Medha is reported to support SAML single sign-on (as of 2026-12-07). Svod
  has no SAML; people can sign in with OIDC or personal keys.
- ⚠️ **Possibly a one-call rollback to an earlier version.** Medha's restore tools are reported
  alongside its history tools (as of 2026-12-07); if they roll a memory back to an earlier
  version, that is a single tool call. Svod's `restore` only undoes a soft delete: to go back to
  an earlier version an agent reads it with `get_revision` and writes it back with `write`, and a
  person can revert all of one agent's changes with `svod-engine undo-agent`.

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
one call.

## Sources and date

Written 2026-12-11. Every Medha fact on this page (the former name, git commits per change, soft
deletes, history and restore tools, optimistic locking and SAML) comes from a research note dated
2026-12-07 and was not confirmed against Medha's own repository when this page was written, so each
one is marked ⚠️ and this page gives no repository link. Confirm them on Medha's own pages before
you rely on them.

- Svod security facts and known gaps: [security overview](security-overview.md)
- Single writer, atomic writes and git-backed history: [ADR-0001](adr/0001-integrity-core.md)
- Typed memory and review: [ADR-0018](adr/0018-memory-fact-classification.md)
- Users, roles and vault grants: [ADR-0020](adr/0020-team-sharing-users-and-roles.md)
- Svod facts in general: this repository's [README](../README.md) and its [LICENSE](../LICENSE)

Corrections are welcome.
