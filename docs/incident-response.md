# Incident response: a leaked or misbehaving agent token

Use this runbook when an agent token has leaked or an agent is writing things it should not. For a planned departure, see [offboarding-agents.md](offboarding-agents.md). For the threat model, see [memory-poisoning-defense.md](memory-poisoning-defense.md).

## Before you start

- Step 1 uses the App API with an admin key read from a file, so the engine must be running at that point.
- `agent-report`, `undo-agent` and `evidence-pack` hold the vault lock, so the engine must be stopped for them.
- `agent-report` and `undo-agent` act on the default vault only.
- Note the time you first suspected the leak and use it as ‹date› below.
- Before deleting anything, write down the agent's `agentId`, user, email and `token` file ref from `agents[]` in config.json.

## Timeline

1. **Contain.** Revoke the agent with `DELETE /api/v1/agents/{id}`; its token gets 401 at once:

   ```
   curl -X DELETE -H "Authorization: Bearer $(cat ‹admin-key-file›)" ‹base-url›/api/v1/agents/‹id›
   ```

   To keep the agent instead, rotate: write a new token file, then call `PUT /api/v1/agents/{id}` with `tokenRef` pointing at it. Overwriting the file alone does nothing until the PUT. Delete the old token file by hand. Details: [runbook](runbook-central-instance.md#7-per-colleague-issuance-revocation-rotation).
2. **Stop the engine.**
3. **Scope.** Show the agent's writes and refusals since the suspected time. A deleted bound agent still shows under its id via the Svod-Agent trailer:

   ```
   svod-engine agent-report ‹config.json› --since ‹date› --json
   ```

4. **Preview, then revert.** The first command changes nothing:

   ```
   svod-engine undo-agent ‹config.json› ‹agent› --since ‹commit|date›
   ```

   Then add `--apply` to revert as one commit authored `svod-undo`. Files edited later by others are skipped and listed.
5. **Verify.** `svod-engine audit-verify ‹config.json› --json` exits 1 on the first broken line. Then run `svod-engine doctor ‹config.json›` and read the `grants` and `expiry` warnings.
6. **Record.** Keep evidence for the post-mortem:

   ```
   svod-engine evidence-pack ‹config.json› --out ‹dir› --since ‹date›
   ```

   It writes a dated folder with the doctor, lint, audit-verify and agent-report JSON, manifest.json and SHA256SUMS.
7. **Start the engine again.** If the vault was damaged beyond what undo can fix, follow [restore-from-backup.md](restore-from-backup.md).

## What this does not cover

- Writes outside the default vault.
- Text already copied out by clients or present in git clones; purged text stays in git history, see [Deletion and retention](security-overview.md#deletion-and-retention).
- Person App API keys have no expiry.
- There is no SSO/SCIM deprovisioning.
