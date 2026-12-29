# Moving from Letta (MemGPT)

This page is for people who keep agent memory in Letta (formerly MemGPT) and are thinking about
moving it into a Svod vault. It compares the two honestly and then walks through the migration
step by step, using only tools Svod already has: the Markdown import and the `remember` MCP tool.
Facts about Svod come from this repository. Facts about Letta come from its public pages (see
[Sources and date](#sources-and-date)), and none of them could be checked again when this page was
written, so each one is marked ⚠️ and "reported". Check Letta's own docs before you act on any of
them.

## Why move

- ⚠️ **A change in Letta's memory tools is reported.** Letta is reported to be retiring its old
  server-side memory tools in favour of Context Repositories. We could not confirm this. Read
  Letta's changelog first: you may only need to move to Context Repositories, not off Letta.
- **You want memory you can read and own.** Svod keeps memory as Markdown files in a git
  repository on your machine, so you can open it in an editor and fix a wrong fact by hand.
- **You want to know who changed what.** Every write is one attributed git commit.
- **You want any MCP agent to use it.** Svod's agent interface is MCP, with no Python and no
  separate server to run.

## What both share

- **Long-term memory for agents.** Agents keep facts and preferences and get them back later.
- **Git-backed memory.** ⚠️ Letta's Context Repositories are reported to be git-backed.

See [Svod vs Letta Context Repositories](compare-letta.md#what-both-share) for the full list.

## Where Svod differs

Svod stores notes as Markdown in git, with one attributed commit per write, and is used through
MCP by any agent. See the table in [Svod vs Letta Context Repositories](compare-letta.md#where-svod-differs)
instead of a second copy here.

## Where Letta is ahead

- **An agent framework.** ⚠️ Letta is reported to run agents that edit their own memory as they
  run. Svod is a memory store: your agent runtime stays your own.
- **A hosted option.** ⚠️ Letta is reported to offer Letta Cloud. Svod is self-host only today.
- **SDKs.** ⚠️ Letta is reported to ship official SDKs. Svod's interface is MCP plus a local HTTP
  App API.

## Getting your memory out

⚠️ We could not confirm the details of Letta's export. It is reported to offer an agent file
(`.af`) export, and API calls that list an agent's core memory blocks and archival memory
passages. Svod has no Letta import format, so do not wait for one. Use whatever export Letta
documents today, and convert it by hand as below:

1. Write each core memory block as one Markdown file named after its label, in a folder per agent
   so that two agents' `human` blocks do not land on the same path, for example
   `agent-123/human.md` and `agent-123/persona.md`, with the block text as the body:

   ```markdown
   ---
   source: letta
   letta_block: human
   letta_agent_id: agent-123
   ---
   The user prefers short status updates on Fridays.
   ```

2. Write each archival passage as `archival/<passage id>.md`, with its creation time as `created`
   (the key Svod's search date filters read) and tags if the passage has any:

   ```markdown
   ---
   source: letta
   letta_passage_id: passage-456
   created: 2026-01-15T10:00:00Z
   tags: [work, project-x]
   ---
   Project X ships in March.
   ```

3. Keep all the files under one folder. Stable names mean a second export lands on the same paths
   and is not imported twice.

## Importing into Svod

Put all the files in one folder and import it with the engine stopped (the vault lock is
exclusive):

```bash
svod-engine import <config.json> <folder> letta
```

- The last argument is the folder inside your vault the notes land in; here, `letta/`.
- To preview first, run `svod-engine import <config.json> <folder> letta --dry-run`. It writes
  nothing and works with the engine running.
- The files are copied as they are, frontmatter included, through the single writer. The import is
  committed to git in batches, and the notes are indexed for search.
- Running the import again is safe: a note whose content is unchanged is left alone, and a note
  whose content differs is skipped and never overwritten. That includes a memory you changed in
  Letta after the first import: the import does not update it, so edit that note in Svod.
- The import reports the paths it skipped (the command prints them; the App API returns them in
  `skipped`). If secret scanning is turned on in your config (`secretScanning`, off by default), a
  Markdown file in which it finds a secret is also skipped, so check that list. With it off,
  secrets in your export are imported and committed to git history.
- While the engine is running, use the App API instead, with the same folder:

  ```bash
  curl -X POST http://127.0.0.1:7517/api/v1/import \
    -H 'Content-Type: application/json' \
    -d '{"source": "/path/to/folder", "format": "obsidian", "into": "letta"}'
  ```

  `source` is a path on the machine running the engine. See
  [Import an existing Obsidian vault](obsidian.md#import-an-existing-obsidian-vault) for who may
  call it.

Svod has no Letta or JSONL import format: the `obsidian` format above only reads Markdown files.

For only a few memories, skip the files: ask your agent to call the `remember` MCP tool once per
memory. `remember` turns each one into a typed memory note and deduplicates by content. The
`write` tool stores a plain note at a path you choose.

## What does not carry over

- **Block limits and read-only flags.** Character limits and read-only settings on core memory
  blocks are not enforced in Svod.
- **The self-editing memory loop.** Letta's memory-editing functions (such as appending to or
  replacing a block) are not Svod tools. Agents write through Svod's MCP tools instead.
- **Message history.** Recall (conversation) history does not come over unless you export it
  separately and write it as notes.
- **Embeddings.** Archival embeddings are not imported. Svod embeds the notes again with its own
  embedder. Semantic search needs one, such as the in-process `onnx-local`.
- **Tools and agent state.** Agent configuration, tools and runtime state stay in Letta.
- **Shared blocks.** Blocks shared across agents become ordinary notes in a shared vault, with a
  separate token per agent.

## Sources and date

Written in 2026-12. The Letta facts on this page (the retirement of its server-side memory tools,
Context Repositories, the export format and API calls, whether passages export with timestamps,
Letta Cloud, SDKs, and agent editing of memory) could not be fetched when this page was written,
so each is marked ⚠️. Confirm them on Letta's own pages before you rely on them:

- Letta docs: <https://docs.letta.com>
- Letta website: <https://www.letta.com>
- Letta repository: <https://github.com/letta-ai/letta>
- Svod facts: this repository's [README](../README.md) and the
  [Obsidian import](obsidian.md#import-an-existing-obsidian-vault)

Corrections are welcome.
