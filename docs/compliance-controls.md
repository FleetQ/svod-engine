# Compliance control map for agent memory

Hand this page to a compliance or security reviewer. It maps each question to the Svod control that answers it and the read-only `svod-engine` command that checks it.

## Control map

| Reviewer question | Svod control | Command that proves it | Read more |
| --- | --- | --- | --- |
| Can you show every change an agent made, and that the log was not edited? | Every change is a git commit. Agent writes and refused calls also go to a hash-chained agent audit log. | `svod-engine audit-verify ‹config.json› --json`, then `svod-engine agent-report ‹config.json› --since ‹date› --json` | [Audit trail](security-overview.md#audit-trail) |
| Can you reverse one agent's changes? | `undo-agent` reverts what one agent changed in the default vault (unless `--vault ‹id›` names another) since a commit or date, as one new commit authored `svod-undo`. Files someone else edited later are skipped and listed. | `svod-engine undo-agent ‹config.json› ‹agent› --since ‹commit\|date›` previews, with the engine stopped. Add `--apply` to revert. | [Deletion and retention](security-overview.md#deletion-and-retention) |
| Do agent memories need a person's approval? | `memory.requireReview` and `agents[].requireReview` hold an agent's fact, policy and procedure memories in the review queue. Other memory types and plain note writes are stored at once. | `svod-engine agent-report ‹config.json›` shows notes waiting for review. `svod-engine lint ‹config.json› --review-days 7` lists notes waiting too long. `svod-engine lint ‹config.json› --require-approved ‹folder›` fails on active, non-private notes there whose current approval or text git history does not trace to a person; a person's own edit of the text after approval counts as approved. `reviews.json` in the `evidence-pack` folder lists the approve, decline and reopen decisions found in git history. | [Reviewed memory quickstart](quickstart-reviewed-memory.md) |
| Are credentials kept out of memory? | Opt-in `secretScanning` blocks a note write before the commit. Opt-in `personalDataScanning` sends agent writes with personal data to the review queue instead. | `svod-engine lint ‹config.json›` runs the same secret rules read-only over stored notes, whatever `secretScanning` is set to. This is CLI only. | [Pre-commit secret scan](security-overview.md#pre-commit-secret-scan) |
| Can an agent write only where it should? | `agents[].writePaths` limits where an agent writes. `agents[].tools` narrows its tools. Each agent has a role per vault. | Access review: `svod-engine agents ‹config.json› --json`. `svod-engine doctor ‹config.json› --json` checks the config. Refused writes show in the audit-log outcomes of `svod-engine agent-report`. | [Authentication and access control](security-overview.md#authentication-and-access-control) |
| Can you erase one person's data? | Soft delete and admin purge, with the git history rewrite done outside Svod. | No command finds a person's data: search the viewer and `grep` the vault (`lint` has no personal-data rules). `svod-engine audit-verify ‹config.json›` and `svod-engine doctor ‹config.json›` check afterwards. | [Erasure guide](erasure-guide.md) |
| What happens when a person or agent leaves? | Revoke via the App API, then `agent-report` and `undo-agent` on what they wrote. | Access review: `svod-engine agents ‹config.json› --json`. Then `svod-engine agent-report ‹config.json› --since ‹date›`, then `svod-engine undo-agent ‹config.json› ‹agent› --since ‹commit\|date›` | [Offboarding checklist](offboarding-agents.md) |
| Is the setup itself sound (secrets as references, TLS, ports)? | `doctor` checks config, secrets, vault, ports and model. | `svod-engine doctor ‹config.json›` | [Security overview](security-overview.md) |

## Run the checks

```bash
svod-engine doctor config.json
svod-engine agents config.json --json
svod-engine audit-verify config.json
svod-engine agent-report config.json --since 2026-01-01
svod-engine lint config.json
svod-engine evidence-pack config.json --out evidence/
```

`evidence-pack` writes one dated folder with six JSON reports: the five above (the `agents` one is `agents.json`) and `reviews.json`, which lists every approve, decline and reopen decision found in the git history of the default vault's current, non-private memories (path, decision, reviewer, dates, commit and proposing agent). `--since` keeps only decisions committed at or after that date. The folder also has `manifest.json` (versions, vault ids, audit chain head hash) and `SHA256SUMS`. It needs the engine stopped, never writes into the vault and holds no note text. Copying `manifest.json` off the machine gives the outside anchor for the last hash that the gaps section below talks about; Svod itself still does not anchor the chain.

None of these change the vault. `doctor` and `audit-verify` can run while the engine is up. So can `agents`, which reads only the config and audit logs. `agent-report` and `lint` need the engine stopped; on a running engine they exit 2 without a report. `agent-report`, `lint` and `undo-agent` cover the default vault unless `--vault ‹id›` names another, one vault per run, while `audit-verify` checks every configured vault. The `lint`, `agent-report` and `reviews.json` parts of `evidence-pack` cover the default vault only.

`doctor` exits 1 on a failed check (warnings exit 0). `audit-verify` exits 1 on a broken chain and 2 when a log cannot be read. `lint` exits 1 on a failing finding (warnings only exit 0). `agent-report` only reports.

## What these commands do not prove

- Person App API keys have no expiry. Agent token expiry is opt-in per agent (`expiresAt`), with no automatic rotation. Revoke or rotate a key or token to end it; see the [rotation runbook](runbook-central-instance.md#7-per-colleague-issuance-revocation-rotation) and [Known gaps](security-overview.md#known-gaps).
- Svod holds no certification. See [Certifications](security-questionnaire.md#certifications).
- Svod has no built-in encryption at rest. See [Encryption at rest](security-overview.md#encryption-at-rest).
- The audit log's hash chain has no outside anchor. Someone with write access to the log can rewrite it in full or cut lines off the end, and `audit-verify` will not notice. Copy the log or its last hash off the machine to detect that; see [Known gaps](security-overview.md#known-gaps).
- `secretScanning` does not block captured session transcripts: with the scan on, only recognised patterns in them are redacted. It does not block binary files either. Transcripts captured earlier or with the scan off remain in git history, so rotate those credentials.
- `lint` does not scan git history, binary files, `messy/` drafts (captured session transcripts included) or dot-folders such as `.trash/`.
- Purge does not remove data from git history or remotes; see the [erasure guide](erasure-guide.md).
- There is no audit log rotation or retention. The files grow until the operator rotates them.
- `reviews.json` is a record of what git history says and not cryptographic proof of who reviewed: git authorship is not signed. A decision made with a shared App API key shows the reviewer `svod-ui`. `decidedByAgent` names the agent when an agent's commit made the decision; an unbound agent with a custom email that was since deleted from the config is not recognised, and a person who uses the same email as an unbound agent is shown as that agent, so give each its own. A commit that only puts an earlier `reviewed_at` back, as `undo-agent` does, is not listed as a decision. Deleted notes and private notes are not listed, a new note at the path of a deleted or moved one does not take over its decisions, and a decision on a discarded side of a merge can be missing. `untracedPaths` lists current notes whose `reviewed_at` matches no listed decision, such as imports, moves between vaults or a rename git did not detect, or cannot be read because the frontmatter is not valid YAML; `--since` does not filter it. `historyComplete` is `false` when the vault is a shallow clone, so older decisions can be missing.
- `lint --require-approved` reads who made each commit, and git authorship is not signed. Someone who can write to the repository can fake an author. An agent with a custom email is recognised only when it is in the config used. An approval made with a shared App API key shows as `svod-ui` and counts as a person's. Changes to other frontmatter after approval (title, subject) are not checked. An agent that puts back an earlier text a person approved or wrote under the same approval is not reported; one that restores an approval after a decline, reopen, revocation, replacement, removal, expiry or newer review is. A person's edit of the text counts as approval of the whole text, including parts an agent wrote before it. A person's commit that changes only link targets, as renaming a linked note does in this vault or another, does not count as such an edit; when an agent renames a note, approved notes that link to it are reported until approved again.
