# Evaluate Svod in one day: a proof-of-concept plan

This page is a time-boxed plan for a buyer or team champion. You will set Svod up, connect two agents, review a
memory, roll an agent back, check isolation, back up, import and verify. Every step has a pass and a fail
criterion. At the end you have a filled scorecard you can forward.

## Before you start

Bring:

- One machine you can reach from your agents.
- A JDK, or a release binary of `svod-engine` (see [Download & install](../README.md#download--install)).
- Two MCP clients, or two sessions of one client, so each agent can use its own token.
- An existing memory export, if you have one (Mem0, ChatGPT, Claude.ai or Claude Code memory).
- A checkout of this repository, for the reference web viewer in `examples/web-viewer`.

## Plan for the day

| When | Steps |
| --- | --- |
| Morning | 1. Install and check the setup; 2. Connect two agents; 3. Write and review a memory; 4. Search |
| Afternoon | 5. Roll back; 6. Check agent isolation; 7. Back up and restore; 8. Import existing memory; 9. Lint and verify |

## 1. Install and check the setup

About 20 minutes.

```sh
svod-engine init ~/svod-poc
svod-engine doctor ~/svod-poc/config.json
```

`init` writes `~/svod-poc/config.json` and never overwrites an existing one. `doctor` is a read-only setup check.
Pass when `doctor` exits 0. For client setup see [Connecting clients](connect-clients.md).

To try Svod on sample data first, add `--demo`:

```sh
svod-engine init ~/svod-demo --demo
```

This also seeds a few linked sample notes, one note waiting in Memory review and one duplicate that
`svod-engine lint` reports. It never overwrites an existing config or a non-empty vault folder.

## 2. Connect two agents

About 45 minutes. Replace the agent entry `init` wrote with two agents. Agent A sends its memories to review.
Agent B can write only under `projects/poc`. The tokens below are placeholders: use your own random values.

```json
{
  "agents": [
    {
      "token": "sva_placeholder-token-for-agent-a",
      "agentId": "agent-a",
      "role": "WRITE",
      "name": "Agent A",
      "requireReview": true
    },
    {
      "token": "sva_placeholder-token-for-agent-b",
      "agentId": "agent-b",
      "role": "WRITE",
      "name": "Agent B",
      "writePaths": ["projects/poc"]
    }
  ],
  "webViewerPath": "/path/to/your/checkout/examples/web-viewer"
}
```

Keep the other keys `init` wrote (vault path and ports). Start the engine with `svod-engine ~/svod-poc/config.json`.
Connect each client with its own token, as described in [Connecting clients](connect-clients.md). Pass when both
agents list their tools.

## 3. Write and review a memory

About 30 minutes. Ask agent A to remember a fact. It calls the `remember` tool, and the memory waits in the
Memory review queue. While it waits, the `context_pack` tool must not return it. Approve it in the web viewer, or
with the App API. List the queue, then post the path, the action and the revision back (see
[Reviewed memory in 10 minutes](quickstart-reviewed-memory.md)):

```sh
curl http://localhost:7517/api/v1/memory/review
curl -X POST http://localhost:7517/api/v1/memory/review \
  -H 'Content-Type: application/json' \
  -d '{"path": "‹path from the list›", "action": "approve", "expectedRevision": "‹revision from the list›"}'
```

Pass when `git log` on the note in the vault shows the write commit attributed to agent A, followed by a
separate approval commit.

## 4. Search

About 20 minutes. From agent B, use the `search` and `context_pack` tools to find the note you approved.
Pass when both tools return it.

## 5. Roll back

About 30 minutes. First give agent A something to undo: ask it to write a plain scratch note, for example
`messy/poc-scratch.md`, with the `write` tool. Review only applies to memories from `remember`, so this note is
stored at once and nobody else changes it.

Then stop the engine: `undo-agent` runs with the engine stopped. Preview, then apply:

```sh
svod-engine undo-agent ~/svod-poc/config.json agent-a --since 2026-01-01
svod-engine undo-agent ~/svod-poc/config.json agent-a --since 2026-01-01 --apply
```

Without `--apply` nothing changes. `--apply` makes one new commit and does not rewrite history. A note that
someone else changed after the agent is skipped and listed, not reverted: the memory you approved in step 3 is
such a note, so it stays. The scratch note is reverted: a note the agent created moves to `.trash/`. Restart the engine and check the result with the `history` tool. Note that the
`restore` tool brings a deleted note back from `.trash/`. It is not a backup restore.

## 6. Check agent isolation

About 30 minutes. Each agent has a `role`, a list of `vaults` and an optional `writePaths`. Ask agent B to write a
note outside `projects/poc`: it is refused. Ask it to write inside `projects/poc`: that works. Agent B can still
read notes elsewhere, because `writePaths` limits writes, not reads. For the full model see
[Security overview](security-overview.md). Pass when the outside write is refused and the inside write succeeds.

## 7. Back up and restore

About 45 minutes. Configure the per-vault backup and run backup now, as described in the
[runbook](runbook-central-instance.md#11-per-vault-backup-adr-0014). The backup is the vault's branch on the
remote ref `refs/svod/backup/‹vaultId›`.

To prove you can restore, use plain git. Fetch that ref into an empty directory, then point a second config at
that directory as its vault:

```sh
git init restored-vault
git -C restored-vault fetch ‹backup remote URL› refs/svod/backup/‹vaultId›:refs/heads/restored
git -C restored-vault checkout restored
```

The fetch goes into a new branch, because git refuses to fetch into the branch an empty repository already has
checked out (often `main`).

The vault backup holds notes and history only. The config and the tokens are not in it: back them up separately.
There is no restore subcommand; restoring is a git fetch. Stop the first engine before you start the second one,
or give the second config its own `appApiPort` and `mcpPort`. Pass when a second engine started on the restored
folder finds the approved note.

## 8. Import existing memory

About 30 minutes. Use the import command that matches your export. With `--review`, imported notes wait in the
review queue instead of going live. Stop the engine first.

```sh
svod-engine import-chat-memory ~/svod-poc/config.json ‹export› --from chatgpt --review
```

For a Claude.ai export use `--from claude`. For a Mem0 export use the `import-mem0` subcommand, which also takes `--review`. See
[Migrate from ChatGPT and Claude.ai memory](migrate-from-chatgpt-claude-memory.md) and
[Migrate from Mem0](migrate-from-mem0.md). Pass when the imported notes appear in the review queue or the vault.

## 9. Lint and verify

About 15 minutes, with the engine stopped:

```sh
svod-engine lint ~/svod-poc/config.json
svod-engine audit-verify ~/svod-poc/config.json
```

Pass when both exit 0.

## Pass/fail scorecard

Fill in one line per step and forward the table to your team.

| Step | Pass | Fail |
| --- | --- | --- |
| 1 Install and check | `doctor` exits 0 | `doctor` reports a FAIL line |
| 2 Connect two agents | Both agents connect with their own token | An agent is rejected or sees the other's identity |
| 3 Write and review | Agent A's memory waits, is hidden from `context_pack`, then is approved; the write commit is attributed to A | The memory is live without approval, or the write commit is not attributed to A |
| 4 Search | `search` and `context_pack` from agent B find the approved note | The note is not found, or a provisional note is returned |
| 5 Roll back | Preview lists the scratch note to revert and the approved memory as skipped; `--apply` adds one commit that moves the scratch note to `.trash/` | The scratch note is not reverted, the approved memory is reverted, or history is rewritten |
| 6 Isolation | Write outside `projects/poc` is refused; inside succeeds | Agent B writes outside its path |
| 7 Back up and restore | A second engine on the fetched backup finds the note | The backup ref is missing or the restored vault lacks the note |
| 8 Import | Imported notes appear, in review when `--review` is used | The import fails or notes go live despite `--review` |
| 9 Lint and verify | `lint` and `audit-verify` both exit 0 | Either exits non-zero |

## Next steps

- [Central instance runbook](runbook-central-instance.md): run Svod for a team.
- [Security questionnaire](security-questionnaire.md): pre-answered vendor review questions.
- [Cost of ownership](cost-of-ownership.md): what self-hosting costs.
- [Sizing a shared engine](sizing.md): tiers, scaling signals and when to split vaults.
- [Adoption playbook](adoption-playbook.md): the first four weeks after a passed proof of concept.
- [FAQ](faq.md): short answers to common buyer questions.
