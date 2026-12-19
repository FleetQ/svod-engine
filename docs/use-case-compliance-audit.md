# Auditable agent memory for compliance

Use case: a regulated team has to show what an agent knew, who changed it and when.

## The problem

Regulated teams must be able to show what an agent knew, who changed it and when. They must also be able to correct or remove a memory. Opaque agent memory gives none of that.

## How Svod solves it

- **A per-change audit trail.** Every change is a git commit with an author, an agent or a person, and a `Svod-Agent` trailer. See [Audit trail](security-questionnaire.md#audit-trail).
- **History and rollback.** Point-in-time history and rollback come from git.
- **Human review.** Agents can be required to have a person review their memories first; see [Reviewed memory quickstart](quickstart-reviewed-memory.md).
- **Access.** Per-vault grants and a read-only org vault are described in [Layered memory](layered-memory.md).
- **Opt-in checks.** Secret scanning and personal-data review are covered in [Security overview](security-overview.md).
- **Your data, your host.** Svod is self-hosted, so the data stays where you run it. See [Data location](security-questionnaire.md#data-location).

## What Svod does not do

- Svod is not certified: it holds no certification. See [Certifications](security-questionnaire.md#certifications).
- It has no built-in encryption at rest. Encrypt the host volume; see [Encryption at rest](security-overview.md#encryption-at-rest).

## Try it

- [Quickstart](../README.md#quickstart)
- [Evaluate Svod in one day](evaluate-svod.md)
- [Security questionnaire](security-questionnaire.md)
- [Security overview](security-overview.md)
- [Layered memory](layered-memory.md)
- Comparing with another tool: [Svod vs Statewave](compare-statewave.md)
