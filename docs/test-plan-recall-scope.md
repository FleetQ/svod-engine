# Test plan: finding notes in a growing vault

| # | Case | Test |
|---|---|---|
| S1 | A close subject is named; an unrelated or already used one is not | `MemoryClassificationTest` |
| C1 | Close memories cluster with vectors and without; `contradicts` is flagged | `MemoryClustersTest` |
| C2 | Other types, hidden, private and non-memory notes are left out | `MemoryClustersTest` |
| C3 | Neighbours do not chain | `MemoryClustersTest` |
| B0 | Rules about the project, then mentions, then the rest, newest first; `total` counts the cut ones, a blank project changes nothing | `MemoryReviewApiTest` |
| A1 | Responses match the contract | `AppApiContractTest` |
| H1 | Hook: folder or main checkout name, hidden rules counted, 6,000 characters kept | `test-claude-hooks.py` (`svod-ui-macos`) |
