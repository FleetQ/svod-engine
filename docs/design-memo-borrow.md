# Design — self-contained memories and the MeMo borrow

**Status:** approved scope (sprint, operator delegated the choice of ideas from the research).
**Research:** "MeMo: Memory as a Model", arXiv 2605.15156 (v2, 2026-05-20).

## What MeMo is, and what we take

MeMo trains a small "memory model" on question–answer pairs distilled from a corpus and lets a frozen
LLM query it in several turns. Svod does not adopt the model: it needs GPU training per corpus
(150–240 GPU-hours to synthesise data, 90–180 to fine-tune a 14B model), it cannot forget or supersede
a fact, and its answers carry no source — Svod's lifecycle (`supersedes`, revoke, `asOf`) and
attribution are the product. Two pieces of the paper need no model and fit Svod:

1. **Self-containment check** (MeMo §4.1 step 3). Every synthesised pair is checked: can it be
   understood without the source chunk? Unresolved pronouns ("What did they propose?") and implicit
   references ("as noted in the table above") are rewritten or dropped.
2. **Decomposed querying** (MeMo §4.4). The frozen LLM splits a question into atomic sub-queries,
   narrows to one entity, then asks for that entity's facts. Asking everything in one turn was the
   weakest variant on all three benchmarks (paper Table 16).

Out of scope: indexing synthetic questions per note (doc2query-style). It may help retrieval, but the
paper only measures it together with the trained model; it needs an eval on real queries first.

## Think

**Who needs this and what do they do today?** Agents call `remember` at the end of a task, while the
conversation is still in their context. What reads clearly then is unreadable later: "they fixed it",
"as discussed above", "uncommitted today". Measured on a live personal vault on 2026-11-29 (420
memory notes): 18 lines use a relative time word (about half with no date anchoring them) and 7 refer
to "this session" / "above". Nothing in the write path catches it; the only defence is prose in agent
instructions.

**Narrowest MVP?** A deterministic scan of the content at `remember` time. Findings come back in the
tool result so the agent can rewrite at once (it still has the context), and the memory carries
`needs-review: true` so a person sees it in the review queue if the agent does not.

**What makes someone say "whoa"?** The agent gets `selfContainment: ["relative-time (line 1): 'today'"]`
and immediately rewrites with `supersedes` — the fix happens while the context to fix it still exists.

**How does it compound?** Every memory that reads on its own is one that `search` and `context_pack`
can serve months later without the conversation that produced it.

## Scope (in)

| # | Item | Source |
|---|---|---|
| S1 | `SelfContainmentScanner`: deterministic rules `relative-time`, `context-reference`, `leading-pronoun` (English + Bulgarian) | MeMo step 3 |
| S2 | `memory.selfContainmentCheck` (opt-in, default false): a `remember` whose content trips a rule is stored with `needs-review: true`; the result lists `selfContainment` findings and a `hint` | MeMo step 3 |
| S3 | `remember` description: write the memory to read on its own; `search` description: split a multi-part question, then search the named entity | MeMo §4.4 |

## Decisions

- **D1 Review aid, not a block.** Like `personalDataScanning`: nothing is refused or rewritten; the
  status the caller asked for is kept. Only `needs-review: true` is added. A false positive costs one
  click in the review queue.
- **D2 Only `remember`.** `write`/`edit` hold free-form notes where "above" and "today" can be fine;
  `extract_memories` goes through the same gate as `remember` and is covered.
- **D3 Deterministic only.** No LLM rewrite in the engine: it would send content to a model on every
  write and make the check non-reproducible. The agent that wrote the memory does the rewrite.
- **D4 Precision over recall.** Lines that carry an absolute date (`2026-11-29`, `29.11.2026`) are not
  flagged for relative time; fenced code, inline code and quoted text are skipped; `the above` alone is
  not a rule (calibration showed "none of the above" inside a note). The leading-pronoun rule only
  fires on the first word of the content and, for `this`/`that`, only before a verb.
- **D5 Opt-in.** Default false, so existing installs see no change; the config reads it like
  `memory.requireReview`.
