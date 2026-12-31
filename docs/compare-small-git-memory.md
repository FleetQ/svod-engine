# Svod vs saga, memgit, DiffMem, zircote/mnemonic, Krimto and OpenContext

This page is for teams searching for git-based agent memory and finding several small projects. It
compares Svod with saga, memgit, DiffMem, zircote/mnemonic, Krimto and OpenContext. Svod keeps memory
as Markdown in a git repository that people and agents both read and edit, with agents writing
through MCP tools. ⚠️ saga, memgit, DiffMem and zircote/mnemonic are each reported (as of
2026-12-15) to be a small git or Markdown agent-memory project. ⚠️ Krimto and OpenContext are
reported (as of 2026-12-17) to be git/Markdown MCP memory projects listed on mcpservers.org. Facts
about Svod come from this repository. The facts about the other six come from research notes dated
2026-12-15 (saga, memgit, DiffMem, zircote/mnemonic) and 2026-12-17 (Krimto, OpenContext), and were
not checked against their repositories when this page was written, so every one of them is marked ⚠️
together with its note's date, or says "not verified". Where the research notes say nothing about a
control, this page says "not reported" rather than claiming the tool lacks it. zircote/mnemonic is a different project from the
mnemonic (danielmarbach) covered in [Svod vs mnemonic and memory-mcp](compare-git-first-servers.md).

## What they share

- **Markdown in git as memory.** Svod notes are plain Markdown files in a git repository, and every
  create, update, delete and move is a commit. ⚠️ saga, memgit, DiffMem and zircote/mnemonic are
  reported to be small git or Markdown memory projects (as of 2026-12-15), and ⚠️ Krimto and
  OpenContext to be git/Markdown MCP memory projects (as of 2026-12-17); what each one stores and
  how is not verified. Notes kept as Markdown can be moved over; see
  [Moving from a Markdown memory server](migrate-from-markdown-memory.md).

## Decision points side by side

| | Svod | saga | memgit | DiffMem | zircote/mnemonic | Krimto | OpenContext |
|---|---|---|---|---|---|---|---|
| **Store of record** | Markdown files in a git repository | ⚠️ Small git or Markdown memory project reported (as of 2026-12-15) | ⚠️ Small git or Markdown memory project reported (as of 2026-12-15) | ⚠️ Small git or Markdown memory project reported (as of 2026-12-15) | ⚠️ Small git or Markdown memory project reported (as of 2026-12-15) | ⚠️ Git/Markdown MCP memory project reported (as of 2026-12-17) | ⚠️ Git/Markdown MCP memory project reported (as of 2026-12-17) |
| **Licence** | Apache-2.0 ([LICENSE](../LICENSE)) | not verified | not verified | not verified | not verified | not verified | not verified |
| **Last commit** | See the repository's commit log | not verified | not verified | not verified | not verified | not verified | not verified |
| **Stars** | See the repository's page | not verified | not verified | not verified | not verified | not verified | not verified |
| **History** | `history` lists a note's commits; `get_revision` reads the content at any of them | not verified | not verified | not verified | not verified | not verified | not verified |
| **Human approval** | Per agent: with `agents[].requireReview`, an agent's fact, policy and procedure memories wait in the Memory review queue until a person approves them | not verified | not verified | not verified | not verified | not verified | not verified |
| **Verifiable audit log** | A hash-chained `.svod/audit/audit.log` checked by `svod-engine audit-verify`, plus every change as a git commit | not verified | not verified | not verified | not verified | not verified | not verified |
| **Access control** | Agents bound to people, with reader, writer or maintainer roles per vault ([ADR-0020](adr/0020-team-sharing-users-and-roles.md)) | not verified | not verified | not verified | not verified | not verified | not verified |
| **Memory layers** | Separate vaults (e.g. personal, team, org), each its own git repo; agents reach only granted vaults, with a reader/writer/maintainer role per vault; no automatic inheritance between vaults | not verified | not verified | not verified | not verified | ⚠️ Reported user→team→org memory hierarchy (as of 2026-12-17), not verified | not verified |

## Layered memory (user → team → org)

- ⚠️ **Krimto.** Reported (as of 2026-12-17) to organise memory in a user → team → org hierarchy.
  This is not verified, and how the layers merge or override each other is not reported.
- **Svod's equivalent is separate vaults.** Use one vault per layer ([ADR-0011](adr/0011-multi-vault.md))
  and grant each agent the layers it needs, with a role per vault
  ([ADR-0020](adr/0020-team-sharing-users-and-roles.md)). For example, an agent writes its person's
  vault and reads the team and org vaults. There is no automatic user → team → org inheritance: the
  operator chooses the layout with grants. `svod-engine doctor` warns about risky multi-vault grant
  layouts. There is no merged search: an MCP call reads one vault, chosen by its `vault` argument,
  so no single call searches across layers. For an example config and a checklist, see
  [Layered memory](layered-memory.md); for the team setup, see
  [Run one shared engine for a team](../README.md#run-one-shared-engine-for-a-team).

## When to pick them

- ⚠️ **A small git or Markdown project.** If you want a small git or Markdown memory project, saga,
  memgit, DiffMem and zircote/mnemonic are each reported to be that kind of project (as of
  2026-12-15). Whether each one runs a server, is meant for one user or has a review step is not
  reported. Check on each project's own page that it does what you need.
- ⚠️ **A git/Markdown MCP memory server.** Krimto and OpenContext are reported to be git/Markdown MCP
  memory projects listed on mcpservers.org (as of 2026-12-17). Whether each one is meant for one
  user or has a review step is not reported. Check on each project's own page too.

## When to pick Svod

- **Review before memory counts.** Agents' memories can wait in the Memory review queue until a
  person approves them (per-agent `requireReview`).
- **A verifiable audit chain.** `svod-engine audit-verify` checks the hash-chained audit log.
- **Undoing an agent.** `svod-engine undo-agent` previews, then reverts, everything one agent changed.
- **One vault for several agents.** When you run several agents against one vault, each can be
  bound to a person, with roles per vault.

## Where Svod has gaps

These come from [Known gaps](security-overview.md#known-gaps) in the security overview:

- **No SAML SSO** and no SCIM provisioning; OIDC sign-in covers people on the App API only, not MCP agents, which use bearer tokens.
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

Svod's agent interface is 24 MCP tools.

## Sources and date

Written 2026-12-18. Every saga, memgit, DiffMem and zircote/mnemonic fact on this page comes from a
research note dated 2026-12-15, and every Krimto and OpenContext fact from a research note dated
2026-12-17. None was confirmed against any project's own repository when this
page was written, so each one is marked ⚠️ or says "not verified", and this page gives no
repository link. Licence, last commit and stars are left "not verified" for the same reason. Confirm
them on the projects' own pages before you rely on them.

- One vault per layer: [ADR-0011](adr/0011-multi-vault.md)
- Typed memory and review: [ADR-0018](adr/0018-memory-fact-classification.md)
- Agents bound to people, roles per vault: [ADR-0020](adr/0020-team-sharing-users-and-roles.md)
- Svod facts in general: this repository's [README](../README.md) and its [LICENSE](../LICENSE)
- Moving notes over: [Moving from a Markdown memory server](migrate-from-markdown-memory.md)

Corrections are welcome.
