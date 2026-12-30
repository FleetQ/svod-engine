# Leaving Svod: what you take with you

Svod is Apache-2.0 and self-host only. Your vault and logs are files on the machine that runs the engine, so
leaving means copying files, not running an export job.

With the default settings, note text does not leave that machine. If you set up a sync or backup remote, it
also holds the notes and their git history, and it keeps them after you leave until you delete them there. Other services
you may have configured, such as a remote embedder, received note text too: see
[Outbound connections](security-overview.md#outbound-connections).

## What you take with you

Items 1 to 4 are per vault. With several vaults, repeat the copy steps for each.

1. **The vault.** A folder of Markdown notes with YAML frontmatter and `[[wikilinks]]`, in a git repository.
   Every write is an attributed commit.
2. **Review history.** The note frontmatter holds the current state (`status`, `reviewed_at`, `reviewed_by`,
   `superseded_by`), and `git log` holds the earlier changes.
3. **The agent audit log.** `.svod/audit/audit.log` in the vault, plus rotated files in `.svod/audit/archive/`.
4. **The memory suggestions inbox.** `.svod/recall-proposals.json` in the vault, if it exists: suggested memories
   with their accept or reject status and notes. It is not in git, so a clone loses it unless you copy it.
5. **The App API audit log.** `audit-api.log` in the config directory.

## Before you leave

Stop the engine. In the commands below, `‹config.json›` is your engine config.

Check that the agent audit log's hash chain is intact:

```bash
svod-engine audit-verify ‹config.json›
```

Two optional steps:

- `svod-engine evidence-pack ‹config.json› --out ‹dir›` keeps dated doctor, lint, audit-verify, agent-report and agents reports and `reviews.json` (the default vault's review decisions) with a `manifest.json` and `SHA256SUMS`; it holds no note text. It exits 1 when a report has findings.
- `svod-engine export-rules ‹config.json› AGENTS.md` writes the active policies, preferences and procedures of the default vault into an agent instructions file.

## Copy the vault

Run `git clone` on the vault folder from your config, or make a plain copy of the folder. Attachments and
soft-deleted notes in `.trash/` are part of the vault.

A clone holds only committed files. Edits made after the engine stopped, or just before, may not be committed
yet, and new files that your `.gitignore` lists are skipped. Run `git status --ignored` in the vault first. It
always lists `.svod/`, which you copy by hand as described below, so do not commit that. If it shows any other
file you want to keep, commit it (`git add -f` for an ignored one) or make a plain copy instead.

If you only have a sync remote, the vault is under `refs/svod/sync/‹vaultId›` there, or under your `syncBranch`
if you set one. A default `git clone` does not fetch the `refs/svod/sync/` ref; it gets the remote's `main`
mirror, which is best effort and can be behind. Use `svod-engine clone ‹remote› ‹dest› ‹vaultId›` instead, and
add `--branch ‹syncBranch›` if you set one. For backup remotes, see
[Restore a vault from its backup](restore-from-backup.md).

`.svod/` is gitignored, so a clone leaves all of it behind. The search index, the graph data and any models are
not needed to read your notes. The agent audit log and the memory suggestions inbox are there too and cannot be
rebuilt, so copy them as described next.

## Copy the audit log

Git does not carry these, so copy them by hand:

- the `.svod/audit/` folder of each vault (the log and `archive/`);
- `.svod/recall-proposals.json` of each vault, if it exists. Accepting a suggestion only changes its status in
  this file, so copy the file even when no suggestion is open;
- `audit-api.log` from the config directory.

Keep the audit files unchanged and keep the folder layout, so the hash chain can still be checked.

## Open it in another tool

Open the folder as an Obsidian vault (see [Using a Svod vault with Obsidian](obsidian.md)) or in any Markdown
or git tool. Frontmatter and wikilinks need no conversion. Svod's own frontmatter keys are just extra YAML to
other tools.

## What does not come with you

- **Agent tokens, keys and the `secrets/` directory.** Do not hand them on. Svod's own agent tokens and user keys
  work only against your engine, so they are useless once it is gone for good; if it will run again, revoke them
  first, see [Offboarding a person or agent](offboarding-agents.md). Credentials for other services, such as a
  git remote's access token or an embedder API key, keep working after Svod is gone: revoke them at the
  service that issued them.
- **The search index and embeddings.** They are derived from the notes, and a tool that needs them builds its
  own.
- **The memory suggestions inbox, if you only clone.** `.svod/recall-proposals.json` is not in git and nothing
  rebuilds it. Copy it by hand, see [Copy the audit log](#copy-the-audit-log).
- **Svod's own settings and bookkeeping in `.svod/`.** Backup and sync settings (`backup.json`),
  answers to sync conflicts (`sync-resolutions.json`), the external source list (`sources.json`, `source-manifests/`) and
  `recall-distill.json`. They are not in git either, and only Svod uses them.
- **A clean history.** Content you deleted is still in git history and travels with a clone or a copy. To
  remove it, follow the [erasure guide](erasure-guide.md) before you copy.

Where each file lives is listed under [Data location](security-overview.md#data-location).
