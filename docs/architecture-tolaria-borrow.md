# Architecture: ideas from Tolaria (App API contract 0.47.0, additive)

Design: [design-tolaria-borrow.md](design-tolaria-borrow.md). Tests: [test-plan-tolaria-borrow.md](test-plan-tolaria-borrow.md).
Everything runs inside the engine; no config, no index schema change, no migration.

## S1 Relations survive a move

New `graph/Relations.kt`:

- `MEMORY_KEYS` = `contradicts`, `supersedes`, `superseded_by`, `supersededBy`.
- `targets(value)` flattens a frontmatter value to note targets: a scalar, a list, or an unquoted `[[a/b]]`, which YAML
  loads as a list in a list. Brackets, `|alias` and `#heading` are dropped.
- `LinkResolver` is the resolution of `LinkGraph`, now shared. Its `resolveRelation` is stricter: exact path, path + `.md`,
  and a unique file name only for a bare name. Approval retires only a note named by its path (`resolvePath`): a file name can come to mean another note.

`LinkRewriter.rewrite` keeps rewriting `[[links]]` everywhere and now also the plain values of `MEMORY_KEYS` inside the
frontmatter block. The YAML parser gives the position of each value, so whole values are compared, never substrings, and
the quoting and the `.md` or its absence stay. The result is parsed; if the frontmatter is not exactly the old one with
the targets replaced, the plain values stay as they were; lint reports a stale `contradicts` if the frontmatter is readable. A move to another vault writes `vault:path`.

Readers that go through `Relations`: `VaultLint.contradictsTargets` (also used by `MemoryClusters`),
`MemoryReview.supersedesOf` + `liveProcedure`, and `ReviewItem.contradicts` / `supersedes`, which clients open by path.

A bare name whose new file name another note already has is replaced with the path, in `[[links]]` too. A plain
`vault:path` in another vault follows a later move the way a qualified link does (`crossVaultRelink`).

## S2 Named relations

`Relations.of(text)` gives `(name, target)` pairs: `MEMORY_KEYS` in either form, and every other key whose value holds a
`[[wikilink]]`. A `private: true` note has none and `<private>` spans are removed first. `LinkGraph` holds them beside
the links: `relations(path)` (outgoing, with the resolved path) and `relatedFrom(path)` (incoming).

- MCP `graph_query`: `relations: [{relation, target, resolved}]`, `relatedFrom: [{relation, path}]`.
- `GET /api/v1/file/links`: the same two arrays. `LinkIndex` caches relations per note like targets.

## S3 Orientation

`SvodTools.tree` with an empty `pathPrefix` adds:

- `types: [{type, notes}]`, notes recall shows by default, most used first.
- `instructions`, when the vault has a root `AGENTS.md` that recall shows: `{path, content, truncated}` with at most
  6000 characters of the body, or `{path, withheld}` when a person did not write it. "A person" is the rule of
  `lint --require-approved` (`VaultLint.byPerson`): no `Svod-Agent` trailer and not an agent's or the engine's address.
  `VaultLint.bodyByPerson` looks at every commit that brought this body to the path (`GitRepo.introductions`), so an
  agent's text that a person restores or reverts to stays withheld. A move onto the path, or a commit that changed only
  link targets (moving a linked note makes one under the mover's name), does not show who wrote the text.
  A move from another vault arrives as an ordinary write, so it counts as the mover's text. An edit on disk has no author and is withheld.

## S4 Comparison page

`docs/compare-tolaria.md`, linked like its siblings, with a `CompareTolariaDocsConsistencyTest`.

## Pull requests

1. S1 (fix) and these documents.
2. S2 and S3, on top of 1.
3. S4.

## Tasks

- [x] T1 `Relations` and shared `LinkResolver`; `LinkGraph` uses it {verified}
- [x] T2 `move` rewrites plain relation values in the frontmatter, same vault and cross vault {verified}
- [x] T3 Lint, clusters and the review item read every form of a relation {verified}
- [x] T4 Approval retires the superseded version whatever form names it, also after a move {verified}
- [x] T5 Mutation test: revert T2, T3 and T4 one at a time, confirm a test fails, restore {verified}
- [x] T6 `graph_query` returns named relations in both directions {verified}
- [x] T7 `GET /api/v1/file/links` returns them; contract 0.47.0 {verified}
- [x] T8 `tree` at the root returns the types in use {verified}
- [x] T9 `tree` at the root returns `AGENTS.md`, withheld when an agent changed it last {verified}
- [x] T10 Mutation test: revert the T9 guard and the private filter of T6, confirm a test fails, restore {verified}
- [x] T11 `docs/compare-tolaria.md` with its links and consistency test {verified}
- [x] T12 README, tool descriptions and CHANGELOG {verified}
- [x] T13 Issue for the macOS inspector in `svod-ui-macos`: https://github.com/FleetQ/svod-ui-macos/issues/32
