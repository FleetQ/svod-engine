# Offboarding a person or an agent

A checklist for when a person or an agent leaves a Svod instance: cut access, see what was written, revert bad writes, re-check the setup, and prove the audit log is intact. Issuing and revoking keys is described in [the runbook](runbook-central-instance.md#7-per-colleague-issuance-revocation-rotation); reviewer questions are mapped to commands in [compliance controls](compliance-controls.md).

## Before you start

- `svod-engine agent-report` and `svod-engine undo-agent` open the vault lock, so run them with the engine stopped.
- They act on the config's default vault only.
- The App API calls need an admin person's key. Read it from a file, do not type it.

## Checklist

1. **Revoke.** For each of the person's agents, call `DELETE /api/v1/agents/{id}` first. Then call `DELETE /api/v1/users/{id}`. The agent's token stops working at once, but the agent token file stays on disk, so delete it by hand. The engine deletes the user key file itself. The engine does not refuse deleting a person who still has bound agents, so do the agents first. For a planned departure you can instead set `expiresAt` on the agent with `PUT /api/v1/agents/{id}`; MCP refuses the token from that instant.
2. **See what was written.** `svod-engine agent-report ‹config.json› --since ‹date› --json` shows what each agent wrote and which of its writes were refused.
3. **Revert bad writes.** `svod-engine undo-agent ‹config.json› ‹agent› --since ‹commit|date›` previews the revert in the default vault and changes nothing. Add `--apply` to revert as one commit authored `svod-undo`. Files that someone else edited later are skipped and listed. A deleted agent's id still matches commits that carry its `Svod-Agent` trailer. A bound agent shares the person's email, so only the trailer identifies it. For an unbound agent's commits without a trailer, pass its author email as ‹agent›: `‹agentId›@agents.svod.local`, or the email set in its config.
4. **Re-check grants and expiry.** `svod-engine doctor ‹config.json›`: read the `grants` warnings (for example a vault reached by no agent) and the `expiry` warnings.
5. **Prove the log is intact.** `svod-engine audit-verify ‹config.json› --json` checks the agent audit-log hash chain. To keep a dated record, `svod-engine evidence-pack ‹config.json› --out ‹dir›` writes one.

## What this does not cover

- Agents outside the default vault: `agent-report` and `undo-agent` do not look there.
- Notes already copied out by clients, or into git clones and remotes. Purged text stays in git history; see [Deletion and retention](security-overview.md#deletion-and-retention).
- Person App API keys have no expiry: they stop only when you delete the person.
- SSO or SCIM deprovisioning: Svod has none, so remove the person in your identity provider yourself.
