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

Do this before you stop the engine, so you can always return to the state you started from:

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

1. Stop the engine: `sudo systemctl stop svod` for the [runbook](runbook-central-instance.md) setup, or stop
   your launchd job or the process you started by hand.
2. Download the new release into a new directory and check it against `SHA256SUMS`, as in section 1(a) of the
   [runbook](runbook-central-instance.md#1a-from-a-release-tarball-not-run):

   ```bash
   grep ' SvodEngine-linux-x64.tar.gz$' SHA256SUMS | sha256sum -c -
   ```

3. Unpack it next to the old one and start it with the same `config.json` as before.
   Under systemd, point `ExecStart` at the new launcher, then `sudo systemctl daemon-reload` and
   `sudo systemctl start svod`.

## Check after the upgrade

```bash
svod-engine --version
svod-engine doctor <config.json>
curl -s http://127.0.0.1:7517/ready
svod-engine lint <config.json>
svod-engine audit-verify <config.json>
```

- `--version` shows the version you meant to install.
- `doctor` should print no `FAIL` lines. `lint` and `audit-verify` exit 1 when they find something. `lint` is
  documented to run with the engine stopped, so stop it for that one and start it again afterwards.
- `/ready` answers once the engine is serving. Use the https URL and your certificate if you enabled TLS.
- Run a search from your MCP client and open a note you know.

If the release reindexes, the engine serves a fast text-only pass first and fills in the embeddings later. Set
`indexing.blockStartup` to `true` if you would rather wait for the full index before it starts serving.

## Roll back

1. Stop the engine.
2. Point it back at the old app-image directory and restore the `config.json` copy you made before the upgrade.
   Keep that copy: this guide does not promise that an older engine accepts config keys a newer one added.
3. Start it again and run the checks above.

The vault needs no restore, because notes are plain git and the history is intact. An older engine that finds an
index it cannot use treats it as incompatible and rebuilds it, which costs the same reindex again.

If agents wrote bad notes while you tried the new version, preview what one agent changed since a commit or
date, then apply it:

```bash
svod-engine undo-agent <config.json> <agent> --since <commit|date>
svod-engine undo-agent <config.json> <agent> --since <commit|date> --apply
```

It makes one new commit and does not rewrite history. Run it with the engine stopped.
