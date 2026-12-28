# Moving from a Markdown memory server

This page is for people who keep agent memory as Markdown files with YAML frontmatter in a tool such
as Engram, mnemonic, memory-mcp (pali) or smriti-mcp, and want to move those notes into a Svod
vault. It uses only tools Svod already has. Facts about Svod come from this repository. Facts about
the other tools come from Svod research notes (see [Sources and date](#sources-and-date)); none of
them could be checked against the tools' own pages, so each is marked ⚠️ and "reported". Look at
your own files and at each tool's docs before you act on any of them.

## Why move

- **You want to undo mistakes.** Svod commits every write to git, so a wrong memory can be restored
  to an earlier revision, and one agent's changes can be reverted in bulk.
- **You want a person to approve what agents remember.** Svod has a review queue for notes marked
  provisional.
- **You want one vault.** Svod keeps memory, notes and agent writes in one git repository you can
  open in any editor, including Obsidian.

## What carries over

The import copies the folder into the vault as it is, through the same importer used for Obsidian
vaults. Nothing is rewritten.

- **Body text and frontmatter** are kept verbatim, and so are `[[wikilinks]]`.
- **Every other file comes along too.** Files that are not Markdown are copied byte for byte and
  committed, so an index or database file in the folder ends up in the vault's git history.
- **Dot entries are left out.** Files and folders whose names start with a dot (for example `.git`)
  are skipped without being listed.
- **Tags** stay in the frontmatter and are read from there for search.
- **Keys Svod reads.** `type`, `status` (`revoked` or `provisional`), `superseded_by` (also
  `supersededBy`), `expires_at` (also `expiresAt` or `expires`) and `needs-review` (also
  `needsReview`). A note whose status is revoked, whose `superseded_by` is set or whose
  `expires_at` has passed is treated as no longer current.
- **Other keys Svod reads.** `title`, `tags` (also `tag`), `created` (also `date` or
  `createdAt`), `modified` (also `updated` or `updatedAt`) and `private`. A note with
  `private: true` is left out of search and out of the Memory review queue, even when it also has
  `status: provisional`.
- **Other names for these ideas** are kept in the file but Svod does not act on them. If your tool
  writes its own names for a lifecycle, a date or privacy, rename them in the files before you
  import.

⚠️ We could not confirm which frontmatter keys each of these tools writes. Open a few of your own
files and compare them with the list above.

## Before you import

1. Find the folder where your tool keeps its Markdown files, and copy it somewhere safe.
2. Open a few files. ⚠️ Engram, mnemonic, memory-mcp (pali) and smriti-mcp are reported to keep
   memories as Markdown, but their layout and keys may differ, and some may keep part of their
   state elsewhere (for example an index or a database). Only the Markdown files become notes, but
   the import copies every file it finds, so remove any index or database file from your copy first.
   If the tool keeps its notes in a folder whose name starts with a dot, import that folder itself,
   not its parent.
3. If you want the imported notes to wait for a person before they count as approved, add
   `status: provisional` to each file's frontmatter first. The plain `import` command has no
   `--review` flag (the Mem0, chat-memory, JSONL and Claude Code importers do), so frontmatter is
   the way. (`needs-review: true` also
   puts a note in the queue, but a note can only be approved or declined when its frontmatter has a
   `status` or a `type`, so use `status: provisional`.)
4. Check that no file holds a secret. If secret scanning is turned on in your config
   (`secretScanning`, off by default), it applies to imported Markdown files only: a `.md` file
   that trips it is skipped. Files that are not Markdown (for example a `config.json`, `.yaml` or
   `.txt` file) are never scanned and are committed as they are, even with scanning on, so remove
   them from the folder or check them by hand first. With the default config, Markdown files with
   secrets are imported and committed to git history too.

## Importing into Svod

Import the folder with the engine stopped (the vault lock is exclusive):

```bash
svod-engine import <config.json> <folder> [into]
```

- The optional last argument is the folder inside your vault the notes land in, for example
  `memory-import/`.
- To preview first, run `svod-engine import <config.json> <folder> [into] --dry-run`. It writes
  nothing and works with the engine running.
- The files are copied as they are, committed to git in batches and indexed for search.
- Running the import again is safe: a note whose content is unchanged is left alone, and a note
  whose content differs is skipped and never overwritten.
- The import reports the paths it skipped (the command prints them; the App API returns them in
  `skipped`), including Markdown files blocked by secret scanning when it is on, so check that
  list.
- While the engine is running, use the App API instead:

  ```bash
  curl -X POST http://127.0.0.1:7517/api/v1/import \
    -H 'Content-Type: application/json' \
    -d '{"source": "/path/to/folder", "format": "obsidian", "into": "memory-import"}'
  ```

  `source` is a path on the machine running the engine. See
  [Import an existing Obsidian vault](obsidian.md#import-an-existing-obsidian-vault) for who may
  call it.

For only a few memories, skip the files: ask your agent to call the `remember` MCP tool once per
memory. `remember` turns each one into a typed memory note and deduplicates by content.

## Reviewing what you imported

Notes imported with `status: provisional` appear in the app's Memory review queue. A person can
approve, decline or reopen each one there. A note marked only `needs-review: true`, with neither a
`status` nor a `type` in its frontmatter, also shows in the queue but cannot be approved or
declined; add `status: provisional` to it. The same queue is available over the
App API: `GET /api/v1/memory/review` lists it and `POST /api/v1/memory/review` applies a decision.

## What you gain

- **History.** Every write, including the import, is a git commit you can read with `git log`.
- **Revert.** `POST /api/v1/file/revert` writes an earlier revision of a note back as a new commit,
  and the viewer has a "Restore this version" button.
- **Review queue.** Memories that need a person wait there until approved.
- **Undo an agent.** `svod-engine undo-agent <config.json> <agent> --since <commit|date>` previews
  reverting everything one agent changed since then; add `--apply` to do it.
- **Audit log.** Svod records who changed what.
- **Typed memory.** The `remember` MCP tool stores new memories with a type and a lifecycle.

## Where those tools are ahead

- ⚠️ Each of these tools is built around its own memory model, and Svod does not copy their internals
  or key names. Anything beyond the Markdown files (an index, scores, relations kept elsewhere) does
  not come across.
- ⚠️ Some are reported to offer features Svod does not have, or to be lighter to run. See
  [Svod vs Engram](compare-engram.md) for an honest side-by-side with one of them.
- Svod imports only local files and folders, and has no importer that maps another tool's keys to
  its own.

## Sources and date

Written in 2026-12. The facts on this page about Engram, mnemonic, memory-mcp (pali) and smriti-mcp
(that they keep Markdown with YAML frontmatter, and which keys and layout they use) come from Svod
research notes and could not be checked against the projects' own pages, so each is marked ⚠️.
Confirm them in each project's own repository and docs before you rely on them; Engram's is
<https://github.com/rwnalds/engram>. Svod facts come from this repository's
[README](../README.md), the [Obsidian import](obsidian.md#import-an-existing-obsidian-vault) and
[Svod vs Engram](compare-engram.md).

Corrections are welcome.
