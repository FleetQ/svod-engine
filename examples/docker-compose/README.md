# Shared engine in a container

A container-ready starting point for a shared Svod engine: a sample config with container paths under `/srv/svod`, file-based secrets, no local admin and the engine's own git backup to a remote.

**Not included yet:** a `compose.yaml`. No Svod image is published either. Build the image from [`dist/central-docker/Dockerfile`](../../dist/central-docker/Dockerfile) after `gradlew installDist` (the Dockerfile copies the `svod-engine/` install directory next to it). Until a compose file is added, use this page for the config, the volume layout and the healthcheck.

## Volume layout

Mount one volume at `/srv/svod`:

```
/srv/svod/
  config/            config.json (copy of config.example.json)
  config/secrets/    token, key and keystore password files (mode 700)
  config/tls/        engine.p12 keystore
  vaults/            one git repository per vault, e.g. vaults/team
  home/              HOME for the engine: logs and the discovery file
```

`/srv/svod` must stay writable. The engine rewrites `config.json` and writes into `secrets/`. The image's root filesystem itself can be read-only.

## Running as a non-root user

Run the container with a fixed non-root uid and make that uid own `/srv/svod`. Set `HOME=/srv/svod/home` so logs and the discovery file persist with the volume.

Create the secret files with a restrictive umask, for example:

```sh
umask 077
mkdir -p /srv/svod/config/secrets
openssl rand -hex 32 > /srv/svod/config/secrets/agent-claude.token
openssl rand -hex 32 > /srv/svod/config/secrets/user-admin.key
openssl rand -hex 32 > /srv/svod/config/secrets/keystore.pass
```

The keystore `engine.p12` must use that password. The sample config sets a non-loopback host, so the engine requires TLS on both ports, at least one user and `localAdmin: false`.

## Config

Copy this to `/srv/svod/config/config.json`. It is the same file as [`config.example.json`](config.example.json).

```json
{
  "host": "0.0.0.0",
  "appApiPort": 7517,
  "mcpPort": 7518,
  "hostId": "svod-shared",
  "vaults": [{ "id": "team", "path": "/srv/svod/vaults/team" }],
  "defaultVault": "team",
  "embedder": { "provider": "none" },
  "localAdmin": false,
  "secretScanning": true,
  "users": [
    { "userId": "admin", "name": "Example Admin", "email": "admin@example.com",
      "keyRef": "file:/srv/svod/config/secrets/user-admin.key", "admin": true,
      "grants": [{ "vault": "team", "role": "EDITOR" }] }
  ],
  "agents": [
    { "token": "file:/srv/svod/config/secrets/agent-claude.token", "agentId": "team-claude",
      "role": "WRITE", "user": "admin", "vaults": [{ "vault": "team", "role": "maintainer" }] }
  ],
  "backup": {
    "remote": "https://git.example.com/your-org/svod-backup.git",
    "backupOnStartup": true,
    "backupIntervalMinutes": 60
  },
  "mcpTls": { "keystorePath": "/srv/svod/config/tls/engine.p12", "keystorePassword": "file:/srv/svod/config/secrets/keystore.pass",
              "keyAlias": "svod", "keyPassword": "file:/srv/svod/config/secrets/keystore.pass" },
  "appApiTls": { "keystorePath": "/srv/svod/config/tls/engine.p12", "keystorePassword": "file:/srv/svod/config/secrets/keystore.pass",
                 "keyAlias": "svod", "keyPassword": "file:/srv/svod/config/secrets/keystore.pass" }
}
```

Every secret is a `file:` reference, so no token or key sits in the config. Replace the placeholder names, email and backup remote.

## Backup

Off-site backup is the engine's own `backup` setting: it pushes the vaults to the git remote on startup and every 60 minutes here. No sidecar container is needed. The remote in the sample is a placeholder without credentials. See the [central instance runbook](../../docs/runbook-central-instance.md) for running the engine.

## Healthcheck

Two options:

- `GET /health` on the App API port (7517). The sample config serves it over HTTPS.
- `svod-engine doctor /srv/svod/config/config.json`. It exits 0 while the engine runs, because a port that the running engine itself uses is only a warning.

## Next steps

- [Sizing a shared engine](../../docs/sizing.md)
- [Upgrade](../../docs/upgrade.md)
- [Restore from backup](../../docs/restore-from-backup.md)
- [Central instance runbook](../../docs/runbook-central-instance.md)
