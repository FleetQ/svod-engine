# Layered memory: org, team and personal vaults

This guide shows how to build three memory layers in one Svod engine with features that already exist: several
vaults, a role per vault for each agent, a read-only org vault and `writePaths`. It ends with a checklist you can
run to prove the layers behave as described, and says plainly what Svod does not do.

## The three layers

| Layer | Vault | Who writes | What it holds |
|---|---|---|---|
| Org | `org` | People only. The vault is `readOnly`, so agents can read it and never change it. | Reference material that people curate: policies, glossary, standards. |
| Team | `team` | Agents with the `writer` role, and people. | Shared notes and memories the whole team's agents use. |
| Personal | `personal` | One person's agent, with the `maintainer` role. | That person's own notes and memories. |

A layer is just a vault with its own git repository. What differs is who gets which role on it.

## Example config

The file is [examples/layered-memory/config.json](../examples/layered-memory/config.json). It is a loopback
config, so it needs no TLS and no `users`. The tokens are placeholders.

```json
{
  "vaults": [
    { "id": "org", "path": "/srv/svod/org", "name": "Org reference", "readOnly": true },
    { "id": "team", "path": "/srv/svod/team", "name": "Team memory" },
    { "id": "personal", "path": "/srv/svod/alice", "name": "Alice personal" }
  ],
  "defaultVault": "personal",
  "agents": [
    {
      "token": "sva_placeholder-token-for-alice-claude",
      "agentId": "alice-claude",
      "role": "WRITE",
      "name": "Alice's agent",
      "vaults": [
        { "vault": "personal", "role": "maintainer" },
        { "vault": "team", "role": "writer" },
        { "vault": "org", "role": "reader" }
      ],
      "writePaths": ["memory", "messy", "projects/alpha", "inbox"]
    },
    {
      "token": "sva_placeholder-token-for-ci-bot",
      "agentId": "ci-bot",
      "role": "READ_ONLY",
      "name": "CI bot",
      "vaults": [
        { "vault": "team", "role": "reader" },
        { "vault": "org", "role": "reader" }
      ]
    }
  ]
}
```

- `readOnly: true` on `org` makes the engine refuse every write tool on that vault for every MCP agent, whatever
  its role. Even a `maintainer` grant cannot write there.
- Each `vaults` entry is `{vault, role}` with `reader`, `writer` or `maintainer`. `alice-claude` maintains
  `personal`, writes to `team` and reads `org`. `ci-bot` only reads.
- The order of `vaults` matters: the first entry is the agent's primary vault, used when a call leaves out
  `vault`. `defaultVault` only applies to agents with no `vaults` list. Put the vault the agent should write to
  first, never the read-only `org`. Here `alice-claude` defaults to `personal` and `ci-bot` to `team`.
- `writePaths` limits the folders where an agent may write. Today one list applies to every vault the agent is
  granted. Reads are not limited. Keep `memory` in the list so `remember` can store memories (it writes under
  `memory/` unless you pass an `into` folder). Keep `messy` in the list so the `maintainer` can `promote` drafts,
  because `promote` moves a note out of `messy/` and checks both paths.
- The global `role` of `ci-bot` is `READ_ONLY`, so its `tools/list` shows only the reading tools.

For a shared engine, add the people. Each person gets a `users` entry with `grants` (`reader` or `editor` per
vault), and an agent is bound to its person with `agents[].user`. A non-loopback engine also needs TLS and
`localAdmin` set to `false`. See the team section of the [README](../README.md#run-one-shared-engine-for-a-team)
and the [central-instance runbook](runbook-central-instance.md). Give people `editor` on `org` only if they curate it.

## How an agent reads each layer

Each MCP call takes an optional `vault` argument. When it is left out, the agent's primary vault (the first
entry of its `vaults` list) is used. An agent is refused any vault it is not granted.

The `search` and `context_pack` MCP tools both take it. Search the org layer:

```json
{ "name": "search", "arguments": { "vault": "org", "query": "incident severity levels" } }
```

Build a context pack from the team layer:

```json
{ "name": "context_pack", "arguments": { "vault": "team", "query": "alpha release checklist" } }
```

With no `vault`, the same calls read the agent's primary vault. A call reads one vault at a time. To use all
three layers, the agent makes one call per layer.

## Publishing changes to the org layer

Agents cannot change `org`, so people do. Options:

- A person with an `editor` or `admin` key edits notes through the App API or the web viewer.
- Edit the vault's git repository directly and let the engine pick the change up.
- Replicate the vault from a curated remote with two-way sync. With `syncBranch` set, the engine syncs
  through a plain branch such as `main`, so people can push their changes there with plain git. See
  [the runbook](runbook-central-instance.md#sync-through-a-plain-branch-syncbranch). Backup is
  push-only and does not bring changes in.

`readOnly` stops MCP agents only. It is not an App API or filesystem lock; see the
[security overview](security-overview.md#authentication-and-access-control).

## What Svod does not do

- **No revision pin.** There is no setting that pins a vault to a git revision. A read-only org vault changes
  whenever people with editor or admin keys, direct edits to its git repository, sync or source sync change it.
  Git history and the `history` tool give you the audit trail, so you can see what changed and when.
- **No merged search.** An MCP call reads one vault, chosen by its `vault` argument. There is no single call
  that searches or packs context across several layers.
- **No filesystem lock.** `readOnly` is enforced on MCP calls, not on the files.

## Verification checklist

- [ ] A write to `org` is refused for every agent, the `maintainer` included.
- [ ] `ci-bot` gets no write tools in `tools/list`.
- [ ] A `remember` by `alice-claude` with no `vault` lands in `personal` under `memory/`.
- [ ] A write by `alice-claude` outside `memory`, `messy`, `projects/alpha` and `inbox` is refused and shows in the audit trail.
- [ ] A `search` on `org` works for both agents.
- [ ] A `search` on a vault the agent is not granted is refused.
- [ ] `svod-engine doctor <config.json>` reports no `FAIL` lines.
- [ ] When an agent is bound to a user, `git log` in `team` shows the person as author, with a `Svod-Agent:` trailer.

## Next steps

- [Run one shared engine for a team](../README.md#run-one-shared-engine-for-a-team) in the README.
- [Central team instance runbook](runbook-central-instance.md).
- [ADR-0020: team sharing, users and roles](adr/0020-team-sharing-users-and-roles.md).
