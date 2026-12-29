# Which agent memory tool fits you?

This page is the entry point to Svod's comparison pages. Find the situation closest to yours,
follow the link, and use the [README comparison table](../README.md#how-it-compares) for the
side-by-side view.

## Find your situation

### You want hosted memory with zero ops

Svod is self-host only; there is no hosted Svod product yet. If you do not want to run a
service yourself, a managed store such as Mem0's hosted platform is less setup. See
[Where Mem0 is ahead](compare-mem0.md#where-mem0-is-ahead) for what a hosted store gives you.

### You self-host and need an audit trail

Svod stores memory as Markdown in a git repository: every change is a commit, the commit author
records which agent (or which person behind it) made it, and every MCP action, including denials
and conflicts, lands in an append-only audit log. See
[Svod vs Letta Context Repositories](compare-letta.md) for git-backed memory, and
[ADR-0001](adr/0001-integrity-core.md) for the single-writer, atomic, git-backed core. For a
governance-led evaluation (access policies, audit receipts, tenant isolation), see
[Svod vs Statewave](compare-statewave.md). For an agent memory reported to keep Markdown in git
with diff, blame and rollback tools, see [Svod vs Palinode](compare-palinode.md). For an MCP server
that is reported to commit every memory change to git, see [Svod vs Medha](compare-medha.md). For a tool reported
to keep Markdown as the truth, make writes git commits, and use AGPL and OpenAI embeddings, see
[Svod vs Hypermnesic](compare-hypermnesic.md). To choose among Markdown memory servers, see
[Svod vs mnemonic and memory-mcp](compare-git-first-servers.md). For small git and Markdown memory
projects, see [Svod vs saga, memgit, DiffMem, zircote/mnemonic, Krimto and OpenContext](compare-small-git-memory.md).
For a notes app over Markdown and git that agents can also use, see [Svod vs Tolaria](compare-tolaria.md).
Moving over from Letta? See
[Moving from Letta](migrate-from-letta.md).

### You want Markdown you can read and edit

Svod notes are plain Markdown files you can open in any editor. See
[Svod vs Basic Memory](compare-basic-memory.md) for two Markdown + MCP tools side by side, and
[Svod vs Hindsight](compare-hindsight.md) for LLM-extracted facts versus memory you can read.
A Basic Memory project imports directly with `svod-engine import-basic-memory`; see
[Moving from Basic Memory](migrate-from-basic-memory.md). Notes from other Markdown memory servers
import with plain `svod-engine import`; see
[Moving from a Markdown memory server](migrate-from-markdown-memory.md).

### You are moving off a hosted store (Mem0, Supermemory)

Svod imports a Mem0 JSON export into a vault, one note per memory, through the local App API.
Run `svod-engine import-mem0` with the engine stopped, or call the App API while it runs; add
`--review` to approve the imported memories before agents use them. See
[Importing an existing Mem0 export](compare-mem0.md#importing-an-existing-mem0-export), or the
full walkthrough in [Moving from Mem0](migrate-from-mem0.md).
Svod has no Supermemory import format; [Moving off Supermemory](migrate-from-supermemory.md)
shows how to bring those memories over as Markdown files with the existing import. For a
side-by-side, see [Svod vs Supermemory](compare-supermemory.md).
Saved ChatGPT or Claude.ai memories import with `svod-engine import-chat-memory`; see
[Moving from ChatGPT or Claude.ai memory](migrate-from-chatgpt-claude-memory.md).
Memories from Hindsight, agentmemory, Statewave or a custom store import as JSON Lines with
`svod-engine import-jsonl`; see [Moving from any JSON-exporting store](migrate-from-jsonl.md).

### Your team reviews what agents remember

Memory review is chosen per agent (`requireReview`): an agent that opts in has its facts and
policies wait in the Memory review queue until a person approves them. Agents can be bound to the
person behind them, and vault grants carry roles. See
[ADR-0018](adr/0018-memory-fact-classification.md) for typed memory and review, and
[ADR-0020](adr/0020-team-sharing-users-and-roles.md) for users and roles. For other tools built
around human review, see [Svod vs Memmo and agent-memory-mcp](compare-reviewed-memory.md). If you
want procedures (how-to memory) that a person approves, see [Svod vs Zep](compare-zep.md). Moving over from Zep? See
[Moving from Zep](migrate-from-zep.md). For
coding-agent memory, where automatic capture through hooks is weighed against reviewed writes, see
[Svod vs agentmemory](compare-agentmemory.md).

### Several agents or people share one memory

Each agent gets its own bearer token in one vault, and the git commit author records who wrote each
change. Roles and per-vault grants come from
[ADR-0020](adr/0020-team-sharing-users-and-roles.md), and `requireReview` holds an agent's fact,
policy and procedure memories for a person to approve. See [Svod vs Engram](compare-engram.md).

## Git-first memory servers

These servers, like Svod, keep agent memory as Markdown in git. Competitor cells are only what was
reported, marked ⚠️, and everything else says "not verified".

| | Svod | mnemonic | Hypermnesic | memory-mcp |
|---|---|---|---|---|
| Review queue | per-agent `requireReview` holds fact, policy and procedure memories in the Memory review queue ([ADR-0018](adr/0018-memory-fact-classification.md)) | not verified | not verified | not verified |
| Rollback | `git revert`, or `svod-engine undo-agent` to revert one agent's changes | not verified | ⚠️ reported (as of 2026-12-13): revert | not verified |
| Audit chain | append-only audit log with a hash chain, checked by `svod-engine audit-verify` | not verified | not verified | not verified |
| Access control | agents bound to people, with reader, writer or maintainer roles per vault ([ADR-0020](adr/0020-team-sharing-users-and-roles.md)) | not verified | ⚠️ reported (as of 2026-12-13): OAuth | not verified |

Unverified claims: the competitor facts come from Svod research notes of 2026-12-13. They were not
checked against the projects' code or docs and may be out of date.

- mnemonic: ⚠️ reported (as of 2026-12-13) as an active git and Markdown project with about 895 commits.
- memory-mcp: ⚠️ reported (as of 2026-12-13) as written in Rust with hybrid search. It is not
  agent-memory-mcp, which is covered in [Svod vs Memmo and agent-memory-mcp](compare-reviewed-memory.md).

For a side-by-side of Svod with mnemonic and memory-mcp, see
[Svod vs mnemonic and memory-mcp](compare-git-first-servers.md).

## When Svod is not the right pick

- **You want a fully hosted SaaS with zero ops.** There is no hosted Svod product; Mem0, Letta
  and Basic Memory all offer hosted tiers today, and a hosted Hindsight cloud is reported (see
  each comparison page).
- **You want memories extracted from conversations automatically.** Mem0 and Hindsight do this
  by default. Svod's extraction is opt-in, needs a local model, and waits for a person to approve.
- **You want memory captured automatically by coding-agent hooks, with nothing to set up or
  approve.** Svod's Claude Code hooks are opt-in, need a local model, and every captured memory
  waits for a person to approve it. agentmemory is reported to capture memory through hooks with no
  explicit write (see [Svod vs agentmemory](compare-agentmemory.md)).
- **You want an agent framework, not a memory store.** Letta's agents manage their own memory as
  part of how they run; Svod leaves the agent loop to you.
- **You only need vector similarity over documents.** If nobody will read or edit the memory, a
  vector database with a RAG setup is simpler.
- **You are deep in a framework's built-in memory SDK** and need neither an audit trail nor
  history.

## All comparison pages

- [Svod vs agentmemory](compare-agentmemory.md)
- [Svod vs Basic Memory](compare-basic-memory.md)
- [Svod vs Engram](compare-engram.md)
- [Svod vs Hindsight](compare-hindsight.md)
- [Svod vs Hypermnesic](compare-hypermnesic.md)
- [Svod vs Letta Context Repositories](compare-letta.md)
- [Svod vs Medha](compare-medha.md)
- [Svod vs Mem0](compare-mem0.md)
- [Svod vs Memmo and agent-memory-mcp](compare-reviewed-memory.md)
- [Svod vs mnemonic and memory-mcp](compare-git-first-servers.md)
- [Svod vs Palinode](compare-palinode.md)
- [Svod vs saga, memgit, DiffMem, zircote/mnemonic, Krimto and OpenContext](compare-small-git-memory.md)
- [Svod vs Statewave](compare-statewave.md)
- [Svod vs Supermemory](compare-supermemory.md)
- [Svod vs Tolaria](compare-tolaria.md)
- [Svod vs Zep](compare-zep.md)
- [Moving off Supermemory](migrate-from-supermemory.md)
- [Moving from Basic Memory](migrate-from-basic-memory.md)
- [Moving from a Markdown memory server](migrate-from-markdown-memory.md)
- [Moving from Letta](migrate-from-letta.md)
- [Moving from Mem0](migrate-from-mem0.md)
- [Moving from Zep](migrate-from-zep.md)
- [Moving from ChatGPT or Claude.ai memory](migrate-from-chatgpt-claude-memory.md)
- [Moving from any JSON-exporting store](migrate-from-jsonl.md)
- [README comparison table](../README.md#how-it-compares)
