# Test plan: ideas from Tolaria

Result: PASS 2026-12-27

## S1 Relations survive a move
- A plain, single-quoted, double-quoted, block-list and flow-list value each follow the move; the rest of the note is
  byte for byte the same, CRLF included.
- So does a value on its own line, in a list over several lines, under a quoted key, or before a comment with brackets.
- A value of 100,000 characters in one note does not stop the move of another.
- A value without `.md` stays without it. `[[note]]`, quoted or not, follows the move.
- `old.md` moving does not touch `very/old.md`, `my old.md`, or the same text in the body or under another key.
- A new path that needs YAML quoting is quoted. A Cyrillic path works.
- A note with broken YAML keeps its plain values.
- A move to another vault writes `vault:path`.
- Lint: `[[note]]`, `[[note|alias]]`, `note` and a unique file name are not reported as missing; a really missing one is.
- Two contradicting notes linked with `[[ ]]` are reported as an unresolved contradiction.
- Approving a procedure retires the version it supersedes: named with `[[ ]]`, without `.md`, and after a move.

## S2 Named relations
- `graph_query` on both ends of `contradicts` gives the outgoing and the incoming side.
- A custom key (`blocked_by: "[[x]]"`) is a relation; a plain string under a custom key is not.
- A private note shows no relations and appears in nobody's `relatedFrom`; nor does a target in a `<private>` span.
- `outlinks` and `backlinks` are unchanged. `/file/links` agrees with `graph_query`, also after an edit and a delete.

## S3 Orientation
- Types are counted without private, revoked, superseded, expired and provisional notes.
- With a `pathPrefix` neither field is present.
- An agent's `AGENTS.md` stays withheld after a person renames a note it links to; a person's stays available.
- An agent's text that a person restores, reverts to, or moves in stays withheld.
- `AGENTS.md`: last changed by a person gives the text; by an unbound agent, and by an agent bound to a person, it is
  withheld; missing or private gives no field; over the limit it is cut and marked.

## S4
- The consistency test passes and every link resolves.

## Acceptance
- `./gradlew test` and CI green on each pull request.
