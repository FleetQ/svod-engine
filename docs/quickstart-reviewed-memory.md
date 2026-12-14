# Agent memory with human review in 10 minutes

This page is a copy-paste walkthrough. You create a vault, make one agent's memories wait for a
person, let the agent remember something, and approve or decline it. At the end you undo an agent's
changes and check the vault. Every `svod-engine` command below exists in this repository. For how
this compares with other tools, see [Svod vs human-reviewed agent memory](compare-reviewed-memory.md).

## Before you start

You need the `svod-engine` binary and a checkout of this repository (the viewer files live in
`examples/web-viewer`). Download a release or build from source as described in the
[README](../README.md#download--install). The short version is in the
[Quickstart](../README.md#quickstart).

## 1. Create a vault

```sh
svod-engine init ~/svod
```

This writes `~/svod/config.json` and never overwrites an existing one. The config has one `WRITE`
agent with `"agentId": "agent"` and a generated token. Keep that token: your client needs it.

## 2. Turn on review for one agent

Open `~/svod/config.json`. In the entry of the agent `agent`, add `"requireReview": true`. Then add a
top-level `"webViewerPath"` that points to `examples/web-viewer` in your checkout. Keep the other
fields as `init` wrote them:

```json
{
  "agents": [
    { "token": "‹token init wrote›", "agentId": "agent", "role": "WRITE", "name": "My agent", "requireReview": true }
  ],
  "webViewerPath": "/path/to/checkout/examples/web-viewer"
}
```

What this does:

- `fact`, `policy` and `procedure` memories from this agent wait as `provisional` by default.
  `preference`, `episode` and `note` memories are stored `active` at once.
- Review is a default, not a security boundary. An agent that passes its own `status` to `remember`
  (for example `active`) skips the queue, and `write` or `edit` can change a note's frontmatter.
- Agents without their own `requireReview` follow `memory.requireReview`, which is off by default
  since 1.30.0.

## 3. Start the engine and the viewer

```sh
svod-engine ~/svod/config.json
```

Open `http://127.0.0.1:7517/` in your browser. To check the setup first, run
`svod-engine doctor ~/svod/config.json`. It changes nothing.

## 4. Connect a client

For Claude Code (`init` printed this line with your token filled in):

```sh
claude mcp add --transport http svod-memory http://127.0.0.1:7518/mcp --header "Authorization: Bearer ‹token init wrote›"
```

For other clients, see [Connecting an LLM agent](../README.md#connecting-an-llm-agent).

## 5. Let the agent remember

Ask the agent: "Remember that our staging database is reset every Monday." The agent calls the
`remember` tool. A memory without a `type` is a `fact`, so with review on it is saved as `provisional`.

A provisional memory is not used yet. Ask the agent to recall it, or call the `context_pack` tool
yourself: it does not return the memory until a person approves it.

## 6. Approve or decline

In the viewer, open the Memory review pane. Pick the memory, then approve or decline it.

Or use the App API. List the queue:

```sh
curl http://127.0.0.1:7517/api/v1/memory/review
```

Then act on one item. `action` is `approve`, `decline` or `reopen`. `expectedRevision` is optional:
if you leave it out, the engine uses the revision it reads.

```sh
curl -X POST http://127.0.0.1:7517/api/v1/memory/review \
  -H "Content-Type: application/json" \
  -d '{"path": "‹path from the list›", "action": "approve"}'
```

An approved memory becomes `active`, and `context_pack` returns it from then on. A declined one is
revoked. Either way the change is committed to git as you.

The App API is described in the [README](../README.md#the-ui-interface--local-app-api).

## 7. Undo, lint and verify

Stop the engine before you run `undo-agent` or `lint`: both run only while the engine is stopped.
`audit-verify` does not take the vault lock, so it also works while the engine is running.

Preview what an agent changed since a date, then apply the revert:

```sh
svod-engine undo-agent ~/svod/config.json agent --since 2026-01-01
svod-engine undo-agent ~/svod/config.json agent --since 2026-01-01 --apply
```

Lint the vault. It reports memories stuck in review for longer than `--review-days` (default 7):

```sh
svod-engine lint ~/svod/config.json
```

Check that the agent audit log was not tampered with:

```sh
svod-engine audit-verify ~/svod/config.json
```

## Next steps

- [Svod vs human-reviewed agent memory](compare-reviewed-memory.md) for a side-by-side comparison.
- [Security overview](security-overview.md): `secretScanning` (on in a config `init` wrote) blocks a
  note write before the commit. `personalDataScanning` (off by default; `init` does not turn it on)
  sends agent writes that add emails, `+` phone numbers, IBANs or card numbers to the Memory review
  queue.
- [Troubleshooting](../README.md#troubleshooting) if something does not start.
