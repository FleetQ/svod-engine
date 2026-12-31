# Svod vs agentmemory

agentmemory, by rohitg00, is memory for coding agents. ⚠️ It is reported (as of 2026-12-04) to be
open source and to capture what a coding agent does through agent hooks, so the agent does not have
to call a write tool. Svod takes a different path: memory is a git repository of Markdown that
people and agents both read and edit, and agents write to it through MCP tools. If your team is
choosing memory for coding agents such as Claude Code, Codex or Cursor, this page sets out what the
two have in common, where Svod differs, and where agentmemory is ahead. It aims to be fair: facts
about Svod come from this repository. The facts about agentmemory come from research notes dated
2026-12-04 and were not yet confirmed against its public pages (see
[Sources and date](#sources-and-date)), so every one of them is marked ⚠️ together with that date.

## What both share

- **Open source.** Svod is Apache-2.0. ⚠️ agentmemory is reported as Apache-2.0 (as of 2026-12-04,
  not confirmed against its `LICENSE` file).
- **MCP access.** Svod's agent interface is MCP. ⚠️ agentmemory is reported to be reachable over
  MCP (as of 2026-12-04).
- **Claude Code use.** Svod ships a ready-to-paste `claude mcp add` setup and imports Claude Code
  auto-memory folders. ⚠️ agentmemory is reported to offer a Claude Code plugin (as of 2026-12-04).
- **Long-lived coding-agent memory.** Svod keeps memory that outlives a single session. ⚠️
  agentmemory is reported to be built for the same (as of 2026-12-04).

## Where Svod differs

| | Svod | agentmemory |
|---|---|---|
| **Store of record** | A folder of ordinary `.md` files with frontmatter, in a git repository, readable and editable in any editor | ⚠️ Not checked (as of 2026-12-04); see its docs for the storage backend |
| **Provenance** | Every change is a git commit whose author is the specific agent (or the person bound to it); `blame`, `history` and `recent_changes` show who changed what and when | ⚠️ Not documented as per-change authorship (as of 2026-12-04) |
| **Review** | With `requireReview`, an agent's facts, policies and procedures are stored provisional and wait in the Memory review queue until a person approves them | ⚠️ Captured memory is not reported to wait for human approval (as of 2026-12-04) |
| **Access control** | Per-agent bearer tokens, a WRITE or READ_ONLY role per agent, and an optional `tools` allowlist | ⚠️ Not checked (as of 2026-12-04) |
| **Audit** | An append-only, hash-chained audit log of MCP actions, checked read-only by `svod-engine audit-verify` | ⚠️ Not documented as a tamper-evident audit log (as of 2026-12-04) |
| **Restore** | Every change is a git commit: read any earlier version with `get_revision`, compare with `diff`; leaving is a `git clone` | ⚠️ Not checked (as of 2026-12-04) |
| **Agent interface** | 24 MCP tools, usable from any MCP-capable agent | ⚠️ Hooks and plugins for coding agents, plus MCP (as of 2026-12-04) |

What this means in practice: if you want coding-agent memory a person can open, review, correct and
diff, with "which agent wrote this, when, and what did it say before?" answered by git, Svod does
that locally with no extra service.

## Where agentmemory is ahead

- ⚠️ **Automatic capture.** agentmemory is reported to record memory through agent hooks, with no
  explicit write call from the agent (as of 2026-12-04). In Svod, capture is opt-in: you add the Claude
  Code hooks yourself, they need a configured local model, and what they capture waits for approval.
- ⚠️ **More install channels.** agentmemory is reported to ship plugins for Claude Code, Codex,
  Cursor and Copilot CLI (as of 2026-12-04). Svod connects through each agent's own MCP configuration.
- ⚠️ **A larger community.** The agentmemory repository was reported at about 30.8k GitHub stars
  (as of 2026-12-04, not confirmed).

## What Svod offers: opt-in Claude Code hooks

- **Two hooks you add yourself.** `svod-engine hook session-start` prints the vault's active policies,
  preferences and procedures into a new session. `svod-engine hook session-end` sends the newest part of the
  finished session to `extract_memories`, so what it captures is stored provisional and will wait for
  approval. Both are opt-in; see the [setup example](../examples/claude-code-hooks/README.md).
- **Extract memories from a Claude Code session.** `extract_memories` with `format: "claude-code"`
  takes the contents of a Claude Code session JSONL file and keeps only the user prompts and the
  assistant text; tool calls, tool results and thinking are dropped. It needs a configured local
  model, and every candidate memory is stored provisional until a person approves it in the Memory
  review queue.
- **Catch up at session start.** The `recall` MCP prompt tells the agent to call `recent_changes` to
  see what changed since its last session, then `context_pack` to load the active policies and
  preferences. Both are read tools, so READ_ONLY agents get it too; it is offered only to an agent
  that can reach both, so one with a narrow `tools` allowlist is never told to call a tool it cannot use.
- **Connect Claude Code.** The [README](../README.md) has a ready-to-paste `claude mcp add` command
  that points Claude Code at Svod's MCP endpoint with the agent's bearer token.

Moving over? See [Moving from Hindsight, agentmemory, Statewave or a custom store (JSONL import)](migrate-from-jsonl.md).

## Sources and date

Written 2026-12-05. Every agentmemory fact on this page (hook-based capture, MCP access, the Claude
Code, Codex, Cursor and Copilot CLI plugins, licence and star count) comes from research notes
dated 2026-12-04 and was not confirmed against the primary sources below when this page was
written, so each one is marked ⚠️. Features and numbers change, so confirm them on agentmemory's own
pages before you rely on them:

- agentmemory repository and licence: <https://github.com/rohitg00/agentmemory> (see its `LICENSE` file)
- Svod facts: this repository's [README](../README.md) and its [LICENSE](../LICENSE)

Corrections are welcome.
