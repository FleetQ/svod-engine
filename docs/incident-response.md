# Incident response: a leaked or misbehaving agent token

Use this page when an agent token has leaked or an agent is writing things it should not. For a planned departure, see [Offboarding a person or agent](offboarding-agents.md). For the threat model, see [Memory poisoning defense](memory-poisoning-defense.md).

## Before you start

- Step 1 calls the App API with an admin key read from a file, so the engine must still be running for it.
- `svod-engine agent-report`, `svod-engine undo-agent` and `svod-engine evidence-pack` open the vault lock, so run them with the engine stopped. `svod-engine rotate-token` needs the engine stopped too.
- `agent-report` and `undo-agent` act on the default vault unless given `--vault ‹id›`. Run them once for each vault the agent could write to.
- Use as ‹date› below the earliest time the token could have been exposed or the agent could have started misbehaving, not the time you noticed. If unsure, use when the token was issued or last rotated; a later ‹date› misses the earlier writes.
- Before deleting, write down the agent's `agentId`, `user`, `email` and `token` file ref from `agents[]` in `config.json`. Deleting an agent removes it from the config, and steps 3 and 4 need the email of an unbound agent.

## Timeline

1. **Contain.** Revoke the agent with `DELETE /api/v1/agents/{id}`; its token gets 401 at once. To keep the agent instead, rotate: write a new token file and call `PUT /api/v1/agents/{id}` with `tokenRef` pointing at it. Overwriting the file alone does nothing until the PUT. Delete the old token file by hand. Details: [per-colleague issuance, revocation, rotation](runbook-central-instance.md#7-per-colleague-issuance-revocation-rotation).
2. **Stop the engine.** If step 1 was not possible through the API, run `svod-engine rotate-token ‹config.json› ‹agentId›` now. It replaces a literal token or the contents of an existing `file:` ref; `env:` and `keychain:` tokens are changed at their source.
3. **Scope.** `svod-engine agent-report ‹config.json› --since ‹date› --json` shows what each agent wrote and which writes were refused. Add `--vault ‹id›` for a vault other than the default. A deleted bound agent still shows under its id, through the `Svod-Agent` trailer on its commits. A deleted unbound agent's commits have no trailer and its email is no longer in the config, so they are counted under other commits; use `undo-agent` with its email (step 4) to list them.
4. **Preview, then revert.** `svod-engine undo-agent ‹config.json› ‹agent› --since ‹commit|date›` previews the revert and changes nothing. Add `--vault ‹id›` for a vault other than the default. Add `--apply` to revert as one commit authored `svod-undo`. Files that someone else edited later are skipped and listed. Once an unbound agent is deleted, its id matches nothing, so pass the author email you wrote down as ‹agent›: `‹agentId›@agents.svod.local`, or the `email` set in its config.
5. **Verify.** `svod-engine audit-verify ‹config.json› --json` exits 1 on the first broken line. Then run `svod-engine doctor ‹config.json›` and read the warnings.
6. **Record.** `svod-engine evidence-pack ‹config.json› --out ‹dir› --since ‹date›` writes a dated folder with the doctor, lint, audit-verify, agent-report and agents JSON, `reviews.json` (review decisions from git history), `manifest.json` and `SHA256SUMS`, for the post-mortem. Its lint, agent-report and `reviews.json` parts cover the default vault only, so for each other vault save the output of `svod-engine agent-report ‹config.json› --since ‹date› --vault ‹id› --json` separately.
7. **Start the engine again.** If the vault was damaged beyond what undo can fix, do not start it yet: follow [restore from backup](restore-from-backup.md), which restores and checks the vault with the engine stopped and then starts it.

## What this does not cover

- `evidence-pack` takes no `--vault`: its lint, agent-report and `reviews.json` parts cover the default vault only.
- Text already copied out by clients or present in git clones. Purged text stays in git history; see [Deletion and retention](security-overview.md#deletion-and-retention).
- Person App API keys have no expiry; rotate them by hand.
- There is no SCIM deprovisioning. OIDC sign-in covers people on the App API only, so disabling an account in the identity provider does not revoke an agent token or a personal key.
