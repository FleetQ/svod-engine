# Sizing a shared engine

This page helps you size one shared Svod engine and decide when to split it. Every figure comes from [the performance report](perf-report.md). Where nothing was measured, the page says so and quotes no number. It quotes no prices; for cost drivers see [cost of ownership](cost-of-ownership.md).

## What was measured

The figures come from `LargeVaultPerfTest`, run on one macOS host with a 2,048 MB test heap:

- A 5,000-note authoritative run and a 1,000-note calibration run.
- Keyword-only search: the run used the `NoneEmbedder`, so no embedding model was in the write path.
- Each note was written through the engine's normal write path, so each write was one atomic file write and one git commit.

| Measure | Result |
|---|---|
| Write throughput at 1,000 notes | 15.9 notes/sec |
| Write throughput at 5,000 notes | 6.1 notes/sec |
| Search p50 at 5,000 notes | 0.62 ms |
| Search p95 at 5,000 notes | 3.89 ms |
| Search p99 at 5,000 notes | 10.09 ms |
| Used heap at 5,000 notes | 12.8 MB (2.6 KB/note) |

Write throughput fell as the vault grew. Search, indexing and memory were not the limit at this scale. The report's bottleneck section explains why.

## Tiers

The tiers are ordered by vault size and write rate. The agent counts in the names are examples. They are not measured limits.

| Tier | Example shape | Vault size and write rate | What to plan for |
|---|---|---|---|
| Solo | One person, one or two agents | Up to about 1,000 notes, a few writes at a time | Nothing special. This is the calibration run's scale. |
| Small team | A handful of agents and people on one central engine | Up to about 5,000 notes, steady writes | Write rate. Watch the signals below. |
| Large team | Many agents and people | Beyond the measured 5,000 notes | Not measured. Measure first, and consider splitting vaults. |

Notes on every tier:

- **Search and heap** were not the limit at the measured scale.
- **Writes** are serialised through one actor, and each write is one git commit. Write rate and bulk imports are what to plan for. See the bottlenecks in [the performance report](perf-report.md#bottlenecks).
- **Embeddings.** `onnx-local` runs on the engine host's CPU with no per-call fee. `remote-openai` bills tokens per note, and again for a full re-embed when an upgrade changes the index schema or you change the embedding model. See [embeddings in cost of ownership](cost-of-ownership.md#embeddings) and [the upgrade guide](upgrade.md).
- **Disk** grows with note text plus git history. The index can be rebuilt from the vault.
- **Bulk imports.** The built-in importers write one commit per batch. Loading notes through separate write calls makes one commit per note, so prefer the importers and run large imports off peak.

## Signals to scale on

The example Prometheus rules in [the monitoring examples](../examples/monitoring/README.md) cover the signals that matter for sizing:

| Signal | Alert and metric | What it means |
|---|---|---|
| Queue depth | `SvodWriteQueueBacklog` (`svod_queue_depth`) | Writers are waiting on the single write actor. |
| Write latency | `SvodWriteLatencyHigh` (`svod_write_latency_avg_ms`) | Writes are slow on average since engine start, which the report ties to vault size. The value is cumulative, so it reacts slowly. |
| Index sync | `SvodIndexNotSynced` (`svod_index_synced`) | The index is behind the vault. |
| Embedding | `SvodEmbeddingError` | The embedder is failing. Check the embedding backend. |

Two more signals have no alert or metric, so measure them yourself:

- **Search latency.** Time searches from your client and compare your own p95 with the measured 3.89 ms. A steady climb well above it means measure again.
- **Lint findings.** A rising count of findings means the vault is growing faster than it is reviewed. See [memory hygiene](memory-hygiene.md).

## When a vault outgrows one engine

1. **Split by team or project** into separate vaults, using layered memory: an org layer, team layers and personal layers. Keep the org vault read-only and limit each agent with `writePaths`. See [layered memory](layered-memory.md).
2. **Run more engines**, or one central instance, as described in [the central instance runbook](runbook-central-instance.md).
3. **Use the built-in importers for bulk loads**, off peak, so they do not compete with interactive writes.

Smaller vaults keep each git commit cheaper, which is the cost the report found growing with vault size.

## What this page does not cover

The following were not measured, so measure on your own hardware and vault:

- Concurrent agents. The write runs used an 8-way writer pool and the queue check was a 64-writer burst of write calls; neither modelled agents mixing reads and writes.
- ONNX or Ollama embedding in the write path. The run was keyword-only.
- Disk use per note, including git history.
- Hosts other than macOS.
