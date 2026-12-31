# Security questionnaire

Answers to the questions buyer security reviews usually ask. Each answer is short and links to the
place that backs it. The detail lives in [security-overview.md](security-overview.md), which is
checked against the code by CI. This page is an index into it, not a second copy.

Svod is software you run yourself. It is not a hosted service, and no Svod operator receives your data.

## Access control

**Q: How do you stop an agent from poisoning shared memory?**
**A:** `requireReview` (off by default; set engine-wide or per agent) holds fact, policy and procedure memories in
the review queue until a person approves them; `remember` ignores a status the agent passes, and an update
replaces the old memory only on approval. `requireReview` does not hold `write`, `edit`, `move` or `delete`.
`writePaths` and per-vault roles limit where an agent can write, and opt-in `contentRules` reject or
send matching text to review. Svod does not detect injection inside note text. See
[Memory poisoning and prompt injection](memory-poisoning-defense.md) and
[Authentication and access control](security-overview.md#authentication-and-access-control).

**Q: How do people and agents authenticate?**
**A:** People use personal API keys (`svk_…`). Each agent has its own MCP bearer token, so one agent can be
revoked without affecting the others. See
[Authentication and access control](security-overview.md#authentication-and-access-control).

**Q: Is there role-based access?**
**A:** Yes. People get per-vault grants of `READER` or `EDITOR`, and may be engine admins. Agents get a role
per vault, and a `READ_ONLY` agent is never offered write tools. `agents[].tools` narrows an agent further.
See [Authentication and access control](security-overview.md#authentication-and-access-control).

**Q: Who can reach the engine over the network?**
**A:** By default only the local machine: it binds to `127.0.0.1`, the App API on port `7517` and MCP on port
`7518`. The keyless `localAdmin` mode is for a single-user desktop. To bind another address the engine
refuses to start unless TLS is on for both ports, an admin user exists and `localAdmin` is false. See
[Network exposure](security-overview.md#network-exposure).

## Audit trail

**Q: Is activity logged?**
**A:** Yes. Agent writes and refused or rate-limited agent calls go to `.svod/audit/audit.log` in each vault,
keyed App API requests go to `audit-api.log` in the config directory, and every change is a git commit with
its author. The paths of the notes a successful `context_pack` call delivers are logged per agent, unless
`memory.recallTrail` is `false`; `read`, `search`, `grep` and MCP resources are not logged, and neither are
keyless local requests on a single-user engine. `GET /api/v1/audit/recalls` shows per note who received it,
from the live and the archived logs. See [Audit trail](security-overview.md#audit-trail).

**Q: Can the audit log be tampered with?**
**A:** The agent log is a SHA-256 hash chain and `audit-verify` detects edited, reordered or removed lines
inside the chain. It has no outside anchor, so a full rewrite, lines cut off the end and hash-less lines added
at the start are not detected; copy the log or its last hash off the machine for stronger guarantees. See
[Known gaps](security-overview.md#known-gaps).

**Q: How long are audit logs kept?**
**A:** There is no automatic expiry. `audit-rotate` archives the agent log into `.svod/audit/archive/`
and nothing is deleted, and `audit-verify` checks the chain across the archived files. `audit-api.log` is
not rotated. See [Audit trail](security-overview.md#audit-trail).

## Encryption (host disk and network)

**Q: Is data on the host disk encrypted at rest?**
**A:** Not by the engine itself. The supported setup is host volume or full-disk encryption with a key you hold. See
[Encryption at rest](security-overview.md#encryption-at-rest).

**Q: Is data encrypted in transit to the host?**
**A:** The engine listens on loopback by default. Off loopback, TLS is required on both the App API and MCP, and
there is no plain-HTTP mode. Embedder, reranker and LLM endpoints you configure are not forced to HTTPS
(Ollama endpoints default to plain `http://`), so see
[Network exposure](security-overview.md#network-exposure) and
[Outbound connections](security-overview.md#outbound-connections).

## Secret handling

**Q: How are keys and tokens stored?**
**A:** Secret config values (agent tokens, TLS keystore passwords, remote API keys) can be secret references
(`env:`, `file:`, `keychain:`) resolved at runtime. Those fields also accept a literal value, so keep the
config file owner-only. Personal keys must be references and are shown once. Secret files the engine writes
are owner-only (0600). See
[Secrets](security-overview.md#secrets).

**Q: Are credentials blocked from entering notes?**
**A:** Optionally. The pre-commit scan (`secretScanning`) is opt-in and off by default. When it is on,
recognised secrets in captured session transcripts are redacted before the commit; only recognised patterns
are covered. Binary files are not scanned, and transcripts captured earlier or with the scan off remain in
git history, so rotate those credentials. See
[Pre-commit secret scan](security-overview.md#pre-commit-secret-scan).

## Data location

**Q: Where is data stored?**
**A:** On the machine running the engine: Markdown notes in a git repository per vault, plus a derived index
and the agent audit log under the vault's `.svod/`. The config directory holds the config, key and token files
in `secrets/` and `audit-api.log`. Logs go to `$SVOD_LOG_DIR` (default `~/.svod/logs`). The default engine
binds `127.0.0.1` only. See
[Data location](security-overview.md#data-location) and
[`SvodConfig.kt`](../engine/src/main/kotlin/dev/svod/engine/lifecycle/SvodConfig.kt).

**Q: Can we take our data with us if we stop using Svod?**
**A:** Yes. Notes are Markdown files in a git repository on your machine, so you copy the folder or clone it.
The audit logs and the memory suggestions inbox are not in git and are copied by hand. See [Leaving Svod](exit-guide.md).

**Q: How is a person's data erased?**
**A:** Notes are soft-deleted and then purged by an admin, but the content stays in git history until the
operator rewrites history in the vault and every remote. See
[Deletion and retention](security-overview.md#deletion-and-retention) and the
[erasure guide](erasure-guide.md).

## Sub-processors

**Q: Does any third party process our data?**
**A:** None by default. Note text goes only to endpoints the operator configures: an embedder, a reranker, a
graph-summary or memory-extraction LLM, and sync or backup git remotes. Error logs go to Sentry only when
`SENTRY_DSN` is set. There is no usage telemetry. See
[Outbound connections](security-overview.md#outbound-connections).

## Incident response

**Q: How do we report a vulnerability, and which versions get fixes?**
**A:** Privately, as described in [SECURITY.md](../SECURITY.md), which also lists the supported versions.

**Q: What can we do if a key or an agent is compromised?**
**A:** Step by step: [Incident response runbook](incident-response.md).
Revoke or rotate the key or token; it takes effect immediately
([runbook](runbook-central-instance.md#7-per-colleague-issuance-revocation-rotation)). Check the agent log
with `audit-verify`, revert one agent's changes with `undo-agent`
([Deletion and retention](security-overview.md#deletion-and-retention)), and [restore from a backup remote](restore-from-backup.md)
([runbook](runbook-central-instance.md#11-per-vault-backup-adr-0014)).

## Certifications

**Q: Which certifications are held?**
**A:** None: no SOC 2, ISO 27001 or HIPAA attestation. Svod is software you run yourself, not a hosted service.

**Q: Is there SSO?**
**A:** OIDC is supported for people on the App API, when `oidc` is configured: an ID token from your identity
provider is matched by verified email to an existing user. There is no SAML SSO and no SCIM provisioning, and MCP
agents keep their own tokens. See all limits in
[Known gaps](security-overview.md#known-gaps).
