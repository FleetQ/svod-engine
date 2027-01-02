# Svod examples

Reference integrations and demos for the Svod engine. These are **examples**, not
supported product surfaces.

## Reference web viewer — `web-viewer/` ✅ built

A trivial, dependency-free web viewer (`index.html` + `style.css` + `app.js`, no build step)
that tells the Svod story in one screen:

> **Watch agents write, then `git diff` their memory.**

It consumes the engine's **App API + WebSocket** (`agent.activity`, `commit.created`,
`index.updated`, …) to show a live, per-agent activity feed; click any change to see the
colorized `git diff` of that write.
When it connects, reconnects or switches vault, the feed is filled from the latest 50 commits (`GET /api/v1/changes`).
A **Memory review** pane lists the review queue (`GET /api/v1/memory/review`) and approves, declines
or reopens a memory through `POST /api/v1/memory/review` with its `expectedRevision`. A waiting row
opens to the full note beside the one it supersedes or contradicts, with changed lines marked for
supersedes; approval applies to the version shown. **Edit** corrects a waiting memory's text (not its
frontmatter), and **Save and approve** writes it through `PUT /api/v1/file` and then approves the saved
revision, as two commits. A waiting row also says who made the note's latest
change and how many whole days it has waited since. It has an optional reason field, sent as `reason`
with that row's Approve or Decline and stored in the note as `review_reason` (App API contract 0.44.0).
Ticked rows (or **Select all shown**, which skips needs-review and contradicting ones) can be approved
or declined together after one confirmation; each is still its own request and commit. A memory with an
unsaved correction cannot be approved, alone or in a batch, until the correction is saved or cancelled.
**Later** (or **Later selected**) sets waiting memories aside until the **Later until** date, a week ahead unless
changed: action `defer` with `until`. The row keeps its status, stays listed and counted, and moves to the end of
the queue with its return date until that day (UTC). **Select all shown** skips such rows. Agents with write access
can write the `deferred_until` and `deferred_by` keys themselves; those rows stay listed and counted too. A defer is
a commit, so it restarts the wait shown by `waitDays`, `review-digest` and the `lint` `pending-review` finding.
A link ending in `#review=<path>` opens that memory's row and decides nothing; the engine returns it as
`reviewUrl` from `remember` and `extract_memories` when the memory waits for review. The field is absent when
no viewer is served, the engine binds a wildcard address, `publicMcpUrl` is set, or the memory is not in the
default vault. If the row is not listed, the pane says so.
A link ending in `#note=<path>&vault=<id>` opens that note in that vault, and **Copy link** in the open note's
header copies one. The link holds no key: the reader needs their own access to that vault. A link copied from a
`127.0.0.1` engine works only on that machine, and it opens the note as it is now, not as it was when copied.
A collapsed **Recently decided** section lists approved and declined memories, newest decision first, with
status, reviewer, time and reason (`GET /api/v1/memory/review/decided`, App API contract 0.46.0). Its
**Reopen** button also works after a page reload.
A **Rules** pane lists the active policies, preferences and procedures of the vault, grouped by type
(`GET /api/v1/memory/rulebook`, up to 200), and a row opens its note. A listed rule was not necessarily reviewed
by a person.
**Add a rule** in that pane writes a policy, preference or procedure, with an optional subject, as
`memory/‹type›/rule-‹hash›.md`. It makes two commits: a create-only `PUT /api/v1/file` of a provisional note, then
an approval of exactly that revision (`POST /api/v1/memory/review`). It never overwrites a note: the same type and
text sent again is refused. Someone who is not one of the folder's approvers can save the rule, but it stays in
**Memory review**, not active, until an approver decides. On a local engine without a key both commits are by
`svod-ui`; with a personal key they are under that person's name.
**Retire**, on an open active memory and on each Rules row, hides the memory from recall with an optional reason. It
sends the decline action with the revision on screen, so the memory is listed under **Recently decided**, where it can
be reopened. Private, expired and session notes are not offered. Someone who may not decide the memory (a reader, or
not one of the folder's approvers) gets the engine's 403 shown as a message.
A read-only **Browse** pane shows the vault's folders and files as a tree (`GET /api/v1/tree`) with a note count
per folder, each note's memory type and a summary of types; a note opens on click. Folders start closed and show
200 entries at a time. It follows the vault picker and reloads on commits. Private notes show no type, because
they are never indexed, and are counted as without a type.
A read-only **Vault health** pane, for engine admins only, lists the findings of `GET /api/v1/lint` with their fix
hints, and a finding opens its note. It follows the vault picker and loads on connect, on a vault switch and on
**Refresh**, not on live events. The secret, orphan, code-reference and unapproved checks remain CLI only.

### Run it

These files are built into the engine. Start it and open the App API root:

```sh
open http://127.0.0.1:7517/
```

To serve your own copy instead, for example while you edit these files, set `webViewerPath` to its folder:

```jsonc
// config.json
{ "...": "...", "webViewerPath": "/Users/you/htdocs/svod/examples/web-viewer" }
```

The engine serves it **same-origin** (so its WebSocket + fetch need no CORS). It is on when `localAdmin` is
true; a shared engine (`localAdmin: false`) serves it only with `webViewer: true` or a `webViewerPath`.
`webViewer: false` turns it off. You can also point the endpoint box at any reachable engine.
See [ADR-0008](../docs/adr/0008-reference-web-viewer.md).

## Obsidian review plugin — `obsidian-review-plugin/`

A dependency-free Obsidian plugin (`manifest.json`, `main.js`, `styles.css`) that lists the memory
review queue in a side view, shows the last change and approves, declines or reopens a memory, with an
optional reason on a waiting one.

1. Copy the three files to `<vault>/.obsidian/plugins/svod-memory-review/`.
2. Turn on "Svod memory review" under Settings → Community plugins.
3. Set the engine URL and, if needed, an API key with write access.

See [docs/obsidian.md](../docs/obsidian.md#review-memory-in-obsidian).

## Monitoring — `monitoring/`

Prometheus alert rules, a scrape config and a Grafana dashboard for the engine's `/metrics` endpoint.
See [monitoring/README.md](monitoring/README.md).

## Layered memory config — `layered-memory/`

An org / team / personal vault layout with a read-only org vault, per-vault agent roles and `writePaths`.
See [Layered memory](../docs/layered-memory.md).

## Shared engine in a container — `docker-compose/`

A sample config with container paths, file-based secrets and git backup for a shared engine.
See [docker-compose/README.md](docker-compose/README.md).

## Agent frameworks

Copy-paste MCP setups for LangGraph / LangChain, the OpenAI Agents SDK, the Vercel AI SDK and Mastra
live in [Use Svod from your agent framework](../docs/integrations-agent-frameworks.md). Each one
connects to the engine's MCP endpoint with a bearer token and calls `search` and `remember`.

## Retrieval eval

[`golden.sample.jsonl`](golden.sample.jsonl) is a commented example golden set for
`svod-engine eval <config.json> <golden.jsonl>`, which scores search on your own vault (engine stopped).
Replace its paths with notes from your vault. Format, metrics and baseline numbers:
[Retrieval quality](../docs/retrieval-quality.md).

## FleetQ integration

FleetQ attaches to Svod like any other MCP client — a first-party *reference* integration
and proof point, **not** an embedded client. The engine itself stays FleetQ-agnostic (see
[ADR-0002](../docs/adr/0002-repo-split-and-license.md)). The FleetQ example will live here
once the MCP server (Step 3) is in place.

## Claude Code hooks — `claude-code-hooks/`

Opt-in session-start and session-end hooks for Claude Code: load the vault's active rules, and send the
finished session for review; see [claude-code-hooks/README.md](claude-code-hooks/README.md).

## Vault CI — `vault-ci/`

A GitHub Actions workflow and a git pre-push hook that run `svod-engine lint --json` on a vault repository; see [vault-ci/README.md](vault-ci/README.md) and [docs/vault-ci.md](../docs/vault-ci.md).
