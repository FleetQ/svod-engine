# Cost of ownership

Svod is released under the Apache-2.0 licence. Svod charges no per-seat or per-call fee. What you pay for is your own infrastructure and your own time. This page lists those cost drivers and gives a method for comparing them with hosted memory services. It quotes no prices.

## Compute

Svod runs as one engine process per machine, or as one central instance that a team shares (see [the central instance runbook](runbook-central-instance.md)). For sizing, start from the measurements in [the performance report](perf-report.md). This page gives no sizing numbers of its own, so measure on your own hardware and vault. For tiers and scaling signals built on those measurements, see [the sizing guide](sizing.md).

## Embeddings

Semantic search needs embeddings. The provider is set in the `embedder` block of the config:

- `onnx-local` is the default. It runs the multilingual-e5-small model on the CPU of the engine host. It has no per-call cost.
- `local-ollama` uses an Ollama server that you run, on your own GPU or CPU.
- `remote-openai` calls an OpenAI-compatible API. It is the only option with a per-token bill from a third party. The key is given in `apiKeyRef`; use a secret ref such as `env:` or `file:` rather than a literal key.
- `none` turns embeddings off. Search is keyword only and embedding cost is zero.

The `skipTypes` setting lists note types that are not embedded. Its default is `session`, so session transcripts do not add embedding work.

Reranking is off by default. If you set the `reranker` provider to `remote`, each search also calls that reranking endpoint, which can carry its own per-call bill.

## Storage

Notes are Markdown files in a git repository. Storage grows with the text of your notes plus their git history. The search index kept next to the vault is derived data and can be rebuilt from the notes. There is no database licence to buy.

## Backups

A per-vault backup remote (`backup.remote`) pushes the vault to any git host you already pay for. Three settings control when it pushes: `backupOnStartup`, `backupIntervalMinutes` and `backupOnChange`. See [per-vault backup](runbook-central-instance.md#11-per-vault-backup-adr-0014) for the setup. Encryption at rest is not done by the engine. If you need it, use host volume encryption, as described in [the security overview](security-overview.md#encryption-at-rest).

## Upgrades

An upgrade swaps the binary or tarball (see [Download & install](../README.md#download--install)). If a new version changes the index schema, or you change the embedding model, the engine rebuilds the index and embeds every note again. With `remote-openai` that is a one-off token bill for the whole vault, so plan for it. [The upgrade guide](upgrade.md) lists what to back up, check and roll back. The vault is plain Markdown in git, so there is no export fee and no lock-in migration when you move or stop using Svod.

## Operator time

Operator time is easy to leave out of a comparison, so count it. The recurring tasks are:

- Issuing, revoking and rotating keys for colleagues and agents ([runbook section 7](runbook-central-instance.md#7-per-colleague-issuance-revocation-rotation)).
- Reviewing queued memory writes in a shared vault.
- Watching metrics and alerts (see the [monitoring examples](../examples/monitoring/README.md)).

## Comparing with hosted memory

Fill in this worksheet for your own situation, once for each option.

Inputs:

- Number of seats.
- Agent calls per month.
- Embedding tokens per month.
- Retention period.
- Data residency requirements.

Hosted cost = per-seat price × seats + per-call price × calls + overage. Take every figure from the vendor's current pricing page on the day you compare. Prices change, so do not copy them from this page or from an old quote.

Self-hosted cost = VM + storage + git host + (optional) remote embedding tokens + (optional) remote reranker calls + operator hours × your hourly rate.

Two costs appear on neither bill. One is the cost of leaving: with Svod your notes are Markdown in git, so you can take them with you. With a hosted service, check what export gives you. The other is where the data lives, which matters for residency and review. For procurement, see [the pre-answered security questionnaire](security-questionnaire.md).
