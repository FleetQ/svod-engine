# Restore a vault from its backup

Use this when the server or the vault folder is gone and you need the vault back. The restore uses plain
`git`. It works from the backup remote's `refs/svod/backup/‹vaultId›` ref, so it also works when the
browsable `main` mirror was skipped because `syncBranch` is set. Backup itself is described in the
[runbook](runbook-central-instance.md#11-per-vault-backup-adr-0014) and
[ADR-0014](adr/0014-per-vault-backup-and-mcp-vault-selection.md).

Placeholders: `‹remote›` is the backup remote URL, `‹dest›` is the new vault folder, `‹vaultId›` is the
vault's id in `config.json`.

## What a backup holds

`BackupService.backupNow` force-pushes the vault's current branch to `refs/svod/backup/‹vaultId›` on the
remote. It also mirrors the branch to `main`, except when `syncBranch` is set. A vault with two-way sync
on (`syncEnabled`) gets no backup push and so no backup ref: its sync remote is its off-site copy, and
`svod-engine clone` restores it (runbook section 10).

Only committed files travel. The engine gitignores `.svod/`, so these are **not** in the backup:

- the search index (it rebuilds on first start);
- the audit log, `.svod/audit/audit.log`;
- `.svod/backup.json`, the vault's backup setting;
- `.svod/sync-resolutions.json`.

The config directory (`config.json`, `secrets/`, TLS) is outside the vault and is not in the backup either.

## Before you need it

Keep a file-level copy, made on a schedule, of:

- the config directory: `config.json`, `secrets/` (user keys, agent tokens, the backup-remote secret) and TLS files;
- each vault's `.svod/audit/audit.log`;
- each vault's backup settings, because `.svod/backup.json` is not in the git backup. Save the output of
  `GET /api/v1/sync/config?vault=‹vaultId›` (or a copy of `.svod/backup.json`). Note `syncBranch` above all.

Store the copy somewhere other than the server and the backup remote. See the "Not covered by vault backup"
note in runbook [section 11](runbook-central-instance.md#11-per-vault-backup-adr-0014). Rehearse the
restore once, before you need it.

## Rehearse with restore-check

`restore-check` does the fetch and check-out below for you, in a temp folder:

```bash
svod-engine restore-check ‹config.json›                      # every vault
svod-engine restore-check ‹config.json› --vault ‹vaultId›    # one vault
svod-engine restore-check ‹config.json› --json               # one JSON object
```

It works while the engine is running. It writes nothing to a vault or to the backup remote, and it deletes the
temp folder. Exit codes: `0` no backup failed (there may be warnings), `1` a vault's backup cannot be restored
or could not be checked, for example because the temp folder is full, `2` usage or config error. A vault with no backup is a warning, or a failure when you name it with `--vault`.
A vault folder that is missing or holds no git repository (an unmounted disk, for example), with no `backup` in
`config.json`, is a failure, because its backup setting went with it. A synced vault is reported and skipped. A cron
line that rehearses every Monday at 06:00; cron often runs without a UTF-8 locale, and note names that are not ASCII
need one:

```bash
0 6 * * 1 LC_ALL=C.UTF-8 svod-engine restore-check /srv/svod/config/config.json
```

It checks that:

- the backup ref exists and can be fetched;
- the copy checks out and the engine opens it, and how many notes it holds;
- what lint finds in the copy, as counts only (findings warn, they do not fail the check);
- how far the backup is behind the live vault.

It does **not** check the audit log, `config.json`, `secrets/` or `.svod/backup.json`. None of them is in the git
backup, so you still need the file-level copy above.

## Restore the vault

Stop the old engine's backup first, so two engines never push to one ref. Make an empty folder that the
engine user owns, then fetch the ref and check it out:

```bash
sudo -u svod git init -b main ‹dest›
sudo -u svod git -C ‹dest› fetch ‹remote› refs/svod/backup/‹vaultId›
sudo -u svod git -C ‹dest› reset --hard FETCH_HEAD
```

If the remote needs credentials, use the URL from your `backup-‹name›.secret` file or your usual git
credential helper. Do not leave a URL with a token in `.git/config`: the engine keeps the remote in its own
setting, so no `origin` is needed.

Do not copy `.svod/` from another machine. Its vectors come from a different embedder; the engine builds
its own index. `svod-engine clone` is for sync remotes, not backup remotes (see runbook section 10).

## Restore config, keys and agent tokens

Put the saved config directory back. In `config.json`, point `vaults[].path` at ‹dest› and keep the same
vault id. Keep `secrets/` mode 0600 and owned by the engine user. Without the saved directory, everyone
needs new keys and tokens (runbook [section 7](runbook-central-instance.md#7-per-colleague-issuance-revocation-rotation)).

## Restore the audit log

Before the first start, copy the saved log back:

```bash
sudo -u svod mkdir -p ‹dest›/.svod/audit
sudo -u svod cp ‹saved›/audit.log ‹dest›/.svod/audit/audit.log
```

Without the copy the vault starts with no audit history.

## Check the result

Run the setup check before you start the engine:

```bash
svod-engine doctor ‹config.json›
```

Start the engine. The index rebuilds on first start; with `onnx-local` this takes minutes on a CPU for
thousands of notes. Then check the audit chain:

```bash
svod-engine audit-verify ‹config.json›
```

`ok (N chained, M pre-chain)` means the restored log's hash chain is intact. `no audit log` means no
`audit.log` file is in place: either the vault never had one, or you skipped the copy step. Spot-check
`GET /api/v1/tree?vault=‹vaultId›`, and `GET /api/v1/file/history?vault=‹vaultId›&path=‹note›` for a few
notes.

## Turn backup back on

`.svod/backup.json` was not restored, so configure the backup again. Send **every** setting you saved
before the loss, with the same `file:` secret ref. Do this before the first backup push.

**If the vault had `syncBranch` set, send it again.** Without `syncBranch`, the next backup force-pushes
the vault onto the remote's `main`. That overwrites any commits people pushed to that branch since the
backup was made. The example below assumes the saved settings had `"syncBranch":"main"`:

```bash
curl -s -H "Authorization: Bearer $AK" -H 'Content-Type: application/json' \
  -X PUT "https://svod.example.com/api/v1/settings/backup?vault=‹vaultId›" \
  -d '{"remote":"file:/srv/svod/config/secrets/backup-team.secret","enabled":true,"backupIntervalMinutes":60,"syncBranch":"main"}'
```

Leave `syncBranch` out only if the saved settings had it as `null`. Check that the response shows the
settings you saved, then push:

```bash
curl -s -H "Authorization: Bearer $AK" -X POST "https://svod.example.com/api/v1/backup/now?vault=‹vaultId›"
```

## What was tested

`BackupRestoreRoundTripTest` opens a vault, writes notes (one in a subfolder, one with a Cyrillic name),
adds audit entries and backs up to a local bare repository, with and without `syncBranch`. It then runs the
three `git` commands above with the real `git` binary, copies the audit log back, checks the log chain and
opens the restored folder with the engine.

`RestoreCheckTest` runs `restore-check` against local bare repositories: a good backup, a ref that was never
pushed, an unreachable remote and a backup that is behind.

Not covered: a real hosted remote, systemd, and the `onnx-local` index rebuild time.
