# Test plan — self-contained memories (MeMo borrow)

## Scanner (`engine/src/test/kotlin/dev/svod/engine/memory/SelfContainmentScannerTest.kt`)

- C1 `relative-time`: "Deployed it yesterday" → one finding, line 1, phrase `yesterday`; Bulgarian "Пуснахме го вчера" → `вчера`; "миналата седмица" (two words) matched.
- C2 date anchor: "Also today (2026-04-27) the flag moved" and "днес, 29.11.2026, ..." → no `relative-time`.
- C3 word boundary: "todays", "yesterdayish", "днешен" → no finding (Bulgarian "днешен" is not "днес").
- C4 `context-reference`: "as discussed above", "in this session", "по-горе", "както обсъдихме" → found; "none of the above" → not found.
- C5 `leading-pronoun`: "It broke after the upgrade" → found; "This is why…" → found; "This repo uses Gradle" → not found; "Той не работи" → found; "Italy" / "Tested on…" → not found; a pronoun on line 2 → not found; leading "- It …" and "# It …" → found.
- C6 skipping: the phrase inside a ``` fence, inside `` `today` ``, inside "…" / „…“ → no finding; line numbers after a fence still count fence lines.
- C7 one finding per rule per line; several rules on one line → several findings.
- C8 disabled scanner → empty list for any input.
- C9 `report()` format: `relative-time (line 1): 'yesterday'`.

## Tool (`engine/src/test/kotlin/dev/svod/engine/mcp/SelfContainmentReviewTest.kt`)

- R1 check on, "They fixed it yesterday" → written, `needsReview` true, `selfContainment` has two entries, `hint` present; note frontmatter `needs-review: true`; status as the caller/default (not forced provisional); listed by `MemoryReview.list`.
- R2 check on, clean content → no `selfContainment`, no `needs-review`.
- R3 check off (default `SvodConfig().memory.selfContainmentCheck == false`), same content → no flag, no field.
- R4 duplicate restatement of a flagged memory → `deduped`, no second write.
- R5 audit line contains `self-containment: relative-time`.
- R6 `extract_memories` with a fake extractor proposing "They moved the runner yesterday" → that memory carries `selfContainment` and `needsReview`.
- R7 `SvodConfig.load` reads `memory.selfContainmentCheck: true`.

## MCP descriptions

- M1 `remember` description mentions `selfContainment`; `search` description mentions searching each part.
- M2 existing description/consistency tests (`AgentFrameworkDocsConsistencyTest`, allowlist tests) stay green.

## Regression

- Full suite green (`./gradlew test`, JDK 20, see CONTRIBUTING).
- Negative check: drop `|| selfFindings.isNotEmpty()` locally → R1 fails; remove the date anchor → C2 fails.
