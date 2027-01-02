# Claude Code hooks (opt-in)

Two hooks that connect Claude Code sessions to a running Svod engine. Nothing turns them on for you:
installing the Svod Claude Code plugin adds only the MCP server.

## What they do

- **Session start** (`svod-engine hook session-start`) prints the vault's active policies, preferences
  and procedures, which Claude Code adds to the session's context. The output is at most 6000 characters;
  when rules are cut or left out it says so, and the agent can load them with `context_pack`.
- **Session end** (`svod-engine hook session-end --background`, which returns at once and does the work in a
  second process) sends the newest user prompts and assistant text of the finished session to
  `extract_memories`. Tool input and tool output are not sent. A session that looks like it holds a secret is
  not sent at all. Every memory the model proposes is stored `provisional` and waits in the Memory review queue.

## Setup

1. Run your engine with `hook settings`, by its path (for example `/path/to/svod-engine hook settings`):

   ```sh
   svod-engine hook settings
   ```

   It prints the settings for both hooks, with the engine's path and `session-end --background`. Add
   `--url <mcp-url>` to write a non-default MCP endpoint into the commands. It edits nothing and prints no token.
2. Merge the output by hand into `~/.claude/settings.json`, or into a project's `.claude/settings.json`.
3. Set the agent token in the shell that starts Claude Code: `SVOD_TOKEN`, or `SVOD_AGENT_TOKEN` (the one the
   plugin uses).

If you move the engine, run `hook settings` again and replace the old path. When the output names a bare
`svod-engine` (a run on a plain JVM), put `svod-engine` on the `PATH` of that shell. Under PowerShell a quoted
path with spaces does not run as a command: keep the engine in a folder without spaces, or use Git Bash.

### Manual alternative

An existing setup with `session-end.sh` keeps working. To set it up: put `svod-engine` on the `PATH`, copy
`session-end.sh` to a folder you keep, merge [`settings.json`](settings.json) by hand and replace
`/ABSOLUTE/PATH/TO` with that folder. The snippet holds no token.

## Environment variables

| Variable | Meaning |
|---|---|
| `SVOD_TOKEN`, else `SVOD_AGENT_TOKEN` | The agent's bearer token |
| `SVOD_MCP_URL` | The engine's MCP endpoint (default `http://127.0.0.1:7518/mcp`); `--url` wins over it |
| `SVOD_HOOK_TIMEOUT_MS` | Time limit per request (default 5000 at session start, 180000 at session end) |
| `SVOD_HOOK_MAX_TRANSCRIPT_CHARS` | Set it to the engine's `memory.extractionMaxTranscriptChars` if that is not 20000 |
| `SVOD_HOOK_LOG` | The session-end log (default `~/.svod/claude-code-hook.log`) |

## The log

Each session end replaces the log with that run's messages: what was sent, left out or refused, or why it
failed. A hook that fails at run time prints one line and exits 0, so it does not stop your session.

## Check it by hand

With the engine running and the token set:

```sh
svod-engine hook session-start
```

For session end, give the command a sample hook input that points at a session file, wait for it to finish,
then read the log:

```sh
echo '{"transcript_path":"/path/to/session.jsonl"}' | svod-engine hook session-end --background
cat ~/.svod/claude-code-hook.log
```

With the manual setup, pipe the same input to `sh session-end.sh`. Then end a real Claude Code session and read
the log again, to see that the background process was not stopped together with Claude Code. That has not been
tested.

## Turn it off

Remove the two entries from your `settings.json`.

## Limits

- Only the newest turns of a long session are sent; older ones are left out.
- `session-end.sh` is for macOS and Linux. Use of `hook settings` and `--background` on Windows has not been
  tested.
- Whether the background process outlives Claude Code has not been tested.
- Session end needs a configured extraction model (`memory.extractionProvider`); without one nothing is saved.
- Session end needs a `WRITE` agent. Session start also works with a `READ_ONLY` one.
- An "active" rule does not mean a person reviewed it, unless `requireReview` was on when it was written.
