# Moving from Claude Code memory

This page is for people whose Claude Code has built up auto-memory and who want those memories in a
Svod vault. It uses the `svod-engine import-claude-memory` command that Svod already has.

## Where Claude Code keeps memory

Claude Code keeps auto-memory per project in `~/.claude/projects/<project>/memory/`. Each memory is
one Markdown file with `name`, `description` and `metadata.type` frontmatter, and a `MEMORY.md` file
indexes them. Open a few of your own files before you import, because the layout can change between
Claude Code versions.

## Before you start

1. Run `svod-engine init` if you do not have a vault yet.
2. Stop the engine. The import holds the vault lock.
3. Optionally copy the memory folder somewhere safe. The import only reads it.

## Importing into Svod

```bash
svod-engine import-claude-memory <config.json> <memory-dir> [into]
```

`<memory-dir>` is the folder from the first section. The optional `into` is the folder in your vault
the notes land in; it defaults to `claude-memory`. For example:

```bash
svod-engine import-claude-memory config.json ~/.claude/projects/my-project/memory
```

It prints one line:

```
import: 12 imported, 0 unchanged, 1 skipped
```

Re-running is safe: a note whose content is unchanged is reported as unchanged, and a note that
already exists with different content is skipped and never overwritten. The skipped paths are listed
under the line.

There is no App API import format for Claude Code memory; the command line is the only route.

## What the import produces

- **Notes under `claude-memory/`** (or under `into`), one per memory file, with frontmatter and body
  kept.
- **Tags.** `tags: [claude-memory, <type>]` is added, with the type taken from `metadata.type` or
  `type`. If the frontmatter already has `tags` or `tag`, or cannot be parsed, it is kept byte for
  byte.
- **Links.** A `[[name]]` link to another memory's `name` is rewritten to `[[path|name]]` so it
  resolves in the vault.
- **MEMORY.md.** The top-level `MEMORY.md` index is skipped. One in a subfolder is imported.
- **Symlinks** are not followed.

## What is not imported

`CLAUDE.md` files and any folder other than the memory folder you pass in are not imported. Copying
those into the vault is a manual step.

## Reviewing what you imported

Imports are written straight into the vault as git commits by the author `claude-memory-import`.
They do not go through the review queue, so look at them yourself: open the notes in the web viewer,
read the git history, or list agents with `svod-engine agent-report <config.json>`. To roll the
import back, run `svod-engine undo-agent <config.json> import@svod.localhost --since <commit|date>`
(a preview; add `--apply` to do it). The import's commits carry that author email, and `undo-agent`
accepts an email as the agent.

From then on, new agent writes can wait for a person to approve them: see
[Reviewed memory quickstart](quickstart-reviewed-memory.md).

## Connect Claude Code

Start the engine, then follow [Connect MCP clients](connect-clients.md#claude-code) (`claude mcp add`
or the plugin). Ask Claude Code to run a `search` tool call for one of the memories you imported to
check that it comes back.
