# Claude Code hooks for Svod

Two ready-made [Claude Code hook](https://docs.claude.com/en/docs/claude-code/hooks) scripts connect a
Claude Code session to a running Svod engine through the App API. They need no engine change and no
plugin; they are plain bash scripts in `dist/hooks/`.

| Script | Hook events | What it does |
|---|---|---|
| `dist/hooks/svod-session-start.sh` | `SessionStart` | Prints the confirmed rule book (`GET /api/v1/memory/rulebook`) and the vault changes since your last session (`GET /api/v1/changes`). Claude Code adds that text to the new session's context. |
| `dist/hooks/svod-capture.sh` | `Stop`, `PreCompact`, `SessionEnd` | Posts the session transcript, compacted to its user and assistant text, to `POST /api/v1/memory/capture`. |

The hooks complement the MCP connection (see [Connecting an LLM agent](../README.md#connecting-an-llm-agent)):
MCP lets the model search and write memory on demand; the hooks make sure every session starts with
the rules and ends with a record.

## What it does, and how it differs from claude-mem

Tools such as claude-mem also capture sessions from hooks and inject memory at session start. Svod's
hooks differ in where the data goes and how it becomes memory:

- **Git history.** Every capture that stores a larger transcript is a commit in your vault, with the
  author and time. The session-start
  hook reads that same history (`/changes`), so a new session sees what other agents and people changed
  since the last one, not only its own past sessions.
- **A grow-only, quarantined capture.** Transcripts land under `messy/sessions/` as one note per
  session. The engine replaces a session note only with a larger transcript, never a smaller one, and
  captured transcripts are always excluded from recall (`search`, `context_pack`). Raw transcripts
  never leak back into a prompt on their own.
- **Review before rules.** What reaches the next session is the rule book: active `policy` and
  `preference` notes that a person confirmed. Memories that agents propose start as `provisional`
  and wait in the review queue; the session-start header shows how many are waiting
  ("N awaiting review"), and you confirm them in the web viewer or with `POST /api/v1/memory/review`.

## Requirements

- `bash` (3.2 or newer, so the macOS system bash works), `curl` 7.55 or newer, and `jq` 1.6 or newer.
- A running Svod engine (`svod-engine run`) with its App API reachable from the machine running Claude Code.
- Capture needs write access to the vault; the rule book and the change feed need read access.

## Auth

- **Local engine (the default setup).** With `localAdmin` on (the default in `svod-engine init`), a
  keyless caller on loopback is the local admin. Leave `SVOD_API_KEY` unset.
- **Shared or remote engine.** Set `SVOD_API_KEY` to your personal App API key: the value behind your
  entry in the config's `users[]` list (its `keyRef`). This is **not** an MCP agent token from
  `agents[]`; those only open the MCP endpoint. The scripts pass the key to curl through a file
  descriptor, so it never shows up in the process list.

## Setup

1. Copy the two scripts somewhere stable, for example `~/.claude/hooks/`:

   ```sh
   mkdir -p ~/.claude/hooks
   cp dist/hooks/svod-session-start.sh dist/hooks/svod-capture.sh ~/.claude/hooks/
   ```

2. Register them in `~/.claude/settings.json` (or a project's `.claude/settings.json`). Replace
   `/path/to` with the folder from step 1; merge the `hooks` object into any you already have:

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

   The scripts are called through `bash`, so they do not need the executable bit.

3. Start a new Claude Code session. With the engine running, the first lines of context are the
   rule book and the latest vault changes.

## Environment variables

Set them in the shell that starts Claude Code, or in the `env` object of `settings.json`.

| Variable | Default | Meaning |
|---|---|---|
| `SVOD_API_URL` | from the discovery file, else `http://127.0.0.1:7517` | App API base URL, e.g. `https://svod.example.org:7517`. |
| `SVOD_DISCOVERY_FILE` | `~/.config/svod/engine.json` | The file a running engine writes with its `host` and `appApiPort`; used when `SVOD_API_URL` is unset. |
| `SVOD_API_KEY` | unset | Personal App API key, sent as `Authorization: Bearer …`. Unset means keyless loopback. |
| `SVOD_VAULT` | the engine's default vault | Vault id, passed as `vault=` on every call. |
| `SVOD_HOOK_DEBUG` | unset | When set, `svod-capture.sh` writes one line per capture (event, bytes, `deduped`) to stderr. |

## What the hooks do in detail

**`svod-session-start.sh`** reads the hook JSON on stdin, then:

1. `GET /api/v1/memory/rulebook` and prints `## Svod rule book (N awaiting review)` with one line per
   item: type, title, path and summary. Each note is read in full only when the model asks for it.
2. `GET /api/v1/changes?max=20`, with `since=` the head saved last time, and prints each commit: short
   id, time, agent (or author), first message line and the first five paths with their kind
   (`add`, `modify`, `delete`, `rename`, `restore`). The first session has no saved head and gets the
   newest 20 commits.
3. Saves the response `head` for the next session.

Every curl call in this script has `--max-time 3`. When the engine is down, the hook prints nothing.

**`svod-capture.sh`** reads `session_id`, `transcript_path`, `cwd` and `hook_event_name` from stdin.
jq reads the transcript JSONL file directly and builds the request body: `sessionId`, `project` (the
last folder of `cwd`), `transcript` (user and assistant text, tool calls as `[tool: name]`,
`isCompactSummary` entries dropped), and `startedAt` / `endedAt` (epoch millis from the entry
timestamps). The transcript never passes through argv. The post is bounded by `--max-time 10`.

- `PreCompact` and `SessionEnd` always post.
- `Stop` posts on the first capture of a session, then only once the transcript is at least twice the
  size last accepted. A session of many turns makes a handful of commits, not one per answer.

## State files

| File | Written by | Holds |
|---|---|---|
| `${XDG_STATE_HOME:-~/.local/state}/svod/hooks/last-head-<vault or default>` | session start | The vault head seen by the last session; the next one asks for changes since it. Delete it to see the newest 20 again. |
| `${TMPDIR:-/tmp}/svod-capture/<session_id>` | capture | The transcript size (UTF-8 bytes) last posted, written only when curl succeeded (a `deduped` answer included). |

## Verify

1. Run a short Claude Code session and end it (`/exit`).
2. Look under `messy/sessions/` in the vault: there is one note for the session, with
   `type: session` in its frontmatter. `GET /api/v1/memory/sessions` lists it as well.
3. Start a new session: the context shows the rule book header and the capture commit among the
   changes since your last session.

To debug capture, run Claude Code with `SVOD_HOOK_DEBUG=1`, or feed a hook payload by hand:

```sh
echo '{"session_id":"test","transcript_path":"/path/to/session.jsonl","cwd":"'"$PWD"'","hook_event_name":"SessionEnd"}' \
  | SVOD_HOOK_DEBUG=1 bash dist/hooks/svod-capture.sh
```

## Known limits

- **Best-effort.** Every path of both scripts exits with status 0, so a failure never blocks Claude
  Code; it also means a failure is silent. A killed terminal (no `SessionEnd`) loses at most the part
  of the session since the last doubling.
- **Malformed JSONL.** jq reads the whole transcript file; if the last line is half written, jq fails
  and that event captures nothing. The next event retries.
- **Captured transcripts never appear in recall.** They are raw material for review, not memory. To
  turn a session into memory, have an agent read it and write `provisional` memories from it, then
  confirm them in the review queue. The hooks do not run such a step themselves.
- **No Windows variant.** The scripts need bash; on Windows run Claude Code under WSL or Git Bash.
