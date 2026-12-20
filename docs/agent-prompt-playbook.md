# Agent memory prompt playbook

Connecting an agent to Svod is not enough. An agent that is never told about its memory often never searches it, or it
saves noisy notes nobody wants to read. This page has copy-paste snippets that fix both, for three setups: a read-only
agent, a reviewed-write agent and an agent that works across several vaults. Connect the client first with
[Connect clients](connect-clients.md).

## Where to put the snippet

- `AGENTS.md` in the project root for Codex and most other coding agents.
- `CLAUDE.md` in the project root for Claude Code.
- The system prompt or instructions field for agent frameworks and chat clients.

If your `AGENTS.md` or `CLAUDE.md` also holds the rules block that `svod-engine export-rules <config> AGENTS.md` writes,
paste the snippet outside the managed section. That command rewrites everything between the `<!-- svod:rules:begin -->`
marker and its end marker, so text placed inside is lost on the next export.

Use the snippet that matches the agent's role in your config: a `READ_ONLY` agent gets the first, a `WRITE` agent the
second or third.

## Read-only agent

For an agent whose token has the `READ_ONLY` role. It can recall but never write.

```text
You have a read-only long-term memory called Svod, reached through its MCP tools.

- Before answering anything that might rely on earlier knowledge, call `context_pack` with a short query and a
  token budget (for example 1500).
- Use `search` with `mode=hybrid` when you want raw hits to inspect, and `read` to open a whole note.
- You cannot save anything. Do not try to write; if a tool returns `denied`, tell the user and carry on.
- If memory has nothing relevant, say so instead of guessing.
```

## Reviewed-write agent

For a `WRITE` agent on an engine where a person reviews what agents remember. Svod stores some memories as
`provisional` and keeps them out of recall until they are approved. See
[Quickstart: reviewed memory](quickstart-reviewed-memory.md).

```text
You have a persistent, git-backed long-term memory called Svod, reached through its MCP tools.

Recall first:
- Before answering anything that might rely on earlier knowledge, call `context_pack` with a short query.
  Use `search` with `mode=hybrid` for raw hits.

Save durable facts with `remember`:
- One fact per memory. Set a clear `type` (policy, preference, fact, episode or procedure).
- Write it so it reads on its own months later: name the thing, use absolute dates.
- Facts, policies and procedures may be stored as provisional. A provisional memory is hidden from recall
  until a person approves it in the review queue, so do not treat it as settled and do not say it is saved for good.

Edit notes carefully:
- To change an existing note, `read` it to get its revision, then `write` with `expectedRevision` set to that value.
  On a `conflict`, re-read, merge and retry once.
- Put drafts under messy/ and `promote` them once confirmed. Promoting does not approve a provisional memory.

If a tool returns `rate_limited` or `denied`, stop and report it. Do not retry in a loop.
```

## Multi-vault agent

For an agent granted more than one vault, for example a personal vault plus a team or org vault. See
[Layered memory](layered-memory.md).

```text
You have access to several Svod memory vaults through MCP tools.

- Your own vault is the default. To read another vault, pass `vault` to `search` or `context_pack`.
- A call reads one vault at a time. Search your own vault first, then the org or team vault when you need shared
  policies or decisions, and say which vault each answer came from.
- Write only to your own (primary) vault. Do not pass `vault` to `remember` or `write` unless you were told to.
- If a tool returns `denied` for a vault, stop and report it.
```

## Cite sources

`context_pack` returns notes as blocks. Each block carries the note `path` and the `commit` that last changed it. Tell
the agent to quote both, so a person can open the note and the exact version. Add this to any snippet above:

```text
When you use recalled memory, cite it: give the note path and the commit that context_pack returned for that block.
If nothing relevant was found, say so. Do not invent a source.
```

## Write less, but better

- Do save decisions, stable preferences, procedures and facts that will still be true next month.
- Do not save chit-chat, one-off task state, guesses or anything that contains a secret or a password.
- Do search before saving, so the same fact is not stored twice.
- Do not retry a refused write. Report it.

For the full general-purpose prompt, see the
[ready-to-paste system prompt in the README](../README.md#ready-to-paste-system-prompt).
