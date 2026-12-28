# Moving from Mem0

This page is for people who keep agent memory in Mem0 and are thinking about moving it into a
Svod vault. It compares the two briefly and then walks through the migration step by step, using
only what Svod already has: the Mem0 JSON import, in the `svod-engine import-mem0` command and in
the local App API. Facts about Svod come from this repository. Facts about Mem0 come from its
public pages (see [Sources and date](#sources-and-date)). They could not be checked again when
this page was written, so each one is marked ⚠️. Check Mem0's own docs before you act on them.

## Why move

- **You want memory you can read and own.** Svod keeps memory as Markdown files in a git
  repository on your machine, so you can open it in an editor and fix a wrong fact by hand.
- **You want to know who changed what.** Every write is one attributed git commit.
- **You want review before agents trust a memory.** An import with `--review` puts every memory
  in a review queue until a person approves it.
- **You want any MCP agent to use it.** Svod's agent interface is MCP, with no separate hosted
  service to depend on.

## What both share

- **Long-term memory for agents.** Agents keep facts and preferences and get them back later.

See [Svod vs Mem0](compare-mem0.md#what-both-share) for the full list.

## Where Svod differs

Svod stores notes as Markdown in git, with one attributed commit per write, and is used through
MCP by any agent. See the table in [Svod vs Mem0](compare-mem0.md#where-svod-differs) instead of
a second copy here.

## Where Mem0 is ahead

- **A hosted platform.** ⚠️ Mem0 is reported to offer a managed platform with no servers to run.
  Svod is self-host only today.
- **SDKs.** ⚠️ Mem0 is reported to ship official SDKs. Svod's interface is MCP plus a local HTTP
  App API.
- **Automatic extraction.** ⚠️ Mem0 is reported to extract memories from conversations by
  default. In Svod, agents usually write notes explicitly, and extraction is opt-in (see below).

See [Where Mem0 is ahead](compare-mem0.md#where-mem0-is-ahead) for more.

## Getting your memories out

⚠️ We could not confirm the exact steps for exporting from Mem0's hosted platform or from the
open-source library. Follow Mem0's own documentation to get all your memories as a JSON file, and
check that the file has one of these shapes:

- a top-level array of memories, or
- an object holding a `results` array or a `memories` array.

Each entry needs a string `id` and a non-blank string `memory`. The import also reads
`created_at`, `updated_at`, `user_id`, `agent_id`, `app_id`, `run_id`, `categories` and
`metadata` when they are present. The file may be at most 64 MiB.

## Importing into Svod

With the engine stopped (the vault lock is exclusive), use the CLI:

```bash
svod-engine import-mem0 /path/to/config.json /path/to/mem0-export.json [into] [--review]
```

- To preview first, run `svod-engine import-mem0 /path/to/config.json /path/to/mem0-export.json --dry-run`.
  It writes nothing, works with the engine running and shows what would be imported and skipped.
- The notes go into the config's default vault.
- `into` is the folder in your vault the notes land in. The default is `mem0`.
- Add `--review` to mark every imported memory for review (see below). Only the CLI has it.

While the engine is running, use the App API instead:

```bash
curl -X POST http://127.0.0.1:7517/api/v1/import \
  -H 'Content-Type: application/json' \
  -d '{"source": "/path/to/mem0-export.json", "format": "mem0"}'
```

`source` is a path on the machine running the engine. `7517` is the default `appApiPort`; use the
value from your config if you changed it. The API import never sets a type or status. See
[Importing an existing Mem0 export](compare-mem0.md#importing-an-existing-mem0-export) for who may
call it.

## What carries over

Each memory becomes one note at `mem0/‹id›.md` (`into` changes the folder), written through the
single writer and committed to git.

- **Title:** the first line of the memory, cut to 80 characters.
- **Body:** the memory text.
- **Frontmatter:** `source` is `mem0`, and `mem0_id` is the Mem0 id. `created` and `updated` come
  from `created_at` and `updated_at`. `mem0_user_id`, `mem0_agent_id`, `mem0_app_id` and
  `mem0_run_id` keep those Mem0 fields. `tags` holds `mem0` plus the Mem0 categories, with spaces
  turned into hyphens. `mem0_metadata` keeps the metadata object.
- **With `--review`:** the note also gets `type: fact` and `status: provisional`.
- **Re-runs are safe.** The path depends only on the Mem0 id, so importing again with the same
  `into` and the same `--review` choice changes nothing for unchanged memories. A note that differs
  from what the import would write is skipped and never overwritten: a note you edited locally, a
  note you approved or declined in review (that rewrites its frontmatter), and every earlier note
  if you switch `--review` on or off. A memory you changed in Mem0 after the first import is not
  updated, so edit that note in Svod.

## What does not carry over

- **Skipped entries.** An entry that is not an object, has no string `id`, an unsafe id, a blank
  memory or a duplicate id is not imported. The result lists it under `skipped` as
  `entry N: reason`, and the rest of the import carries on.
- **Memories that look like secrets.** A note the secret scanner blocks is not written and is
  listed under `skipped` by its path.
- **Embeddings.** Mem0's vector embeddings are not copied. Svod builds its own search index.
- **History and graph.** Mem0's per-memory change history and graph relations are not imported.
- **Automatic extraction.** Nothing is extracted from conversations unless you configure the
  opt-in `extract_memories` tool.

## Checking the import

1. Read what the import reports. The App API returns the `imported`, `unchanged` and `skipped`
   lists; the CLI prints how many are in each and the full `skipped` list. Look at every skipped
   entry.
2. If you used `--review`, list the queue with `GET /api/v1/memory/review`, and approve the
   memories you trust with `POST /api/v1/memory/review` (`"action": "approve"`) or in the app's
   review queue. They stay out of default recall until a person approves them.
3. Run a few searches over the vault for facts you know were in Mem0.
4. Look at the git log: each batch of up to 512 memories that wrote something is a commit with the
   message `import: mem0, N memories`, where N counts every memory in the batch.

## Cutting over

1. Point your agents' MCP client at Svod. See the setup in the [README](../README.md).
2. Export again and run the import again for any memories added in Mem0 meanwhile, with the same
   `into` and the same `--review` choice as the first time. If you used `--review`, stop the
   engine and use the CLI: the App API import never sets a status, so new memories would skip the
   review queue and the earlier, still provisional notes would all be reported as skipped.
3. When agents work well against Svod, retire Mem0.

## Sources and date

Written in 2026-12. The Mem0 facts on this page (hosted platform, SDKs, automatic extraction and
the export steps) could not be fetched when this page was written, so each is marked ⚠️. Confirm
them on Mem0's own pages before you rely on them:

- Mem0 repository and licence: <https://github.com/mem0ai/mem0>
- Mem0 website and hosted platform: <https://mem0.ai>
- Svod facts: this repository's [README](../README.md) and
  [Svod vs Mem0](compare-mem0.md)

Corrections are welcome.
