# Agent memory with human review in 10 minutes

This page is a copy-paste walkthrough. You will create a vault, make one agent's memories wait for a person,
let the agent remember something, approve or decline it, and then check and undo the agent's work.

Review is chosen per agent. It is off by default. An agent with `"requireReview": true` has its fact, policy and
procedure memories stored as `provisional`. They wait in the review queue until you approve them.

## Before you start

You need the `svod-engine` binary. Either download a release (see [Download & install](../README.md#download--install))
or build it from source (see [Quickstart](../README.md#quickstart)).
On macOS (Apple Silicon) and Linux (x64), the quickest way to get the command is to
[install it with one command](../README.md#install-with-one-command-macos-and-linux).

The web viewer is built into the engine, so you need nothing else.

## 1. Create a vault

```sh
svod-engine init ~/svod
```

This writes `~/svod/config.json` and never overwrites an existing one. The config has one `WRITE` agent with the
id `agent` and a random token. The command prints that token and ready-made client setups. Keep the token for
step 4.

To try it on sample data first, add `--demo`:

```sh
svod-engine init ~/svod-demo --demo
```

This also seeds a few linked sample notes, one note waiting in Memory review and one duplicate that
`svod-engine lint` reports. It never overwrites an existing config or a non-empty vault folder.

## 2. Turn on review for one agent

Open `~/svod/config.json`. Add `"requireReview": true` to the agent's entry. Leave the other keys as they are.

```json
{
  "agents": [
    {
      "token": "sva_your-token-stays-as-init-wrote-it",
      "agentId": "agent",
      "role": "WRITE",
      "name": "My agent",
      "requireReview": true
    }
  ]
}
```

Only fact, policy and procedure memories wait as `provisional`. Other types are stored as usual. An agent
without its own `requireReview` follows the engine-wide `memory.requireReview` setting, which is off by default.

## 3. Start the engine and the viewer

To check the setup first, run `svod-engine doctor ~/svod/config.json`. Then start the engine:

```sh
svod-engine ~/svod/config.json
```

Open <http://127.0.0.1:7517/>. That is the built-in web viewer, where you review memories.

## 4. Connect a client

For Claude Code, use the token from step 1:

```sh
claude mcp add --transport http svod-memory http://127.0.0.1:7518/mcp --header "Authorization: Bearer ‹agent token›"
```

Other clients are listed in [Connecting an LLM agent](../README.md#connecting-an-llm-agent).

## 5. Let the agent remember

Ask the agent to remember a fact, for example: "Remember that our staging database is reset every Monday."
The agent calls the `remember` tool. The memory is stored as `provisional`.

Now ask the agent what it knows about staging. The `context_pack` tool does not return the provisional memory.
It only returns it after you approve it.

## 6. Approve or decline

Open the **Memory review** pane in the viewer. Read the memory, then approve or decline it.

You can do the same with the App API. List the queue:

```sh
curl http://127.0.0.1:7517/api/v1/memory/review
```

Each item has a `path` and a `revision`. Approve one by posting the path, the action and the revision back.
The action is `approve`, `decline` or `reopen`:

```sh
curl -X POST http://127.0.0.1:7517/api/v1/memory/review \
  -H 'Content-Type: application/json' \
  -d '{"path": "‹path from the list›", "action": "approve", "expectedRevision": "‹revision from the list›"}'
```

Approve makes the memory `active`. Decline makes it `revoked`. Ask the agent again: `context_pack` now returns
the approved memory.

You can say why, in an optional `reason` of at most 500 characters. To decline with a reason:

```sh
curl -X POST http://127.0.0.1:7517/api/v1/memory/review \
  -H 'Content-Type: application/json' \
  -d '{"path": "<path from the list>", "action": "decline", "reason": "Staging is reset on Sundays"}'
```

The reason is stored in the note as `review_reason`. An agent gets it back when it reads the note or remembers
exactly the same text again, and from `recent_changes`, next to the decision on the note's path.

You can also do it in a terminal, while the engine runs. List the queue and read one memory:

```sh
svod-engine review ~/svod/config.json list
svod-engine review ~/svod/config.json show '<path from the list>'
```

`show` prints the whole note, its revision and ready `approve` and `decline` commands:

```sh
svod-engine review ~/svod/config.json approve '<path>' --revision '<revision from show>'
svod-engine review ~/svod/config.json decline '<path>' --revision '<revision from show>' --reason 'Staging is reset on Sundays'
```

If the note changed after `show`, nothing is approved or declined; run `show` again. On a shared engine, put your
personal key in the `SVOD_API_KEY` environment variable. With TLS, pass `--url https://<host>:<port>` with the host
name in the certificate if the default `localhost` does not match it. With `--url` the config file is not read, so
reviewers do not need access to it.

Like the App API, this is not a barrier against an agent that has a shell on the same machine: while `localAdmin`
is on, a local call without a key counts as you.

## 7. Undo, lint and verify

`undo-agent` and `lint` run with the engine stopped. Stop it first.

Preview what the agent changed since a date. Nothing is changed until you add `--apply`:

```sh
svod-engine undo-agent ~/svod/config.json agent --since 2026-01-01
svod-engine undo-agent ~/svod/config.json agent --since 2026-01-01 --apply
```

`--apply` makes one new commit. History is never rewritten. A note that someone else changed after the agent
is skipped and listed, not reverted. A memory you approved or declined in step 6 is such a note.

Check the vault for memories that wait too long in review, expired notes and broken links. Use `--review-days` to
set how many days count as too long:

```sh
svod-engine lint ~/svod/config.json --review-days 3
```

Check that the agent audit log has not been tampered with. This check also works while the engine runs:

```sh
svod-engine audit-verify ~/svod/config.json
```

## Next steps

- [Reviewed memory compared](compare-reviewed-memory.md): how other tools handle human approval.
- [Security overview](security-overview.md): with `secretScanning` on, a note that holds a secret is blocked
  before the commit. `personalDataScanning` is different: it sends agent writes with personal data to the
  review queue.
- [Troubleshooting](../README.md#troubleshooting): if something does not start.
