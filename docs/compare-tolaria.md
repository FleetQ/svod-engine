# Svod vs Tolaria

Both keep notes as Markdown files in git and let an AI agent work with them over MCP. They start from
opposite ends. Tolaria is a notes app: a person writes, and an agent helps (as of 2026-12-27). Svod is
an agent memory: agents write, and a person reads, corrects and approves. Facts about Svod come from
this repository. Facts about Tolaria come from its public repository, read on 2026-12-27; the app was
not installed or measured (see [Sources and date](#sources-and-date)).

## Which one fits

- **Take Tolaria** if you want to write and organise notes yourself, in an editor, on a computer or
  an iPhone (in beta, as of 2026-12-27).
- **Take Svod** if several agents share one memory and you need to know which agent wrote what, to
  approve it before others rely on it, and to undo it.
- **Both on one folder** is possible, because both read plain Markdown. Svod commits a change made on
  disk by another program as an external edit. This pairing was not tested.

## What both share

- **Markdown with YAML frontmatter.** Every note opens in any editor, with or without the tool. The
  same holds for Tolaria (as of 2026-12-27).
- **Git history.** Svod makes a commit for every change. Tolaria recommends git as its history and
  sync layer and also opens plain folders without it (as of 2026-12-27).
- **Wikilinks and named relations.** In both, a frontmatter field that holds a `[[link]]` is a
  relation with the name of the field. Svod took the idea from Tolaria (as of 2026-12-27).
- **An `AGENTS.md` in the vault.** Tolaria's `get_vault_context` returns it (as of 2026-12-27).
  Svod's `tree` does too, only when git history shows a person wrote it or
  moved it in from another vault.

## Side by side

| | Svod | Tolaria (as of 2026-12-27) |
|---|---|---|
| **Made for** | Shared memory for agents, checked by people | Personal and team notes, with an AI panel |
| **Where you write** | Any editor, the macOS app, or an agent; Svod is not a notes editor | Its own editor on macOS, Windows and Linux; iPhone and iPad in beta |
| **Agent interface** | 24 MCP tools, plus the local App API | An MCP server that reads, searches, creates and updates notes and steers the app |
| **Two writers at once** | `write` and `edit` can check the git revision the agent read; a mismatch is a conflict and nothing is written | `update_note` can check the file's modification time when the agent passes it |
| **Search** | Keyword and meaning, with a local model by default | Keyword |
| **Human approval** | With `agents[].requireReview`, an agent's facts, policies and procedures wait until a person approves them | Not found in its docs or MCP server |
| **Who wrote it** | Each commit names the agent, or the person with a `Svod-Agent` trailer; `blame` shows it per line | Git history and per-note diff in the app |
| **Rights per agent** | A token per agent with a role and vaults; optionally the folders it may write, its tools and an expiry date | Vault folders the user allows; a safe and a full mode for its AI panel; no per-agent rights found |
| **Undo** | `restore` for a deleted note, `svod-engine undo-agent` for what one agent changed and nobody changed since | Git history |
| **Sync** | Its own merge over a git remote; real conflicts are shown, never settled silently | Pull and push to a git remote from the app, with conflict resolution |
| **Licence** | Apache-2.0 | AGPL-3.0 |

## Where Tolaria is ahead

- **Writing.** A rich editor, tables, media previews, custom views and an inbox (as of 2026-12-27). Svod has none of
  these, and points you to the editor you already use.
- **Phones.** Tolaria has a beta for iPhone and iPad (as of 2026-12-27). Svod has no mobile app.
- **Start without a server.** Tolaria is one app to install (as of 2026-12-27). Svod is an engine that runs in the
  background, and agents connect to it.

## Where Svod differs

- **Memory with a lifecycle.** `remember` stores a typed memory that can be superseded, contradicted
  or expire, and recall leaves out what no longer holds
  ([ADR-0018](adr/0018-memory-fact-classification.md)).
- **A person decides.** Memories from an agent under review stay out of recall until approved.
- **Teams.** People and their agents get a role per vault
  ([ADR-0020](adr/0020-team-sharing-users-and-roles.md)).
- **An audit log.** Every change an agent makes over MCP is recorded, with the conflicts and most refusals;
  `svod-engine audit-verify` checks its hash chain.

Svod has gaps of its own, such as no encryption at rest: see [Known gaps](security-overview.md#known-gaps).

## Sources and date

Written 2026-12-27 from Tolaria's repository at commit `d336aeb`. Tolaria changes quickly, so check
its own pages before you decide.

- Tolaria: <https://tolaria.md/>, <https://github.com/refactoringhq/tolaria> (README, `mcp-server/`,
  `site/concepts/`, `docs/adr/0009`, `docs/adr/0010`, `docs/adr/0045`, `LICENSE`)
- Svod: this repository's [README](../README.md), [security overview](security-overview.md) and
  [LICENSE](../LICENSE)

Corrections are welcome.
