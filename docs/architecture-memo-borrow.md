# Architecture — self-contained memories (MeMo borrow)

Design: [design-memo-borrow.md](design-memo-borrow.md). Test plan: [test-plan-memo-borrow.md](test-plan-memo-borrow.md).

## Data flow

```
remember(content, …)
  → secret scan (unchanged, may block)
  → personal-data gate (unchanged, may force provisional)
  → self-containment scan  ← new, only when memory.selfContainmentCheck
  → classify (unchanged)
  → buildMemoryNote(needsReview = UNCERTAIN || selfContainment findings)
  → guarded write → result { …, needsReview, selfContainment[], hint }
```

DUPLICATE (exact or classified) stays a no-op: nothing is written, so nothing is flagged.

## Components

### `dev.svod.engine.memory.SelfContainmentScanner`

Sibling of `PersonalDataScanner`, same shape: `class SelfContainmentScanner(val enabled: Boolean)`,
`fun scan(content: String): List<Finding>`, `companion val OFF`.

`data class Finding(val rule: String, val line: Int, val phrase: String)` with
`report() = "$rule (line $line): '$phrase'"`. The phrase is the matched words; unlike personal data
they are not sensitive and tell the agent exactly what to rewrite.

Pre-processing per line (line numbers stay the content's own):
- lines inside a ``` or ~~~ fence are skipped;
- inline code spans (`` `…` ``) and quoted spans (`"…"`, `„…“`, `“…”`, `«…»`, in that order) are blanked;
- the first non-blank raw line is the "first line" for `leading-pronoun`, even if it is only quoted text.

Rules (case-insensitive, Unicode word boundaries):

| Rule | Matches | Not flagged |
|---|---|---|
| `relative-time` | EN: yesterday, today, tomorrow, tonight, last night, this morning/afternoon/evening, last/next week, earlier today, just now. BG: вчера, днес, утре, довечера, снощи, тази сутрин, тази вечер, миналата/следващата седмица, онзи ден, преди малко, току-що | a line that also has an absolute date (`\d{4}-\d{2}-\d{2}`, also as the start of an ISO instant, or `\d{1,2}\.\d{1,2}\.\d{4}`) |
| `context-reference` | EN: as mentioned/discussed/noted/described above/earlier/before, see above, mentioned above, this/that conversation/session/chat/thread, earlier in this/the conversation/session/chat, the previous message/answer/reply/turn. BG: горното, по-горе, гореспоменат…, гореописан…, както казахме/обсъдихме/споменахме, този разговор, тази сесия, този чат, предишното съобщение | — |
| `leading-pronoun` | first word of the content (after a leading `#`/`-`/`*`/`>` marker): it, they, he, she (English case-sensitive, so `IT` is not matched); this/that before is/was/will/would/should/fixed/fixes/broke/breaks/means/works/worked. BG: то, той, тя, те, това | any later line |

At most one finding per rule per line (the first match).

### `SvodConfig.MemorySettings.selfContainmentCheck: Boolean = false`

Read from `"memory": { "selfContainmentCheck": true }`. No App API change: `GET /api/v1/settings` is not
extended in this sprint (additive later if the app needs it).

### `SvodTools`

- constructor param `selfContainmentScanner: SelfContainmentScanner = SelfContainmentScanner.OFF`;
- `rememberUnguarded`: `val selfFindings = selfContainmentScanner.scan(content)` after the personal-data
  gate; `needsReview = plan.classification == UNCERTAIN || selfFindings.isNotEmpty()`;
- result: `needsReview: true` in either case; `selfContainment` array of `report()` strings and `hint`
  ("Write the memory so it reads without this conversation: name the thing instead of a pronoun, use an
  absolute date, drop references to 'above' or 'this session'. Then remember the rewrite with
  supersedes=<path>.") only when there are findings;
- audit detail gains ` self-containment: <rules>` when there are findings.

### `SvodNode.toolsFor`

Passes `SelfContainmentScanner(config.memory.selfContainmentCheck)`.

### MCP descriptions (`SvodMcpServer`)

- `remember`: one sentence — write it to read on its own; with `memory.selfContainmentCheck` on, a
  memory that leans on the conversation is stored with `needs-review: true` and listed in `selfContainment`.
- `search`: one sentence — for a question with several parts, search each part on its own, then search
  the thing they point to.

### Docs

README memory row and memory section, CHANGELOG `Unreleased`, contract `needs-review` description
widened (no schema change). `docs/security-overview.md` is not touched: this is a review aid, not a
security control.

## Tasks
- [x] T1 `SelfContainmentScanner` with the three rules, fences/code/quote skipping, date anchor, and its unit tests
- [x] T2 `memory.selfContainmentCheck` config field (default false) and wiring in `SvodNode.toolsFor`
- [x] T3 `remember` flags `needs-review`, returns `selfContainment` + `hint`, audit detail; tool-level tests (on/off, config parse, duplicate, extract_memories path)
- [x] T4 `remember` and `search` MCP descriptions
- [x] T5 README and CHANGELOG entries
