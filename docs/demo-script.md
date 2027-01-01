# Sales demo script: Svod in 10 minutes

This page is for sales and solution engineers who present Svod live. It runs on the sample vault from
`svod-engine init --demo`. Each step has what to run, what the buyer should see, and a likely objection with the
page that answers it. In the commands, `‹...›` marks a value you fill in.

## Before the call

Do this ahead of time. It is not part of the 10 minutes.

1. Create the demo in a new folder:

```sh
svod-engine init ~/svod-demo --demo
```

This writes `~/svod-demo/config.json` and seeds sample notes, among them `demo/start-here.md`, a few notes about a
made-up project called Atlas, one duplicate pair and one note that waits for review,
`demo/memory/cache-ttl.md`. It never overwrites an existing config or a non-empty vault folder.

2. Check the setup:

```sh
svod-engine doctor ~/svod-demo/config.json
```

3. `init` writes one agent, with the id `agent` and no review. In `config.json`, replace the `agents` list with two
   agents and keep the other keys. `demo-reviewed` has its memories reviewed. `demo-scoped` can write only under
   `demo/projects/atlas`. The tokens below are placeholders: use your own long random values.

```json
{
  "agents": [
    {
      "token": "sva_placeholder-token-for-reviewed-agent",
      "agentId": "demo-reviewed",
      "role": "WRITE",
      "name": "Reviewed agent",
      "requireReview": true
    },
    {
      "token": "sva_placeholder-token-for-scoped-agent",
      "agentId": "demo-scoped",
      "role": "WRITE",
      "name": "Scoped agent",
      "writePaths": ["demo/projects/atlas"]
    }
  ]
}
```

4. Start the engine and leave its terminal open:

```sh
svod-engine ~/svod-demo/config.json
```

5. Connect two MCP clients, or two sessions of one client, one with each token. See
   [Connecting clients](connect-clients.md). The client setups that `init` printed carry the old token, so put the
   new one in.

Keep a second terminal ready for `curl` and the CLI. Rehearse once, then stop the engine and repeat steps 1 to 5
in another folder for the call: a fresh demo has the default agent again. Use that folder instead of `~/svod-demo` in
every command below.

## Timeline

| Step | Minutes | What the buyer sees |
| --- | --- | --- |
| 1. Set the scene | 1 | Memory is plain Markdown in git |
| 2. An agent writes, a reviewer approves | 3 | A memory waits for a person |
| 3. Search finds it | 1 | The approved memory is recalled |
| 4. Agent isolation | 2 | A write outside the agent's folder is refused |
| 5. Audit and undo | 2 | The log checks out and one agent's work is reverted |
| 6. Evidence pack | 1 | A folder of reports to hand to a reviewer |

## 1. Set the scene

Open `demo/start-here.md` from the vault folder in any editor:

```sh
cat ~/svod-demo/vault/demo/start-here.md
git -C ~/svod-demo/vault log --oneline
```

Say: every note is a Markdown file, and every change is a git commit.

Expected output: the "Start here" note with its links to the Atlas notes and to `demo/memory/cache-ttl`, and a
log with the commit `demo: seed sample notes`.

Objection: "Why not a hosted memory service?" See [Choosing a memory tool](choose-memory-tool.md).

## 2. An agent writes, a reviewer approves

In the client that uses the reviewed agent's token, ask: "Remember that the Atlas staging database is reset every
Monday." The agent calls the `remember` tool.

Expected output: the tool result has `memoryStatus` set to `provisional` and a path under `memory/fact/`.

List the review queue:

```sh
curl http://127.0.0.1:7517/api/v1/memory/review
```

Expected output: the new memory and the seeded `demo/memory/cache-ttl.md`, each with a `path` and a `revision`.

Approve the new memory:

```sh
curl -X POST http://127.0.0.1:7517/api/v1/memory/review \
  -H 'Content-Type: application/json' \
  -d '{"path": "‹path from the list›", "action": "approve", "expectedRevision": "‹revision from the list›"}'
```

If the agent does not call the tool, approve `demo/memory/cache-ttl.md` from the list in the same way and search
for "cache lifetime" in step 3.

For teams that want the queue in a cron job or chat message, there is
`svod-engine review-digest ~/svod-demo/config.json`. It works while the engine runs; the demo shows it in step 5.
It lists what still waits, including `demo/memory/cache-ttl.md` if you did not approve it.

Objection: "Who checks what agents store?" A person does, for facts, policies and procedures that an agent with review on stores through `remember`. `remember` ignores a `status` such an agent passes. `write`, `edit`, `move` and `delete` are not held. See [Reviewed memory in 10 minutes](quickstart-reviewed-memory.md) and the limits in [Memory poisoning defense](memory-poisoning-defense.md).

## 3. Search finds it

In the scoped agent's client, ask: "Search memory for the staging database." The agent calls the `search` tool.

Expected output: the approved memory is among the hits. Before the approval it was not returned. The demo config
has no embedder, so this is keyword search: use words that are in the note.

Then show who wrote it. Open the web viewer at `http://127.0.0.1:7517/`, open that memory from the search results,
press **Who wrote this**, then **Show diff** on one block.

Expected output: the memory's text is credited to the agent, and the lines the approval changed are credited to whoever
approved it (the local API shows as `svod-ui`).

Press **Who wrote this** again. Then spot it and fix it. Say the memory turned out to be wrong. With that memory still
open, press **Retire**, give a reason and confirm with **Retire memory**. Ask the agent to search again.

Expected output: the memory is no longer among the hits. In the viewer, **Recently decided** under Memory review lists it
with your reason and a **Reopen** button.

Objection: "How good is the search on our data?" You can measure it on your own vault. See [Retrieval quality](retrieval-quality.md).

## 4. Agent isolation

In the scoped agent's client, ask it to use the `write` tool to create `demo/projects/other.md`, which is outside
its folder.

Expected output: the call is refused: `agent 'demo-scoped' may not write 'demo/projects/other.md' (outside its writePaths)`.

Then ask it to create `demo/projects/atlas/demo-call.md` with one line of text.

Expected output: the write succeeds and returns a `revision` and a `commit`.

Objection: "Can a misbehaving agent overwrite everything?" `writePaths` limits where it writes, not what it reads. See [Memory poisoning defense](memory-poisoning-defense.md).

## 5. Audit and undo

Stop the engine with Ctrl-C: only `undo-agent` here needs the engine stopped.

```sh
svod-engine review-digest ~/svod-demo/config.json
svod-engine audit-verify ~/svod-demo/config.json
svod-engine undo-agent ~/svod-demo/config.json demo-scoped --since ‹date›
```

Use yesterday's date as `‹date›`, in the form year-month-day. A date means the start of that day in UTC, so today's
local date can still lie in the future and match nothing. In a fresh demo, yesterday covers the whole call.

Expected output: `review-digest` lists the notes still waiting. `audit-verify` reports `ok` for the vault. The
`undo-agent` line starts with `undo-agent: preview, nothing changed` and lists `demo/projects/atlas/demo-call.md`
to trash.

```sh
svod-engine undo-agent ~/svod-demo/config.json demo-scoped --since ‹date› --apply
```

Expected output: `undo-agent: applied in commit` followed by the commit id. History is not rewritten, and notes
that someone else changed later are skipped and listed.

Objection: "What do we do when a token leaks?" See [Incident response](incident-response.md).

## 6. Evidence pack

The engine is still stopped.

```sh
svod-engine evidence-pack ~/svod-demo/config.json --out ~/svod-demo-evidence
```

Expected output: a new dated folder with JSON reports, `manifest.json` and `SHA256SUMS`. It holds no note text.
The command exits 1 here, because the `lint` report finds the duplicate pair that the demo seeds on purpose. Say
so before you run it.

Objection: "What can we show an auditor?" See [Compliance controls](compliance-controls.md), which also lists what these reports do not prove.

## Objection handling

| Objection | Answer from |
| --- | --- |
| "Where is our data, and is there telemetry?" | [FAQ](faq.md) |
| "What happens if we leave?" | [FAQ](faq.md) |
| "What does it cost to run?" | [Cost of ownership](cost-of-ownership.md) |
| "How does it compare with the tool we use now?" | [Choosing a memory tool](choose-memory-tool.md) |
| "Is it encrypted at rest? Do you have SSO or certifications?" | [Security overview](security-overview.md#known-gaps) |

## After the call

- [Evaluate Svod in one day](evaluate-svod.md): send this to a buyer who wants a proof of concept.
- [Adoption playbook](adoption-playbook.md): the first four weeks after a passed proof of concept.
