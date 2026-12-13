# Svod vs Basic Memory

Both projects give AI agents a long-term memory made of plain Markdown files they can read and
write over MCP. If you are choosing between them, this page sets out what they have in common,
where Svod differs, and where Basic Memory is ahead. It aims to be fair: facts about Svod come
from this repository, and facts about Basic Memory come from its public pages (see
[Sources and date](#sources-and-date)). Anything we could not confirm is marked ⚠️.

## What both share

- **Markdown is the store of record.** Notes are ordinary `.md` files with frontmatter. You can
  open, edit and grep them with any editor, including Obsidian (see
  [Using a Svod vault with Obsidian](obsidian.md)).
- **MCP is the agent interface.** Agents read, search and write memory through MCP tools rather
  than a vendor SDK.
- **Local-first.** Both run on your own machine against a folder you own. Neither needs a cloud
  account to work.
- **Low lock-in.** Leaving either one means keeping a folder of Markdown files. Svod can also
  import a Basic Memory project directly with
  `svod-engine import-basic-memory <config.json> <dir> [into]`. Observations, relations and
  frontmatter are kept verbatim, and relations become resolvable wikilinks.

## Where Svod differs

| | Svod | Basic Memory |
|---|---|---|
| **Licence** | Apache-2.0 (permissive) | AGPL-3.0 (copyleft, network clause) |
| **History** | One attributed git commit per write. `log`, `diff` and restore of any earlier revision are built in | ⚠️ No built-in per-write history, and none in the v1.0/v1.1 notes as reported (2026-12-06). Bring your own git or sync |
| **Concurrency** | A single serialized writer with an optimistic `expectedRevision`. A stale write is surfaced as a conflict and never silently merged | ⚠️ reported in v1.0, 2026-10-29: revision checks on writes via `expected_checksum` |
| **Durability** | Atomic writes (temp file + rename), soft-delete to `.trash/` plus a commit, and startup crash recovery that completes or rolls back a partial write | ⚠️ Not documented as a guarantee, and not covered by the v1.0/v1.1 notes as reported (2026-12-06) |
| **Provenance** | The commit author is the specific agent, the UI or the external editor that made the change, viewable in `git log` | ⚠️ reported in v1.1, 2026-12-06: author stamps on notes |
| **Human review** | Per-agent `requireReview` holds that agent's fact and policy memories in the Memory review queue, out of recall, until a person approves them. Any connected agent can be set to it | ⚠️ reported in v1.1, 2026-12-06: a beta review queue for changes made by Basic Memory's own agents |
| **Runtime** | Fully in-process on one JVM, with in-process embeddings. No Python and no separate server | ⚠️ A Python package with a local SQLite index |
| **Search** | Hybrid BM25 + vector search fused with RRF | ⚠️ Full-text first. Check its docs for the current semantic search support |
| **Replication** | Git transport between hosts | ⚠️ Its cloud product syncs between devices |
| **Moving notes between vaults** | One MCP `move` (or App API `file/move`) call with `toVault`: an attributed commit in each vault, the source copy soft-deleted to `.trash/` and restorable, links in the source vault rewritten to `[[toVault:to]]` | ⚠️ Check its docs; not verified here |
| **Tool names** | The 24 MCP tools are advertised by tools/list, and the tool count in these docs is checked against that list by tests | ⚠️ reported in v1.1.0, 2026-12-06 (research 2026-12-09): some `bm_` MCP tools renamed (e.g. `bm_project` split into several tools) with no aliases for the old names, so existing agent configs break. Auto-update now installs only patch releases |

⚠️ If the reports are right, v1.1.0 (2026-12-06) is Basic Memory's second breaking release in
about five weeks, after v1.0 on 2026-10-29.

What this means in practice: Basic Memory v1.x reportedly closes some of the gap on write checks
and authorship. The differences that remain are git history and review. Every Svod write is its
own git commit, so "what did this note say before, and who changed it?" is answered with `log`,
`diff` and restore, without any setup. And Svod's review works for any agent you connect, chosen
per agent with `requireReview`, not only for one vendor's own agents.

## Where Basic Memory is ahead

- **A hosted product.** Basic Memory offers a paid cloud tier with apps. Svod is self-host only
  today. A separate hosted layer is the stated long-term direction
  ([ADR-0002](adr/0002-repo-split-and-license.md)), but nothing is built and the product decision
  has not been taken.
- **Team seats.** Basic Memory's paid plans advertise team use. Svod supports shared vaults
  with users and roles ([ADR-0020](adr/0020-team-sharing-users-and-roles.md)), but you run the
  server yourself.
- **Onboarding.** A polished hosted sign-up gets a non-technical user going faster than
  installing and configuring a JVM service.
- **Copyleft, if that is what you want.** Some teams prefer AGPL-3.0 because it keeps hosted
  forks open.
- **Read-only mode.** ⚠️ Reported in v1.0, 2026-10-29: a read-only mode for a whole Basic Memory
  instance. Svod has read-only agent roles (see the README feature tour), not an instance-wide
  read-only switch.
- **A /changes feed (parity, not a lead).** ⚠️ Reported in v1.1, 2026-12-06: a `/changes` feed of
  recent edits. Svod already has the same kind of feed: the MCP read tool `recent_changes` and the
  App API `GET /api/v1/changes` list commits newest first back to `since`, with author, agent and
  changed paths, and page with a cursor. Listed here only so the v1.1 features are complete.
- **Locked notes.** ⚠️ Reported in v1.1, 2026-12-06: notes can be locked against agent edits.
  Svod has no per-note lock.

## Sources and date

Written in 2026-12. The Basic Memory facts (AGPL-3.0, paid cloud tier, team use) come from its
public pages listed below. They were not fetched again when this page was written. Licences,
prices and features change, so confirm on the project's own pages before you rely on them:

- Basic Memory repository and licence: <https://github.com/basicmachines-co/basic-memory>
  (see its `LICENSE` file)
- Basic Memory releases: <https://github.com/basicmachines-co/basic-memory/releases>, v1.0 (reported 2026-10-29) and v1.1.0 (reported 2026-12-06; earlier reported as 2026-12-04)
- Basic Memory website, cloud and pricing: <https://basicmemory.com>
- Svod facts: this repository's [README](../README.md) feature tour and its [LICENSE](../LICENSE)

The v1.0 and v1.1 facts (`expected_checksum`, the beta review queue, read-only mode, the `/changes`
feed, author stamps, locked notes, the v1.1.0 `bm_` tool renames with no aliases for the old names,
and auto-update installing only patch releases) are taken from Basic Memory's release notes as
reported (last relayed in research notes of 2026-12-09) and were not independently verified. The
other ⚠️ cells were not confirmed against Basic Memory's documentation when this page was written.
Corrections are welcome.
