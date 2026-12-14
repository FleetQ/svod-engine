# FAQ for buyers and security reviewers

Short answers; each links to the source of record.

## Where is my data?

On the machine that runs the engine. Notes are plain Markdown files in a git repository, one per vault. The derived search index and the agent audit log live under the vault's `.svod/`, and logs go to `$SVOD_LOG_DIR` (default `~/.svod/logs`). Svod is software you run yourself, not a hosted service. Copies leave the machine only through services the operator configures: sync and backup git remotes, the embedding and LLM endpoints below, and Sentry. See [Data location](security-overview.md#data-location).

## Does Svod send telemetry?

No usage or analytics telemetry. The only reporting is opt-in: ERROR log lines go to Sentry only when the operator sets the `SENTRY_DSN` environment variable. See [Outbound connections](security-overview.md#outbound-connections).

## Do embeddings send my notes anywhere?

Not by default. The default embedder `onnx-local` runs in-process, so note text stays on the machine. An Ollama or OpenAI-compatible embedder, a remote reranker, graph summaries and memory extraction are opt-in, and each sends note text to an endpoint outside the engine. Check the defaults: an OpenAI-compatible embedder with no `embedder.endpoint` sends note text to `https://api.openai.com`, and graph summaries without their own endpoint use the embedder's endpoint. The first run downloads the model over HTTPS. The native-image binary does not serve `onnx-local` ([ADR-0015](adr/0015-native-image-and-cross-platform-releases.md)). See [Outbound connections](security-overview.md#outbound-connections).

## What is the licence?

Apache-2.0. See [LICENSE](../LICENSE) and [ADR-0002](adr/0002-repo-split-and-license.md).

## How do backups work?

Backups are off by default. You configure a `backup` git remote per vault (or one top-level `backup` for every vault without its own), and the remote receives the full git history of each vault it backs up. See [per-vault backup](runbook-central-instance.md#11-per-vault-backup-adr-0014) and [ADR-0014](adr/0014-per-vault-backup-and-mcp-vault-selection.md). The engine does not encrypt data itself; encryption at rest relies on host volume or full-disk encryption, see [Encryption at rest](security-overview.md#encryption-at-rest) and [ADR-0021](adr/0021-encryption-at-rest.md).

## What if I leave?

The vault is a plain git repository of Markdown and YAML, so leaving is a `git clone` or a copy of the folder. It also opens in Obsidian, see [Obsidian](obsidian.md). Purged notes stay in git history and in any sync or backup remotes, see [Deletion and retention](security-overview.md#deletion-and-retention).

## Does Svod support SSO?

No. People use personal API keys and agents use MCP bearer tokens. See the [At a glance](security-overview.md#at-a-glance) table.

## Does Svod have security certifications?

None (no SOC 2, ISO 27001 or HIPAA attestation). See the [At a glance](security-overview.md#at-a-glance) table.
