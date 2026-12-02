# Claude Code hooks for Svod

Two ready-made [Claude Code hook](https://docs.claude.com/en/docs/claude-code/hooks) scripts ship in
[`dist/hooks/`](../dist/hooks/). They talk to the engine's App API only and need no engine change.

| Script | Hook events | What it does |
|---|---|---|
| `svod-session-start.sh` | `SessionStart` | Prints the active rule book (`GET /api/v1/memory/rulebook`) and the vault changes since the previous session (`GET /api/v1/changes`). Claude Code adds that output to the session as context. |
| `svod-capture.sh` | `Stop`, `PreCompact`, `SessionEnd` | Posts the compacted session transcript to `POST /api/v1/memory/capture`. |

The MCP endpoint (see [Connecting an LLM agent](../README.md#connecting-an-llm-agent)) stays the way
the model reads and writes memory; the hooks only add the start-of-session briefing and the capture.

## What it does, and how it differs from claude-mem

claude-mem-style tools record every session and feed a summary of it back into the next one. Svod
works differently:

- **Git history.** Every write to the vault is a git commit with its author or agent. The
  SessionStart hook reads that history (`GET /api/v1/changes?since=<saved head>`), so a new session
  learns what changed in the vault since the last one, whoever changed it: you in the web viewer,
  another agent, a teammate on a shared engine.
- **A grow-only, quarantined capture.** Captured transcripts go to `messy/sessions/` with
  `type: session`. They are excluded from recall (search and `context_pack`) unconditionally. The
  engine looks up the note for a `sessionId` and rewrites it only when the transcript grew, so a late or
  repeated delivery never shrinks it.
- **The review queue feeds the rule book.** Nothing from a capture reaches the model by itself.
  Policies and preferences become part of the rule book only once they are active, that is after
  review (the review queue in the web viewer or `GET /api/v1/memory/review`). The SessionStart output
  shows how many items are awaiting review.

## Requirements

- `bash`, `curl` and `jq` on the `PATH`. Without `curl` or `jq` the scripts do nothing.
- A running Svod engine reachable from the machine running Claude Code.

## Auth

- **Local engine (the default setup).** With `localAdmin` on, a keyless request from loopback is
  accepted, so no key is needed: leave `SVOD_API_KEY` unset.
- **Otherwise** (a shared engine, or `localAdmin` off) set `SVOD_API_KEY` to your personal App API
  key: the key behind your `users[].keyRef` entry in the engine config. It is sent as
  `Authorization: Bearer <key>`. This is **not** an MCP agent token from the `agents` list; those
  only work on the MCP endpoint.

The rule book and the change feed need read access to the vault; the capture needs write access.

## Setup

1. Copy the two scripts somewhere stable, for example `~/.claude/hooks/`:

   ```sh
   mkdir -p ~/.claude/hooks
   cp dist/hooks/svod-session-start.sh dist/hooks/svod-capture.sh ~/.claude/hooks/
   ```

2. Register them in `~/.claude/settings.json` (or a project's `.claude/settings.json`). Replace
   `/path/to` with the folder from step 1, for example `/Users/you/.claude/hooks`. The scripts are
   called through `bash`, so they do not need to be executable.

   ```json
   {
     "hooks": {
       "SessionStart": [
         { "hooks": [ { "type": "command", "command": "bash /path/to/svod-session-start.sh" } ] }
       ],
       "Stop": [
         { "hooks": [ { "type": "command", "command": "bash /path/to/svod-capture.sh" } ] }
       ],
       "PreCompact": [
         { "hooks": [ { "type": "command", "command": "bash /path/to/svod-capture.sh" } ] }
       ],
       "SessionEnd": [
         { "hooks": [ { "type": "command", "command": "bash /path/to/svod-capture.sh" } ] }
       ]
     }
   }
   ```

   If the file already has a `hooks` object, merge these entries into it.

3. Start a new Claude Code session. Its first context should begin with `## Svod rule book`.

## Environment variables

Set them in the shell that starts Claude Code, or in the `env` object of `settings.json`.

| Variable | Default | Meaning |
|---|---|---|
| `SVOD_API_URL` | from the discovery file, else `http://127.0.0.1:7517` | App API base URL; set it to your shared engine's HTTPS App API URL when you use one. |
| `SVOD_DISCOVERY_FILE` | `~/.config/svod/engine.json` | The discovery file the engine writes on start; its `host` and `appApiPort` are used when `SVOD_API_URL` is unset. |
| `SVOD_API_KEY` | unset | Personal App API key (see [Auth](#auth)). Passed to curl through a config pipe, not on the command line. |
| `SVOD_VAULT` | unset (default vault) | Vault name on a multi-vault engine, sent as `vault=`. |

## State files

- `${XDG_STATE_HOME:-~/.local/state}/svod/hooks/last-head-<vault or default>`: the `head` of the
  last change feed shown. The next SessionStart passes it as `since` and shows at most the 20 newest
  commits after it; when more landed in between, the older ones are not shown (the web viewer's
  history or `GET /api/v1/changes` has them). Without it (first run), or when the engine does not
  know that head (another engine, rewritten history), the hook shows the 20 latest commits. Delete it
  to see those again. The file is kept per vault name, not per engine URL.
- `${TMPDIR:-/tmp}/svod-capture/<session_id>`: the transcript size in bytes the engine last accepted
  for that session. `Stop` posts only on the first capture or once the transcript doubled;
  `PreCompact` and `SessionEnd` always post. It is written only when the request succeeds, so a
  failed post is retried on the next event.

## Verify

- Run `bash /path/to/svod-session-start.sh </dev/null` in a terminal: it prints the rule book, or
  nothing when the engine is not reachable.
- After a session (or a `/compact`), look under `messy/sessions/` in the vault, or call
  `GET /api/v1/memory/sessions`: the session id is in the note's frontmatter.

## Known limits

- **Best-effort.** Every path in both scripts ends with `exit 0`. An engine that is down, a timeout
  (3 s per request for SessionStart, which makes up to three requests; 10 s for capture) or a bad key just means no context or no capture; nothing
  is reported in the session.
- **A malformed last JSONL line.** jq parses the whole transcript file; if Claude Code is still
  writing the last line, jq fails and that event captures nothing. The next event retries.
- **Captured transcripts never appear in recall.** They are quarantined by design. Turn what matters
  into memories (`remember`, or a distiller) and review them; only active policies and preferences
  show up in the rule book.
- **Rarely two notes for one session.** The note path carries `endedAt`, so two *first* captures of
  the same session with different `endedAt` values that race each other (for example `Stop` and
  `PreCompact`) can create two notes. Later captures rewrite one of them.
- A crash or a killed terminal (no `SessionEnd`) loses at most the part of the transcript since the
  last doubling or compaction.
- The scripts need `bash`; there is no Windows PowerShell variant.
