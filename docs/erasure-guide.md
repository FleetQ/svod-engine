# Erase a person's data from agent memory

Use this runbook when someone asks you to erase their personal data (for example a GDPR Art. 17 right-to-erasure request) and that data is in a git-backed Svod vault. It is a runbook, not legal advice, and it is partly manual: Svod soft-deletes and purges notes, but rewriting git history is done with plain `git` tooling outside Svod.

Placeholders: `‹vault›` is the vault folder, `‹config.json›` is the engine config.

## Before you start

Write down every place the vault lives:

- the vault folder on the engine host;
- the vault's remote (its backup settings hold one `remote` URL, used for both backup and sync). Backup pushes `refs/svod/backup/‹vaultId›` (and a `main` mirror unless `syncBranch` is set). Sync uses `refs/svod/sync/‹vaultId›` plus a browsable `main` mirror, or only the plain `syncBranch` when one is set. A vault that was backed up before sync was turned on still has its old backup ref there;
- every other engine that syncs the same vault. Stop all of them now, before the rewrite: a running one fetches, merges and pushes the old history back;
- every external source folder registered for the vault (`GET /api/v1/sources`). The next source sync copies a file from there back into the vault, so erase the data at the source too;
- people's clones and Obsidian copies of the vault;
- host or disk backups.

Take a bundle first, so you can undo a mistaken rewrite, and keep it under the same retention rules as the data you are erasing:

```bash
git -C ‹vault› bundle create ~/svod-pre-erasure.bundle --all
```

Delete that bundle once the erasure is verified, because it still holds the data. Stop the engine for the CLI steps below.

## Find the data

1. Search the web viewer or the App API (`/api/v1/search`) for the person's name, email address and handles.
2. Search the files themselves, including `messy/` drafts and `.trash/`, which the viewer search may not show. Repeat for each email address and handle:

   ```bash
   grep -ril --exclude-dir=.git --exclude-dir=.svod '‹name›' ‹vault›
   ```

   `svod-engine lint` does not help here: it runs only the secret rules, with no rules for names or email addresses.

3. Search `.svod/` as well, leaving out the index and model files. The graph sidecar `.svod/graph`, the memory inbox `.svod/recall-proposals.json` and `.svod/recall-distill.json`, `.svod/sync-resolutions.json`, `.svod/source-manifests` and the archived audit logs in `.svod/audit/archive/` can hold note text or paths:

   ```bash
   grep -ril --exclude-dir=index --exclude-dir=models '‹name›' ‹vault›/.svod
   ```

4. Find past versions and their paths in history. Svod's commit messages name the note path (`write: ‹path›`, `delete: ‹path› -> .trash/…`, `purge: …`), so search the messages too:

   ```bash
   git -C ‹vault› log -i -S '‹name›' --all --name-only
   git -C ‹vault› log -i --grep='‹name›' --all --name-only
   ```

5. Run `svod-engine agent-report ‹config.json›` to see which agents wrote the notes.

## Delete and purge

Soft-delete each note: in the web viewer, with `DELETE /api/v1/file`, or with a WRITER agent's delete. The note moves to `.trash/`.

Then an admin purges it (an editor gets 403): list the trash with `GET /api/v1/trash`, and call `DELETE /api/v1/file` with the `.trash/` path. A purge only adds a `purge:` commit. The content stays in git history; see [Deletion and retention](security-overview.md#deletion-and-retention).

A note that only mentions the person in passing can be edited with a normal write instead of deleted.

## Rewrite git history

With the engine stopped, rewrite the vault's history. `git filter-repo` is a separate tool that you install yourself; Svod does not include it. Run it on the vault (it may ask for `--force` on a clone that is not fresh):

```bash
# remove whole files from every commit: a deleted note is in history under its old path and its .trash/ path
git -C ‹vault› filter-repo --invert-paths --path ‹file› --path ‹trash-file›

# replace strings in files that stay and in commit messages (one rule per line in expressions.txt)
git -C ‹vault› filter-repo --replace-text expressions.txt --replace-message expressions.txt
```

If the person is also a commit author, rewrite their name and email with `--mailmap`.

Then drop the old objects:

```bash
git -C ‹vault› reflog expire --expire=now --all
git -C ‹vault› gc --prune=now --aggressive
```

Commit ids change. Then replace the history on every remote by force-pushing the rewritten branch (`‹branch›`) to each ref that holds the vault. These refs live on the remote, not in the vault, so name them in an explicit refspec:

```bash
# backup remote: the backup ref, plus the main mirror when syncBranch is not set
git -C ‹vault› push --force ‹backup-remote› ‹branch›:refs/svod/backup/‹vaultId›
git -C ‹vault› push --force ‹backup-remote› ‹branch›:refs/heads/main

# sync remote: the default sync ref and its main mirror, or the plain syncBranch when it is set
git -C ‹vault› push --force ‹sync-remote› ‹branch›:refs/svod/sync/‹vaultId›
git -C ‹vault› push --force ‹sync-remote› ‹branch›:refs/heads/main
git -C ‹vault› push --force ‹sync-remote› ‹branch›:refs/heads/‹syncBranch›
```

Sync pushes without force and merges whatever it fetches. Any other engine that syncs the same vault, and any clone, still holds the old history and brings it back on its next sync or push. Keep every engine that syncs the vault stopped (see [Before you start](#before-you-start)), and set those vaults up again from the rewritten remote (`svod-engine clone`) instead of restarting them on their old folders. Tell everyone with a clone to re-clone.

Run `gc` on the remote side where you can. Whether a hosted remote keeps unreachable objects after a force-push depends on the host, so ask your host.

## Rebuild the index

The search index under `.svod/index` is derived data and still holds the old text. Delete `.svod/index` before you start the engine, and it is rebuilt from the notes on start (see [Upgrade](upgrade.md)). On a running engine you can instead call `POST /api/v1/maintenance/reindex`. With `onnx-local` the rebuild takes minutes.

The other `.svod/` files found in step 3 of [Find the data](#find-the-data) are not rebuilt by a reindex. With the engine stopped, delete `.svod/graph` (rebuild it later with `POST /api/v1/graph/rebuild`) and remove the matching entries from `.svod/recall-proposals.json`, `.svod/recall-distill.json` and `.svod/sync-resolutions.json`.

## Check the result

1. Run `svod-engine doctor ‹config.json›` and `svod-engine audit-verify ‹config.json›`.
2. Repeat the `git log -S` and `git log --grep` searches and the `grep` searches. They must return no hits.
3. Search in the web viewer.
4. Record the request and the date outside the vault.

## What Svod does not do

- Svod has no built-in history rewrite or erasure command.
- The agent audit log, `.svod/audit/audit.log`, and its archives under `.svod/audit/archive/` can hold note paths and detail. Editing it breaks the hash chain that `audit-verify` checks. After a history rewrite, the commit ids it records point to commits that no longer exist.
- The App API access log, `audit-api.log` in the config directory, records each request's user, method, path, vault, status and client IP address. It has no hash chain, but Svod does not edit or erase it either.
- Svod cannot reach clones, Obsidian copies, host or disk backups, or model providers that received the text.
- There is no automatic retention period for notes or logs.
- This page makes no compliance or certification claim.
