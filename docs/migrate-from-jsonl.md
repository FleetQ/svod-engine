# Moving from Hindsight, agentmemory, Statewave or a custom store (JSONL import)

Many memory stores can dump their memories as JSON. This page shows how to turn such a dump into a JSON Lines file (one memory per line) and import it into a Svod vault, so the memories become plain Markdown notes in git that you can review, edit and share with your agents.

## Why move

- Memories in a vault are Markdown files in a git repository: every change is a commit, and you can read, diff and roll back each one.
- The same memories can serve every agent you connect over MCP.
- With `--review`, nothing is trusted until a person approves it.

## The JSONL format

One JSON object per line. Blank lines are ignored.

| Field | Required | Meaning |
|---|---|---|
| `text` | yes | The memory, a non-blank string. |
| `id` | no | A string or an integer, made of letters, digits, `.`, `_` and `-`, starting with a letter or digit, at most 128 characters. It names the note: `into/‹id›.md`. |
| `title` | no | The note title. Default: the first line of the text, cut at 80 characters. |
| `tags` | no | An array of strings, or one string. |
| `created` | no | A date or timestamp, kept as written. |
| `type` | no | One of `policy`, `preference`, `fact`, `episode`, `procedure`. |

Example:

```
{"id": "pref-1", "text": "Prefers tabs over spaces", "tags": ["style"], "created": "2026-01-02", "type": "preference"}
{"text": "The staging database is reset every Monday"}
```

A line without an `id` gets the first 16 hex characters of the SHA-256 of the trimmed text as its id. A single JSON array is refused: convert it with `jq -c '.[]'`. Pretty-printed JSON (one object over several lines) is refused too: write it with `jq -c`.

## Getting your memories out

Use whatever export your store offers, then reshape it with `jq`. ⚠️ Each vendor's export shape below is unverified: check your own file first and adjust the field names.

```
jq -c '.[] | {id, text: .content, tags, created: .created_at}' export.json > memories.jsonl
```

- ⚠️ Hindsight: unverified, export the memories through its API or tooling, then map the text field to `text`.
- ⚠️ agentmemory: unverified, export its stored observations or memories, then map the text field to `text`.
- ⚠️ Statewave: unverified, export its memories, then map the text field to `text`.
- A custom store: write one object per memory with at least `text`.

## Importing into Svod

Stop the engine, then run:

```
svod-engine import-jsonl <config.json> <file.jsonl> [into] [--review]
```

- To preview first, run `svod-engine import-jsonl <config.json> <file.jsonl> --dry-run`. It writes nothing, works with the engine running and shows what would be imported and skipped.
- The default `into` folder is `jsonl`.
- Running the import again is safe: identical notes are unchanged, a locally edited note is never overwritten, and a repeated id in one file is skipped. Bad lines are reported as `line N: reason` and do not stop the import.
- `--review` adds `type` (the line's valid `type`, else `fact`) and `status: provisional` to each note. We recommend it for imports you have not read.

## Reviewing what you imported

Notes imported with `--review` have `status: provisional`, so they wait in the Memory review queue and stay out of default recall until a person approves them. List them with `GET /api/v1/memory/review` or in the viewer's review queue. See [Reviewed memory quickstart](quickstart-reviewed-memory.md) for the approval flow. To add a memory by hand later, an agent can use the `remember` tool.

## What does not carry over

- Embeddings and vector indexes: Svod builds its own index from the notes.
- Graphs and relations between memories.
- Any field beyond `text`, `id`, `title`, `tags`, `created` and `type`.

For a Mem0 export, see [Moving from Mem0](migrate-from-mem0.md).

## Sources and date

Checked 2026-12. The vendor export shapes above were not verified against the live products; the importer itself only reads the fields listed in this page.
