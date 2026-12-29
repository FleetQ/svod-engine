# Moving from Basic Memory

This page is for people who keep agent memory in a Basic Memory project and want to move it into a
Svod vault. It explains what carries over, what changes, and walks through the import step by step
with the existing `svod-engine import-basic-memory` command. Facts about Svod come from this
repository. Facts about Basic Memory come from its public pages (see
[Sources and date](#sources-and-date)), and none of them could be checked again when this page was
written, so each one is marked ⚠️ and "reported". Check Basic Memory's own docs before you act on
any of them. For a side-by-side comparison of the two tools, see
[Svod vs Basic Memory](compare-basic-memory.md).

## Why move

- ⚠️ **You have to redo your setup anyway.** Basic Memory v1.0 (2026-10-29) is reported to be a
  breaking release: its MCP server is reported to expose only tools whose names start with `bm_`,
  and its cloud sync is reported to be replaced by explicit pull and push commands. Basic Memory
  v1.1.0 (reported 2026-12-06) is reported to break things again: some MCP tool names were changed
  with no alias kept for the old names (for example, `bm_project` is reported to be split into
  several new ones), and auto-update is reported to install only patch releases, so upgrading to
  v1.1 means editing your agent configs a second time. If you are reconfiguring your agents and
  sync anyway, it is a good moment to compare alternatives.
- **History for every write.** Svod commits each write to git with the agent as the author, so
  `git log`, diff and restore of any earlier revision work on your agent's memory.
- **One in-process JVM.** The Svod engine, its index and its embeddings run in one JVM process.
  There is no Python environment to install or keep up to date.
- **Self-hosting.** Svod runs on your own machine or server, with no account.

## What carries over

The import is a faithful copy of the project folder, with one targeted rewrite of links:

- **Markdown files, YAML frontmatter, observations and relations are copied verbatim.** Observation
  lines (`- [category] text #tag`) and relation lines (`- rel_type [[Target]]`) stay exactly as they
  were, so you can still read them in the notes.
- **Relations that point at a title or permalink are made resolvable.** Basic Memory relations
  point at a note's frontmatter `title` or `permalink`, which Svod's link graph does not resolve.
  A link is rewritten only when it does not already resolve by Svod's own rules (exact path,
  path + `.md`, or a unique filename) and its target matches the `title` or `permalink` of exactly
  one imported note. It then becomes `[[path|Original]]`, so a reader sees the same text as before.
- **Ambiguous or unmatched links are left as they are.** A link whose target matches several notes,
  or none, is copied unchanged.
- **Other files come along too.** Non-Markdown files are copied as they are.
- **Some entries are skipped.** Dot-directories and dotfiles are skipped. Symbolic links are skipped
  and listed in the import's summary.

## What changes

- **No observation or relation schema.** Svod does not parse observations or relation types into a
  graph schema of its own. The lines stay in the notes as text, and Svod's link graph follows the
  wikilinks in them (backlinks and the `link` tool work on those).
- **Different MCP tools.** Your agents use Svod's MCP tools instead of the `bm_` ones. For example,
  the `search`, `read`, `write` and `remember` tools cover finding, reading, writing and storing
  typed memories. Ask your client for the engine's tools/list to see every tool it offers.
  Svod's 24 MCP tools are advertised by tools/list, and the tool count on these pages is
  test-checked.
- **Search by meaning needs an embedder.** A vault created with
  `svod-engine init --embedder onnx-local` searches by meaning with an in-process model. Without an
  embedder, search is by keyword only.
- **The index is rebuilt.** ⚠️ Basic Memory's own index database (reported to live in a
  `.basic-memory` folder in your home directory) is not imported. Svod builds its own index from
  the imported notes.

## Before you start

1. **Install Svod** as described in the [README](../README.md), and create a vault and config with
   `svod-engine init`. Add `--embedder onnx-local` if you want search by meaning.
2. **Find your Basic Memory project folder.** ⚠️ The default project is reported to live in
   `~/basic-memory`; if you created other projects, each has its own folder. Import one folder at a
   time.
3. **Pull first if you use cloud sync.** ⚠️ If you sync your project through Basic Memory's cloud,
   run its pull command first so the local folder holds your latest notes.

## Importing into Svod

Stop the engine first: the vault lock is exclusive, so the import cannot run while the engine is
serving. Then run:

```bash
svod-engine import-basic-memory <config.json> <basic-memory-dir> [into]
```

- To preview first, run `svod-engine import-basic-memory <config.json> <basic-memory-dir> [into] --dry-run`.
  It writes nothing, works with the engine running and lists what would be imported and skipped.
- `<config.json>` is your Svod config and `<basic-memory-dir>` is the Basic Memory project folder.
- `into` is optional: the folder inside your vault the notes land in, for example `basic-memory`.
  Leave it out to import into the root of the vault.
- When it finishes, the command prints a summary such as
  `import: 42 imported, 0 unchanged, 1 skipped`, followed by the paths it skipped.
- Running the import again is safe. A note whose content is unchanged is reported as `unchanged`,
  and a note whose content differs in the vault is skipped and never overwritten. If you changed a
  note in Svod after the first import, the second import leaves your change alone.
- If secret scanning is turned on in your config (`secretScanning`, off by default), it applies to
  imported Markdown files too: a note in which a secret is found is skipped, so check the list of
  skipped paths. Non-Markdown files are not scanned.
- There is no App API import format for Basic Memory, so the command line is the only route for
  this import.

## After the import

1. **Start the engine** again.
2. **Point your MCP clients at Svod** as described in the [README](../README.md), and remove the
   Basic Memory server entries (the `bm_` tools) from your client configs so agents do not write to
   both.
3. **Open the vault in Obsidian** if you like: see
   [Open your vault in Obsidian](obsidian.md#open-your-vault-in-obsidian).
4. **Check the history.** Run `git log` in the vault to see the import commits, and every write
   your agents make from now on.

## Sources and date

Written in 2026-12. The Basic Memory facts on this page (the v1.0 release and its date, the `bm_`
tool names, pull and push replacing cloud sync, the v1.1.0 release and its date, its renamed `bm_`
names with no aliases, auto-update installing only patch releases, the default project folder and
the index database location) could not be fetched when this page was written, so each is marked
⚠️. Confirm them on Basic Memory's own pages before you rely on them:

- Basic Memory docs: <https://docs.basicmemory.com>
- Basic Memory releases: <https://github.com/basicmachines-co/basic-memory/releases>, v1.0 (reported 2026-10-29), v1.1.0 (reported 2026-12-06), as relayed in research notes of 2026-12-09 (not fetched directly)
- Basic Memory changelog and repository: <https://github.com/basicmachines-co/basic-memory>
- Svod facts: this repository's [README](../README.md) and
  [Svod vs Basic Memory](compare-basic-memory.md)

Corrections are welcome.
