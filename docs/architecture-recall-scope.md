# Architecture: finding notes in a growing vault

Design: [design-recall-scope.md](design-recall-scope.md). Tests: [test-plan-recall-scope.md](test-plan-recall-scope.md).

## Similar subjects

`FactClassifier.retrieve` already reads the nearest memories and drops those with another subject. The dropped ones
are kept aside. When the memory is `NEW` and no candidate has its subject, up to three are returned as
`similarSubjects`: at least half of the shorter subject's words are shared, or the text overlap is in the ambiguous
band. No extra search, embedding or model call.

## Clusters

`MemoryClusters` compares active, non-private, typed notes under `memory/` within one type, by the note vectors the
index holds, or by word overlap where there is none. Greedy around the note with the most close ones, so every member
is close to the first and neighbours do not chain. Quadratic, capped at the 3,000 newest memories.

## Rule book

With `project`, rules naming it as whole words in subject, tags or title come first, then those whose text mentions it
(private spans removed), then the rest; each group is newest first. The Claude Code hook in `svod-ui-macos` sends the project folder's name and prints how many
rules did not fit.

## Rollout

Release → `/opt/svod/<version>` on Friday and the team engines on fleetq-01, through the harness deploy script (backup,
health check, automatic revert). Merge and
deploy were requested by the owner with the sprint.

## Tasks

- [x] T1 Golden set from real agent searches, kept outside the repository, and a baseline
- [x] T2 Folder weights measured and rejected (design, "Rejected"); code removed
- [x] T3 `similarSubjects` in `remember`
- [x] T4 `GET /api/v1/memory/clusters`
- [x] T5 `project` and `total` in the rule book
- [x] T6 Hook sends the project and reports hidden rules (`svod-ui-macos`)
- [x] T7 Contract 0.45.0
- [x] T8 README, memory hygiene guide, changelog
- [ ] T9 Release and rollout
