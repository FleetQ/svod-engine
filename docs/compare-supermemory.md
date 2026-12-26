# Svod vs Supermemory

Both Svod and Supermemory keep memory for agents. This page compares the two and tries to be fair.
Facts about Svod come from this repository. Facts about Supermemory come from its public pages and,
for its review queue, from Svod's design notes (see [Sources and date](#sources-and-date)). They could not be checked again when this page was written,
so each one is marked ⚠️ and dated. Check them against Supermemory's own docs before you rely on
them.

## What they share

- **Memory for agents.** Agents store facts and preferences and get the relevant ones back later by
  search. ⚠️ Supermemory is reported to do this (as of 2026-12-22).
- **MCP access.** Svod's agent interface is MCP. ⚠️ Supermemory is reported to offer an MCP server
  too (as of 2026-12-22).

## Where Svod differs

| | Svod | Supermemory |
|---|---|---|
| **Storage and history** | Markdown files in a git repository, one attributed commit per write, with `history`, `blame` and restore of an earlier revision | ⚠️ Its own hosted stores; a restorable per-change history is not documented (as of 2026-12-22) |
| **Review** | Set per agent with `requireReview` (off by default); held memories wait in the Memory review queue until a person approves them | ⚠️ Reported to have a memory-review queue too, which Svod's own queue was modelled on (as of 2026-09-17); per-agent settings not checked |
| **Access** | Each agent has its own bearer token and its own vault grants | ⚠️ Not checked (as of 2026-12-22) |
| **Where it runs** | Self-hosted: on your machine or your own server | ⚠️ A hosted service; whether you can self-host it from its open-source repository was not checked (as of 2026-12-22) |
| **Agent interface** | 24 MCP tools, plus the local App API (contract 0.46.0) | ⚠️ A REST API, SDKs and an MCP server (as of 2026-12-22) |
| **Licence** | Apache-2.0 | ⚠️ Has an open-source repository; check its licence (as of 2026-12-22) |

## Where Supermemory fits better

- **Hosted, zero ops.** ⚠️ Supermemory is reported to run the service for you (as of 2026-12-22).
  Svod has no hosted tier: you run the engine yourself.
- **Managed extraction.** ⚠️ Supermemory is reported to extract memories from content and
  conversations for you (as of 2026-12-22). In Svod, agents usually write memories explicitly; the
  `extract_memories` tool is opt-in, needs a configured local model, and every memory it proposes
  waits for a person to approve it.
- **Connectors.** ⚠️ Supermemory is reported to offer connectors that pull in content from other
  services (as of 2026-12-22). Svod imports only from local files and folders.
- **SDKs.** ⚠️ Supermemory is reported to ship official SDKs (as of 2026-12-22). Svod's interface is
  MCP plus a local HTTP App API.

## Which one to pick

| If you want... | Pick |
|---|---|
| Memory you can open, edit and audit as files in git | Svod |
| A service someone else runs | Supermemory |
| Ready-made connectors and SDKs | Supermemory |

## Moving over

Svod has no Supermemory import format. [Moving off Supermemory](migrate-from-supermemory.md) shows
how to bring your memories over as Markdown files with the existing import.

## Sources and date

Written 2026-12-23. The Supermemory facts on this page were reported as of 2026-12-22, except the
review queue (2026-09-17), and could not be fetched when it was written. Features change; check them
before you rely on them:

- Supermemory docs and API reference (reported 2026-12-22): <https://supermemory.ai/docs>
- Supermemory repository and licence (reported 2026-12-22): <https://github.com/supermemoryai/supermemory>
- Supermemory memory-review queue (reported 2026-09-17): Svod's
  [memory review design](design-supermemory-borrow.md), which names it as a source
- Svod facts: this repository's [README](../README.md) and its [LICENSE](../LICENSE)

Corrections are welcome.
