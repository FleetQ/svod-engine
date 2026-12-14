# Svod vs Engram

This page is for teams where several agents or people share one memory vault. Facts about Svod come
from this repository. Facts about Engram come from research notes of 2026-12-11 and have not been
checked against Engram's own pages, so each one is marked ⚠️ with that date. The page makes no other
claims about Engram.

## What they share

- **A shared vault of Markdown in git for many agents.** Svod keeps one vault that every agent reads
  and writes. ⚠️ Engram is reported to do the same (as reported 2026-12-11).
- **One MCP endpoint.** Svod serves its 24 MCP tools from one endpoint. ⚠️ Engram is reported to give
  agents one MCP endpoint (as reported 2026-12-11).
- **A token per agent.** Svod gives each agent its own bearer token. ⚠️ Engram is reported to use a
  token per agent (as reported 2026-12-11).

## Where Svod differs

| | Svod | Engram |
|---|---|---|
| **History and rollback** | Every change is a git commit; `history` and `diff` show it, and `svod-engine undo-agent` reverts one agent's changes since a commit or date | ⚠️ Not checked (as of 2026-12-11) |
| **Delete and restore** | Delete is a soft delete into `.trash/`, and the `restore` MCP tool brings a note back | ⚠️ Not checked (as of 2026-12-11) |
| **Who wrote it** | A bearer token per agent, the git commit author, and a hash-chained append-only audit log | ⚠️ Token per agent reported (as of 2026-12-11) |
| **Review** | Set per agent with `requireReview`; held writes wait in the Memory review queue | ⚠️ Not checked (as of 2026-12-11) |
| **Roles and access** | Users, roles and per-vault grants, see [ADR-0020](adr/0020-team-sharing-users-and-roles.md) | ⚠️ Not checked (as of 2026-12-11) |
| **Search** | Hybrid BM25 plus vectors, fused with RRF | ⚠️ MiniSearch full-text only, as reported (as of 2026-12-11) |
| **Contradictions** | `remember` keeps both sides with a `contradicts:` link, and `svod-engine lint` reports them | ⚠️ Reported to check for contradictions on write (as of 2026-12-11) |

## Where Engram fits better

- ⚠️ **Google sign-in** is reported for Engram (2026-12-11). Svod has no SSO and uses bearer tokens.
- ⚠️ **One-click Railway or Render deploy** is reported for Engram (2026-12-11). Svod has no hosted
  tier, so you run the JVM yourself.
- ⚠️ **Contradiction checks at write time** are reported for Engram (2026-12-11). Svod records a
  contradiction when `remember` is called and reports it with `svod-engine lint`.

## Sources and date

- Svod: this repository, its README and [the decision guide](choose-memory-tool.md).
- Engram: <https://github.com/rwnalds/engram>, research notes of 2026-12-11, not checked against the
  project's own pages.
