# Design: finding notes in a growing vault

Date: 2026-12-25. Input: requirements agreed with the owner on the same day.

## Problem

Notes pile up and agents find the right one less often. Measured on one real vault of about 4,000 searchable
notes, 500 of them typed memories:

- Near-duplicate memories are rare, so merging notes would not help much today.
- Bulk project documents were 63% of search results (672 of 1,068) but 23% of the notes agents opened from a search (19 of 82). Agents open
  those documents mostly by a path they already know.
- 316 different subjects over 348 memories with a subject, so `remember` rarely finds what to compare with.
- The session-start rule book showed 21 of 135 active policies, cut alphabetically.

## Decisions

| # | Decision | Why |
|---|---|---|
| D1 | **Rejected after measurement:** folder ranking weights | See below |
| D2 | `remember` names close memories filed under other subjects | The agent decides; the engine does not resolve entities (ADR-0018) |
| D3 | `GET /memory/clusters` reports close memories and writes nothing | Shows whether consolidation is worth building |
| D4 | `GET /memory/rulebook?project=` puts the project's rules first and returns `total` | A cut list keeps what the session needs and says what it left out |

## Rejected: ranking a bulk folder lower

The acceptance rule was set first: R@5 of the whole set rises and R@5 of questions answered in the bulk folder does
not fall. A golden set of 71 real agent queries, hybrid search with `bge-m3`, weight applied to the final position:

| Weight | R@1 all | R@5 all | R@5 answer in the bulk folder | R@5 answer elsewhere |
|---|---|---|---|---|
| 1.0 (none) | 0.303 | 0.667 | 0.733 | 0.785 |
| 0.9 | 0.268 | 0.676 | 0.633 | 0.833 |
| 0.8 | 0.261 | 0.676 | 0.467 | 0.844 |
| 0.7 | 0.261 | 0.634 | 0.267 | 0.844 |
| 0.5 | 0.261 | 0.620 | 0.200 | 0.844 |

The other 11 questions had an answer outside the current results; their R@5 rose from 0.091 to 0.273 at 0.8 and below.
It trades one kind of question for the other. In an offline replay of the saved result lists, capping the folder's
share did the same, and one result per note left R@5 unchanged (0.636). The set favours the current ranking, because
most answers in it were opened from the current results, so it can show harm better than gain. The code was removed. A
caller that wants curated memories only can already pass `type` to `search`.

## Out of scope

Automatic consolidation (waits for the D3 numbers), forgetting by age, resolving contradictions, consolidation across
vaults. Search ranking and the default rule-book order stay as they were.
