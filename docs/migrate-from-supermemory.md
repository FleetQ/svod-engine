# Moving off Supermemory

This page is for people who keep agent memory in Supermemory and are thinking about moving it into
a Svod vault. It compares the two honestly and then walks through the migration step by step,
using only tools Svod already has. Facts about Svod come from this repository. Facts about
Supermemory come from its public pages (see [Sources and date](#sources-and-date)), and none of them
could be checked again when this page was written, so each one is marked ⚠️ and "reported".
Check Supermemory's own docs before you act on any of them.

## Why move

- ⚠️ **An API deadline is reported.** Supermemory is reported to be retiring older versions of its
  API (v3 and v4), with 2026-12-31 given as the shutdown date. We could not confirm the date or
  which versions are affected. If you call Supermemory from your own code, read its changelog
  first: you may only need to move to its current API, not off Supermemory.
- **You want memory you can read and own.** If you want to open your agent's memory in an editor,
  fix a wrong fact by hand, and see who changed what and when, Svod keeps memory as Markdown files
  in a git repository on your machine.
- **You want no hosted dependency.** Svod runs on your own machine or server, with no account and
  no per-request costs.

## What both share

- **Long-term memory for agents.** Agents store facts, preferences and documents and get the
  relevant ones back later by search.
- **Semantic search.** Both find memories by meaning, not only by exact words. Svod needs an
  embedder for this, such as the in-process `onnx-local`; a config written by `svod-engine init`
  without `--embedder onnx-local` searches by keyword only. ⚠️ Supermemory's semantic search is
  reported.
- **MCP access.** Svod's agent interface is MCP. ⚠️ Supermemory is reported to offer an MCP server
  as well as its REST API and SDKs.

## Where Svod differs

| | Svod | Supermemory |
|---|---|---|
| **Store of record** | A git repository of Markdown files with YAML frontmatter | ⚠️ Its own hosted stores behind its API |
| **Readable and editable** | Ordinary `.md` files. Open, edit and grep them in any editor, including Obsidian | ⚠️ Memories are read and changed through its API, SDKs or dashboard |
| **History** | One attributed git commit per write. `log`, `diff` and restore of any earlier revision are built in | ⚠️ Not documented as a restorable per-change history |
| **Lock-in** | None: leaving means keeping a git clone of Markdown files | ⚠️ Depends on what its API lets you list and export (see [Getting your memories out](#getting-your-memories-out)). Its open-source repository may lower this; check its licence and self-host instructions |
| **Runtime** | Fully in-process on one JVM, with in-process embeddings. No Python and no separate server | ⚠️ A hosted service you call over HTTP |
| **Hosting and cost** | Self-host only. Free and Apache-2.0; you pay for your own machine | ⚠️ Hosted, with usage-based paid plans and a reported free tier |

What this means in practice: with Svod, "what does my agent remember, and who told it that?" is
answered by opening a folder and running `git log`, without any service in between.

## Where Supermemory is ahead

- **Hosted, zero ops.** ⚠️ Supermemory is reported to run the service for you. Svod is self-host only today: there
  is no hosted Svod product, and you run the engine yourself.
- **Managed extraction.** ⚠️ Supermemory is reported to extract memories from content and
  conversations for you. In Svod, agents usually write memories explicitly; the `extract_memories`
  tool is opt-in, needs a configured local model, and every memory it proposes waits for a person
  to approve it.
- **Connectors.** ⚠️ Supermemory is reported to offer connectors that pull in content from other
  services such as document and note apps. Svod imports only from local files and folders.
- **SDKs.** ⚠️ Supermemory is reported to ship official SDKs. Svod's interface is MCP plus a local
  HTTP App API.

## Getting your memories out

⚠️ We could not confirm that Supermemory documents a bulk export, or its format. Svod has no
Supermemory import format either, so do not wait for one. If Supermemory's docs describe an export
today, use it and convert each memory as below. Otherwise use this manual fallback:

1. List your memories or documents through Supermemory's API or dashboard. Look for a "list
   documents" or "list memories" call in its API reference, and page through all results.
2. Save each memory as one Markdown file. Put the memory text in the body and what you know about
   it in the frontmatter, for example:

   ```markdown
   ---
   source: supermemory
   supermemory_id: abc123
   tags: [work, project-x]
   ---
   The user prefers short status updates on Fridays.
   ```

3. Name each file after its Supermemory id (for example `abc123.md`), so a second export lands on
   the same paths and is not imported twice, and keep all of them in one folder.

## Importing into Svod

Put all the files in one folder and import it with the engine stopped (the vault lock is
exclusive):

```bash
svod-engine import <config.json> <folder> supermemory
```

- The last argument is the folder inside your vault the notes land in; here, `supermemory/`.
- To preview first, run `svod-engine import <config.json> <folder> supermemory --dry-run`. It writes
  nothing and works with the engine running.
- The files are copied as they are, frontmatter included, through the single writer. The import is
  committed to git in batches, and the notes are indexed for search.
- Running the import again is safe: a note whose content is unchanged is left alone, and a note
  whose content differs is skipped and never overwritten. That includes a memory you changed in
  Supermemory after the first import: the import does not update it, so edit that note in Svod.
- The import reports the paths it skipped (the command prints them; the App API returns them in
  `skipped`). A file is also skipped when secret scanning finds a
  secret in it, so check that list.
- While the engine is running, use the App API instead, with the same folder:

  ```bash
  curl -X POST http://127.0.0.1:7517/api/v1/import \
    -H 'Content-Type: application/json' \
    -d '{"source": "/path/to/folder", "format": "obsidian", "into": "supermemory"}'
  ```

  `source` is a path on the machine running the engine. See
  [Import an existing Obsidian vault](obsidian.md#import-an-existing-obsidian-vault) for who may
  call it.

For only a few memories, skip the files: ask your agent to call the `remember` MCP tool once per
memory. `remember` turns each one into a typed memory note (preference, fact, policy, procedure or
episode) and deduplicates by content. The `write` tool stores a plain note at a path you choose.

## Sources and date

Written in 2026-12. The Supermemory facts on this page (the API v3/v4 shutdown and its date, the
current API version, an export and its format, pricing and a free tier, the licence and self-host
option, hosting, semantic search, MCP, connectors and extraction) could not be fetched when this page was written, so each
is marked ⚠️. Confirm them on Supermemory's own pages before you rely on them:

- Supermemory docs and API reference: <https://supermemory.ai/docs>
- Supermemory pricing: <https://supermemory.ai/pricing>
- Supermemory repository and licence: <https://github.com/supermemoryai/supermemory>
- Svod facts: this repository's [README](../README.md), the
  [Obsidian import](obsidian.md#import-an-existing-obsidian-vault) and its [LICENSE](../LICENSE)

Corrections are welcome.
