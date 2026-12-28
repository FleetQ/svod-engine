# Design: ideas worth taking from Tolaria

[Tolaria](https://github.com/refactoringhq/tolaria) is a desktop notes app over Markdown and git (AGPL-3.0).
Svod is Apache-2.0, so only ideas are taken, never code. Compared on 2026-12-27.

## Who needs this

- **Agents** that follow how memories relate. `contradicts`, `supersedes` and `superseded_by` are plain paths, so
  they are outside the link graph and go stale when the note they name is moved.
- **Reviewers** who approve a new procedure version. If the version it supersedes was moved while it waited, the
  approval activates the new one and leaves the old one active.
- **Agents new to a vault.** They need several calls to learn its folders and types, and nothing tells them the vault
  has an `AGENTS.md` with its own rules.

## What we build

| # | Slice | Result |
|---|---|---|
| S1 | Relations survive a move | `move` updates the three fields; lint, clusters and approval read `[[note]]`, `note` and `note.md` alike; approval needs the path, not only a file name |
| S2 | Named relations in the graph | `graph_query` and `GET /api/v1/file/links` say which field links two notes, in both directions |
| S3 | Orientation in one call | `tree` at the vault root also returns the memory types in use and the vault's `AGENTS.md` |
| S4 | Svod vs Tolaria page | The comparison people will ask for |

## Decisions

- **D1. The fields stay plain paths.** Vaults, the macOS app and the review pane already read them so. Reading both
  forms and rewriting both on a move needs no migration.
- **D2. Any top-level frontmatter key whose value, or list of values, holds a `[[wikilink]]` is a relation named after the key** (Tolaria's rule), plus the
  three memory fields in either form. No list of allowed names and no configuration.
- **D3. Relations are a new field.** `outlinks` and `backlinks` keep their meaning, so graph expansion, orphans and
  existing clients do not change.
- **D4. `AGENTS.md` is returned only when a person made its last change.** Its text steers every agent that connects;
  otherwise one agent with write access could instruct all the others. When an agent changed it last, `tree` says
  the file exists and why it is held back.
- **D5. No new MCP tool.** `tree` is already the orientation tool, and every tool costs context in each session.

## Not building

- A link to a memory that waits for review: PR #280 already does it.
- Backlinks and rendered Markdown in the reference web viewer: the macOS app and Svod Cloud have them.
- Lint for links to a missing heading: such a link still opens the right note.
- Editor, live co-editing, mobile, saved views, a vault inside another repository: outside what Svod is for.

## For the macOS app

It shows a note's own `contradicts` / `supersedes` / `superseded_by`, but not who points at it. With S2 the inspector
can show "contradicted by".
