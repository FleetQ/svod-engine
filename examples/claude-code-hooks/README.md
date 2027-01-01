# Claude Code hooks (opt-in)

Two hooks that connect Claude Code sessions to a running Svod engine. Nothing turns them on for you:
installing the Svod Claude Code plugin adds only the MCP server.

## What they do

- **Session start** (`svod-engine hook session-start`) prints the vault's active policies, preferences
  and procedures, which Claude Code adds to the session's context. The output is at most 6000 characters;
  when rules are cut or left out it says so, and the agent can load them with `context_pack`.
- **Session end** (`session-end.sh`, which runs `svod-engine hook session-end` in the background) sends the
  newest user prompts and assistant text of the finished session to `extract_memories`. Tool input and tool
  output are not sent. A session that looks like it holds a secret is not sent at all. Every memory the model
  proposes is stored `provisional` and waits in the Memory review queue.

## Setup

1. Put `svod-engine` on the `PATH` of the shell that starts Claude Code.
2. Set the agent token in that shell: `SVOD_TOKEN`, or `SVOD_AGENT_TOKEN` (the one the plugin uses).
3. Copy `session-end.sh` to a folder you keep.
4. Merge [`settings.json`](settings.json) by hand into `~/.claude/settings.json`, or into a project's
   `.claude/settings.json`, and replace `/ABSOLUTE/PATH/TO` with that folder. The snippet holds no token.

## Environment variables

| Variable | Meaning |
|---|---|
| `SVOD_TOKEN`, else `SVOD_AGENT_TOKEN` | The agent's bearer token |
| `SVOD_MCP_URL` | The engine's MCP endpoint (default `http://127.0.0.1:7518/mcp`); `--url` wins over it |
| `SVOD_HOOK_TIMEOUT_MS` | Time limit per request (default 5000 at session start, 180000 at session end) |
| `SVOD_HOOK_MAX_TRANSCRIPT_CHARS` | Set it to the engine's `memory.extractionMaxTranscriptChars` if that is not 20000 |
| `SVOD_HOOK_LOG` | The session-end log (default `~/.svod/claude-code-hook.log`) |
| `SVOD_HOOK_EXCLUDE_PATHS` | Absolute folders, separated by `:` on macOS and Linux and `;` on Windows; a session in one of them or inside one is not sent |

## Keep folders out of capture

Set this in the shell that starts Claude Code:

```sh
export SVOD_HOOK_EXCLUDE_PATHS="$HOME/work/client-a:$HOME/private"
```

`session-end` then sends nothing when the session's working folder, or the working folder of any record in the
session file, is one of these folders or inside one. `~` is not expanded inside the value; write `$HOME` as
above, or the full path. It also sends nothing when it cannot decide: an entry is not an absolute path (an empty
one included), the session's folder is unknown or a folder cannot be resolved. The log says why. An entry that
names no existing folder does not stop the session from being sent; the log then says to check the spelling and the
separator. Session start is not affected.

## The log

Each session end replaces the log with that run's messages: what was sent, left out or refused, or why it
failed. A hook that fails at run time prints one line and exits 0, so it does not stop your session.

## Check it by hand

With the engine running and the token set:

```sh
svod-engine hook session-start
```

For session end, give the script a sample hook input that points at a session file, then read the log:

```sh
echo '{"transcript_path":"/path/to/session.jsonl","cwd":"/path/to/project"}' | sh session-end.sh
cat ~/.svod/claude-code-hook.log
```

Then end a real Claude Code session and read the log again, to see that the background job was not stopped
together with Claude Code.

## Turn it off

Remove the two entries from your `settings.json`.

## Limits

- Only the newest turns of a long session are sent; older ones are left out.
- `SVOD_HOOK_EXCLUDE_PATHS` filters by the session's working folder, not by which files the session read. A
  session started elsewhere that reads an excluded folder is still sent. Spell folders as they are on disk: names
  are compared case-sensitively.
- `session-end.sh` is for macOS and Linux.
- Session end needs a configured extraction model (`memory.extractionProvider`); without one nothing is saved.
- Session end needs a `WRITE` agent. Session start also works with a `READ_ONLY` one.
- An "active" rule does not mean a person reviewed it, unless `requireReview` was on when it was written.
