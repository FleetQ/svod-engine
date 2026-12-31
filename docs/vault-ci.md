# Vault CI: memory hygiene checks on every push

If your vault lives in a git remote, you can run `svod-engine lint` on every push and fail the build when a note leaks a secret, links to a missing note or points at a contradiction that does not exist. No new infrastructure: one workflow file or one git hook, and the native binary from the releases page.

The recipe is two example files in [`examples/vault-ci/`](../examples/vault-ci/README.md). Both are for **your vault repository**, not for this repository.

Both run the same minimal config. It only points at a clone of the vault and turns semantic search off, which lint does not need:

```json
{"vaultPath": "‹path›", "embedder": {"provider": "none"}}
```

## GitHub Actions

Copy `examples/vault-ci/svod-vault-lint.yml` to `.github/workflows/` in the vault repository and set `SVOD_VERSION` to a release tag.

On every push and pull request it checks out the full history, downloads the `svod-engine-linux-x64` release asset (see [Native binary](../README.md#native-binary-single-executable-no-jvm)), writes the config above into the runner's temp directory (never into the vault) and runs `svod-engine lint <config> --json`. Each finding becomes a `::warning::` or `::error::` annotation. It needs no secrets beyond the default `github.token`, which downloads the release asset.

## Pre-push hook

Copy `examples/vault-ci/pre-push` to `.git/hooks/pre-push` in a human working clone of the vault and `chmod +x` it. **Never install it in the folder an engine has open.**

- `lint` opens the vault the way the engine does, and on open the engine commits any uncommitted change as a `recovery: complete interrupted write` commit. Linting your working tree would therefore commit your half-finished edits. Instead, for every ref you push (git passes them to the hook), the hook makes a temporary `git clone`, checks out the commit being pushed and lints that. So `git push origin feature` checks `feature` even when you are on another branch. It removes the clone afterwards. Deleting a remote ref is not checked.
- The engine does not run the vault's hooks (see [Programs named in git config](security-overview.md#programs-named-in-git-config)), but git commands you run by hand in its folder still do. So the hook exits 0 at once when `.svod/lock` exists, which means an engine has opened that folder.

Skip it once with `git push --no-verify`.

A pre-commit hook is deliberately not offered, for the same two reasons.

## What fails the check

`lint --json` exits 0 when there are no findings or only warnings, 1 when there is a failing finding and 2 on a usage or read error. The recipe fails only on these checks:

- `secret`
- `broken-link`
- `dangling-contradicts`

Both print the others (`stale`, `pending-review`, `expired`, `expiring-soon`, `contradiction`, `duplicate`) as warnings: the workflow as `::warning::` annotations, the hook as `warning` lines. Both fail closed: any other exit code (2, or a crash), or a report they cannot read, fails the check. To change the list, edit `FAIL_CHECKS` at the top of the workflow or of the hook. The check names are the `check` values in the JSON report; see [Troubleshooting](../README.md#troubleshooting) for the report shape.

## Require a person's approval in one folder

A team that wants every note in a folder approved by a person changes its own copy of the workflow or hook: add `--require-approved ‹folder›` to the `svod-engine lint` command and `unapproved` to `FAIL_CHECKS`. The check reads git history, so it needs a full clone (the workflow already checks out the full history); on a shallow clone lint exits 2. It recognises an agent with a custom email only when that agent is in the config lint runs with, so list such agents there. See [what these commands do not prove](compliance-controls.md#what-these-commands-do-not-prove).

## Audit chain on the engine host

`svod-engine audit-verify` checks the hash chain of the audit log. The log lives in `.svod/audit/`, and `.svod/` is gitignored by the vault, so it never reaches the remote. A CI job on a pushed clone would always report that there is no audit log. Run it on the engine host instead, from cron or a systemd timer, and alert on exit 1 or 2:

```
17 * * * * svod-engine audit-verify /etc/svod/config.json --json || echo "audit chain check failed" | mail -s svod ops@example.com
```

See the [compliance control map](compliance-controls.md) for what the audit chain evidences, and [shared memory for a coding-agent team](use-case-coding-agent-team.md) for a setup where a vault remote is shared.
