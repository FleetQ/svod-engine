# Offboarding a person or an agent

A checklist for when a person or an agent leaves a Svod instance: cut access, see what was written, revert bad writes, re-check the setup, and prove the audit log is intact. Issuing and revoking keys is described in [the runbook](runbook-central-instance.md#7-per-colleague-issuance-revocation-rotation); reviewer questions are mapped to commands in [compliance controls](compliance-controls.md).

## Before you start

- Step 1 uses the App API, so the engine must be running. Stop it afterwards.
- `svod-engine agent-report`, `svod-engine undo-agent` and `svod-engine evidence-pack` open the vault lock, so run them with the engine stopped.
- `agent-report` and `undo-agent` act on the config's default vault unless given `--vault ‹id›`. Run them once for each vault the agent could write to.
- The App API calls need an admin person's key. Read it from a file, do not type it.
- Before you delete anything, run `svod-engine agents ‹config.json› --json` and keep the output. It prints each agent's `agentId` (as `agent`), `user`, vault grants and token source kind, and works with the engine running.
- It prints neither `email` nor the token reference, so also note those from `agents[]` in the config: `token` (the token file to delete in step 1) and `email`. Deleting an agent removes it from the config, and steps 2 and 3 need the email of an unbound agent.

## Checklist

1. **Revoke.** For each of the person's agents, call `DELETE /api/v1/agents/{id}` first. Then call `DELETE /api/v1/users/{id}`. The agent's token stops working at once, but the agent token file stays on disk, so delete it by hand. The engine deletes the user key file itself when the person's `keyRef` is a `file:` ref in the config's secrets folder; otherwise remove the key yourself. The engine refuses to delete a person who still has bound agents, so do the agents first. For a planned departure you can instead set `expiresAt` on the agent with `PUT /api/v1/agents/{id}`; MCP refuses the token from that instant.
2. **See what was written.** `svod-engine agent-report ‹config.json› --since ‹date› --json` shows what each agent wrote and which of its writes were refused. Add `--vault ‹id›` for a vault other than the default. A deleted bound agent still shows under its id, through the `Svod-Agent` trailer on its commits. A deleted unbound agent's commits have no trailer and its email is no longer in the config, so they are counted under other commits; use `undo-agent` with its email (step 3) to list them.
3. **Revert bad writes.** `svod-engine undo-agent ‹config.json› ‹agent› --since ‹commit|date›` previews the revert in the default vault, or the one `--vault ‹id›` names, and changes nothing. Add `--apply` to revert as one commit authored `svod-undo`. Files that someone else edited later are skipped and listed. Only a bound agent's commits carry a `Svod-Agent` trailer, so a deleted bound agent's id still matches them. A bound agent shares the person's email, so only the trailer identifies it. An unbound agent's commits never carry a trailer, so once it is deleted pass the author email you wrote down as ‹agent›: `‹agentId›@agents.svod.local`, or the `email` set in its config.
4. **Re-check grants and expiry.** `svod-engine doctor ‹config.json›`: read the `grants` warnings (for example a vault reached by no agent) and the `expiry` warnings. `svod-engine agents ‹config.json›` shows the remaining agents' grants and token expiry.
5. **Prove the log is intact.** `svod-engine audit-verify ‹config.json› --json` checks the agent audit-log hash chain. To keep a dated record, `svod-engine evidence-pack ‹config.json› --out ‹dir›` writes one, with `reviews.json` (review decisions from git history) among its parts. Its lint, agent-report and `reviews.json` parts cover the default vault only, so for each other vault save the output of `svod-engine agent-report ‹config.json› --vault ‹id› --json` separately.

## What this does not cover

- `evidence-pack` takes no `--vault`: its lint, agent-report and `reviews.json` parts cover the default vault only.
- Notes already copied out by clients, or into git clones and remotes. Purged text stays in git history; see [Deletion and retention](security-overview.md#deletion-and-retention).
- Person App API keys have no expiry: they stop only when you delete the person.
- Svod has no SCIM, so removing a person in your identity provider does not remove them from Svod. With OIDC sign-in configured, still delete the person in Svod as in step 1: until then their personal key keeps working and an ID token already issued is accepted until it expires. Also remove them in the identity provider yourself.
