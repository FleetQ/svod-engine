# Moving from Claude Code memory

This page is for people whose Claude Code has built up auto-memory and who want those memories in a
Svod vault. It uses the `svod-engine import-claude-memory` command that Svod already has.

## Where Claude Code keeps memory

Claude Code keeps auto-memory per project in `~/.claude/projects/<project>/memory/`, where
`<project>` is the project's path with its separators turned into dashes (run `ls ~/.claude/projects`
to find yours). Each memory is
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

It prints a summary line, plus a second line listing the skipped paths when any were skipped:

```
import: 12 imported, 0 unchanged, 1 skipped
  skipped (present-but-differs / blocked): claude-memory/notes.md
```

Re-running is safe: a note whose content is unchanged is reported as unchanged, and a note that
already exists with different content is skipped and never overwritten. Symlinks, unreadable files
and writes the vault refuses (for example by secret scanning) are reported as skipped too.

There is no App API import format for Claude Code memory; the command line is the only route.

## What the import produces

- **Notes under `claude-memory/`** (or under `into`), one per memory file, with frontmatter and body
  kept.
- **Tags.** `tags: [claude-memory, <type>]` is added, with the type taken from `metadata.type` or
  `type`. If the frontmatter is missing, already has `tags` or `tag`, or cannot be parsed, the file
  is kept byte for byte.
- **Links.** A `[[name]]` link to another memory's `name` is rewritten to `[[path|name]]` so it
  resolves in the vault.
- **MEMORY.md.** The top-level `MEMORY.md` index is skipped. One in a subfolder is imported.
- **Symlinks** are not followed; each one is listed as skipped.

## What is not imported

`CLAUDE.md` files and any folder other than the memory folder you pass in are not imported. Copying
those into the vault is a manual step.

## Reviewing what you imported

Imports are written straight into the vault as git commits by the author `claude-memory-import`.
They do not go through the review queue, so look at them yourself in the web viewer or in the
vault's git history. The import is not a configured agent, so `svod-engine agent-report <config.json>`
does not give it a row of its own; its commits are only counted in the report's "by others" total.

To roll the import back, `svod-engine undo-agent <config.json> import@svod.localhost --since <commit>`
previews reverting the commits with that author email made after `<commit>`; add `--apply` to do
it. Every Svod importer (Obsidian, Notion, Basic Memory, Mem0 and this one) commits with the same
email, so pass as `<commit>` the last commit before this import, never a wide date, and read the
preview before you apply it.

From then on, new agent writes can wait for a person to approve them: see
[Reviewed memory quickstart](quickstart-reviewed-memory.md).

## Connect Claude Code

Start the engine, then follow [Connect MCP clients](connect-clients.md#claude-code) (`claude mcp add`
or the plugin). Ask Claude Code to run a `search` tool call for one of the memories you imported to
check that it comes back.
