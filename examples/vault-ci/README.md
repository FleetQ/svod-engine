# Vault CI

Two copy-paste files that run `svod-engine lint --json` on a vault kept in a git remote:

- `svod-vault-lint.yml`: a GitHub Actions workflow. Copy it to `.github/workflows/` in the **vault** repository and set `SVOD_VERSION`.
- `pre-push`: a git hook. Copy it to `.git/hooks/pre-push` in a working clone and run `chmod +x .git/hooks/pre-push`. Do not install it in the folder an engine has open.

Both fail on secrets, broken links and dangling contradicts, and print other findings as warnings. Details, the audit-chain check for the engine host and the reasons for these choices are in [docs/vault-ci.md](../../docs/vault-ci.md).
