# Memory poisoning and prompt injection in agent memory

This page is for security reviewers and operators who give agents write access to shared memory. It maps each poisoning or injection scenario to the Svod controls that exist today and to the read-only `svod-engine` command that checks each one. It also says plainly what Svod does not defend against. For the full control descriptions, see the [security overview](security-overview.md); for the reviewer question to command map, see [compliance controls](compliance-controls.md).

## Threat map

| Attack | Svod control | Command that checks it | Read more |
|---|---|---|---|
| An agent stores a false fact, policy or procedure that other agents then recall. | `memory.requireReview` or `agents[].requireReview` holds the memory as provisional in the review queue, out of default recall, until a person approves it. | `svod-engine agent-report ‹config.json›` and `svod-engine lint ‹config.json› --review-days 7` | [Reviewed memory quickstart](quickstart-reviewed-memory.md) |
| Instructions or forbidden text are written into memory. | Opt-in `contentRules`: action reject blocks the agent's write, action review stores it as provisional in the review queue. | `svod-engine doctor ‹config.json› --json` fails on an invalid rule. | [Content rules](security-overview.md#content-rules) |
| Credentials or personal data are planted in memory or leak into it. | Opt-in `secretScanning` blocks the write before the commit. Opt-in `personalDataScanning` sends the note to review. | `svod-engine lint ‹config.json›` re-runs the secret rules over stored notes. | [Pre-commit secret scan](security-overview.md#pre-commit-secret-scan), [Personal data review](security-overview.md#personal-data-review) |
| An agent rewrites or deletes a memory a person approved. | Opt-in `memory.protectReviewed` refuses the agent's change to a reviewed note. | Refusals show in `svod-engine agent-report ‹config.json›`. | [Reviewed notes](security-overview.md#reviewed-notes) |
| A compromised agent writes outside its area or into a shared org vault. | `agents[].writePaths`, `agents[].tools`, per-vault roles and `readOnly` vaults. | `svod-engine doctor ‹config.json› --json`; refusals show in `svod-engine agent-report ‹config.json›`. | [Authentication and access control](security-overview.md#authentication-and-access-control) |
| A stolen or long-lived agent token is used. | `agents[].expiresAt` makes MCP refuse the token from that instant, and a single agent can be revoked at runtime. | `svod-engine doctor ‹config.json›` has an expiry check that warns before and after. | [Authentication and access control](security-overview.md#authentication-and-access-control) |
| Someone hides or denies what was written. | Every change is a git commit with its author, and the hash-chained agent audit log records writes, refusals and blocked calls. | `svod-engine audit-verify ‹config.json› --json` | [Audit trail](security-overview.md#audit-trail), [Deletion and retention](security-overview.md#deletion-and-retention) |

To see what these controls stop in practice, read the [measured results](memory-poisoning-results.md) for Svod's own set of poisoning cases, including the ones that get through.

## Run the checks

```bash
svod-engine doctor ‹config.json› --json
svod-engine audit-verify ‹config.json› --json
svod-engine agent-report ‹config.json› --since ‹date›
svod-engine lint ‹config.json› --review-days 7
```

None of these four commands change the vault; `undo-agent --apply` (below) does. `doctor` and `audit-verify` can run while the engine is up. `agent-report`, `lint` and `undo-agent` need the engine stopped, and they cover the default vault unless `--vault ‹id›` names another. `doctor` exits 1 on a failed check (warnings exit 0). `audit-verify` exits 1 on a broken chain and 2 when a log cannot be read. `lint` exits 1 on a failing finding (warnings only exit 0). `agent-report` only reports. More in [compliance controls](compliance-controls.md).

## If you suspect poisoning

1. Contain it first: revoke or rotate the agent's token (or set its `expiresAt` to now), so it cannot write again when the engine restarts. Then run `svod-engine audit-verify ‹config.json›`.
2. See what an agent wrote: `svod-engine agent-report ‹config.json› --since ‹date›`.
3. Preview what would be reverted: `svod-engine undo-agent ‹config.json› ‹agent› --since ‹commit|date›`. Add `--apply` to revert. It needs the engine stopped.
4. Notes that were soft-deleted can be restored through the MCP `restore` tool or the App API.

Reverted and provisional content stays in git history; see [Deletion and retention](security-overview.md#deletion-and-retention) and [compliance controls](compliance-controls.md).

## What Svod does not defend against

- Svod does not detect prompt injection or instructions hidden in note text. Content read through `search` or `context_pack` goes to the agent as-is.
- `requireReview` is off by default: `memory.requireReview` is false, and an agent without its own `agents[].requireReview` follows it. It covers only fact, policy and procedure memories. Plain note writes are stored at once.
- `requireReview` holds `remember` only: under it `remember` ignores a caller's `status` for a fact, policy or procedure, and an update replaces the old memory only when a person approves it. `write` and `edit` can still change a note's frontmatter, including its `status`, and `move` and `delete` are not held either.
- The scanners are off by default: `secretScanning` (block), `personalDataScanning` (review) and `contentRules` (reject or review) do nothing until an operator turns them on in the config. A config written by `svod-engine init` turns on only `secretScanning`.
- The review queue and the scanners are not a security boundary: an agent can rephrase text, and an agent with write access can delete or edit notes, including reviewed ones unless `memory.protectReviewed` is on.
- `remember` with `mayReplace: false` never changes an existing note, but the caller chooses it on each call, and it does not cover `write`, `edit`, `delete`, `move` or `extract_memories`. See [project notes for coding agents](project-notes-for-agents.md#runs-that-read-text-from-outsiders).
- `writePaths` does not limit reads.
- Provisional and reverted content stays in git history.
- `undo-agent` restores bytes without re-scanning them.
- App API, sync, import and session capture writes are not checked by the content and personal data rules.
- The audit chain has no outside anchor: someone with write access to the log can rewrite it in full.

See [Known gaps](security-overview.md#known-gaps).
