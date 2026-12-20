# Erase a person's data from agent memory

Use this runbook when someone asks you to erase their personal data (for example a GDPR Art. 17 right-to-erasure request) and that data is in a git-backed Svod vault. It is a runbook, not legal advice, and it is partly manual: Svod soft-deletes and purges notes, but rewriting git history is done with plain `git` tooling outside Svod.

Placeholders: `‹vault›` is the vault folder, `‹config.json›` is the engine config.

## Before you start

Write down every place the vault lives:

- the vault folder on the engine host;
- the per-vault backup remote, which holds `refs/svod/backup/‹vaultId›` (and a `main` mirror unless `syncBranch` is set);
- any sync remote and its `syncBranch`;
- people's clones and Obsidian copies of the vault;
- host or disk backups.

Take a bundle first, so you can undo a mistaken rewrite, and keep it under the same retention rules as the data you are erasing:

```bash
git -C ‹vault› bundle create ~/svod-pre-erasure.bundle --all
```

Delete that bundle once the erasure is verified, because it still holds the data. Stop the engine for the CLI steps below.

## Find the data

1. Search the web viewer or the App API (`/api/v1/search`) for the person's name, email address and handles.
2. With the engine stopped, run `svod-engine lint ‹config.json› --json`. Its personal-data rules list notes that match. It does not scan git history, `messy/` drafts or `.trash/`, so also search those folders:

   ```bash
   grep -ril '‹name›' ‹vault›/messy ‹vault›/.trash
   ```

3. Find past versions and their paths in history:

   ```bash
   git -C ‹vault› log -S '‹name›' --all --name-only
   ```

4. Run `svod-engine agent-report ‹config.json›` to see which agents wrote the notes.

## Delete and purge

Soft-delete each note: in the web viewer, with `DELETE /api/v1/file`, or with a WRITER agent's delete. The note moves to `.trash/`.

Then an engine admin purges it: list the trash with `GET /api/v1/trash`, and call `DELETE /api/v1/file` with the `.trash/` path. A purge only adds a `purge:` commit. The content stays in git history; see [Deletion and retention](security-overview.md#deletion-and-retention).

A note that only mentions the person in passing can be edited with a normal write instead of deleted.

## Rewrite git history

With the engine stopped, rewrite the vault's history. `git filter-repo` is a separate tool that you install yourself; Svod does not include it. Run it on the vault (it may ask for `--force` on a clone that is not fresh):

```bash
# remove whole files from every commit
git -C ‹vault› filter-repo --invert-paths --path ‹file›

# replace strings in files that stay (one rule per line in expressions.txt)
git -C ‹vault› filter-repo --replace-text expressions.txt
```

Then drop the old objects:

```bash
git -C ‹vault› reflog expire --expire=now --all
git -C ‹vault› gc --prune=now --aggressive
```

Commit ids change. Force-push every branch, and `refs/svod/backup/*`, to each sync and backup remote, then run `gc` on the remote side where you can. Whether a hosted remote keeps unreachable objects after a force-push depends on the host, so ask your host. Tell everyone with a clone to re-clone; an old clone still holds the data.

## Rebuild the index

The search index under `.svod/index` is derived data and still holds the old text. Delete `.svod/index` before you start the engine, and it is rebuilt from the notes on start (see [Upgrade](upgrade.md)). On a running engine you can instead call `POST /api/v1/maintenance/reindex`. With `onnx-local` the rebuild takes minutes.

## Check the result

1. Run `svod-engine doctor ‹config.json›` and `svod-engine audit-verify ‹config.json›`.
2. Repeat the `git log -S` search, the lint run and the `grep` searches. They must return no hits.
3. Search in the web viewer.
4. Record the request and the date outside the vault.

## What Svod does not do

- Svod has no built-in history rewrite or erasure command.
- The agent audit log, `.svod/audit/audit.log`, and `audit-api.log` can hold paths and detail. Editing them breaks the hash chain that `audit-verify` checks. After a history rewrite, their commit ids point to commits that no longer exist.
- Svod cannot reach clones, Obsidian copies, host or disk backups, or model providers that received the text.
- There is no automatic retention period for notes or logs.
- This page makes no compliance or certification claim.
