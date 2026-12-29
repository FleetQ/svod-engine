# Moving from Zep

This page is for people who keep agent memory in Zep (built on the Graphiti temporal knowledge
graph) and are thinking about moving it into a Svod vault. It walks through the migration step by
step, using only tools Svod already has: hand-converted Markdown files, the generic Markdown
import, and the Memory review queue. Facts about Svod come from this repository. Facts about Zep
come from its public pages (see [Sources and date](#sources-and-date)), and none of them could be
checked again when this page was written, so each one is marked ⚠️ and "reported". Check Zep's and
Graphiti's own docs before you act on any of them.

## Why move

- ⚠️ **The state of Zep's open-source core is reported to have changed.** One research note says
  Zep's open-source core is no longer maintained. We could not confirm this. Check Zep's and
  Graphiti's own repositories first: you may not need to move at all.
- **You want memory you can read and own.** Svod keeps memory as Markdown files in a git
  repository on your machine, so you can open it in an editor and fix a wrong fact by hand.
- **You want to know who changed what.** Every write is one attributed git commit, and an agent
  can be set so that its facts wait for a person to approve them.
- **You want any MCP agent to use it.** Svod's agent interface is MCP, with no separate service
  to run.

## What carries over

- **Entities and facts, as notes.** Each entity and each fact becomes one Markdown note.
- **Relationships, as wikilinks.** A fact's two ends become `[[wikilinks]]` to the entity notes.
- **Valid-from and valid-to dates, as frontmatter.** Svod keeps them in the note's frontmatter,
  but does not query them as a temporal graph.
- **Sessions, as notes.** Episodes or messages become a dated list in one note per session.

## Getting your memory out

⚠️ We could not confirm the details of Zep's export. Use whatever Zep or Graphiti API or SDK lists
your users' facts (edges), episodes and sessions (threads) today, and save the results as files.
Svod has no Zep or Graphiti import format, so do not wait for one.

## Turning Zep data into Markdown

Write three kinds of notes. Every note carries `source: zep` and `status: provisional`, so that
it waits in the review queue (see [Reviewing what you imported](#reviewing-what-you-imported)).
The paths below are where the notes land in the vault. In your folder, leave off the leading
`zep/` (the import adds it), so `zep/entities/<name>.md` is `entities/<name>.md` in the folder.

1. One note per entity node, for example `zep/entities/<name>.md`:

   ```markdown
   ---
   source: zep
   status: provisional
   zep_entity: Project X
   ---
   Project X is the billing rewrite.
   ```

2. One note per fact edge, for example `zep/facts/<edge uuid>.md`, with the fact text as the body
   and a wikilink for each end of the edge. Keep the validity dates verbatim, and use `created`
   (the key Svod's search date filters read) for the creation time:

   ```markdown
   ---
   source: zep
   status: provisional
   created: 2026-01-15T10:00:00Z
   zep_valid_at: 2026-01-15T10:00:00Z
   zep_invalid_at: null
   ---
   Alice leads [[zep/entities/Project X]]. ([[zep/entities/Alice]] to [[zep/entities/Project X]])
   ```

   A fact whose invalid date has passed gets `status: revoked` instead, or is left out. A fact
   whose invalid date is still ahead can also carry `expires_at` with that date, so Svod hides it
   from search and `context_pack` once the date passes.

3. One note per session or thread, for example `zep/sessions/<session id>.md`, with the episodes
   or messages as a dated list:

   ```markdown
   ---
   source: zep
   status: provisional
   ---
   - 2026-01-15: Alice asked for the billing rewrite plan.
   - 2026-01-16: The plan was agreed.
   ```

Keep all the files under one folder. Stable names mean a second export lands on the same paths and
is not imported twice.

## Importing into Svod

Put all the notes in one folder and import it with the engine stopped (the vault lock is
exclusive). Keep the raw Zep export out of that folder: any file that is not Markdown is copied
into the vault as an attachment.

```bash
svod-engine import <config.json> <folder> zep
```

- The last argument is the folder inside your vault the notes land in; here, `zep/`.
- To preview first, run `svod-engine import <config.json> <folder> zep --dry-run`. It writes
  nothing and works with the engine running.
- The files are copied as they are, frontmatter included. The import is committed to git in
  batches, and the notes are indexed for search.
- Running the import again is safe: a note whose content is unchanged is left alone, and a note
  whose content differs is skipped and never overwritten. That includes a note you approved or
  declined in review (that rewrites its frontmatter) and a fact that changed in Zep after the
  first import: the import does not update it, so edit that note in Svod.
- The import reports the paths it skipped (the command prints them; the App API returns them in
  `skipped`). If secret scanning is turned on in your config (`secretScanning`, off by default), a
  Markdown file in which it finds a secret is also skipped, so check that list. With it off,
  secrets in your export are imported and committed to git history.
- While the engine is running, use the App API instead, with the same folder:

  ```bash
  curl -X POST http://127.0.0.1:7517/api/v1/import \
    -H 'Content-Type: application/json' \
    -d '{"source": "/path/to/folder", "format": "obsidian", "into": "zep"}'
  ```

  `source` is a path on the machine running the engine. See
  [Import an existing Obsidian vault](obsidian.md#import-an-existing-obsidian-vault) for who may
  call it.

Svod has no Zep or Graphiti import format: the `obsidian` format above copies the folder as it
is and does not parse Zep or Graphiti data.

For only a few facts, skip the files: ask your agent to call the `remember` MCP tool once per
fact.

## Reviewing what you imported

Notes with `status: provisional` appear in the Memory review queue: in the web viewer's review
pane, or through `GET` and `POST /api/v1/memory/review`. Approve or decline them there. See
[Quickstart: reviewed memory](quickstart-reviewed-memory.md).

## What does not carry over

- **Automatic fact invalidation.** ⚠️ Graphiti is reported to mark a fact as invalid when a newer
  one contradicts it. Svod does not do this: a stale fact stays until someone edits or revokes it.
- **Graph traversal queries.** Svod searches notes; it does not walk the graph.
- **Embeddings.** They are not imported. Svod embeds the notes again with its own embedder.
  Semantic search needs one, such as the in-process `onnx-local`.
- **Zep user and group objects.** They have no equivalent: use folders and per-agent tokens.
- **Agent Skills and the hosted dashboard.** ⚠️ Reported Zep features that Svod does not have.
  See [where Zep fits better](compare-zep.md#where-zep-fits-better).

## Verification checklist

- [ ] The number of Markdown files you wrote matches the notes imported (plus unchanged, on a
  re-run).
- [ ] You read the skipped list and understood every path on it.
- [ ] A fact's wikilinks resolve in the viewer.
- [ ] Search with `includeAll` (or with `status` set to `provisional`) finds a fact you know is in
  the export. Default search hides provisional notes until you approve them.
- [ ] The provisional notes show in the Memory review queue, and `context_pack` does not return
  them before you approve them.
- [ ] `git log` in the vault shows the import commits.
- [ ] Your agent is connected as in [Connect clients](connect-clients.md).

## Sources and date

Written on 2026-12-17. The Zep facts on this page (the state of its open-source core, the export
and API, Graphiti's fact invalidation, user and group objects, Agent Skills, the dashboard) could
not be fetched when this page was written, so each is marked ⚠️. Confirm them on Zep's own pages
before you rely on them:

- Zep: <https://www.getzep.com> and <https://help.getzep.com>, reported as of 2026-11-30
- Graphiti repository: <https://github.com/getzep/graphiti>
- Svod facts: this repository's [README](../README.md) and the
  [Obsidian import](obsidian.md#import-an-existing-obsidian-vault)

Corrections are welcome.
