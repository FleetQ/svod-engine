# Svod vs Statewave

This page is for security and compliance buyers who are choosing agent memory on governance: who
may read and write, how data is classified, how tenants are kept apart, and whether the record of
changes can be trusted. ⚠️ Statewave is reported (as of 2026-12-03) to be a self-hosted agent
memory built around governance controls: access policies, sensitivity labels, tenant isolation,
tamper-evident audit receipts, superseded memories with provenance and an admin console. Svod keeps
memory as Markdown in a git repository that people and agents both read and edit, with agents
writing through MCP tools. Facts about Svod come from this repository. The facts about Statewave
come from a research note dated 2026-12-03 and were not confirmed against Statewave's own docs or
repository when this page was written (see [Sources and date](#sources-and-date)), so every one of
them is marked ⚠️ together with that date.

## What both share

- **Self-hosted.** Svod runs on your own machine or server; there is no hosted Svod product. ⚠️
  Statewave is reported to be self-hosted (as of 2026-12-03).
- **Open source.** Svod is Apache-2.0. ⚠️ Statewave is reported as Apache-2.0 (as of 2026-12-03,
  not confirmed against its licence file).
- **Governance first.** Svod is built around provenance, review and audit of what agents remember.
  ⚠️ Statewave is reported to be built around governance controls (as of 2026-12-03).

## Governance controls side by side

| | Svod | Statewave |
|---|---|---|
| **Access control** | A bearer token per agent, roles per vault, and `agents[].tools` to narrow an agent to a named tool list; a READ_ONLY agent is never offered write tools | ⚠️ Access policies reported (as of 2026-12-03) |
| **Sensitivity / data classification** | No sensitivity labels. Opt-in `personalDataScanning` and `contentRules` (with `reject` or `review` actions) send matching agent writes to the Memory review queue or refuse them | ⚠️ Sensitivity labels reported (as of 2026-12-03) |
| **Tenant isolation** | Separate vaults, each its own git repository, with grants per vault; a vault the caller has no grant for returns 404. This is not multi-tenant isolation within one store | ⚠️ Tenant isolation reported (as of 2026-12-03) |
| **Tamper-evident audit** | A hash-chained `.svod/audit/audit.log` checked by `svod-engine audit-verify`, plus every change as a git commit you can check with ordinary git tools | ⚠️ Tamper-evident audit receipts reported (as of 2026-12-03) |
| **Superseded memories with provenance** | `supersedes` / `superseded_by`, with the old version set to `status: revoked` in the same commit; `history` lists the earlier commits and `get_revision` reads the content at any of them | ⚠️ Superseded memories with provenance reported (as of 2026-12-03) |
| **Human approval** | Per agent: with `agents[].requireReview` (agents without one follow `memory.requireReview`), an agent's fact, policy and procedure memories wait in the Memory review queue until a person approves them; memories from `extract_memories` always wait | ⚠️ Not checked (as of 2026-12-03) |
| **Admin console** | The reference web viewer, with Memory review and an admin-only Audit log pane | ⚠️ Admin console reported (as of 2026-12-03) |
| **Store of record** | Markdown files in a git repository | ⚠️ Postgres reported (as of 2026-12-03) |
| **Encryption at rest** | Svod does not encrypt data itself; use host volume or full-disk encryption with a key you hold ([Encryption at rest](security-overview.md#encryption-at-rest)) | ⚠️ Not checked (as of 2026-12-03) |
| **Incident recovery** | `svod-engine undo-agent` previews, then reverts, everything one agent changed since a commit or date | ⚠️ Not checked (as of 2026-12-03) |

## Where Statewave is ahead

- ⚠️ **Postgres as the store.** Statewave is reported to keep memory in Postgres (as of
  2026-12-03), so teams get familiar database operations, backups and SQL. Svod's store is a git
  repository of Markdown.
- ⚠️ **Sensitivity labels.** Statewave is reported to label memories by sensitivity (as of
  2026-12-03). Svod has no sensitivity labels; its personal-data and content-rule scans only route matches to
  review or refuse them.
- ⚠️ **Multi-tenant isolation in one deployment.** Statewave is reported to isolate tenants within
  one deployment (as of 2026-12-03). Svod separates teams by vault, each its own git repository.
- ⚠️ **An admin console built for governance.** Statewave is reported to ship an admin console for
  governance (as of 2026-12-03). Svod's web viewer is a reference client, not a governance console.

## Where Svod has gaps

These come from [Known gaps](security-overview.md#known-gaps) in the security overview:

- **The audit hash chain has no outside anchor.** Someone with write access to the audit log can
  rewrite it in full or cut lines off the end and `audit-verify` will not notice; copy the log or
  its last hash off the machine regularly.
- **No audit log rotation or retention.** The audit log files grow until the operator rotates them.
- **Purge does not rewrite git history.** A purged note stays in git history and in sync or backup
  remotes; erasing it fully means rewriting git history outside Svod.
- **No SAML SSO** and no SCIM provisioning; OIDC sign-in covers people on the App API only, not MCP agents.
- **No key or token expiry.** Keys stay valid until revoked or rotated.
- **Personal-data scanning is a review aid**, not a security boundary: an agent with write access
  can still read the note or remove the personal data.
- **No SOC 2 or ISO 27001 attestation.** Svod is software you run yourself.

Svod's agent interface is 24 MCP tools; none of them adds labels or tenants.

Moving over? See [Moving from Hindsight, agentmemory, Statewave or a custom store (JSONL import)](migrate-from-jsonl.md).

## Sources and date

Written 2026-12-06. Every Statewave fact on this page (self-hosting, licence, access policies,
sensitivity labels, tenant isolation, audit receipts, superseded memories, admin console and the
Postgres store) comes from a research note dated 2026-12-03 and was not confirmed against
Statewave's own docs or repository when this page was written, so each one is marked ⚠️ and this
page gives no repository link. Confirm them on Statewave's own pages before you rely on them.

- Svod security and encryption facts: [security overview](security-overview.md)
- Typed memory and review: [ADR-0018](adr/0018-memory-fact-classification.md)
- Users, roles and vault grants: [ADR-0020](adr/0020-team-sharing-users-and-roles.md)
- Svod facts in general: this repository's [README](../README.md) and its [LICENSE](../LICENSE)

Corrections are welcome.
