# Claude Code hooks (opt-in)

Two hooks that connect Claude Code sessions to a running Svod engine. Nothing is enabled until you add them
to your settings; installing the Svod Claude Code plugin does not add them.

## What each hook does

- **SessionStart** runs `svod-engine hook session-start`. It prints the vault's active policies, preferences and
  procedures, which Claude Code adds to the context. The output is at most 6000 characters; when rules are cut or
  left out it says so and points to `context_pack`. A vault without rules prints nothing.
- **SessionEnd** runs [`session-end.sh`](session-end.sh), which starts `svod-engine hook session-end` in the
  background and returns at once. The command reads the session file, keeps only user prompts and assistant text,
  and sends the newest part to `extract_memories`. Every resulting memory is **provisional** and waits in the
  Memory review queue until a person approves it.

Before anything is sent, the session text is checked for secrets, whether or not the engine has
`secretScanning` on. On a finding nothing is sent and only the rule names are reported.

## Setup

1. Start the engine, and make `svod-engine` available on the `PATH` that Claude Code sees.
2. Set the agent token in the environment Claude Code starts from: `export SVOD_AGENT_TOKEN=<agent token>`
   (or `SVOD_TOKEN`). Do not put the token in a settings file.
3. For SessionEnd, configure an extraction model on the engine (`memory.extractionProvider`, see the
   [main README](../../README.md)) and use an agent with the WRITE role. SessionStart works with a READ_ONLY agent.
4. Copy `session-end.sh` somewhere stable.
5. Merge [`settings.json`](settings.json) by hand into `~/.claude/settings.json` or a project's
   `.claude/settings.json`, replacing `/ABSOLUTE/PATH/TO` with the folder from step 4.

## Environment variables

| Variable | Meaning |
|---|---|
| `SVOD_TOKEN`, `SVOD_AGENT_TOKEN` | Agent token; `SVOD_TOKEN` wins when both are set. |
| `SVOD_MCP_URL` | MCP endpoint (default `http://127.0.0.1:7518/mcp`); `--url` on the command overrides it. |
| `SVOD_HOOK_TIMEOUT_MS` | Timeout of each request for both hooks (defaults: 5 s at start, 180 s at end). |
| `SVOD_HOOK_MAX_TRANSCRIPT_CHARS` | Set it to match `memory.extractionMaxTranscriptChars` if you changed that (default 20000). |
| `SVOD_HOOK_LOG` | Log of the background SessionEnd run (default `~/.svod/claude-code-hook.log`, replaced on each run). |

## Checking it by hand

With the engine running:

```sh
svod-engine hook session-start
```

For SessionEnd, pass a hook input that names a real session file:

```sh
echo '{"transcript_path":"/home/you/.claude/projects/<project>/<session>.jsonl"}' | sh session-end.sh
cat ~/.svod/claude-code-hook.log
```

Then check it once in a real session: end the session, wait for the model, and read the log. If the log stays
empty, your platform may have ended the background process together with the session.

Failures (engine down, wrong token, extraction not configured, bad input) are written to stderr, or to the log for
SessionEnd, and the hook still exits 0.

## Turning it off

Remove the two entries from your settings file.

## Limits

- Only the newest turns that fit the engine's transcript limit are sent; older ones are left out.
- The background wrapper is for macOS and Linux.
- Extraction needs a configured model on the engine.
- SessionEnd needs a WRITE agent.
- "Active" does not mean a person reviewed the rule, unless `requireReview` is on for the agents that write.
