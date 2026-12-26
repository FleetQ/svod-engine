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
| **History and rollback** | Every change is a git commit; `history` and `diff` show it, and `svod-engine undo-agent` previews, then reverts, one agent's changes since a commit or date | ⚠️ Not checked (as of 2026-12-11) |
| **Delete and restore** | Delete is a soft delete into `.trash/`, and the `restore` MCP tool brings a note back | ⚠️ Not checked (as of 2026-12-11) |
| **Who wrote it** | A bearer token per agent, the git commit author, and a hash-chained append-only audit log | ⚠️ Token per agent reported (as of 2026-12-11) |
| **Review** | Set per agent with `requireReview`; that agent's fact, policy and procedure memories wait in the Memory review queue | ⚠️ Not checked (as of 2026-12-11) |
| **Roles and access** | Users, roles and per-vault grants, see [ADR-0020](adr/0020-team-sharing-users-and-roles.md) | ⚠️ Not checked (as of 2026-12-11) |
| **Search** | Hybrid BM25 plus vectors, fused with RRF | ⚠️ MiniSearch full-text only, as reported (as of 2026-12-11) |
| **Contradictions** | `remember` checks a new memory at write time and keeps both sides with a `contradicts:` link; a plain `write` is not checked; `svod-engine lint` reports linked contradictions still open | ⚠️ Reported to check for contradictions on write (as of 2026-12-11) |

## Where Engram fits better

- ⚠️ **Google sign-in** is reported for Engram (2026-12-11). Svod has no built-in
  Google sign-in button; people on the App API can use an OIDC ID token from a configured identity
  provider or a personal API key, there is no SAML or SCIM, and MCP agents use bearer tokens.
- ⚠️ **One-click Railway or Render deploy** is reported for Engram (2026-12-11). Svod has no hosted
  tier, so you run the JVM yourself.
- ⚠️ **Contradiction checks on every write** are reported for Engram (2026-12-11). Svod checks only
  memories written through `remember`; a plain `write` is not checked, and `svod-engine lint` only
  reports contradictions that already carry a `contradicts:` link.

## Sources and date

- Svod: this repository, its README and [the decision guide](choose-memory-tool.md).
- Engram: <https://github.com/rwnalds/engram>, research notes of 2026-12-11, not checked against the
  project's own pages.
