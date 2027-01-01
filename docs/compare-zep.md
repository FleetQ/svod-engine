# Svod vs Zep

Both Svod and Zep give agents a memory for how to do things (procedures), and both let a person
approve it before agents rely on it (⚠️ for Zep, as reported 2026-11-04 and 2026-11-30). This page compares the two and tries to be fair. Facts about
Svod come from this repository. The facts about Zep come from research notes of 2026-11-04 and
2026-11-30. They were not checked against Zep's own pages yet (see [Sources and date](#sources-and-date)),
so each one is marked ⚠️ with the date it was reported.

## What they share

- **Procedural memory.** In Svod, a `type: procedure` note holds the ordered how-to steps for a
  `subject`; `context_pack` with `enumerate=true` `type=procedure` loads them all. ⚠️ Zep is
  reported to offer Agent Skills, generally available since 2026-11-04 and free on all plans until
  2027-01-04.
- **A person approves before agents rely on a memory.** In Svod, an agent with `requireReview` set
  has its facts, policies and procedures held `provisional` in the Memory review queue
  (`GET`/`POST /api/v1/memory/review`, or the web viewer's Memory review pane) until a person
  approves them. ⚠️ Zep is reported to let people approve skills in its dashboard (as of 2026-11-30).

## Where Svod differs

| | Svod | Zep |
|---|---|---|
| **History** | Every change is a git commit; `history`, `diff` and `blame` work on every procedure note. A new `active` procedure version revokes the previous one and links to it when the similarity search finds it or `supersedes` names it (when an agent's version waits for review, this happens when a person approves it) | ⚠️ Not checked (as of 2026-11-30) |
| **Past state** | `search` and `context_pack` with `asOf` return the notes in force at a past date, judged by commit time | ⚠️ Reported to track how facts change over time (as of 2026-11-30) |
| **Who wrote it** | Each agent has its own bearer token, and the agent (or the person it is bound to, with a `Svod-Agent:` trailer) becomes the git commit author; every MCP action goes to a hash-chained, append-only audit log | ⚠️ Not checked (as of 2026-11-30) |
| **Review** | Set per agent with `requireReview` (agents without a setting use `memory.requireReview`, off by default); held writes wait in the Memory review queue | ⚠️ Skill approval in the Zep dashboard (as of 2026-11-30) |
| **Where it runs** | On your machine or your own server: one JVM process, embeddings in-process | ⚠️ Hosted service (as of 2026-11-30) |
| **Store of record** | Markdown files in a git repository, readable in any editor | ⚠️ A temporal knowledge graph (Graphiti) with vector search (as of 2026-11-30) |
| **Agent interface** | 24 MCP tools, plus the local App API (contract 0.50.0) | ⚠️ SDKs and API; MCP not checked (as of 2026-11-30) |
| **Content rules** | Opt-in `secretScanning` blocks a note write that contains a key or token; opt-in `personalDataScanning` sends agent writes that add emails, phone numbers, IBANs or card numbers to the Memory review queue | ⚠️ Typed content policies on the Enterprise plan (as of 2026-11-30) |
| **Licence** | Apache-2.0 | ⚠️ Not checked; Graphiti is reported to be Apache-2.0 and Zep Cloud proprietary (as of 2026-11-30) |

What this means in practice: if you want to answer "who changed this procedure, when, and who
approved it?" with git history and an audit log on your own machine, Svod does that today.

Moving over? See [Moving from Zep](migrate-from-zep.md).

## Where Zep fits better

- **A hosted dashboard and zero ops.** ⚠️ Zep is a hosted service with a dashboard where people
  approve skills (as of 2026-11-30). Svod has no hosted tier: you run the engine yourself, and
  review happens in the reference web viewer or through the App API.
- **A managed temporal knowledge graph.** ⚠️ Zep's store is reported to be a temporal knowledge
  graph (Graphiti) that tracks how facts change over time (as of 2026-11-30). Svod stores Markdown
  notes with links; its graph features are built from those notes, not a managed temporal graph. Its `asOf`
  uses the time a change was committed (or merged, when it came in through a sync merge); there is
  no separate valid-time for when a fact became true in the world.
- **Content policies as a plan feature.** ⚠️ Zep is reported to offer typed content policies on its
  Enterprise plan (as of 2026-11-30). Svod has two fixed, opt-in scanners, not configurable
  policies.

## Sources and date

Written 2026-12-05. Every Zep fact on this page comes from research notes and was not checked
against Zep's own pages when this page was written, so each one is marked ⚠️. Features and plans
change; check them on Zep's pages before you rely on them:

- Zep (reported 2026-11-04 and 2026-11-30): <https://www.getzep.com> and <https://help.getzep.com>.
  Agent Skills GA reported 2026-11-04, free until 2027-01-04; skill approval and Enterprise content
  policies reported 2026-11-30.
- Svod facts: this repository's [README](../README.md) feature tour and its [LICENSE](../LICENSE)

Corrections are welcome.
