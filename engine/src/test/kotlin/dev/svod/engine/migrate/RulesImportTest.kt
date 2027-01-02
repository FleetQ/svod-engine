package dev.svod.engine.migrate

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.memory.MemoryReview
import dev.svod.engine.memory.RulesExport
import dev.svod.engine.security.SecretScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RulesImportTest {

    private fun tmp(name: String): Path = Files.createTempDirectory("svod-rules-$name-")

    private fun write(dir: Path, rel: String, text: String): Path {
        val f = dir.resolve(rel)
        Files.createDirectories(f.parent)
        return Files.writeString(f, text)
    }

    private fun <T> withEngine(vault: Path, block: suspend (SvodEngine) -> T): T = runBlocking {
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default), SecretScanner(false)).use { block(it) }
    }

    private fun run(source: Path, vault: Path, into: String = "rules") = withEngine(vault) { RulesImport.import(source, it, into = into) }

    private fun doc(vault: Path, rel: String) = MarkdownChunker.parse(Files.readString(vault.resolve(rel)))

    private fun body(vault: Path, rel: String) = doc(vault, rel).body.trim()

    private fun allNotes(vault: Path, result: ObsidianImport.Result) =
        result.imported.joinToString("\n") { it + "\n" + Files.readString(vault.resolve(it)) }

    @Test
    fun `a file is split at level 1 and 2 headings outside fenced code`() {
        val src = tmp("split")
        val vault = tmp("split-vault")
        write(
            src, "CLAUDE.md",
            "Intro text.\n\n# Project\n\n## Build\nRun it.\n\n### Flags\n-x\n\n```sh\n# a comment\n## not a heading\n```\n\n" +
                "## Empty\n\n## Style ##\nTabs.\n",
        )
        val r = run(src, vault)
        assertEquals(listOf("rules/claude/build.md", "rules/claude/claude-md.md", "rules/claude/style.md"), r.imported)
        assertEquals(emptyList(), r.skipped)
        assertEquals("CLAUDE.md", doc(vault, "rules/claude/claude-md.md").title)
        assertEquals("Intro text.", body(vault, "rules/claude/claude-md.md"))
        assertEquals("Build", doc(vault, "rules/claude/build.md").title)
        assertEquals("Run it.\n\n### Flags\n-x\n\n```sh\n# a comment\n## not a heading\n```", body(vault, "rules/claude/build.md"))
        assertEquals("Style", doc(vault, "rules/claude/style.md").title)
    }

    @Test
    fun `every note waits for review and none is exported before approval`() {
        val src = tmp("gate")
        val vault = tmp("gate-vault")
        write(src, "CLAUDE.md", "## A\none\n\n## B\ntwo\n")
        withEngine(vault) { engine ->
            val r = RulesImport.import(src, engine)
            assertEquals(2, r.imported.size)
            for (path in r.imported) {
                val d = doc(vault, path)
                assertEquals("policy", d.type, path)
                assertEquals("provisional", d.status, path)
                assertEquals("import", d.frontmatter["review_cause"], path)
                assertEquals("rules-file", d.frontmatter["source"], path)
                assertEquals("CLAUDE.md", d.frontmatter["source_file"], path)
                assertEquals(listOf("rules-import"), d.tags, path)
                assertTrue(MemoryReview.awaitsReview(path, d, System.currentTimeMillis() / 1000), path)
            }
            assertEquals(emptyList(), RulesExport.collect(engine, System.currentTimeMillis() / 1000))
        }
    }

    @Test
    fun `the managed block is left out and malformed markers skip only that file`() {
        val src = tmp("block")
        val vault = tmp("block-vault")
        val block = "${RulesExport.BEGIN}\n## Policies\n\n### X\nexported rule\n${RulesExport.END}"
        write(src, "CLAUDE.md", "## Before\nkept before\n\n$block\n\n## After\nkept after\n")
        write(src, "AGENTS.md", "$block\n")
        write(src, ".cursorrules", "## Bad\n${RulesExport.BEGIN}\nunclosed\n")
        val r = run(src, vault)
        assertEquals(listOf("rules/claude/after.md", "rules/claude/before.md"), r.imported)
        assertFalse("exported rule" in allNotes(vault, r))
        assertEquals(1, r.skipped.size, r.skipped.toString())
        assertTrue(r.skipped.single().startsWith(".cursorrules: ") && "markers" in r.skipped.single(), r.skipped.toString())
    }

    @Test
    fun `a second run is unchanged and a note edited in the vault is kept`() {
        val src = tmp("again")
        val vault = tmp("again-vault")
        write(src, "CLAUDE.md", "## A\none\n\n## B\ntwo\n")
        val first = run(src, vault)
        val head = withEngine(vault) { it.head() }
        val second = run(src, vault)
        assertEquals(emptyList(), second.imported)
        assertEquals(first.imported, second.unchanged)
        assertEquals(head, withEngine(vault) { it.head() })

        val note = vault.resolve("rules/claude/a.md")
        val approved = Files.readString(note).replace("status: provisional", "status: active")
        Files.writeString(note, approved)
        val third = run(src, vault)
        assertEquals(listOf("rules/claude/a.md"), third.skipped)
        assertEquals(approved, Files.readString(note))
    }

    @Test
    fun `a project folder gives only its rule files`() {
        val src = tmp("find")
        val vault = tmp("find-vault")
        for (f in listOf(
            "CLAUDE.md", ".claude/CLAUDE.md", "AGENTS.md", ".cursorrules", ".cursor/rules/a.mdc", ".cursor/rules/sub/b.md",
            ".cursor/rules/c.txt", "README.md", "node_modules/x/CLAUDE.md", "sub/AGENTS.md",
        )) write(src, f, "## H\ntext of $f\n")
        val r = run(src, vault)
        val sources = r.imported.map { doc(vault, it).frontmatter["source_file"] as String }.sorted()
        assertEquals(
            listOf(".claude/CLAUDE.md", ".cursor/rules/a.mdc", ".cursor/rules/sub/b.md", ".cursorrules", "AGENTS.md", "CLAUDE.md"),
            sources,
        )
        assertEquals("CLAUDE.md", doc(vault, "rules/claude/h.md").frontmatter["source_file"])
        assertEquals(".claude/CLAUDE.md", doc(vault, "rules/claude-2/h.md").frontmatter["source_file"])
        assertTrue("rules/cursorrules/h.md" in r.imported, r.imported.toString())
        assertFalse(src.toString() in allNotes(vault, r), "no absolute path in a note")
    }

    @Test
    fun `symlinks are skipped in a folder and followed when named`() {
        val src = tmp("link")
        write(src, "AGENTS.md", "## A\none\n")
        Files.createSymbolicLink(src.resolve("CLAUDE.md"), Path.of("AGENTS.md"))
        val outside = write(tmp("outside"), "r.md", "## Outside\nx\n")
        Files.createDirectories(src.resolve(".cursor/rules"))
        Files.createSymbolicLink(src.resolve(".cursor/rules/l.mdc"), outside)
        val r = run(src, tmp("link-vault"))
        assertEquals(listOf("rules/agents/a.md"), r.imported)
        assertEquals(2, r.skipped.size, r.skipped.toString())
        assertTrue(r.skipped.any { it.startsWith("CLAUDE.md: symlink") }, r.skipped.toString())
        assertTrue(r.skipped.any { it.startsWith(".cursor/rules/l.mdc: symlink") }, r.skipped.toString())

        val named = run(src.resolve("CLAUDE.md"), tmp("named-vault"))
        assertEquals(listOf("rules/claude/a.md"), named.imported)
    }

    @Test
    fun `a missing source or a folder without rule files is refused`() {
        val src = tmp("none")
        write(src, "README.md", "## A\none\n")
        for (bad in listOf(src, src.resolve("nope"))) {
            val e = assertFailsWith<IllegalArgumentException> { run(bad, tmp("none-vault")) }
            assertFalse('\n' in e.message!!, e.message)
        }
    }

    @Test
    fun `a file that cannot be used is skipped and the rest are imported`() {
        val src = tmp("unusable")
        val vault = tmp("unusable-vault")
        Files.write(src.resolve("CLAUDE.md"), byteArrayOf('#'.code.toByte(), ' '.code.toByte(), 0xC3.toByte(), 0x28))
        write(src, "AGENTS.md", "## Big\n" + "x".repeat(1024 * 1024))
        write(src, ".cursorrules", "---\nprivate: true\n---\n## Secret plan\nhidden\n")
        write(src, ".cursor/rules/ok.mdc", "\uFEFF## Ok\r\nfine\r\nlines\r\n")
        val r = run(src, vault)
        assertEquals(listOf("rules/ok/ok.md"), r.imported)
        assertEquals("fine\nlines", body(vault, "rules/ok/ok.md"))
        assertEquals(listOf(".cursorrules", "AGENTS.md", "CLAUDE.md"), r.skipped.map { it.substringBefore(": ") })
    }

    @Test
    fun `a Cursor header is kept in frontmatter, also when it is not valid YAML`() {
        val src = tmp("cursor")
        val vault = tmp("cursor-vault")
        write(src, ".cursor/rules/ts.mdc", "---\ndescription: TypeScript style\nglobs: *.ts\nalwaysApply: false\n---\n## Types\nNo any.\n")
        write(src, ".cursor/rules/ok.mdc", "---\ndescription: Docs\nglobs:\n  - \"*.md\"\n  - \"*.txt\"\nalwaysApply: true\n---\nWrite plainly.\n")
        run(src, vault)
        val ts = doc(vault, "rules/ts/types.md")
        assertEquals("TypeScript style", ts.frontmatter["cursor_description"])
        assertEquals("*.ts", ts.frontmatter["cursor_globs"])
        assertEquals("false", ts.frontmatter["cursor_always_apply"])
        assertEquals("No any.", ts.body.trim())
        val ok = doc(vault, "rules/ok/ok-mdc.md")
        assertEquals("*.md, *.txt", ok.frontmatter["cursor_globs"])
        assertEquals("true", ok.frontmatter["cursor_always_apply"])
        assertEquals("Write plainly.", ok.body.trim())
    }

    @Test
    fun `a Cursor scope survives an unquoted glob list, a file named directly and a repeated text`() {
        val src = tmp("scope")
        val vault = tmp("scope-vault")
        write(src, ".cursor/rules/a.md", "---\nglobs:\n  - *.ts\n  - \"*.tsx\"\nalwaysApply: false\n---\n## Style\nTabs.\n")
        write(src, ".cursor/rules/b.mdc", "---\nglobs: *.kt\n---\n## Style\nTabs.\n")
        val r = run(src, vault)
        assertEquals(listOf("rules/a/style.md", "rules/b/style.md"), r.imported)
        assertEquals("*.ts, *.tsx", doc(vault, "rules/a/style.md").frontmatter["cursor_globs"])
        assertEquals("*.kt", doc(vault, "rules/b/style.md").frontmatter["cursor_globs"])

        val named = tmp("scope-named-vault")
        run(src.resolve(".cursor/rules/a.md"), named)
        assertEquals("*.ts, *.tsx", doc(named, "rules/a/style.md").frontmatter["cursor_globs"])
    }

    @Test
    fun `a new Cursor rule folder does not rename the notes of the others`() {
        val src = tmp("folders")
        val vault = tmp("folders-vault")
        write(src, ".cursor/rules/lint/RULE.md", "## Use\nlint\n")
        assertEquals(listOf("rules/lint-rule/use.md"), run(src, vault).imported)
        write(src, ".cursor/rules/build/RULE.md", "## Use\nbuild\n")
        val r = run(src, vault)
        assertEquals(listOf("rules/build-rule/use.md"), r.imported)
        assertEquals(listOf("rules/lint-rule/use.md"), r.unchanged)
        assertEquals(emptyList(), r.skipped)
    }

    @Test
    fun `headings in a comment block or in a fence on a list line do not split`() {
        val src = tmp("nosplit")
        val vault = tmp("nosplit-vault")
        val a = "one\n\n<!-- off\n## Old rule\nold\n-->\n\n- ```sh\n  # a comment\n  ```"
        write(src, "CLAUDE.md", "## A\n$a\n\n## B\ntwo\n")
        assertEquals(listOf("rules/claude/a.md", "rules/claude/b.md"), run(src, vault).imported)
        assertEquals(a, body(vault, "rules/claude/a.md"))
    }

    @Test
    fun `adding CLAUDE_md later does not rename the notes of the other files`() {
        val src = tmp("late")
        val vault = tmp("late-vault")
        write(src, ".claude/CLAUDE.md", "## Build\ninner\n")
        write(src, ".cursor/rules/agents.mdc", "## Build\ncursor\n")
        val first = run(src, vault).imported
        write(src, "CLAUDE.md", "## Build\nouter\n")
        write(src, "AGENTS.md", "## Build\nagents\n")
        val r = run(src, vault)
        assertEquals(listOf("rules/agents/build.md", "rules/claude/build.md"), r.imported)
        assertEquals(first, r.unchanged)
        assertEquals(emptyList(), r.skipped)
    }

    @Test
    fun `a section with only a horizontal rule or a comment gives no note`() {
        val src = tmp("blank")
        val vault = tmp("blank-vault")
        write(src, "CLAUDE.md", "<!-- made by a tool -->\n\n# Project\n\n---\n\n## A\none\n\n* * *\n\n## Code\n```\n---\n```\n")
        val r = run(src, vault)
        assertEquals(listOf("rules/claude/a.md", "rules/claude/code.md"), r.imported)
        assertEquals(listOf("CLAUDE.md: section 'CLAUDE.md' is only a comment"), r.skipped)
    }

    @Test
    fun `text taken for an unreadable header is reported`() {
        val src = tmp("rule")
        val vault = tmp("rule-vault")
        write(src, "CLAUDE.md", "---\nAlways run the tests.\n\n---\n## B\ntwo\n")
        val r = run(src, vault)
        assertEquals(listOf("rules/claude/b.md"), r.imported)
        assertTrue(r.skipped.single().startsWith("CLAUDE.md: text between the first ---"), r.skipped.toString())
    }

    @Test
    fun `a private span over several header keys is in no note`() {
        val src = tmp("private-header")
        val vault = tmp("private-header-vault")
        write(src, ".cursor/rules/p.mdc", "---\ndescription: <private>hidden one\nglobs: hidden/**</private>\nalwaysApply: true\n---\n## A\nshown\n")
        val r = run(src, vault)
        assertEquals(listOf("rules/p/a.md"), r.imported)
        assertFalse("hidden" in allNotes(vault, r))
        assertEquals("true", doc(vault, "rules/p/a.md").frontmatter["cursor_always_apply"])
    }

    @Test
    fun `private text that crosses a heading is in no note`() {
        val src = tmp("private")
        val vault = tmp("private-vault")
        write(src, "CLAUDE.md", "## A\nopen\n<private>\nhidden one\n## B\nhidden two\n</private>\n## C\nshown\n")
        val r = run(src, vault)
        assertEquals(listOf("rules/claude/a.md", "rules/claude/c.md"), r.imported)
        assertFalse("hidden" in allNotes(vault, r))
        assertEquals(listOf("CLAUDE.md: <private> text left out"), r.skipped)
    }

    @Test
    fun `names are readable, unique, and repeated or import-only sections are skipped`() {
        val src = tmp("names")
        val vault = tmp("names-vault")
        val long = "a".repeat(59) + "\uD835\uDC00tail"
        write(src, "CLAUDE.md", "## Правила за код\nедно\n\n## Setup\none\n\n## Setup\ntwo\n\n## Setup\nthree\n\n## $long\nl\n\n## ???\nq\n\n## Refs\n@docs/a.md\n\n@b.md\n")
        write(src, "AGENTS.md", "## Правила за код\nедно\n")
        val r = run(src, vault, into = "rules/shop-api")
        val dir = "rules/shop-api/claude"
        assertEquals(
            listOf("$dir/${"a".repeat(59)}.md", "$dir/section.md", "$dir/setup-2.md", "$dir/setup-3.md", "$dir/setup.md", "$dir/правила-за-код.md").sorted(),
            r.imported,
        )
        assertEquals(2, r.skipped.size, r.skipped.toString())
        assertTrue(r.skipped.any { it.startsWith("AGENTS.md: ") && "repeats" in it }, r.skipped.toString())
        assertTrue(r.skipped.any { it.startsWith("CLAUDE.md: ") && "@path" in it }, r.skipped.toString())
    }
}
