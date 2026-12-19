# Compliance control map for agent memory

Hand this page to a compliance or security reviewer. It maps each question to the Svod control that answers it and the read-only `svod-engine` command that checks it.

## Control map

| Reviewer question | Svod control | Command that proves it | Read more |
| --- | --- | --- | --- |
| Can you show every change an agent made, and that the log was not edited? | Every change is a git commit. Agent writes and refused calls also go to a hash-chained agent audit log. | `svod-engine audit-verify ‹config.json› --json`, then `svod-engine agent-report ‹config.json› --since ‹date› --json` | [Audit trail](security-overview.md#audit-trail) |
| Can you reverse one agent's changes? | `undo-agent` reverts everything one agent changed as one new commit authored `svod-undo`. | `svod-engine undo-agent ‹config.json› ‹agent› --since ‹commit\|date›` previews. Add `--apply` to revert. | [Security overview](security-overview.md) |
| Do agent memories need a person's approval? | `memory.requireReview` and `agents[].requireReview` hold an agent's memories in the review queue. | `svod-engine agent-report ‹config.json›` shows notes waiting for review. `svod-engine lint ‹config.json› --review-days 7` lists notes waiting too long. | [Reviewed memory quickstart](quickstart-reviewed-memory.md) |
| Are credentials kept out of memory? | Opt-in `secretScanning` blocks a note write before the commit. Opt-in `personalDataScanning` sends agent writes with personal data to the review queue instead. | `svod-engine lint ‹config.json›` runs the same secret rules read-only over stored notes, whatever `secretScanning` is set to. This is CLI only. | [Pre-commit secret scan](security-overview.md#pre-commit-secret-scan) |
| Can an agent write only where it should? | `agents[].writePaths` limits where an agent writes. `agents[].tools` narrows its tools. Each agent has a role per vault. | `svod-engine doctor ‹config.json› --json` checks the config. Refused writes show in the audit-log outcomes of `svod-engine agent-report`. | [Authentication and access control](security-overview.md#authentication-and-access-control) |
| Is the setup itself sound (secrets as references, TLS, ports)? | `doctor` checks config, secrets, vault, ports and model. | `svod-engine doctor ‹config.json›` | [Security overview](security-overview.md) |

## Run the checks

```bash
svod-engine doctor config.json
svod-engine audit-verify config.json
svod-engine agent-report config.json --since 2026-01-01
svod-engine lint config.json
```

None of these change the vault. `doctor`, `audit-verify` and `lint` exit 1 on a finding. `agent-report` only reports.

## What these commands do not prove

- Person App API keys have no expiry. Agent token expiry is opt-in per agent (`expiresAt`), with no automatic rotation. Revoke or rotate a key or token to end it; see the [rotation runbook](runbook-central-instance.md#7-per-colleague-issuance-revocation-rotation) and [Known gaps](security-overview.md#known-gaps).
- Svod holds no certification. See [Certifications](security-questionnaire.md#certifications).
- Svod has no built-in encryption at rest. See [Encryption at rest](security-overview.md#encryption-at-rest).
- `lint` does not scan git history, binary files or captured session transcripts.
- There is no audit log rotation or retention. The files grow until the operator rotates them.
