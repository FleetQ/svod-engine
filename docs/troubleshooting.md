# Troubleshooting: symptom, cause, fix

Problems in the first hour, looked up by what you see. Run `svod-engine doctor <config.json>` first and paste
its output when you ask for help. It only reads, and it never prints a secret. Each line is `ok`, `warn` or
`FAIL`, with a one-line fix for a warn or fail. For problems in the notes themselves, such as
broken links or expired notes, stop the engine and run `svod-engine lint <config.json>`.
If the problem started right after an upgrade, see the [upgrade guide](upgrade.md) for the checks and how to roll back.

## MCP client does not connect

**What you see:** the client lists no Svod tools, or reports a connection or authorisation error.

**Likely cause:** the config has no agent, the agent token ref does not resolve, a TLS keystore is missing, or the
client uses a different URL or token than the config.

**Fix:** run `svod-engine doctor <config.json>` and read the doctor check `agents` (at least one agent must exist),
the doctor check `secrets` (every `env:` or `file:` token ref must resolve) and the doctor check `tls` (the keystore
file must exist). Then compare the client's URL and token with the config. Guide:
[Connect MCP clients](connect-clients.md#check-it-works).

**Test the login:** with the engine running, run `svod-engine doctor <config.json> --connect --agent <agentId>`
(`--agent` may be left out when the config has one agent). It logs in with that agent's token at the address the
config gives to clients, and adds lines named `connect`. It tests the engine and the token, not the client's own
config file.

- `logged in`, the tools offered, then one line per vault (`read and write`, `read-only`, or granted but not checked
  when the agent has no `graph_status` tool) and whether remembered memories wait for review. Write access and
  `writePaths` are read from the config file. A warning says when the running engine's tools do not match the agent's
  role or `tools` in that file: restart the engine.
- `cannot connect`: no engine answers at that address. Start it. When the line says the host does not resolve, fix
  `publicMcpUrl` or `host` instead.
- `TLS failure`: Java does not trust the certificate, or it is for another name.
- `401`: the token expired (the line names the instant) or the running engine does not accept it, for example
  because it was started with another token or config.
- `not the engine's MCP endpoint`: `publicMcpUrl`, or `host` and `mcpPort`, point somewhere else.

## Search returns nothing

**What you see:** `context_pack` or search comes back empty, or misses notes that match by meaning but not by
words.

**Likely cause:** keyword search does not need embeddings. The engine builds its keyword index first, within
seconds of start, and fills in embeddings afterwards in the background. With the embedder provider set to `none`,
search stays keyword-only. So a missing or still-downloading `onnx-local` model, or provider `none`, gives
weaker results for queries phrased differently from the note, not empty results. If `context_pack` leaves out a memory an agent just
wrote, check whether it is still waiting in review (see below).

**Fix:** run `svod-engine doctor <config.json>` and read the doctor check `embedder`. A warn means the model will be
fetched on first start; let the first start finish. A fail means `onnxLocalPath` or the model id is wrong; follow
its fix line. To test whether search works at all, search for a word that appears in the note. Guide:
[Retrieval quality](retrieval-quality.md).

## Note stuck in review

**What you see:** an agent wrote a memory, but `context_pack` does not return it.

**Likely cause:** the agent has `requireReview` set, so its writes wait in the review queue until a person
approves them.

**Fix:** open the Memory review pane in the viewer, or use the review API, and approve or decline the memory.
In a terminal, with the engine running, `svod-engine review <config.json> list` shows the queue; `show <path>` prints
a memory with the `approve` and `decline` commands. If it answers 401, set `SVOD_API_KEY` to your personal API key.
If it says the note changed since it was shown, run `show` again and read the new text.
`svod-engine lint <config.json>` only reports memories that have waited
in review longer than `--review-days` (7 by default), so it will not show a memory written in the last hour. Guide:
[Approve or decline](quickstart-reviewed-memory.md#6-approve-or-decline).

## Agent does not get a note

**What you see:** a note is in the vault, but `context_pack` or `search` does not return it to an agent.

**Likely cause:** default recall leaves the note out: it is marked `private: true`, is a captured session
transcript, is a draft under `messy/` (unless `includeMessyInRecall` is on), is revoked, is superseded by another
note, has expired, or is provisional and waits for review.

**Fix:** open the note in the web viewer. Above the text it says which of these applies and, for a superseded note,
links to the replacement when it is in the same vault. No message does not promise delivery: ranking, the token
budget, search filters and the agent's grants still apply.

## Obsidian edits show up as external commits

**What you see:** commits authored as `external` that you did not make, often touching `.obsidian/` files.

**Likely cause:** Obsidian's own settings files live inside the vault folder and the engine commits any change
it finds there.

**Fix:** run `svod-engine doctor <config.json>` and read the doctor check `obsidian`. It warns when a vault folder
has an `.obsidian/` directory; list those files in `.gitignore`, and stop git tracking any it already tracks.
Guide: [Obsidian](obsidian.md).

## Write refused for a grant

**What you see:** an agent's write is refused, or the config is rejected at start with an error about a grant.

**Likely cause:** the agent's path or folder grants in the config are invalid, or do not cover the path it
writes to.

**Fix:** run `svod-engine doctor <config.json>`: the doctor check `config` lists every validation error, not only
the first. On a loopback host, a stale grant is a warn and is ignored. Fix or remove the grant. Doctor only
validates the config: it does not know which path an agent tried to write, so a valid grant that simply does not
cover that path shows as `ok`. In that case compare the path in the refused write with the agent's grants in the
config. Also read the doctor check `grants`: it only warns, and it flags an agent bound to a person that can write
a vault that person only reads (or reaches a vault that person has no grant on), an unbound agent that can write a
vault people only read, a vault no agent reaches, and an agent that lists no vaults and so gets only the default
vault. Fixes: a `{vault, role: reader}` grant for the agent, the vault's `readOnly` flag, or listing the vault in the
agent's `vaults`. For a shared engine see [Central team instance runbook](runbook-central-instance.md).

## Port or token wrong

**What you see:** the engine does not start because a port is in use, or requests are rejected as unauthorised.

**Likely cause:** `appApiPort` or `mcpPort` is taken by another process (or by an engine already running), or the
token the caller sends is not the one the config resolves to.

**Fix:** run `svod-engine doctor <config.json>` and read the doctor check `ports` (stop the process using the port
or change the port in the config), the doctor check `engine` (whether an engine is already running) and the doctor
check `secrets` (the token ref resolves). Guide: [Connect MCP clients](connect-clients.md#check-it-works).
To test a token against the running engine, see [MCP client does not connect](#mcp-client-does-not-connect).

## Engine does not start

**What you see:** the engine exits with code 2 and one line on stderr that starts with `svod-engine:`.

**Likely cause:** the line says which of these it is:

- `unknown command`: the first word is a mistyped command. A config path needs a `/` or a `.` in it, or must exist.
- `config file not found`, `cannot parse` or `invalid config`: the config is missing, is not valid, or has settings
  that are refused. A parse error gives a line and column when it can, but never the config text.
- `cannot listen on`: `appApiPort` or `mcpPort` cannot be opened, usually because another process or an engine
  already running holds it.
- `the vault is locked`: another engine holds the vault.

**Fix:** for a mistyped command, run `svod-engine --help`. For a missing config, run `svod-engine init` or pass the
path of your `config.json`. For a config or port message, run `svod-engine doctor <config.json>`, then fix the config
or stop the process using the port. For a locked vault, stop the other engine.

## Engine is not running after a reboot

**What you see:** the engine worked before, but after a restart of the machine clients cannot connect.

**Likely cause:** no service starts it. Or, on Linux, the user service only starts once you log in because linger is
off. Or the config uses an `env:` secret ref: a service does not get your shell's variables.

**Fix:** from a release build, run `svod-engine service <config.json> --install` and then the commands it prints. It
never overwrites an existing service file. On Linux those include `loginctl enable-linger`, which starts the engine
at boot without a login; on macOS the agent starts at login. The command warns about `env:` refs: use a `file:` ref with
an absolute path instead. The service's output is in `journalctl --user -u svod` on Linux and in
`~/Library/Logs/svod` on macOS.

## Vault is not a git repo

**What you see:** doctor warns that a vault folder is not a git repo yet, or does not exist.

**Likely cause:** the folder is new. This is only a warn.

**Fix:** none needed: the engine creates the folder and the git repo on first start. Read the doctor check `vault`
if it is a `FAIL` instead; that means the folder is not writable by the engine user. Run
`svod-engine lint <config.json>` once notes exist to check their content.
