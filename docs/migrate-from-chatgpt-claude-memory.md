# Moving from ChatGPT or Claude.ai memory

ChatGPT and Claude.ai can both save short memories about you. This page shows how to copy those saved memories into a Svod vault, so they become plain Markdown notes in git that you can review, edit and share with your agents.

## Why move

- Memories in a vault are Markdown files in a git repository: every change is a commit, and you can read, diff and roll back each one.
- The same memories can serve every agent you connect over MCP, not one chat product.
- With `--review`, nothing is trusted until a person approves it.

## What carries over

- The text of each saved memory, one note per memory.
- A `created` date, when a JSON export has a `created_at` or `created` string.
- A `chat-memory` tag and a source tag (`chatgpt` or `claude-ai`).

## Getting your memories out

Neither vendor documents a stable machine-readable memory export, so the simplest route is to copy the list by hand.

- ⚠️ ChatGPT: Settings → Personalization → Manage memories (vendor claim, check the current menu names). Copy the entries into a `.txt` file.
- ⚠️ Claude.ai: the memory section of the settings (vendor claim, check the current menu names). Copy the entries into a `.txt` file.
- Alternatively, ask the assistant to list its saved memories verbatim, one per line, and paste the answer into a `.txt` file.

The importer reads two kinds of file:

- A text list: one memory per line, with an optional leading bullet (`-`, `*`, `•`, `1.` or `1)`). Blank lines, Markdown headings (`# Memories`) and horizontal rules (`---`) are skipped.
- A simple JSON file: an array of strings, an array of objects with a `content`, `memory` or `text` field, or an object with a `memories` array. A `.json` file must be valid JSON; any other file is read as JSON only when it starts with `[` or `{` and parses as JSON, otherwise as a text list.

## Importing into Svod

Stop the engine, then run:

```
svod-engine import-chat-memory <config.json> <export> --from chatgpt|claude [into] [--review]
```

- To preview first, run `svod-engine import-chat-memory <config.json> <export> --from chatgpt|claude --dry-run`. It writes nothing, works with the engine running and shows what would be imported and skipped.
- `--from claude` (or `claude-ai`) or `--from chatgpt` sets the source. The default `into` folder is `chatgpt-memory` or `claude-ai-memory`.
- Each note is written at `into/‹id›.md`, where the id is the first 16 hex characters of the SHA-256 of the memory text. Running the import again is safe: identical notes are unchanged, a locally edited note is never overwritten, and a repeated memory in one file is skipped.
- `--review` adds `type: fact` and `status: provisional` to each note.

## Reviewing what you imported

Notes imported with `--review` have `status: provisional`, so they wait in the Memory review queue and stay out of default recall until a person approves them. List them with `GET /api/v1/memory/review` or in the viewer's review queue. See [Reviewed memory quickstart](quickstart-reviewed-memory.md) for the approval flow. To add a memory by hand later, an agent can use the `remember` tool.

## What does not carry over

- Conversation history and the full data export of either product: only the saved memories are imported.
- Anything the vendor stores that you cannot see in its memory settings.
- Edits you make in the vendor product afterwards: run the import again with a new file to add new memories.

## Sources and date

Checked 2026-12. The vendor menu paths above are claims from each vendor's product and were not verified against the live products. For the same flow with another source, see [Moving from Mem0](migrate-from-mem0.md).
