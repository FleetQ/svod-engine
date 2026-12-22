# Leaving Svod: what you take with you

Svod is Apache-2.0 and self-host only. Everything stays on your machine, so leaving means copying files, not
running an export job.

## What you take with you

These paths are per vault, except the last one. With several vaults, repeat the steps for each.

1. **The vault.** A folder of Markdown notes with YAML frontmatter and `[[wikilinks]]`, in a git repository.
   Every write is an attributed commit.
2. **Review history.** The note frontmatter holds the current state (`status`, `reviewed_at`, `reviewed_by`,
   `superseded_by`), and `git log` holds the earlier changes.
3. **The agent audit log.** `.svod/audit/audit.log` in the vault, plus rotated files in `.svod/audit/archive/`.
4. **The App API audit log.** `audit-api.log` in the config directory.

## Before you leave

Stop the engine. In the commands below, `‹config.json›` is your engine config.

Check that the agent audit log's hash chain is intact:

```bash
svod-engine audit-verify ‹config.json›
```

Two optional steps:

- `svod-engine evidence-pack ‹config.json› --out ‹dir›` keeps dated doctor, lint, audit-verify, agent-report and agents reports with a `manifest.json` and `SHA256SUMS`; it holds no note text. It exits 1 when a report has findings.
- `svod-engine export-rules ‹config.json› AGENTS.md` writes the active policies, preferences and procedures of the default vault into an agent instructions file.

## Copy the vault

Run `git clone` on the vault folder from your config, or make a plain copy of the folder. Attachments and
soft-deleted notes in `.trash/` are part of the vault.

If you only have a sync remote, note that the vault is under `refs/svod/sync/‹vaultId›` there, or under your
`syncBranch` if you set one. A default `git clone` does not fetch the `refs/svod/sync/` ref. For backup
remotes, see [Restore a vault from its backup](restore-from-backup.md).

`.svod/` is gitignored, so a clone leaves it behind. The search index, the graph data and any models are not
needed to read your notes. The agent audit log is there too, so copy it as described next.

## Copy the audit log

Git does not carry these, so copy them by hand:

- the `.svod/audit/` folder of each vault (the log and `archive/`);
- `audit-api.log` from the config directory.

Keep the files unchanged and keep the folder layout, so the hash chain can still be checked.

## Open it in another tool

Open the folder as an Obsidian vault (see [Using a Svod vault with Obsidian](obsidian.md)) or in any Markdown
or git tool. Frontmatter and wikilinks need no conversion. Svod's own frontmatter keys are just extra YAML to
other tools.

## What does not come with you

- **Agent tokens, keys and the `secrets/` directory.** Do not hand them on: revoke them, see
  [Offboarding a person or agent](offboarding-agents.md).
- **The search index and embeddings.** They are derived from the notes, and a tool that needs them builds its
  own.
- **A clean history.** Content you deleted is still in git history and travels with a clone or a copy. To
  remove it, follow the [erasure guide](erasure-guide.md) before you copy.

Where each file lives is listed under [Data location](security-overview.md#data-location).
