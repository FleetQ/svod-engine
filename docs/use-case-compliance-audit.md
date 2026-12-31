# Auditable agent memory for compliance

Use case: a regulated team has to show what an agent knew, who changed it and when.

## The problem

Regulated teams must be able to show what an agent knew, who changed it and when. They must also be able to correct or remove a memory. Opaque agent memory gives none of that.

## How Svod solves it

- **A per-change audit trail.** Every change is a git commit authored by the agent or person who made it. An agent acting for a person adds a `Svod-Agent` trailer. Agent writes and refused calls also go to a hash-chained audit log. See [Audit trail](security-questionnaire.md#audit-trail).
- **What was in force on a date.** `context_pack` with `enumerate=true`, `type=policy` and `asOf` returns the policies in force on a date, and `history` and `diff` show how each one changed. One answer holds at most 500 notes, fewer when notes are long, and does not say when it was cut. Add `indexRest=true` to have the policies that did not fit in `tokenBudget` listed or counted.
- **Correct or undo.** A person can restore an earlier version of a note, and `svod-engine undo-agent` previews, then reverts, what one agent changed. Both are new commits, so the history stays. See [Deletion and retention](security-overview.md#deletion-and-retention).
- **Human review.** An agent can be required to have a person approve its fact, policy and procedure memories first; see [Reviewed memory quickstart](quickstart-reviewed-memory.md).
- **Access.** Per-vault grants and a read-only org vault are described in [Layered memory](layered-memory.md).
- **Opt-in checks.** Secret scanning and personal-data review are covered in [Security overview](security-overview.md).
- **Your data, your host.** Svod is self-hosted, so the data stays where you run it. See [Data location](security-questionnaire.md#data-location).

## What Svod does not do

- Svod holds no certification: no SOC 2, ISO 27001 or HIPAA attestation. See [Certifications](security-questionnaire.md#certifications).
- It has no built-in encryption at rest. Encrypt the host volume; see [Encryption at rest](security-overview.md#encryption-at-rest).
- `asOf` shows what the vault's history holds for that time, not proof of what an agent actually read. It follows commit time, but a change that came in through a sync merge counts from the merge, so a later sync can change the answer for an earlier date. It also depends on git history that has not been rewritten.

## Try it

- [Quickstart](../README.md#quickstart)
- [Evaluate Svod in one day](evaluate-svod.md)
- [Security questionnaire](security-questionnaire.md)
- [Security overview](security-overview.md)
- [Compliance control map](compliance-controls.md)
- [Layered memory](layered-memory.md)
- Comparing with another tool: [Svod vs Statewave](compare-statewave.md)
