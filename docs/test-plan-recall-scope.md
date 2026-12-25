# Test plan: finding notes in a growing vault

Result: PASS 2026-12-25

| # | Case | Test |
|---|---|---|
| S1 | A subject close by name or by text is named; an unrelated or already used one is not, also when the note using it is not among the nearest; private text neither matches nor shows | `MemoryClassificationTest` |
| C1 | Close memories cluster with vectors and without; `minSimilarity` decides for vectors; `contradicts` is flagged | `MemoryClustersTest` |
| C2 | Other types, hidden, private and non-memory notes, private spans and empty notes are left out | `MemoryClustersTest` |
| C3 | Neighbours do not chain | `MemoryClustersTest` |
| B0 | Rules about the project, then mentions, then the rest, newest first; `total` counts the cut ones, a blank project changes nothing | `MemoryReviewApiTest` |
| A1 | Responses match the contract | `AppApiContractTest` |
| H1 | Hook: folder or main checkout name, hidden rules counted, 6,000 characters kept | `test-claude-hooks.py` (`svod-ui-macos`) |
