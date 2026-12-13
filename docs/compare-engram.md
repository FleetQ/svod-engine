# Svod vs Engram

Svod lets several agents, or several people with their agents, share one memory vault of Markdown
files in git. ⚠️ Engram (rwnalds/engram) is reported to do the same (as of 2026-12-11). This
page compares the two for teams that share one memory and tries to be fair.
Facts about Svod come from this repository. The facts about Engram come from research notes of
2026-12-11. They were not checked against Engram's own pages yet (see
[Sources and date](#sources-and-date)), so each one is marked ⚠️ with that date.

## What they share

- **One shared Markdown vault in git for many agents.** In Svod, a vault is a git repository of
  Markdown notes that any number of agents read and write. ⚠️ Engram is reported to keep shared
  memory as Markdown in git as well (as reported 2026-12-11).
- **One MCP endpoint.** Svod serves 24 MCP tools over streamable HTTP from one engine.
  ⚠️ Engram is reported to give agents a single MCP endpoint too (as reported 2026-12-11).
- **A token per agent.** In Svod, each agent has its own bearer token. ⚠️ Engram is reported to
  issue a token per agent as well (as reported 2026-12-11).

## Where Svod differs

| | Svod | Engram |
|---|---|---|
| **History and rollback** | Every change is a git commit; `history` and `diff` work on every note, and `svod-engine undo-agent` reverts one agent's changes since a commit or a date | ⚠️ Not checked (as of 2026-12-11) |
| **Delete and restore** | `delete` is a soft delete that moves the note to `.trash/` with a commit; the `restore` MCP tool brings it back | ⚠️ Not checked (as of 2026-12-11) |
| **Who wrote it** | Each agent has its own bearer token and becomes the git commit author (an agent bound to a person commits as that person with a `Svod-Agent:` trailer); every MCP write, every call refused by a per-vault grant role and every rate-limited call goes to a hash-chained, append-only audit log | ⚠️ A token per agent; commit authorship and audit log not checked (as of 2026-12-11) |
| **Review** | Set per agent with `requireReview`; held facts, policies and procedures wait in the Memory review queue until a person approves them | ⚠️ Not checked (as of 2026-12-11) |
| **Roles and access** | People have personal keys, an `admin` flag and per-vault grants; an agent can be bound to a person and given a role per vault (`reader` / `writer` / `maintainer`) ([ADR-0020](adr/0020-team-sharing-users-and-roles.md)) | ⚠️ Google sign-in; roles not checked (as of 2026-12-11) |
| **Search** | Hybrid search: BM25 full-text plus vectors, fused with RRF | ⚠️ Reported as MiniSearch full-text search only (as of 2026-12-11) |
| **Contradictions** | `remember` compares a new memory with stored memory of the same type and subject, but the engine ships no LLM adjudicator, so a close-but-different pair is stored with `needs-review: true` rather than named a contradiction; a `contradicts:` link keeps both sides, and `svod-engine lint` reports contradictions that are still open | ⚠️ Reported to check for contradictions when memory is written (as of 2026-12-11) |

What this means in practice: if your team needs to answer "which agent changed this, when, and
how do we roll it back?" from git history and an audit log, Svod does that today.

## Where Engram fits better

- **Google sign-in.** ⚠️ Engram is reported to support Google sign-in (as reported 2026-12-11).
  Svod has no SSO: agents and people authenticate with bearer tokens and personal keys.
- **One-click deploy.** ⚠️ Engram is reported to offer one-click deploys to Railway and Render
  (as reported 2026-12-11). Svod has no hosted tier and no one-click deploy template: you run
  the engine yourself.
- **Contradiction checks at write time.** ⚠️ Engram is reported to check for contradictions when
  memory is written (as reported 2026-12-11; whether on every write was not checked). Svod ships
  no contradiction detector: `remember` flags a close-but-different memory with `needs-review: true`,
  and a `contradicts:` link is left to `svod-engine lint` and a person.

## Sources and date

Written 2026-12-12. Every Engram fact on this page comes from research notes and was not checked
against Engram's own pages when this page was written, so each one is marked ⚠️. Features
change; check them on Engram's pages before you rely on them:

- Engram (research of 2026-12-11): <https://github.com/rwnalds/engram>
- Svod facts: this repository's [README](../README.md) feature tour and
  [ADR-0020](adr/0020-team-sharing-users-and-roles.md)

Corrections are welcome.
