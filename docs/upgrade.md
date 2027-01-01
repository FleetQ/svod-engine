# Upgrading Svod without losing memory

How to move a running engine to a new release, check it, and go back if you need to. The vault is plain Markdown
in git, so an upgrade replaces the program and leaves your notes where they are. If something goes wrong after
the upgrade, see [troubleshooting](troubleshooting.md).

## Before you upgrade

Find out which version you run, then pick the release you want from the
[Releases page](https://github.com/FleetQ/svod-engine/releases):

```bash
svod-engine --version
```

It prints the engine version and the App API contract version. Write both down: you need them to roll back.

## CHANGELOG checklist

Read every release between your version and the target one in [CHANGELOG.md](../CHANGELOG.md), not only the
newest. Look for:

- **Breaking changes.** Anything marked breaking, removed or changed in behaviour.
- **Renamed or removed MCP tools.** Agent prompts and instruction files may name a tool; update them.
- **The App API contract version.** Each release heading ends with the contract version it ships. A client of
  `/api/v1` (the viewer, the Svod app, your own scripts) must support it.
- **Index schema or embedding model changes.** These trigger a full reindex on the first start. With
  `remote-openai` that re-embeds every note and costs tokens; see [cost of ownership](cost-of-ownership.md#upgrades).
- **New or changed config keys.** Compare your `config.json` with the sample in the new release.

## Back up

Stop the engine first, so nothing writes to the vault while you copy it and the backup holds everything the old
release wrote: `sudo systemctl stop svod` for the [runbook](runbook-central-instance.md) setup, or stop your
launchd job or the process you started by hand. Under the runbook setup the files belong to the `svod` user, so run
the commands in this guide as that user (`sudo -u svod …`). Then:

1. Keep the old app-image directory. Do not delete or overwrite it; unpack the new release next to it.
2. Copy `config.json` and the `secrets` directory next to it (for example `cp -a`), keeping the file modes.
3. Back up the vault. It is a git repo, so one bundle holds the full history:

   ```bash
   git -C <vault> bundle create ~/svod-pre-upgrade.bundle --all
   ```

   If you configured a per-vault backup remote, push to it instead; see
   [per-vault backup](runbook-central-instance.md#11-per-vault-backup-adr-0014).
4. Copy the vault's `.svod` directory too, but you can skip `.svod/index`. The Lucene index under `.svod/index`
   is derived data and the engine rebuilds it from the notes.

## Upgrade

1. Make sure the engine is still stopped (see [Back up](#back-up)).
2. Download the new release into a new directory and check it against `SHA256SUMS`, as in section 1(a) of the
   [runbook](runbook-central-instance.md#1a-from-a-release-tarball-not-run):

   ```bash
   grep ' SvodEngine-linux-x64.tar.gz$' SHA256SUMS | sha256sum -c -
   ```

3. Unpack it next to the old one. Do not start it yet: run the first checks below with the new launcher first.
4. Start it with the same `config.json` as before. Under systemd, point `ExecStart` at the new launcher, then
   `sudo systemctl daemon-reload` and `sudo systemctl start svod`.

### If you used the install script

For an install made by the [one-command install](../README.md#install-with-one-command-macos-and-linux), these steps
replace steps 2 and 3:

1. Stop the engine and [back up](#back-up).
2. Remove only the command script `~/.local/bin/svod-engine`. Keep the version folders in
   `~/.local/share/svod-engine`.
3. Run the installer again. It puts the new release in its own version folder next to the old one.
4. Run the [checks](#check-after-the-upgrade), then start the engine.

A service that names a version folder (for example in `ExecStart`) must be pointed at the launcher in the new folder.
So must the Claude Desktop entry and the start command that `svod-engine init` printed: they name the version folder
that was installed then. Put the full path of `~/.local/bin/svod-engine` there instead, and they follow every upgrade.
After an in-place self-update, a folder's name may no longer match the version inside it; the installer then refuses
to reuse that folder.

## Check after the upgrade

With the engine still stopped, run the new release's launcher (not the old one that may still be on your `PATH`):

```bash
svod-engine --version
svod-engine doctor <config.json>
svod-engine lint <config.json>
svod-engine audit-verify <config.json>
```

- `--version` shows the version you meant to install.
- `doctor` should print no `FAIL` lines. Run it while the engine is stopped: with the engine up, its ports
  check reports them in use.
- `lint` exits 1 on a failing finding (warnings only exit 0); `audit-verify` exits 1 when it finds something. `lint` runs only with the engine stopped.

Then start the engine (step 4 above) and check that it serves:

```bash
curl -fsS http://127.0.0.1:7517/ready
```

- `/ready` returns 200 once the engine is serving; `-f` makes curl fail on the 503 it returns before that. Use
  the https URL and your certificate if you enabled TLS.
- Run a search from your MCP client and open a note you know.

If the release reindexes, the engine serves a fast text-only pass first and fills in the embeddings later. Set
`indexing.blockStartup` to `true` if you would rather wait for the full index before it starts serving.

## Roll back

1. Stop the engine.
2. Point it back at the old app-image directory and restore the `config.json` and `secrets` copies you made
   before the upgrade. Keep those copies: this guide does not promise that an older engine accepts config keys a
   newer one added.
3. Delete each vault's `.svod/index` directory. The new release may have written it in a format the old one
   cannot open, and it is derived data, so the old engine rebuilds it from the notes (that costs the same
   reindex again).
4. Run the checks above with the old launcher, then start it.

The vault needs no restore, because notes are plain git and the history is intact.

With the [one-command install](../README.md#install-with-one-command-macos-and-linux), still restore the `config.json`
and `secrets` copies in step 2. To point back at the old version, remove only the command script
`~/.local/bin/svod-engine`, then run the installer with `SVOD_VERSION` set to the old version:

```bash
curl -fsSL https://raw.githubusercontent.com/FleetQ/svod-engine/main/dist/install.sh | SVOD_VERSION=‹old version› sh
```

It reuses the old version folder if that still reports the old version, without downloading anything. If you updated
that folder in place with self-update, its name may no longer match its version and the installer refuses to reuse it.
In that case rename the folder (for example, add `-updated` to its name) and run the same command again: it downloads
the old release into a new folder.
A service or a Claude Desktop entry that names a version folder must be pointed back at the launcher in the old one.

If the newer release wrote `recalled` lines to an agent audit log (the recall trail, see `memory.recallTrail`), an
older engine's `audit-verify` and `audit-rotate` report that log as `BROKEN`, because it does not know their `paths`
field. The notes and the log are intact, and the newer engine verifies the log again. After a rollback, keep the
newer launcher for audit checks.

If agents wrote bad notes while you tried the new version, preview what one agent changed since a commit or
date, then apply it:

```bash
svod-engine undo-agent <config.json> <agent> --since <commit|date>
svod-engine undo-agent <config.json> <agent> --since <commit|date> --apply
```

It makes one new commit and does not rewrite history. Run it with the engine stopped.
