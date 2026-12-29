# Project notes for a fleet of coding agents

Several coding agents can keep notes about several repositories in one vault. This page is the whole flow. The names and numbers in it are invented.

## One folder per repository

Pick a folder for each repository, for example `memory/shop-api`. An agent writes with `into` and reads with `folder`:

```json
{"content": "Run the migration tests before changing the order table.", "type": "fact", "subject": "shop-api order table",
 "into": "memory/shop-api", "files": ["src/orders/Table.kt"]}
```

Always pass a `subject`, and start it with the repository's name. `remember` compares a new memory with the whole vault, not only with the `into` folder. With a shared subject such as `deploy`, a procedure for one repository would replace another repository's, and a fact that says the same thing would be answered `deduped` and never stored in the second folder.

`remember` stores it under `memory/shop-api/fact/`. `folder` on `search` and `context_pack` matches whole path segments, so `memory/shop-api` never returns `memory/shop-api-legacy`. Keep the folders under `memory/`: the cluster report below only looks there.

Put `files` (repo-relative paths) on every note about code. `context_pack` with `file` then returns what was recorded about a file before an agent changes it.

## Session start

Load the repository's notes with `context_pack`:

```json
{"folder": "memory/shop-api", "enumerate": true, "indexRest": true, "tokenBudget": 4000}
```

`blocks` holds the notes that fit. With `indexRest`, `index` lists the rest as path and title inside the same `tokenBudget`, and `indexOmitted` counts the ones that did not fit even there. The agent reads a listed note with `read` when it needs it. With a `query`, the notes are ranked first. The list then holds the retrieved hits and the keyword matches: a note that is only close in meaning and was not retrieved is neither listed nor counted.

## Runs that read text from outsiders

An agent that reads issues, pull request comments or web pages can be told to "correct" a note. Have such a run call `remember` with `mayReplace: false`. The call then never changes an existing note: an UPDATE is stored `provisional`, and a person's approval in the review queue does the replacing. `supersedes` is refused together with it.

Without a configured adjudicator a similar fact is classified UNCERTAIN, not UPDATE, and the engine has no setting that configures one. So the UPDATE that waits is usually a new procedure version; a similar fact is stored as a second note marked `needs-review`.

`mayReplace` is a choice the caller makes on each call. It does not cover `write`, `edit`, `delete`, `move` or `extract_memories` (whose memories are always `provisional`, so an update there waits for approval too). Such an agent also needs:

- a `tools` allowlist that leaves those tools out, for example `search`, `context_pack`, `read` and `remember`;
- `writePaths`, for example `memory/shop-api/` (it limits writes, not reads);
- `requireReview`, so that its new facts, policies and procedures wait for a person, whatever `status` it passes to `remember`. It does not hold `write`, `edit`, `delete` or `move`.

See [memory poisoning defense](memory-poisoning-defense.md).

## Every week

1. An admin calls `GET /api/v1/memory/clusters` on the running engine and merges notes that say nearly the same thing.
2. Check for drift against a checkout of the repository:

   ```
   svod-engine lint ~/svod/config.json --code-root ~/src/shop-api
   ```

   This check is CLI-only and needs the engine stopped, or a clone of the vault. It reads repository paths written in inline code in a note's text, not the `files` frontmatter. It checks every note in the default vault against that one checkout, so notes about other repositories are reported as naming missing files: act only on code findings whose path is under `memory/shop-api/`, and run it again for each repository.
3. Work the review queue, as in the [memory hygiene routine](memory-hygiene.md).

## Notes you already have

Import them with the engine stopped, so that they wait for review:

```
svod-engine import-jsonl ~/svod/config.json notes.jsonl memory/shop-api --review
```

See [moving from any JSON-exporting store](migrate-from-jsonl.md).
