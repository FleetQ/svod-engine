# Svod for one developer on one machine in 5 minutes

Everything stays on localhost. The vault is a plain git folder of Markdown. No server, no account.

## Before you start

You need the `svod-engine` binary. On macOS (Apple Silicon) and Linux (x64), the quickest way to get the command is to [install it with one command](../README.md#install-with-one-command-macos-and-linux). See also [Download & install](../README.md#download--install) and the [Quickstart](../README.md#quickstart).

## 1. Create a local vault

```sh
svod-engine init ~/svod
```

This writes `~/svod/config.json` and prints your agent token. The vault folder is `~/svod/vault`. It never overwrites an existing config.

Instead of the plain command, you can add options (alone or together):

```sh
svod-engine init ~/svod --demo
svod-engine init ~/svod --embedder onnx-local
```

`--demo` adds a few example notes. `--embedder onnx-local` turns on local semantic search. Pick one `init` line: a second `init` into the same folder is refused because the config already exists.

## 2. Start the engine

First check the setup:

```sh
svod-engine doctor ~/svod/config.json
```

`doctor` changes nothing. It exits 1 on any failure and prints a fix for each one. Then start the engine:

```sh
svod-engine ~/svod/config.json
```

## 3. Connect Claude Code or Cursor

Claude Code:

```sh
claude mcp add --transport http svod-memory http://127.0.0.1:7518/mcp --header "Authorization: Bearer PASTE-YOUR-AGENT-TOKEN"
```

Cursor, in `~/.cursor/mcp.json`:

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

Replace the token with the one `init` printed. Other clients are in [Connect your client](connect-clients.md).

## 4. Let the agent remember

Ask your agent to save a fact with the `remember` MCP tool. For example: "Remember that we deploy on Fridays only after the smoke test."

In a new session, ask it to recall that with the `context_pack` MCP tool.

Then look in the vault folder, `~/svod/vault`. The note is a Markdown file and the write is a git commit. For prompts to put in your agent instructions, see the [agent prompt playbook](agent-prompt-playbook.md).

## 5. Optional: open the vault in Obsidian

Open the vault folder, `~/svod/vault` (not `~/svod`, which holds the config and its token), as an Obsidian vault. To bring an existing one in, stop the engine first, then run:

```sh
svod-engine import ~/svod/config.json ~/ObsidianVault
```

More in [Obsidian](obsidian.md).

Keep it tidy: with the engine stopped, `svod-engine lint ~/svod/config.json` reports expired notes and broken links. See [memory hygiene](memory-hygiene.md).

## When to move to a shared engine

Move when:

- a second person or a second machine needs the same memory,
- several agents need roles or review before their notes count,
- you need an audit trail for compliance.

Next pages:

- [Run a central instance](runbook-central-instance.md)
- [A coding agent team](use-case-coding-agent-team.md)
- [Compliance and audit](use-case-compliance-audit.md)
- [Agent memory with human review](quickstart-reviewed-memory.md)
- [Run one shared engine for a team](../README.md#run-one-shared-engine-for-a-team)
