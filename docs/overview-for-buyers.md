# Svod in 5 minutes

A one-page overview for anyone evaluating Svod, with a map to the page that answers your next question.

## What Svod is

Svod is a local, headless knowledge base that gives one or many AI agents a shared, durable memory. The store
of record is plain Markdown in a git repo, so there is no lock-in, and every write is an attributed git commit
you can diff, blame and roll back. Agents connect over MCP, UIs use a local App API, and search is hybrid
(keyword plus semantic when an embedder is configured). Svod is Apache-2.0 licensed and self-host only: there
is no hosted product yet.

## Who it is for

- Teams that need an audit trail of what their agents remembered, and when.
- Teams that want a person to review what agents remember before it becomes memory (`requireReview`).
- Several agents or people sharing one vault, with stale writes rejected rather than silently overwritten.
- Anyone who wants memory they can read, edit and take with them, because it is just Markdown in git.

## When Svod is not the right pick

If you want a fully hosted service with zero ops, Svod is not it: it is self-host only for now. See
[When Svod is not the right pick](choose-memory-tool.md#when-svod-is-not-the-right-pick) for the full list.

## Which page do I read?

| If you are... | Read |
|---|---|
| Not sure which memory tool fits | [Which agent memory tool fits you?](choose-memory-tool.md) |
| Choosing between Markdown + MCP memory tools | [Svod vs Basic Memory](compare-basic-memory.md) |
| Comparing Markdown memory servers | [Svod vs mnemonic and memory-mcp](compare-git-first-servers.md) |
| Looking at small git/Markdown memory projects | [Svod vs saga, memgit, DiffMem, zircote/mnemonic, Krimto and OpenContext](compare-small-git-memory.md) |
| Wanting git-audited shared memory, one commit per change | [Svod vs Medha](compare-medha.md) |
| Wanting git-first memory where writes are reviewable commits | [Svod vs Hypermnesic](compare-hypermnesic.md) |
| Choosing between a notes app and an agent memory | [Svod vs Tolaria](compare-tolaria.md) |
| Wanting correctable, git-versioned Markdown memory | [Svod vs Palinode](compare-palinode.md) |
| Sharing one vault between several agents or people | [Svod vs Engram](compare-engram.md) |
| Weighing git-backed agent memory | [Svod vs Letta Context Repositories](compare-letta.md) |
| Wanting LLM-extracted facts vs memory you can read | [Svod vs Hindsight](compare-hindsight.md) |
| Picking memory for coding agents | [Svod vs agentmemory](compare-agentmemory.md) |
| Wanting a person to approve what agents remember | [Svod vs Memmo and agent-memory-mcp](compare-reviewed-memory.md) |
| Comparing procedural memory with human approval | [Svod vs Zep](compare-zep.md) |
| Buying on governance (access policies, audit receipts) | [Svod vs Statewave](compare-statewave.md) |
| Comparing with a hosted memory store | [Svod vs Mem0](compare-mem0.md) |
| Comparing with Supermemory, a hosted memory store | [Svod vs Supermemory](compare-supermemory.md) |
| Moving from Basic Memory | [Moving from Basic Memory](migrate-from-basic-memory.md) |
| Moving from a Markdown memory server | [Moving from a Markdown memory server](migrate-from-markdown-memory.md) |
| Moving from Mem0 | [Moving from Mem0](migrate-from-mem0.md) |
| Moving off Supermemory | [Moving off Supermemory](migrate-from-supermemory.md) |
| Moving from ChatGPT or Claude.ai memory | [Moving from ChatGPT or Claude.ai memory](migrate-from-chatgpt-claude-memory.md) |
| Moving from Claude Code memory | [Moving from Claude Code memory](migrate-from-claude-code-memory.md) |
| Moving off Letta | [Moving from Letta](migrate-from-letta.md) |
| Moving off Zep | [Moving from Zep](migrate-from-zep.md) |
| Moving from Hindsight, agentmemory, Statewave or a custom store | [Moving from Hindsight, agentmemory, Statewave or a custom store (JSONL import)](migrate-from-jsonl.md) |
| Worried about lock-in or planning an exit | [Leaving Svod](exit-guide.md) |

## Evaluate it

1. Try it locally: follow the [README quickstart](../README.md#quickstart) and [connect your client](connect-clients.md).
2. Try human review: [Quickstart: reviewed memory](quickstart-reviewed-memory.md).
3. Fix first-hour problems with the [troubleshooting guide](troubleshooting.md).
4. Do the security review: [security overview](security-overview.md) and [security questionnaire](security-questionnaire.md).
5. Estimate running costs: [cost of ownership](cost-of-ownership.md).
6. Read the short answers in the [FAQ](faq.md).
