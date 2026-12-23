# Shared memory for a coding-agent team

Use case: several coding agents and the people behind them work on one codebase and need one memory they can all trust.

## The problem

Claude Code, Codex and Cursor each keep their own private memory. Nobody can review it, and it is not shared. Agents contradict each other, overwrite each other's notes, and a wrong fact stays in place until someone happens to notice it.

## How Svod solves it

- **One vault, every agent.** The memory is a Markdown vault in git. Every agent reaches it over MCP, and a single writer serializes concurrent writes. A write against a stale `expectedRevision` comes back as a conflict, and an overwritten version stays in git history.
- **Attributable changes.** Each change is a git commit with its author. An agent bound to a person carries a `Svod-Agent` trailer.
- **Layers and roles.** Per-vault roles and the org, team and personal layers are described in [Layered memory](layered-memory.md).
- **Optional review.** Facts, policies and procedures can wait for a person to approve them; see [Reviewed memory quickstart](quickstart-reviewed-memory.md).
- **Undo.** A bad memory is a commit, so you roll it back with git.
- **No repeated dead ends.** An agent records a failed or successful attempt with the files it concerns (`remember` with `outcome` and `files`), and the next one asks `context_pack` with `file` before changing them.

## What Svod does not do

- It is self-host only. There is no hosted service.
- It has no built-in encryption at rest. Encrypt the host volume; see [Encryption at rest](security-overview.md#encryption-at-rest).

## Try it

- [Quickstart](../README.md#quickstart)
- [Connect MCP clients](connect-clients.md)
- [Layered memory](layered-memory.md)
- [Run a central instance](runbook-central-instance.md)
- [Evaluate Svod in one day](evaluate-svod.md)
- [Security questionnaire](security-questionnaire.md)
- Choosing between tools: [Choose a memory tool](choose-memory-tool.md)
