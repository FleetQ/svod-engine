# Svod vs git-backed Markdown memory servers (Krimto, Perenna, Saga)

⚠️ Krimto, Perenna and Saga are reported to be MCP servers that, like Svod, keep agent memory as
Markdown files in a git repository (as of 2026-11-29). If you are choosing between them, this page sets out what they have in common,
where Svod differs, and where they are ahead. It aims to be fair: facts about Svod come from this
repository. Every fact about Krimto, Perenna and Saga comes from research notes dated 2026-11-29
and 2026-12-01 and was not confirmed against the projects' own pages (see
[Sources and date](#sources-and-date)), so each one is marked ⚠️ together with the date it was
reported. Where the notes say nothing about a project, the cell says "not checked" rather than
guessing.

## What they share

- **Markdown in git.** Svod's store of record is a folder of ordinary `.md` files with frontmatter
  in a git repository. ⚠️ Krimto, Perenna and Saga are reported to store agent memory the same way
  (as of 2026-11-29).
- **MCP access.** Svod's agent interface is MCP. ⚠️ All three are reported to be MCP servers (as of
  2026-11-29).
- **Open source.** Svod is Apache-2.0. ⚠️ Krimto is reported as Apache-2.0 (as of 2026-12-01, not
  confirmed against its `LICENSE` file). ⚠️ Perenna and Saga are reported to be open source (as of
  2026-11-29); their licences were not checked.

## Where Svod differs

| | Svod | Krimto | Perenna | Saga |
|---|---|---|---|---|
| **Agent identity and roles** | A bearer token per agent; its `agentId` becomes the git commit author (or the person it is bound to, with a `Svod-Agent:` trailer) and its role (`WRITE` / `READ_ONLY`) decides which tools it is offered | ⚠️ Built-in user/team/org scopes; per-agent roles not checked (as of 2026-12-01) | ⚠️ Not checked (as of 2026-11-29) | ⚠️ Not checked (as of 2026-11-29) |
| **Review of agent-written memory** | Opt-in per agent (`requireReview`): its facts and policies wait `provisional` in the Memory review queue until a person approves them | ⚠️ Not checked (as of 2026-12-01) | ⚠️ Not checked (as of 2026-11-29) | ⚠️ Not checked (as of 2026-11-29) |
| **Agent audit log** | Append-only and hash-chained; `svod-engine audit-verify` checks the chain and exits 1 on tampering | ⚠️ Git history; a separate verifiable audit log not checked (as of 2026-12-01) | ⚠️ Git history; a separate verifiable audit log not checked (as of 2026-11-29) | ⚠️ Git history; a separate verifiable audit log not checked (as of 2026-11-29) |
| **Sync conflicts** | Surfaced at `/api/v1/conflicts` with both versions kept, never silently merged; a person settles them in the web viewer's Sync conflicts pane | ⚠️ Not checked (as of 2026-12-01) | ⚠️ Not checked (as of 2026-11-29) | ⚠️ Not checked (as of 2026-11-29) |
| **Search** | Hybrid BM25 + vector search fused with RRF, with in-process embeddings in one JVM | ⚠️ Not checked (as of 2026-12-01) | ⚠️ Not checked (as of 2026-11-29) | ⚠️ Not checked (as of 2026-11-29) |
| **Encryption at rest** | Not done by the engine itself; supported through host volume or full-disk encryption with a key you hold, see [security-overview.md](security-overview.md#encryption-at-rest) | ⚠️ Not checked (as of 2026-12-01) | ⚠️ Not checked (as of 2026-11-29) | ⚠️ Not checked (as of 2026-11-29) |
| **Web viewer** | A reference web viewer (`examples/web-viewer`) for browsing, editing, review, sync conflicts and trash | ⚠️ Not checked (as of 2026-12-01) | ⚠️ Not checked (as of 2026-11-29) | ⚠️ Not checked (as of 2026-11-29) |
| **Agent interface** | 23 MCP tools, usable from any MCP-capable agent | ⚠️ An MCP server; tool list not checked (as of 2026-12-01) | ⚠️ An MCP server; tool list not checked (as of 2026-11-29) | ⚠️ An MCP server; tool list not checked (as of 2026-11-29) |

What this means in practice: Svod keeps memory you can open, read, diff and `git clone`, and ⚠️
the other three are reported to as well (as of 2026-11-29). Svod also documents the controls a
shared deployment tends to need: who each agent is and what it may do, a person approving what
agents write, an audit log you can verify, and conflicts a person settles instead of a silent
merge. Whether Krimto, Perenna and Saga offer the same controls was not checked.

## Where they are ahead

- **One-line install.** ⚠️ They are reported to install with a single npm or Docker command (as of
  2026-11-29). Svod has no npm or Docker one-liner: you download a self-contained app-image (bundled
  runtime, no Java needed) or a native binary from its releases and write a config file.
- **A plugin marketplace.** ⚠️ They are reported to be listed in a plugin marketplace for coding
  agents (as of 2026-11-29), which makes them easier to find and add. Svod has no marketplace
  listing today.
- **Built-in scopes.** ⚠️ Krimto is reported to have user, team and organisation memory scopes out
  of the box (as of 2026-12-01). Svod separates memory by vault and by agent token
  instead, with per-vault grants for people when a vault is shared by a team.

## Sources and date

Written 2026-12-02. Every Krimto, Perenna and Saga fact on this page (storage, MCP access,
licences, scopes, install methods, marketplace listing) comes from research notes dated
2026-11-29 and 2026-12-01 and was not confirmed against the projects' own pages, so each one is
marked ⚠️. The notes did not give repository or site addresses that could be checked, so none
are linked here; look each project up by name and confirm the facts on its own pages before you
rely on them. Features and licences change.

- Model Context Protocol, which Svod speaks and ⚠️ the other three are reported to speak (as of
  2026-11-29): <https://modelcontextprotocol.io>
- Svod facts: this repository's [README](../README.md) feature tour, its
  [security overview](security-overview.md) and its [LICENSE](../LICENSE)

Corrections are welcome.
