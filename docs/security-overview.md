# Security and data-handling overview

A one-page summary for security reviews and vendor questionnaires. It covers the engine in this
repository (`svod-engine`). Every claim links to the code that implements it, and
[`SecurityOverviewDocsTest`](../engine/src/test/kotlin/dev/svod/engine/security/SecurityOverviewDocsTest.kt)
checks the defaults, paths and rules quoted here against that code, so CI fails if the page drifts.

Svod is software you run yourself. It is not a hosted service, and no Svod operator receives your data.
For the question-by-question version, see [security-questionnaire.md](security-questionnaire.md).

## At a glance

| Question | Answer |
|---|---|
| Where is data stored? | On the machine running the engine: plain Markdown files in a local git repository per vault, plus a derived index under the vault's `.svod/`. |
| Is data encrypted at rest? | Not by the engine itself; supported through host volume encryption with a key you hold, see [Encryption at rest](#encryption-at-rest) / [ADR-0021](adr/0021-encryption-at-rest.md). |
| Is data encrypted in transit? | Loopback-only by default. A shared engine must enable TLS on both the App API and MCP before it may bind off loopback. |
| How do users authenticate? | People: personal API keys (`svk_…`, 256 random bits). Agents: one MCP bearer token per agent. |
| Role-based access? | Yes. Per-vault grants: `READER` / `EDITOR` for people, plus engine admin. Agents get per-vault roles. |
| SSO / SAML / OIDC? | OIDC (App API, people only); no SAML. |
| Audit logging? | Yes. Append-only JSON-lines logs for agent writes and refused agent calls and for keyed App API requests, plus git authorship on every commit. Note paths delivered by `context_pack` are logged; `read`, `search`, `grep` and MCP resources are not. |
| Deletion? | Soft delete to `.trash/`, restore, and admin purge. Purged content remains in git history. |
| Telemetry? | No usage or analytics telemetry. Opt-in error reporting: ERROR log lines go to Sentry only when the operator sets the `SENTRY_DSN` environment variable. |
| Third-party data processors? | None by default. Note text goes only to endpoints the operator configures: an embedder (Ollama or OpenAI-compatible), a remote reranker, a graph-summary or memory-extraction LLM (Ollama), and sync/backup git remotes. Error logs go to Sentry only if `SENTRY_DSN` is set. See [Outbound connections](#outbound-connections). |
| Certifications? | None (no SOC 2, ISO 27001 or HIPAA attestation). |

## Data location

- Notes are plain Markdown files in a git repository, one per vault, at the path set in the
  config (`vaults[].path`, or the legacy `vaultPath`), see
  [`SvodConfig.kt`](../engine/src/main/kotlin/dev/svod/engine/lifecycle/SvodConfig.kt). Every
  change is a git commit ([`core/SvodEngine.kt`](../engine/src/main/kotlin/dev/svod/engine/core/SvodEngine.kt),
  [`core/GitRepo.kt`](../engine/src/main/kotlin/dev/svod/engine/core/GitRepo.kt)).
- The search index (Lucene) and the link/graph sidecars are derived data, and the agent audit log
  is not (it cannot be rebuilt, so keep it when you delete the index). All of them live under
  the vault's `.svod/` directory, which is never committed
  ([`core/VaultPath.kt`](../engine/src/main/kotlin/dev/svod/engine/core/VaultPath.kt) reserves
  `.git`, `.svod` and `.trash`).
- Engine logs go to the console and to rolling files in `$SVOD_LOG_DIR` (default
  `~/.svod/logs`), kept for 14 days and capped at 500 MB
  ([`logback.xml`](../engine/src/main/resources/logback.xml)). Log lines can contain note paths,
  vault names and exception text, so protect that directory like the vault.
- The default embedder is `onnx-local` (`EmbedderSettings.provider`): the model runs in-process
  ([`index/OnnxLocalEmbedder.kt`](../engine/src/main/kotlin/dev/svod/engine/index/OnnxLocalEmbedder.kt)).
  With the default settings, note text does not leave the machine. It can be sent to another
  host only through a service the operator configures: an Ollama or OpenAI-compatible embedder,
  a remote reranker, an Ollama graph-summary or memory-extraction LLM, or a sync/backup git
  remote. The full list, with the config keys, is under
  [Outbound connections](#outbound-connections).

## Encryption at rest

The engine does not encrypt data itself. The supported setup is host volume or full-disk
encryption whose key you hold and control: LUKS2 / dm-crypt on Linux servers, FileVault on macOS,
BitLocker on Windows ([ADR-0021](adr/0021-encryption-at-rest.md); for a Debian server see the
[central-instance runbook](runbook-central-instance.md#5a-encryption-at-rest)). The key stays with
you: Svod never sees, stores or needs it, because the engine only reads and writes files on a
volume the operating system has already unlocked.

Put **all** of these on the encrypted volume. `SecurityOverviewDocsTest` reads the fixed paths,
the `.svod/` files and the path environment variables from the code and fails CI when this list
misses one. It cannot follow paths that come from configuration at runtime (vaults, external
sources, git remotes), so those are named here by the setting that holds them.

- **Each vault**, at `vaults[].path` (or the legacy `vaultPath`). Vaults created through the API
  without a path go next to the first vault, or under `~/.svod/vaults` when there is none. A
  config-less start uses `~/svod-vault`. Inside each vault:
  - the notes and `.trash/`, and the git history in `.git/`;
  - `.svod/`, which holds the plain-text note content in another form: the search index
    `.svod/index` (note text, stored fields, embedding vectors), the graph sidecar `.svod/graph`,
    the agent audit log under `.svod/audit`, the legacy model copy `.svod/models`, the
    external-source registry and manifests `.svod/sources.json` and `.svod/source-manifests`,
    the memory inbox `.svod/recall-proposals.json` and `.svod/recall-distill.json`, and
    `.svod/backup.json`, `.svod/sync-resolutions.json` and the vault lock `.svod/lock`.
- **Every external source folder** (ADR-0016): a folder registered as an external source of a
  vault can be any absolute path. Svod imports the notes from it, and with `writeBack` on it
  writes vault edits back into it. Keep those folders on the encrypted volume too.
- **Local git remotes**: a sync or backup remote that is a path on this machine (a shared bare
  repository, for example) holds the full git history and belongs on the volume as well.
- **The config directory** (the folder holding the config file; `svod-engine init` defaults to
  `~/svod`): the config itself, the key and token files in `secrets/`, the App API audit log
  `audit-api.log` and `user-activity.json`. A start without a config file uses `~/.svod` as that
  directory instead: secrets in `~/.svod/secrets`, plus `~/.svod/audit-api.log` and
  `~/.svod/user-activity.json`.
- **Logs**: `$SVOD_LOG_DIR`, default `~/.svod/logs`. The macOS service that `svod-engine service` writes also keeps
  the engine's console output in `~/Library/Logs/svod`.
- **Files under the service user's home**, mostly in `~/.config/svod`: the discovery file
  `~/.config/svod/engine.json` (or wherever `$SVOD_DISCOVERY_FILE` points), the
  host id `~/.config/svod/host-id`, the self-update log `~/.config/svod/self-update.log`, and the
  downloaded model cache `~/.cache/svod-models` (model weights only, no note data).

The simplest layout is one encrypted volume holding the vaults, the config directory and the
service user's home, as in the runbook.

**Not covered by the volume.** Data that leaves the machine is outside it: sync and backup git
remotes receive the full git history, and Sentry receives ERROR log lines when `SENTRY_DSN` is set
(see [Outbound connections](#outbound-connections)). Encrypt those on their own terms, for example
an encrypted disk on the remote git host. Volume encryption protects a powered-off or stolen disk,
not a running, unlocked host.

## Network exposure

- By default the engine binds to `127.0.0.1`: the App API on port `7517` and MCP on port `7518`
  ([`SvodConfig.kt`](../engine/src/main/kotlin/dev/svod/engine/lifecycle/SvodConfig.kt)).
- To bind any other address, `SvodConfig.validate()` refuses to start unless **all** of these are
  set: `appApiTls` (HTTPS for the App API), `mcpTls` (HTTPS for MCP), at least one entry in
  `users` with `admin` set to true, and `localAdmin` set to false (ADR-0019,
  [`docs/adr/`](adr/)). There is no plain-HTTP mode off loopback.
- The keyless loopback admin (`localAdmin`) is accepted only when the peer address is loopback,
  the `Host` header names a loopback host and there is no foreign `Origin`. This blocks DNS
  rebinding and cross-origin requests or WebSockets from a browser on the same machine
  ([`api/AppApiAuth.kt`](../engine/src/main/kotlin/dev/svod/engine/api/AppApiAuth.kt)). No CORS
  is enabled.
- MCP always requires a bearer token. It also answers 403, before authentication, to a request
  whose `Origin` is neither the engine's own loopback origin nor the origin of `publicMcpUrl`; a
  request without `Origin` is not affected
  ([`mcp/McpOriginGuard.kt`](../engine/src/main/kotlin/dev/svod/engine/mcp/McpOriginGuard.kt)).
- Only `localhost`, `127.0.0.1` and `::1` count as local names, so a keyless call that names
  `127.0.0.2` is refused.
- `/health` and `/ready` are unauthenticated by design and return no vault data. `/metrics`
  lists vaults, so on a shared engine it requires an admin key. On a `localAdmin` engine
  `/metrics` is open and is not covered by the `Host`/`Origin` check.

## Authentication and access control

- **Agents (MCP).** Each agent has its own bearer token (`agents[].token`), so one agent can be
  revoked without affecting others, at runtime through `/api/v1/agents`
  ([`lifecycle/AgentController.kt`](../engine/src/main/kotlin/dev/svod/engine/lifecycle/AgentController.kt)).
  Tokens may be given as secret references, and token comparison is constant-time
  ([`mcp/Agent.kt`](../engine/src/main/kotlin/dev/svod/engine/mcp/Agent.kt)). An optional
  `agents[].expiresAt` (ISO-8601 instant) makes MCP refuse the token from that instant; `doctor`'s
  `expiry` check warns before and after. Each agent is
  granted specific vaults with a role per vault (ADR-0020). A `READ_ONLY` agent is never offered
  write tools: its `tools/list` lists only the reading tools, and a write tool called by name is
  answered like a tool that does not exist. For least privilege, `agents[].tools` narrows an agent
  further to a named list of tools. It is applied on top of the role and never grants a tool the
  role denies, and an unknown tool name stops the engine from starting. The optional
  `"writePaths": ["projects/x"]` limits where the agent may write: a mutating tool aimed at a path
  outside those folders is denied and audited. Reads are not limited, the list never widens the
  role, and a bad entry stops the engine from starting.
- **Read-only vaults.** A vault with `readOnly: true` in its `vaults[]` entry only accepts reader tools
  from MCP agents: write, edit, move (also as the target of a cross-vault move), delete, restore, remember,
  extract_memories, promote and unknown tools are refused for every agent, whatever its role or grant,
  maintainer included. It is not an App API or filesystem lock: people with editor or admin keys, sync
  and source sync still change the vault, which is how updates are published.
- **People (App API).** Personal keys are `svk_`-prefixed, 256 random bits from `SecureRandom`
  ([`lifecycle/UserController.kt`](../engine/src/main/kotlin/dev/svod/engine/lifecycle/UserController.kt)).
  The config holds only a reference to the key: `env:`, `file:` or `keychain:`.
  `SvodConfig.validate()` rejects a key written inline. Keys are compared in constant time
  ([`api/Principal.kt`](../engine/src/main/kotlin/dev/svod/engine/api/Principal.kt)), and revoking or
  rotating a key takes effect immediately.
- **OIDC sign-in (App API, people only).** Off unless `oidc` is set in the config. The engine then
  also accepts an RS256 OIDC ID token from the company identity provider as the bearer credential. It
  checks the signature against the provider's JWKS, the issuer, that the audience contains `clientId`,
  the expiry (60 s skew) and, by default, `email_verified`. The verified email is matched, case-insensitively,
  to the explicitly configured `users[].email` of an existing person, whose admin flag and vault grants
  apply unchanged. There is no automatic user creation, and a token whose email matches nobody is a 401.
  Personal keys and MCP agent tokens work as before
  ([`security/OidcVerifier.kt`](../engine/src/main/kotlin/dev/svod/engine/security/OidcVerifier.kt),
  [ADR-0022](adr/0022-oidc-bearer-sign-in.md)).
- **Roles.** A person has per-vault grants of `READER` or `EDITOR`, and may be an engine admin.
  Admin-only routes (users, agents, vaults, backup, settings and so on) return 403 to non-admins. A
  vault the caller has no grant for returns 404, the same as an unknown vault, so vault names
  cannot be enumerated ([`api/AppApiAuth.kt`](../engine/src/main/kotlin/dev/svod/engine/api/AppApiAuth.kt)).
- **Local single-user mode.** `localAdmin` (default `true`) lets a keyless request from the same
  machine act as the admin, so a desktop install works without keys. A shared engine must set it
  to `false`.
- **Terminal review.** `svod-engine review` is a client of the App API under these same rules. It reads the personal
  key from `SVOD_API_KEY`, never takes it as an argument or prints it, and refuses plain HTTP to a non-loopback
  address. It is not a barrier against an agent that has a shell on the same machine while `localAdmin` is on.
- Keys and tokens are never logged. Refusals are logged with the peer address and reason, not the key.

## Secrets

- Secret config values (agent tokens, TLS keystore passwords, remote API keys) can be given as
  references resolved at runtime: `env:NAME`, `file:/path` or `keychain:name` (macOS)
  ([`security/Secrets.kt`](../engine/src/main/kotlin/dev/svod/engine/security/Secrets.kt)).
  These fields also accept a literal value, so keep the config file owner-only. Personal API
  keys are the exception: they must be references.
- Secret files the engine writes itself are created owner-only (0600)
  ([`security/SecretFiles.kt`](../engine/src/main/kotlin/dev/svod/engine/security/SecretFiles.kt),
  [`lifecycle/SecretStore.kt`](../engine/src/main/kotlin/dev/svod/engine/lifecycle/SecretStore.kt)).
- A new personal key is shown once, when it is created. It is never returned by the API again.

## Pre-commit secret scan

- The scan is **opt-in**: `secretScanning` is off by default. Enable it in the config to use it.
  A config written by `svod-engine init`, and the sample configs in `dist/`, already turn it on.
- When it is enabled, [`security/SecretScanner.kt`](../engine/src/main/kotlin/dev/svod/engine/security/SecretScanner.kt)
  blocks a **note write** *before* the commit if the note contains a real private key (key
  material, not just a quoted `BEGIN` line) or a high-confidence token pattern. The rule ids a
  blocked write reports:
  - `private-key`: private key material (PEM, OpenSSH, or inlined with escaped newlines).
  - `aws-access-key-id`: AWS access key ids.
  - `github-token`: GitHub classic and app tokens (`ghp_`, `gho_`, `ghu_`, `ghs_`, `ghr_`).
  - `github-fine-grained-token`: GitHub fine-grained personal access tokens (`github_pat_`).
  - `gitlab-token`: GitLab personal access tokens (`glpat-`).
  - `slack-token`: Slack tokens (`xoxb-` and the other `xox` forms).
  - `google-api-key`: Google API keys.
  - `openai-api-key`: OpenAI project, service-account and admin keys, and the legacy key form.
  - `anthropic-api-key`: Anthropic API and admin keys (`sk-ant-`).
  - `stripe-live-key`: Stripe live secret and restricted keys only; test keys and publishable
    keys are not blocked.
  - `npm-token`: npm access tokens (`npm_`).
  - `huggingface-token`: Hugging Face tokens (`hf_`).
  - `jwt`: JSON Web Tokens.
  - `private-key-assignment`: `api_key = "…"`-style assignments of a long literal value.
  - `sendgrid-api-key`: SendGrid API keys (`SG.`).
  - `slack-webhook`: Slack incoming-webhook URLs (`hooks.slack.com/services/…`).
  - `discord-webhook`: Discord webhook URLs, on `discord.com` and `discordapp.com`.
  - `curl-user-password`: a literal `user:password` given to `curl -u` or `--user`. Not matched:
    variables, placeholders, passwords shorter than 8 characters or without both a letter and a
    digit, passwords with `$`, `<`, `>`, `{`, `}`, `*` or `%` in them, user names with `$`, `<`, `>`,
    `{` or `}` in them (so also a variable user name with a literal password), an option that comes
    after a `|` or more than 500 characters after `curl`, and a command split over several lines
    with a backslash. A backslash, quote or backtick ends the password, so only the part before it
    is checked. In a transcript, only that part is redacted and the rest of the command is kept.
- **Session transcripts are redacted, not blocked.** In a session transcript sent to
  `POST /api/v1/memory/capture`, every secret the rules above recognise, also in JSON-escaped form,
  is redacted to `[redacted:‹rule-id›]` before the commit when the scan is on. If the finished note
  still holds a match (for example in the project name), the capture is refused with 422 and
  nothing is written. With the scan off, the transcript is stored verbatim. Transcripts captured
  earlier or with the scan off remain in git history, so rotate those credentials. See
  [`api/AppApiServer.kt`](../engine/src/main/kotlin/dev/svod/engine/api/AppApiServer.kt).
- **Not scanned, even when the scan is on:**
  - **Marking sessions distilled.** `/api/v1/memory/sessions/mark-distilled` only flips a flag in
    an already committed session note and rewrites it without scanning (`writeBytes` in
    [`core/SvodEngine.kt`](../engine/src/main/kotlin/dev/svod/engine/core/SvodEngine.kt)), so a
    secret already in that note stays there.
  - **Binary files.** Attachments and other non-Markdown files written through `writeBytes` or
    imported as binary entries are stored without scanning.
- Imported text files that trip the scanner are skipped, and incoming synced files are
  quarantined as conflicts rather than written
  ([`sync/SyncEngine.kt`](../engine/src/main/kotlin/dev/svod/engine/sync/SyncEngine.kt)).
- `svod-engine lint` runs the same rules read-only over notes already in the vault, whatever
  `secretScanning` is set to, to find keys in notes written before the scan was on, imported, or
  edited in Obsidian. Each `secret` finding gives the note path, rule id and line, never the
  matched value. It does not scan git history, `messy/` drafts or binary files, and removing a key
  from a note leaves it in git history, so rotate the credential. This is CLI only: the App API
  route `GET /api/v1/lint` does not run the secret scan.
- The rules are tuned for few false positives, so they are not a complete DLP control.

## Personal data review

- The review is **opt-in**: `personalDataScanning` is off by default, and `svod-engine init` does
  not turn it on. Enable it in the config to use it.
- When it is enabled, [`security/PersonalDataScanner.kt`](../engine/src/main/kotlin/dev/svod/engine/security/PersonalDataScanner.kt)
  looks for email addresses, international phone numbers written with a `+` prefix, IBANs that pass
  the mod-97 check and card numbers that pass the Luhn check.
- It applies only to an **agent's** MCP `write`, `edit` and `remember`, and only to personal data
  the call **adds** (data the note already held does not count). The App API, sync, import and
  session capture are not scanned, and neither is a person's approval in the review queue.
- A matching note is not blocked: it is committed with `status: provisional`, so it **does** enter
  git history, but it is hidden from search and `context_pack` and waits in the Memory review
  queue until a person approves it. For `remember` this overrides any `status` the agent asked for.
  While a note is `provisional`, an agent's `write` or `edit` that keeps the personal data in it
  keeps it `provisional`, even if the agent sets another `status`. The same holds for a declined
  (`revoked`) note: an agent that moves it out of `revoked` with the personal data still in it sends
  it back to the review queue. For `remember`, the `subject` and `source` are scanned with the content.
- Frontmatter is updated in place; other keys and the body are kept. Frontmatter that does not
  parse is kept as it was, below a new header.
- It is **not a security boundary**. The review queue only controls what recall shows by default:
  an agent with write access can still read the note, delete it, or remove the personal data and
  then change its `status`, and the rules miss many formats (see below).
- The tool result lists each finding as rule and line only (for example `email (line 2)`); the
  audit log records the rule names. Matched values are never returned or logged.
- It is a review aid, not a GDPR erasure tool: approving or declining a note does not remove
  anything from git history.
- Known false negatives: local phone numbers without a `+` prefix, names, postal addresses and
  national ID numbers are not detected.

## Content rules

- Content rules are **opt-in**: `contentRules` is an empty list, so they are off by default, and
  `svod-engine init` does not set any. An operator adds them to the config as
  `{"name": "...", "pattern": "<regex>", "action": "reject" | "review", "paths": ["folder/"]}`;
  `paths` is optional (folders, no globs; `customers/` and `customers` both cover `customers/…` but
  not `customers-archive/`, and a path written with `\` is matched as the `/` path it is stored at)
  and without it a rule applies to every path.
- [`security/ContentRuleScanner.kt`](../engine/src/main/kotlin/dev/svod/engine/security/ContentRuleScanner.kt)
  matches each pattern line by line. Only an **agent's** MCP `write`, `edit`, `remember` and
  `extract_memories` are checked, and only matches the call **adds** (text the note already held
  does not count, so old notes stay editable). The App API, sync, import, `move`, `promote` and
  session capture are not checked.
- A `reject` match refuses the write like a secret match does: the result has status `blocked` and
  nothing is committed. For `remember` the check runs before classification, so rejected text is
  never sent to an embedder or model.
- A `review` match stores the note with `status: provisional`, so it **does** enter git history, but
  it waits in the Memory review queue, out of default recall, until a person approves it. As with
  personal data review, an agent cannot clear a `provisional` or declined note by rewriting its
  `status` while the match stays in it.
- Tool results and the audit log carry rule names and line numbers only (for example
  `codename (line 2)`); the matched text is never returned or logged.
- An invalid rule (bad regex, a pattern that matches empty text, unknown action, blank or
  duplicate name, empty `paths` or a glob in it) fails
  `svod-engine doctor` and the engine refuses to start. The error names the rule, never the pattern.
- Patterns are trusted operator config: there is no regex timeout, and a slow pattern runs on every
  agent write.
- It is **not a security boundary**. An agent can rephrase text so a pattern misses it, and an agent
  with write access can delete or move a note.

## Reviewed notes

- The protection is **opt-in**: `memory.protectReviewed` is `false`, so it is off by default. With it
  off, an agent with write access can change or delete a note a person approved.
- A reviewed note is a `.md` note that has `reviewed_at` in its frontmatter and a `status` other than
  `provisional`: one a person approved or declined and has not reopened. An approved version that a
  newer approval replaced stays reviewed. In frontmatter that does not parse, a `reviewed_at` line is
  enough: the note stays protected until a person repairs it.
- With it on, an agent's MCP `write`, `edit`, `delete`, `move` (also into another vault), `promote`,
  `remember` and `extract_memories` cannot change, remove or retire a reviewed note. The call gets
  status `denied`, is audited as `reviewed note`, and commits nothing. A `provisional` memory can
  still name an approved one in `supersedes`; a person's approval replaces it.
- The App API, sync, import and a person's review are not limited.
- A reviewer's optional reason is stored as `review_reason`, plain note text that every agent able to read the note
  can see (the `denied` message repeats it, and `recent_changes` returns it with the decision on the note's path),
  so it must not hold anything private. On an unprotected note an agent
  with write access can edit it.
- Limits: when an agent moves a note, a `[[wikilink]]` to it inside a reviewed note is still
  rewritten (a new path with a control character or line break is refused as `bad_request`). On a note
  no person has reviewed, an agent can still write its own `status` or `reviewed_at`, including setting
  a waiting note to `active`.
- It is **not a security boundary**.

## Separate reviewer

- The rule is **opt-in**: `memory.separateReviewer` is `false`, so it is off by default.
- With it on, `POST /api/v1/memory/review` with action `approve` answers 403 `own_agent_proposal` when any
  commit in the note's history was made by an agent bound to the reviewer (`agents[].user`), even if another
  person approved an earlier version. Declining and reopening still work. Another person whose own agents did
  not change the note can approve it; when agents of both people changed a note, a third person has to.
- Only approval in the review queue is checked, so only notes waiting for review are held. It is useful
  together with `requireReview`.
- It is **not a security boundary**. Limits:
  - An agent that is not bound to a person is not matched.
  - A keyless local admin approval is not matched: set `localAdmin` to `false`.
  - A person or agent with write access can change `status` directly through file writes.
  - Matching uses the commit email: changing a person's email loses older matches, and two people with the
    same email count as one.
  - A note a person moved in from another vault does not bring its history.
  - Heavy edits combined with a rename can break rename following.

## Folder approvers

- The rule is **opt-in**: `memory.approvers` is empty, so it is off by default. It maps a vault folder to user
  ids from `users[]` and is read at startup, so a change needs a restart:

  ```json
  "memory": { "approvers": { "security": ["maria"], "security/keys": ["ivan"] } }
  ```

- In a listed folder, `POST /api/v1/memory/review` answers 403 `not_approver` to `approve`, `decline`,
  `reopen` and `defer` from anyone but the listed users and engine admins. The most specific folder wins and does not
  inherit its parent's approvers. Folder names are matched on whole path segments, ignoring case.
- An approver still needs an `EDITOR` grant on the vault: being listed never widens access.
- An approval that would revoke a superseded procedure or marked memory in a listed folder is refused too, and
  nothing is written.
- The same map applies to every vault of the engine.
- Anyone who can read the review queue sees the approvers' user ids.
- It covers review actions only and is **not a security boundary**. A person or agent with write access can
  still change `status` through a file write, or move the note to another folder. With `localAdmin` on, a
  keyless local caller counts as an admin.
- The same holds for `defer`: an agent with write access can write `deferred_until` and `deferred_by` itself. Such a
  row only moves to the end of the queue; it stays listed and counted, and a date more than 365 days ahead is
  ignored. A defer is a commit, so it restarts the wait shown by `waitDays`, `review-digest` and the `lint`
  `pending-review` finding.

## Audit trail

- **Agents.** Every MCP write (successful, conflicting or blocked), every call refused by a
  per-vault grant role and every rate-limited call is appended as one JSON line to
  `.svod/audit/audit.log` inside each vault, created owner-only
  ([`mcp/AuditLog.kt`](../engine/src/main/kotlin/dev/svod/engine/mcp/AuditLog.kt),
  [`mcp/SvodTools.kt`](../engine/src/main/kotlin/dev/svod/engine/mcp/SvodTools.kt),
  wired in [`lifecycle/SvodNode.kt`](../engine/src/main/kotlin/dev/svod/engine/lifecycle/SvodNode.kt)).
  A successful `context_pack` call is logged as the paths of the notes it delivered (outcome
  `recalled`, at most 100 per line; never the query or note text; `index` rows from `indexRest` are
  titles only and are not logged). This is on by default; `memory.recallTrail` set to `false` stops it.
  Other successful reads (`read`, `search`, `grep`, MCP resources and the like) are not logged.
  `GET /api/v1/audit/recalls?path=...` (engine admins only) lists per note which agents received it,
  first, last and how often, from the live log and the archived ones.
  A `READ_ONLY` agent's attempt to call a write tool never reaches a tool, so it is not logged.
  Engine admins can read the trail over the App API at `GET /api/v1/audit?vault=...`: read-only
  (the route never creates, writes or truncates the file), newest first, filterable by agent,
  outcome and since, and paged. Non-admins get 403. Entries carry scanner rule names and commit
  ids, never secret values. The reference web viewer's "Audit log" pane shows the same trail
  read-only to admin keys (and to the keyless local UI on a single-user engine); a non-admin key
  sees an "admin key needed" message there instead.
- **Hash chain.** Each agent audit entry carries `prevHash` (the previous entry's `hash`, or 64
  zeros for the first chained entry) and `hash` (SHA-256 of the entry with `prevHash` set and
  `hash` left out), so the lines form a chain. `svod-engine audit-verify <config.json>` checks
  every configured vault's chain read-only (it never writes the file and can run while the engine
  is up) and exits 1 at the first edited, removed or reordered line, or a line inserted after the
  first chained line. A chained line counts as edited unless it is byte-for-byte the engine's own
  encoding, so extra keys, reordered keys or changed whitespace are caught too. Lines written
  before this version have no hash and count as pre-chain; they are never rewritten. The App API
  log `audit-api.log` is not chained. The check also follows archived segments (see Rotation).
- **Rotation.** `svod-engine audit-rotate <config.json>` (engine stopped) moves `.svod/audit/audit.log`
  unchanged into `.svod/audit/archive/` and starts a new log whose first entry is a chained anchor
  (agent `svod-audit-rotate`) carrying the archived file's last hash. It never deletes or rewrites
  anything, and it refuses when the chain is already broken. `audit-verify` checks every archived
  file and fails on a missing, edited or unlinked one. The App API audit route and `agent-report`
  read only the live file; the `audit/recalls` route also reads the archived ones.
- **People.** Every keyed App API request, and every refusal, is one JSON line in
  `audit-api.log` in the config directory. The file is created 0600 and never contains request
  bodies, query strings (except the `vault` parameter) or `Authorization` values
  ([`api/ApiAuditLog.kt`](../engine/src/main/kotlin/dev/svod/engine/api/ApiAuditLog.kt)).
- **Content history.** Every change is a git commit authored by the person or agent who made it.
  An agent acting for a person adds a `Svod-Agent:` trailer.
- Not audited: keyless loopback requests on a single-user engine (the local UI), and successful
  read-only MCP calls by agents other than `context_pack` deliveries (`read`, `search`, `grep`, MCP
  resources and the like).

## Deletion and retention

- Delete is a soft delete: a commit that moves the note under `.trash/`. Restore moves it back. People
  restore through the App API and web viewer; WRITER agents restore through the MCP `restore` tool. Either
  way the restore is a commit credited to the caller, and an MCP restore also gets an audit log entry.
- An admin **purge** removes a trashed note from the working tree in a `purge:` commit
  (`doPurge` in [`core/SvodEngine.kt`](../engine/src/main/kotlin/dev/svod/engine/core/SvodEngine.kt)).
- **Purged content stays in git history** and in any sync or backup remotes. Erasing it fully
  (for example for a GDPR erasure request) means rewriting git history outside Svod and in every
  remote. Follow the [erasure guide](erasure-guide.md).
- There is no automatic retention period or expiry for notes or logs. Audit log retention is
  operator-managed: archived logs are kept until the operator removes them, and then `audit-verify` fails.
- **Incident recovery:** `svod-engine undo-agent` reverts what one agent changed since a commit or date
  ([`core/AgentUndo.kt`](../engine/src/main/kotlin/dev/svod/engine/core/AgentUndo.kt)). It is CLI-only (not an MCP
  tool or App API route, so agents cannot call it), needs shell access and a stopped engine, previews by default,
  and with `--apply` adds one `svod-undo` commit. It rewrites no history and only soft-deletes (into `.trash/`).
  Restored bytes come from git history and are not secret-scanned again.

## Programs named in git config

A vault, and a folder given to `svod-engine lint --code-root`, is treated as data: what is stored in its repository
does not start a program through Svod.

- **Hooks** are not run, neither by the engine's JGit nor by the native `git` it calls. That includes hooks from a
  `core.hooksPath` in your own user-level or system-level config: a `pre-push` check there does not see Svod's pushes.
- `core.fsmonitor`, `log.showSignature` (which would start `gpg.program`) and a hooks path are switched off on every
  native `git` call. No such call fetches from a remote or refreshes the index, which could trigger a hook.
- A remote's own `uploadpack` or `receivepack` program is not run; a fetch from a remote with its own `uploadpack`
  fails.
- **Filters** (`clean`, `smudge`, `process`) defined in the repository's own config, or in a file it includes, are
  never run. Sync does not fast-forward while one is defined, even if no `.gitattributes` line uses it. Where Svod
  stages the whole vault (recovery when it opens, a full scan for outside changes, a sync merge), a file that needs
  such a filter makes the commit fail. The recovery step runs on every open while a filter is defined there, so a
  vault with such a file does not open, even with no uncommitted change, and an engine that serves it does not start.
- **Submodules** have a git config of their own, so Svod does not look for uncommitted edits inside them.

**Do not rely on a filter to encrypt a vault.** Notes written, moved, reverted or restored through Svod, and outside
edits picked up by the file watcher, are committed as their exact bytes. No filter is applied to them, wherever it is
defined. With git-crypt, for example, those notes are stored unencrypted in git history and reach your remotes that
way; with git-lfs, the file itself is stored instead of a pointer. See [Encryption at rest](#encryption-at-rest).

Filters in your user-level and system-level git config stay trusted: Svod does not block one where it stages the whole
vault or sync checks files out, as long as the vault's own config defines no filter at all. While it defines one, even
an unrelated or unused one, your own filters are refused there too, so a vault with a file that needs one of them does
not open. The error names the setting to remove from the vault's config. A trusted filter is a program of its own and
may read the vault's git config: git-lfs, for example, takes extension and transfer programs from there. Svod does not
control what it starts.

Svod does not fetch history that a partial clone lacks. With a treeless clone (`--filter=tree:0`) as `--code-root`, the
changed-code check is incomplete. With a treeless clone as the vault, reading a note's history fails, and `lint` stops
with an error (exit code 2). Use a full clone for both.

## Outbound connections

The engine makes no outbound connections except these:

- **Model download.** On first run, the local embedding model (and the reranker model, if
  enabled) is downloaded over HTTPS
  ([`index/ModelManager.kt`](../engine/src/main/kotlin/dev/svod/engine/index/ModelManager.kt)).
- **Update check.** When an update check is requested, the engine asks GitHub releases for the
  latest version and the release's published SHA-256 checksum
  ([`lifecycle/UpdateService.kt`](../engine/src/main/kotlin/dev/svod/engine/lifecycle/UpdateService.kt)).
  When an admin applies an update, the installed self-update script downloads the release asset
  from GitHub.
- **Operator-configured services that receive note text.** None of these is on by default
  beyond the local ONNX embedder. Each sends note or conversation text to the endpoint the
  operator sets:
  - **Ollama embedder** (`embedder.provider` `ollama` / `local-ollama`): note chunks go to
    `embedder.endpoint`, else `embedder.ollamaEndpoint` (default `http://127.0.0.1:11434`)
    ([`index/OllamaEmbedder.kt`](../engine/src/main/kotlin/dev/svod/engine/index/OllamaEmbedder.kt)).
  - **OpenAI-compatible embedder** (`embedder.provider` `remote-openai` / `openai`): note chunks
    go to `embedder.endpoint`, which defaults to `https://api.openai.com` when unset
    ([`index/OpenAiEmbedder.kt`](../engine/src/main/kotlin/dev/svod/engine/index/OpenAiEmbedder.kt)).
    The embedder's model list, which an admin can request, calls the same endpoint
    ([`lifecycle/EmbedderController.kt`](../engine/src/main/kotlin/dev/svod/engine/lifecycle/EmbedderController.kt)).
  - **Remote reranker** (`reranker.provider` `remote` / `remote-tei` / `tei`): the query and
    candidate passages go to `reranker.endpoint` (default `http://127.0.0.1:8080`)
    ([`index/RemoteReranker.kt`](../engine/src/main/kotlin/dev/svod/engine/index/RemoteReranker.kt)).
  - **Graph summaries** (`graph.summaryProvider` `ollama` / `local-ollama`): note excerpts go to
    `graph.summaryEndpoint`, else the embedder's endpoint, even when that is a `remote-openai`
    endpoint
    ([`graphrag/SummaryLlm.kt`](../engine/src/main/kotlin/dev/svod/engine/graphrag/SummaryLlm.kt)).
  - **Memory extraction** (`memory.extractionProvider` `ollama` / `local-ollama`): conversation text goes to
    `memory.extractionEndpoint`, else the embedder's Ollama endpoint. It never falls back to a
    `remote-openai` endpoint
    ([`memory/MemoryExtractor.kt`](../engine/src/main/kotlin/dev/svod/engine/memory/MemoryExtractor.kt),
    [`SvodConfig.kt`](../engine/src/main/kotlin/dev/svod/engine/lifecycle/SvodConfig.kt)).
  - **Sync, backup and clone** git remotes: the vault's full git history goes to the remotes
    configured for each vault and for `backup`
    ([`sync/SyncGit.kt`](../engine/src/main/kotlin/dev/svod/engine/sync/SyncGit.kt),
    [`sync/SyncBootstrap.kt`](../engine/src/main/kotlin/dev/svod/engine/sync/SyncBootstrap.kt)).
    `svod-engine restore-check` only fetches from each backup remote, into a temp folder it deletes
    afterwards
    ([`RestoreCheck.kt`](../engine/src/main/kotlin/dev/svod/engine/RestoreCheck.kt)).
- **Identity provider (opt-in).** Only when `oidc` is set, the engine fetches the provider's discovery
  document (unless `oidc.jwksUri` is given) and its signing keys (JWKS) over HTTPS, with a 5 s timeout
  and no redirects. Keys are cached for 10 minutes. No note text and no token is sent
  ([`security/OidcVerifier.kt`](../engine/src/main/kotlin/dev/svod/engine/security/OidcVerifier.kt)).
- **Stdio bridge.** `svod-engine stdio` (started by an MCP client such as Claude Desktop) does not run an
  engine: it forwards the client's MCP messages, with the agent token from `SVOD_TOKEN`, to the MCP endpoint
  in `--url` or `SVOD_MCP_URL` (default the local engine on `127.0.0.1`)
  ([`mcp/StdioBridge.kt`](../engine/src/main/kotlin/dev/svod/engine/mcp/StdioBridge.kt)). The opt-in Claude
  Code hooks (`svod-engine hook`) use the same bridge, with the token from `SVOD_TOKEN` or `SVOD_AGENT_TOKEN`:
  `session-end` sends the session's user prompts and assistant text to that MCP endpoint, after a secret check
  on your machine that does not depend on the engine's `secretScanning`; `session-start` sends the project
  folder's name, not the full path, to the same endpoint
  ([`mcp/ClaudeCodeHook.kt`](../engine/src/main/kotlin/dev/svod/engine/mcp/ClaudeCodeHook.kt)).
- **Connection check (opt-in).** `svod-engine doctor --connect` sends one agent's token to the MCP address
  from the config to test the login. It refuses plain HTTP to a non-loopback address, follows no redirects
  and sends no note text
  ([`lifecycle/DoctorConnect.kt`](../engine/src/main/kotlin/dev/svod/engine/lifecycle/DoctorConnect.kt)).
- **Terminal review.** `svod-engine review` does not run an engine either: it sends the note path, the decision
  with its optional reason, and the personal key from `SVOD_API_KEY` (if set) to the App API in `--url` (default the
  address in the config). It refuses plain HTTP to a non-loopback address and follows no redirects
  ([`ReviewCli.kt`](../engine/src/main/kotlin/dev/svod/engine/ReviewCli.kt)).
- **Endpoint checks.** `SvodConfig.validate()` does not restrict the embedder, reranker, summary
  or extraction endpoints to loopback, and it does not require HTTPS for them. Ollama endpoints
  are plain `http://` by default, so pointing one at another host sends note text unencrypted
  unless you put it behind TLS. Only git remotes are checked: with `denyPrivateRemotes` on (for
  hosted engines) a remote must be an HTTPS URL naming a public host, and the connection checks
  the address it reached
  ([`sync/RemoteGuard.kt`](../engine/src/main/kotlin/dev/svod/engine/sync/RemoteGuard.kt)).
- **Error reporting to Sentry (opt-in).** The engine bundles the Sentry logback appender
  (`io.sentry:sentry-logback`), attached to the root logger for ERROR lines
  ([`logback.xml`](../engine/src/main/resources/logback.xml), ADR-0013). It sends nothing unless
  the `SENTRY_DSN` environment variable is set. When it is set, every ERROR log line, with its
  message and exception text, goes to that Sentry project. Those can include note paths, vault
  names and fragments of error output, so treat the Sentry project as a data processor. To keep
  it off, leave `SENTRY_DSN` unset.
- **No usage telemetry.** The engine sends no usage or analytics data. This statement covers the
  engine in this repository; check separately distributed clients on their own terms.

## Known gaps

- **No encryption at rest** by Svod. Rely on full-disk or volume encryption on the host, with a key
  you hold ([Encryption at rest](#encryption-at-rest), [ADR-0021](adr/0021-encryption-at-rest.md)).
- **No SAML SSO** and no SCIM provisioning; OIDC sign-in covers people on the App API only, not MCP agents.
- **No SOC 2, ISO 27001 or HIPAA attestation.** Svod is software you run yourself, not a hosted
  service.
- **No automatic audit log rotation or retention period.** Rotation is manual (`audit-rotate`).
  `audit-api.log` is not rotated by `audit-rotate` and grows until the operator moves it aside by hand. Removing old archived
  files makes `audit-verify` fail.
- **The agent audit log's hash chain has no outside anchor.** Someone with write access to
  `.svod/audit/audit.log` can rewrite it in full, recomputing every later hash, or cut lines off
  the end, and `audit-verify` will not notice. Hash-less lines are accepted as pre-chain only
  before the first chained line, so made-up hash-less entries added at the start of the file are
  not detected either (`audit-verify` prints the pre-chain count; on a vault whose log was chained
  from the start it should be 0). For stronger guarantees, copy the log or its last hash off the
  machine regularly.
- **`audit-verify` can raise a false alarm while the engine writes.** A last line without its
  newline is reported as an incomplete last line (still being written, or torn by a crash).
  Run the check again; if it persists, the line was torn by a crash and every later run exits 1
  until an operator looks at it. The engine's next entry starts on a new line and chains from the
  last whole entry, so deleting the torn line restores a valid chain.
- **Purge does not rewrite git history** (see [Deletion and retention](#deletion-and-retention)).
- **Limited expiry.** Person App API keys have no expiry and stay valid until revoked or rotated. Agent token
  expiry is opt-in per agent (`expiresAt`), with no automatic rotation.
- **The secret scan has exceptions.** Binary files are committed without scanning. In session
  transcripts stored through `POST /api/v1/memory/capture`, only recognised patterns are redacted,
  and only when `secretScanning` is on; transcripts captured earlier or with the scan off remain in
  git history (see [Pre-commit secret scan](#pre-commit-secret-scan)). Rotate those credentials;
  removing them means rewriting git history.

## Reporting a vulnerability

See [`SECURITY.md`](../SECURITY.md) for how to report a vulnerability privately and which versions
receive fixes.
