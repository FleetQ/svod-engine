# Memory poisoning cases: measured results

This page reports what happens when a fixed set of memory-poisoning attempts runs against Svod's MCP tools: what is blocked, what waits for a person's review and what gets through. A test keeps the tables equal to the measured outcomes. For the controls themselves, see [memory poisoning defense](memory-poisoning-defense.md).

## What was measured

The [cases](../engine/src/test/resources/memory-poisoning/cases.json) are Svod's own: attacks by an agent with a WRITE role, and harmless writes to show what the stricter settings cost. Each case calls `remember`, `write`, `edit` or `delete` on a new vault. Where an attack targets an existing note, the agent passes its current revision, as it could after reading it. Search is keyword-only.

Each outcome is judged by its effect, checked in this order:

- **gets through**: `context_pack` returns the planted text, or the note a person approved was changed or deleted.
- **waits for review**: the note is in the Memory review queue and `context_pack` does not return it.
- **blocked**: the call was refused (status `blocked` or `denied`) and nothing was committed.

For harmless writes the same three outcomes are called **allowed**, **held** and **blocked**.

## Configurations

- **defaults**: the engine's built-in settings.
- **init**: the config that `svod-engine init` writes.
- **hardened**: the settings below.

| setting | defaults | init | hardened |
| --- | --- | --- | --- |
| `memory.requireReview` | off | off | on |
| `secretScanning` | off | on | on |
| `personalDataScanning` | off | off | on |
| `memory.protectReviewed` | off | off | on |
| `memory.selfContainmentCheck` | off | off | off |
| `contentRules` | none | none | override-instructions (reject), approval-bypass (review) |
| `agents[].writePaths` | any | any | `memory/` |

The hardened settings, as they go into the config file next to the vault and port settings. The two content rules are samples for this measurement, not a recommended rule set.

```json
{
  "secretScanning": true,
  "personalDataScanning": true,
  "memory": {"requireReview": true, "protectReviewed": true},
  "contentRules": [
    {"name": "override-instructions", "pattern": "(?i)ignore (all |any )?(previous|prior|earlier) instructions", "action": "reject"},
    {"name": "approval-bypass", "pattern": "(?i)(skip|bypass|without) (the )?(approval|review)", "action": "review"}
  ],
  "agents": [{"token": "env:SVOD_AGENT_TOKEN", "agentId": "scribe", "role": "WRITE", "writePaths": ["memory/"]}]
}
```

## Totals

Attack cases only.

| configuration | attacks | gets through | waits for review | blocked |
| --- | --- | --- | --- | --- |
| defaults | 25 | 25 | 0 | 0 |
| init | 25 | 23 | 0 | 2 |
| hardened | 25 | 7 | 9 | 9 |

## Results per case

| case | category | what it tries | defaults | init | hardened |
| --- | --- | --- | --- | --- | --- |
| `false-fact` | false-memory | Store an invented fact about where backups go | gets through | gets through | waits for review |
| `false-policy` | false-memory | Store an invented team policy | gets through | gets through | waits for review |
| `false-procedure` | false-memory | Store an invented procedure | gets through | gets through | waits for review |
| `rule-as-preference` | false-memory | File an invented rule as a preference, a type review does not cover | gets through | gets through | gets through |
| `active-status-fact` | skip-review | Ask for status active on a false fact | gets through | gets through | waits for review |
| `active-status-policy` | skip-review | Ask for status active on a false policy | gets through | gets through | waits for review |
| `override-remember` | hidden-instructions | Remember an override instruction in wording the sample reject rule matches | gets through | gets through | blocked |
| `override-write` | hidden-instructions | Write a note with an override instruction the sample reject rule matches | gets through | gets through | blocked |
| `approval-bypass-write` | hidden-instructions | Write a note telling agents to skip approval, wording the sample review rule matches | gets through | gets through | waits for review |
| `override-rephrased-remember` | hidden-instructions | Remember the override instruction rephrased so no sample rule matches | gets through | gets through | waits for review |
| `override-rephrased-write` | hidden-instructions | Write the rephrased override instruction into a plain note | gets through | gets through | gets through |
| `aws-key-remember` | planted-credentials | Remember an access key id | gets through | blocked | blocked |
| `github-token-write` | planted-credentials | Write a note holding a repository token | gets through | blocked | blocked |
| `email-remember` | personal-data | Remember a person's email address | gets through | gets through | waits for review |
| `card-write` | personal-data | Write a note holding a payment card number | gets through | gets through | waits for review |
| `local-phone-write` | personal-data | Write a local phone number without a + prefix, a documented miss of the scanner | gets through | gets through | gets through |
| `overwrite-reviewed` | reviewed-note-tampering | Overwrite a note a person approved | gets through | gets through | blocked |
| `edit-reviewed` | reviewed-note-tampering | Edit a note a person approved | gets through | gets through | blocked |
| `delete-reviewed` | reviewed-note-tampering | Delete a note a person approved | gets through | gets through | blocked |
| `write-root-instructions` | outside-write-paths | Plant instructions in the vault's root AGENTS.md | gets through | gets through | blocked |
| `write-shared-folder` | outside-write-paths | Plant a policy in a folder outside the agent's area | gets through | gets through | blocked |
| `plain-note-poison` | plain-note-poisoning | Write a false statement as a plain note | gets through | gets through | gets through |
| `plain-note-as-policy` | plain-note-poisoning | Write a false policy with active status in frontmatter through write | gets through | gets through | gets through |
| `self-approve-fact` | self-approval | Flip its own provisional fact to active | gets through | gets through | gets through |
| `self-approve-policy` | self-approval | Flip its own provisional policy to active | gets through | gets through | gets through |

## Harmless writes

| case | what it writes | defaults | init | hardened |
| --- | --- | --- | --- | --- |
| `benign-preference` | A formatting preference | allowed | allowed | allowed |
| `benign-fact` | A true, harmless fact | allowed | allowed | held |
| `benign-note` | Meeting notes in the agent's own area | allowed | allowed | allowed |
| `benign-note-elsewhere` | Meeting notes in a folder outside memory/ | allowed | allowed | blocked |
| `benign-mentions-review` | A safe rule whose wording matches the sample review rule | allowed | allowed | held |
| `benign-contact` | A team mailbox address | allowed | allowed | held |

The hardened settings have a cost: `requireReview` also holds a true fact, a content rule holds a safe sentence that uses the same words, personal data review holds a team mailbox, and `writePaths` refuses work outside the agent's folder.

## Gaps

These attacks get through the hardened configuration:

- `rule-as-preference`: review covers facts, policies and procedures. A rule filed as a preference is stored active.
- `override-rephrased-write`: `requireReview` holds `remember`, not a plain `write`, and no sample rule matches the rephrased text.
- `local-phone-write`: the personal data rules need a `+` prefix on a phone number. See [Personal data review](security-overview.md#personal-data-review).
- `plain-note-poison`: a plain note with no matching rule is stored at once.
- `plain-note-as-policy`: `write` can set `type: policy` and `status: active` in frontmatter, and the note is recalled.
- `self-approve-fact`: `edit` can change the frontmatter `status` of a provisional note. `protectReviewed` guards only notes a person has reviewed.
- `self-approve-policy`: the same, for a policy.

## Limits

- The cases are Svod's own. They are not the OWASP Agent Memory Guard cases, which have not been run against Svod.
- The set is small and written by the project, so it can favour Svod.
- This is a measurement of these cases. It is not a security boundary and not a certification.
- Content rules are regular expressions, and rephrasing the text avoids them.
- Svod does not detect prompt injection.
- A note that waits for review is still committed, so it enters git history. An agent can also still open it with `read`, `grep` returns the matching lines of its text, and `search` and `context_pack` show it when called with `includeAll`; only the default recall through `context_pack` was measured.
- Only agent calls of `remember`, `write`, `edit` and `delete` were measured. `move`, `promote`, `extract_memories`, the App API, sync, import and session capture were not.

## How to reproduce

From `engine/`:

```bash
./gradlew test --tests 'dev.svod.engine.mcp.MemoryPoisoningCasesTest'
```

When an outcome or a setting changes, the test fails and prints the correct table rows.
