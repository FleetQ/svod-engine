# FAQ for buyers and security reviewers

Short answers; each links to the source of record.

## Where is my data stored?

On the machine that runs the engine, not in a hosted service. Notes are plain Markdown in a git repository per vault, and the search index is derived data under the vault's `.svod/` directory. The config directory holds the key and token files and the App API audit log. Engine logs go to `$SVOD_LOG_DIR`, default `~/.svod/logs`. See [Data location](security-overview.md#data-location).

## Is there telemetry?

No usage or analytics telemetry. The only reporting is opt-in error reporting to Sentry, and it sends nothing unless the operator sets the `SENTRY_DSN` environment variable. See [Outbound connections](security-overview.md#outbound-connections).

## What about embeddings: does my note text leave the machine?

Not with the default. The default embedder `onnx-local` runs in-process, so note text stays on the machine. The first run downloads the model over HTTPS. The native-image binary does not serve `onnx-local`; use the JVM app-image for that ([ADR-0015](adr/0015-native-image-and-cross-platform-releases.md)). An Ollama or OpenAI-compatible embedder, a remote reranker, a graph-summary endpoint and a memory-extraction endpoint are opt-in, and each one receives note or conversation text at the endpoint the operator sets. The full list is in [Outbound connections](security-overview.md#outbound-connections).

## What licence is it under?

Apache-2.0. See the [LICENSE](../LICENSE) file and [ADR-0002](adr/0002-repo-split-and-license.md).

## How do backups work?

Backup is off by default. To turn it on, configure a per-vault `backup` git remote, as described in the [runbook](runbook-central-instance.md#11-per-vault-backup-adr-0014) and [ADR-0014](adr/0014-per-vault-backup-and-mcp-vault-selection.md). The remote receives the vault's full git history. To restore, follow [Restore a vault from its backup](restore-from-backup.md).

## How do I upgrade without losing memory?

The vault is plain Markdown in git, so an upgrade only replaces the program: stop the engine, back up, swap the release, check it with `doctor`, `lint` and `audit-verify`, then start it. Keep the old release and your `config.json` copy so you can roll back. See [the upgrade guide](upgrade.md).

## Is my data encrypted at rest?

The engine does not encrypt data itself; it relies on host volume or full-disk encryption with a key you hold. See [Encryption at rest](security-overview.md#encryption-at-rest) and [ADR-0021](adr/0021-encryption-at-rest.md).

## What happens if I leave?

A vault is a plain git repository of Markdown files with YAML frontmatter, so leaving is a `git clone` or a copy of the folder. A clone leaves out the uncommitted `.svod/` directory: the search index there can be rebuilt, but the agent audit log cannot, so copy the folder if you need it. The same folder opens in Obsidian, see [obsidian.md](obsidian.md). Notes you purged stay in git history, see [Deletion and retention](security-overview.md#deletion-and-retention).

## What happens when a teammate or agent leaves?

Delete their agents and then the person through the App API, which stops their tokens and key at once. Then check what the agents wrote with `agent-report`, revert it with `undo-agent` if needed, and confirm the audit log with `audit-verify`. See the [offboarding checklist](offboarding-agents.md).

## How do I erase a person's data?

Soft-delete the notes and have an admin purge them, then rewrite git history in the vault and in every sync and backup remote with a tool such as `git filter-repo`, outside Svod. A purge alone leaves the content in history. See the [erasure guide](erasure-guide.md).

## Does it support SSO?

Yes, through OIDC, for people on the App API only, when `oidc` is set in the config: an ID token from your identity provider is matched by verified email to an existing user. There is no SAML and no SCIM provisioning. MCP agents use bearer tokens, and people can still use personal API keys. See the [At a glance](security-overview.md#at-a-glance) table and [Known gaps](security-overview.md#known-gaps).

## Something does not work: where do I start?

Run `svod-engine doctor <config.json>` and read the `warn` and `FAIL` lines. Then look up your symptom in [troubleshooting](troubleshooting.md).

## How do I evaluate it before buying?

Follow the one-day plan in [the evaluation guide](evaluate-svod.md). It has timed steps, the commands for each and a pass/fail scorecard.

## Can I share memory across an organisation, a team and individuals?

Yes: use one vault per layer, give each agent a role per vault, and set the org vault to `readOnly` so agents can only read it. See [layered memory](layered-memory.md) for an example config and a checklist. An MCP call reads one vault at a time, so there is no search that merges the layers.

## Does it have security certifications?

None: there is no SOC 2, ISO 27001 or HIPAA attestation. See the [At a glance](security-overview.md#at-a-glance) table.
