# Connect Cursor, Windsurf, VS Code, Claude Desktop, Gemini CLI, Claude Code and Codex CLI to Svod (MCP memory server)

Copy-paste setup for every MCP client Svod supports, then a short check that it works.

## Before you start

- `svod-engine init ~/svod` prints these blocks filled in with your real token. Use that output if you can.
- Start the engine with `svod-engine ~/svod/config.json`. Its MCP endpoint is `http://127.0.0.1:7518/mcp`.
- Replace `PASTE-YOUR-AGENT-TOKEN` with the `token` of an agent in your config's `agents` list. The token is the
  identity: its `agentId` becomes the git commit author and its `role` (`WRITE` or `READ_ONLY`) gates writes.

## Claude Desktop

add to `claude_desktop_config.json`:

```json
{
    "mcpServers": {
        "svod-memory": {
            "command": "svod-engine",
            "args": [
                "stdio"
            ],
            "env": {
                "SVOD_TOKEN": "PASTE-YOUR-AGENT-TOKEN",
                "SVOD_MCP_URL": "http://127.0.0.1:7518/mcp"
            }
        }
    }
}
```

Claude Desktop starts local commands, so this entry runs `svod-engine stdio`, a bridge to the running engine.
If Claude Desktop cannot find `svod-engine`, put its absolute path in `command`.
`init` run from a release download (app-image or single binary) already prints the launcher's absolute path in
`command`; update the entry if you move or rename the launcher.

## Cursor

add to `~/.cursor/mcp.json`:

```json
{
    "mcpServers": {
        "svod-memory": {
            "url": "http://127.0.0.1:7518/mcp",
            "headers": {
                "Authorization": "Bearer PASTE-YOUR-AGENT-TOKEN"
            }
        }
    }
}
```

`init` also prints a one-click install link for Cursor (and VS Code). It carries your token, so do not paste it anywhere public.

## Claude Code

run:

```sh
claude mcp add --transport http svod-memory http://127.0.0.1:7518/mcp --header "Authorization: Bearer PASTE-YOUR-AGENT-TOKEN"
```

Or install the plugin with `/plugin marketplace add FleetQ/svod-engine` then `/plugin install svod@svod`. It reads the token from `SVOD_AGENT_TOKEN`.

## Claude Code hooks (opt-in)

Connecting the server or installing the plugin adds no hooks. If you add them yourself,
`svod-engine hook session-start` prints the vault's active rules into a new session, and
`svod-engine hook session-end` sends the finished session to `extract_memories`, where each memory waits for
approval. Setup, variables and limits: [Claude Code hooks example](../examples/claude-code-hooks/README.md).

## Codex CLI

add to `~/.codex/config.toml`:

```toml
[mcp_servers.svod-memory]
url = "http://127.0.0.1:7518/mcp"
http_headers = { "Authorization" = "Bearer PASTE-YOUR-AGENT-TOKEN" }
```

## VS Code / GitHub Copilot

add to `.vscode/mcp.json` or the user-level MCP config:

```json
{
    "servers": {
        "svod-memory": {
            "type": "http",
            "url": "http://127.0.0.1:7518/mcp",
            "headers": {
                "Authorization": "Bearer PASTE-YOUR-AGENT-TOKEN"
            }
        }
    }
}
```

## Windsurf

add to `~/.codeium/windsurf/mcp_config.json`:

```json
{
    "mcpServers": {
        "svod-memory": {
            "serverUrl": "http://127.0.0.1:7518/mcp",
            "headers": {
                "Authorization": "Bearer PASTE-YOUR-AGENT-TOKEN"
            }
        }
    }
}
```

## Gemini CLI

add to `~/.gemini/settings.json`:

```json
{
    "mcpServers": {
        "svod-memory": {
            "httpUrl": "http://127.0.0.1:7518/mcp",
            "headers": {
                "Authorization": "Bearer PASTE-YOUR-AGENT-TOKEN"
            }
        }
    }
}
```

Or install the extension with `gemini extensions install https://github.com/FleetQ/svod-engine`. It reads the token from `SVOD_AGENT_TOKEN`.

## Check it works

1. Run `svod-engine doctor ~/svod/config.json`. No check should say `FAIL` and the exit code should be 0. With the
   engine running, doctor warns that an engine is already running and that its ports are in use. That is expected here.
2. Run `curl -s http://127.0.0.1:7517/ready`. It should return `"ready":true`.
3. Restart your client and ask the agent to call `remember` with a test fact, then `search` for it.
4. Run `git -C ~/svod/vault log -1 --format='%an <%ae> %s'`. The newest commit is authored by your agent: its `name`
   (`agentId` if it has none) and `<agentId>@agents.svod.local` unless the agent sets an `email`.

If it fails:

- A 401 or unauthorized error means the token is wrong.
- A refused write means the agent is `READ_ONLY`, or its `tools` allowlist leaves out that tool.
- If the client cannot connect, the engine is not running or a port differs from your config. `svod-engine doctor` shows the ports.

## Next: tell your agent how to use memory

Paste a ready-made snippet into `AGENTS.md`, `CLAUDE.md` or your system prompt: see the [Agent memory prompt playbook](agent-prompt-playbook.md).
