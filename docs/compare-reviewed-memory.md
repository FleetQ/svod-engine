# Svod vs human-reviewed agent memory (Memmo, agent-memory-mcp)

Some agent memory tools let a person approve what an agent wants to remember before it counts.
Svod does this too. This page compares Svod with two other tools built around that idea: ⚠️ Memmo,
reported to be a hosted service (as of 2026-11-28), and ⚠️ agent-memory-mcp, reported to be an MCP
server published on GitHub by ipiton (as of 2026-12-01; its licence is not checked). It aims to be fair.
Facts about Svod come from this repository. The facts about Memmo come from research notes of
2026-11-28, and the facts about agent-memory-mcp from research notes of 2026-12-01 and 2026-12-06.
None of them were confirmed against the vendors' own pages yet (see
[Sources and date](#sources-and-date)), so each one is marked ⚠️ together with the date it was
reported.

## What they share

- **A person approves memories before they count.** In Svod, an agent configured with
  `requireReview` has its facts and policies wait in the Memory review queue until a person approves
  them. ⚠️ Memmo (as of 2026-11-28) and agent-memory-mcp (as of 2026-12-01) are reported to hold
  agent-written memories for review too.
- **MCP access.** Svod's agent interface is MCP. ⚠️ agent-memory-mcp is an MCP server (as of
  2026-12-01); Memmo is reported to offer MCP access (as of 2026-11-28).
- **Proposing memories from work output.** Svod's opt-in `extract_memories` tool proposes memories
  from a transcript or a GitHub pull request (`github-pr` format), and each proposal waits for
  review. ⚠️ Memmo is reported to propose memories from sessions and merged PRs (as of 2026-11-28).

## Where Svod differs

| | Svod | Memmo | agent-memory-mcp |
|---|---|---|---|
| **Review granularity** | Chosen per agent: `requireReview` on each agent in the config (`SvodConfig.AgentSettings`), falling back to the engine-wide `memory.requireReview` (off by default) | ⚠️ A review step for proposed memories (as of 2026-11-28); per-agent settings not checked | ⚠️ A review queue (as of 2026-12-01); per-agent settings not checked |
| **History** | Every change is a git commit whose author is the agent (or the person bound to it, with a `Svod-Agent` trailer) | ⚠️ Not checked (as of 2026-11-28) | ⚠️ Not checked (as of 2026-12-01) |
| **Audit** | Every MCP action, including denials and conflicts, goes to a hash-chained, append-only audit log (`mcp/AuditLog.kt`) | ⚠️ Not checked (as of 2026-11-28) | ⚠️ Not checked (as of 2026-12-01) |
| **Proposals from PRs** | `extract_memories` with the `github-pr` format; every proposal waits for a person | ⚠️ Proposes memories from sessions and merged PRs (as of 2026-11-28) | ⚠️ Not checked (as of 2026-12-01) |
| **Hosting and limits** | Self-hosted; no plan-based caps on retrieval | ⚠️ Hosted; paid plans reported at $0 / $29.99 / $99.99 a month (as of 2026-11-28) | ⚠️ Free, self-run (as of 2026-12-01) |
| **Agent interface** | 24 MCP tools, plus the local App API (contract 0.43.0) | ⚠️ MCP access reported (as of 2026-11-28) | ⚠️ An MCP server; v0.19.1 released 2026-11-24 (as of 2026-12-01); ⚠️ includes a `drift_scan` tool (as of 2026-12-06) |
| **Install paths** | Claude Code plugin marketplace (`/plugin marketplace add FleetQ/svod-engine`, then `/plugin install svod@svod`), a `server.json` manifest for the official MCP Registry, a Gemini CLI extension, and release binaries; no Homebrew formula | ⚠️ Hosted; nothing to install (as of 2026-11-28) | ⚠️ Claude Code plugin marketplace, Homebrew tap and an MCP Registry `server.json` reported (as of 2026-12-06) |
| **Store of record** | Markdown files in a git repository, readable in any editor | ⚠️ Hosted store; format not checked (as of 2026-11-28) | ⚠️ Not checked (as of 2026-12-01) |
| **Licence** | Apache-2.0 | ⚠️ Not checked (as of 2026-11-28) | ⚠️ Not checked (as of 2026-12-01) |

What this means in practice: if review is one part of what you need, and you also want "which agent
wrote this, when, and who approved it?" answered by git history and an audit log you can verify,
Svod covers that on your own machine.

## Where the others fit better

- **Zero ops.** ⚠️ Memmo is a hosted service (as of 2026-11-28), so there is nothing to install or
  run. Svod has no hosted tier; you run the engine yourself.
- **A lighter setup.** ⚠️ agent-memory-mcp is a single MCP server focused on memory with a review
  queue (as of 2026-12-01). If you only want that, it is less to learn than Svod's vault, git
  history, roles and App API.
- **Built around PR workflows.** ⚠️ Memmo is reported to turn merged PRs into memory proposals as
  part of its service (as of 2026-11-28). In Svod you call `extract_memories` yourself, and it needs
  a configured local model.
- **Homebrew install and drift checks.** ⚠️ agent-memory-mcp is reported to install through a
  Homebrew tap and to offer a `drift_scan` tool (as of 2026-12-06). Svod has no Homebrew formula and
  no drift-scan MCP tool; the closest it has is the `svod-engine lint` command, which flags stale,
  expired and contradicting notes and broken links.

## Sources and date

Written 2026-12-03, updated 2026-12-07. Every Memmo and agent-memory-mcp fact on this page (review
steps, MCP access, PR proposals, hosting, prices, release version and date, install paths, the
`drift_scan` tool) comes from research notes and was not confirmed against the vendors' own pages
when this page was written or updated, so each one is marked ⚠️.
Prices, versions and features change; check them on the vendors' pages before you rely on them:

- Memmo: the vendor's own site and pricing page (reported 2026-11-28; the site address is not
  confirmed here, so it is not linked)
- agent-memory-mcp (reported 2026-12-01 and 2026-12-06): <https://github.com/ipiton/agent-memory-mcp> (see its
  releases and `LICENSE` file)
- Svod facts: this repository's [README](../README.md) feature tour and its [LICENSE](../LICENSE);
  Svod's install paths: the README section
  [Find Svod in MCP directories](../README.md#find-svod-in-mcp-directories)

Corrections are welcome.
