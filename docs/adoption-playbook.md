# Adoption playbook: the first four weeks

This page is for a team lead whose team has passed the one-day proof of concept in [Evaluate Svod in one day](evaluate-svod.md) and now wants to roll Svod out for real. It is a four-week plan. Each week adds one control, names the `svod-engine` command that checks it, and ends with something you can look at. Week 4 ends in a go/no-go call.

The plan assumes one shared engine, one default vault and a handful of agents. Do the weeks in order; each one builds on the last.

## Before week 1

Run the setup check on the shared engine and fix anything it reports. The engine setup itself is in [Central instance runbook](runbook-central-instance.md).

```
svod-engine doctor <config.json>
```

Name one person who owns the Memory review queue for the whole four weeks, and one backup for holidays. Most failures at the end of this page start with a queue that nobody owns.

## Week 1: one agent, with review on

Pick one agent and set `"requireReview": true` on it, as in [Quickstart: reviewed memory](quickstart-reviewed-memory.md). Its fact, policy and procedure memories then wait in the Memory review queue until a person approves or declines them.

- A person opens Memory review every working day and approves or declines every waiting note.
- Keep the rollback ready: `svod-engine undo-agent <config.json> <agent> --since <date>` shows what the agent changed since a date, and reverts it when you add `--apply`. It runs with the engine stopped.

At the end of the week you should have a feel for what this agent writes and how much of it is worth keeping.

## Week 2: one token per agent, and narrow access

Give every agent its own token, as described in [Connect clients](connect-clients.md). Agents that share a token cannot be told apart in the audit log or in the agent report.

Then narrow each agent in its config entry:

- Per-vault roles in the agent's `vaults` list, so an agent only has the access its job needs. See [Layered memory](layered-memory.md).
- `writePaths`, so every write tool refuses a path outside the folders the agent works in. See [Layered memory](layered-memory.md).
- The `tools` allowlist, so the agent is only offered the tools it needs. See [Connecting an LLM agent](../README.md#connecting-an-llm-agent) in the README.
- Optionally `expiresAt` for a temporary agent, such as a contractor's or a one-month pilot's. From that instant the token is refused. See [Offboarding agents](offboarding-agents.md).

Check the result with `svod-engine doctor <config.json>`, then try one write outside an agent's `writePaths` and confirm it is refused.

## Week 3: the weekly routine, and vault CI

Start the weekly routine from [Memory hygiene](memory-hygiene.md). With the engine stopped:

- `svod-engine lint <config.json> --orphans --json` lists stale notes, notes waiting for review longer than a week and notes nothing links to.
- Clear the review queue.
- `svod-engine audit-verify <config.json>` checks the audit log of each vault.
- `svod-engine agent-report <config.json> --since <date> --json` gives, per agent, what it created, changed and left waiting for review.

Keep the lint and agent-report output as the baseline for week 4.

Then automate the checks, as described in [Vault CI](vault-ci.md), so the routine does not depend on someone remembering it: run lint in CI on every push, and run audit-verify from cron on the engine host. The audit log never reaches the git remote, so audit-verify cannot run in CI.

## Week 4: read the trend, then decide

With the engine stopped, run the same two reports again and compare them with week 3:

- `svod-engine agent-report <config.json> --since <date> --json` gives, per agent, what it created, changed and left waiting for review.
- `svod-engine lint <config.json> --orphans --json` gives the lint counts.

If you want a record of the decision, `svod-engine evidence-pack <config.json> --out <dir>` writes the doctor, lint, audit-verify, agent-report and agents results and `reviews.json` (the default vault's review decisions) into one dated folder. It holds no note text.

Then make the call, using the metrics below. A reasonable go is: the queue is being cleared, the lint counts are flat or falling, and each agent stays inside its folders. A reasonable no-go is a queue nobody clears or findings that keep growing. In that case stay on week 1 or 2 settings for another month rather than loosen them.

## Success metrics

| Metric | Where it comes from | Direction to look for |
|---|---|---|
| Acceptance rate | Counted by hand in the Memory review queue | Steady or rising |
| Notes held for review, per agent | `agent-report` | Falling as you trust an agent |
| `pending-review` | Lint | Near zero at each weekly check |
| `stale` | Lint | Flat or falling |
| `orphan` | Lint, with `--orphans` | Flat or falling |

The acceptance rate is the number of approved notes divided by approved plus declined notes. No command reports it, so count it by hand: keep a tally as you approve and decline notes in Memory review, since a handled note leaves the queue, and total it once a week. A declined note becomes `status: revoked`, so it stays in the vault history.

A falling acceptance rate means an agent writes things your team does not want. Tighten its `writePaths` or its `tools` before you give it more room.

This page sets no numeric targets, because there is no measured baseline for your team. Watch the direction from week to week.

## Common failure modes

- **Nobody owns the review queue.** The `pending-review` count piles up and approved facts arrive late. Name an owner before week 1.
- **Agents share one token.** `agent-report` cannot tell them apart. Give each agent its own token in week 2.
- **Writes go everywhere.** Without `writePaths` an agent can write anywhere its role allows. Set them in week 2.
- **Lint is never run.** The `stale` and `orphan` counts grow unseen. Put the weekly routine in a calendar and in CI.
- **A token outlives the pilot.** Set `expiresAt` on temporary agents and follow [Offboarding agents](offboarding-agents.md) when someone leaves.

## What this page does not cover

- Sizing the engine: see [Sizing a shared engine](sizing.md).
- Pricing: see [Cost of ownership](cost-of-ownership.md).
- The security review: see [Security overview](security-overview.md).
