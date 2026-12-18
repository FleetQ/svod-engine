package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.core.Author
import dev.svod.engine.parseCommand
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.usageText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Keeps docs/layered-memory.md honest: its sections exist, the embedded config is the example file and the engine
 * accepts it, the read-only org vault refuses writes, every tool, subcommand and API path it names is real, its
 * links resolve, and README, llms.txt, the FAQ and the examples README link to it.
 */
class LayeredMemoryDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private val exampleText: String by lazy {
        val p = repoRoot.resolve(EXAMPLE)
        assertTrue(Files.exists(p), "$EXAMPLE does not exist")
        Files.readString(p)
    }

    private fun section(text: String, heading: String, name: String): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("## ") && it.removePrefix("## ").trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '## $heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.slice(start until end).joinToString("\n")
    }

    /** The page's code: the bodies of fenced blocks plus every inline `code` span outside them. */
    private fun codeOf(text: String): List<String> {
        val (blocks, prose) = splitFences(text)
        return blocks + INLINE_CODE.findAll(prose).map { it.groupValues[1] }
    }

    private fun fencedBlocks(text: String): List<String> = splitFences(text).first

    /** The bodies of fenced blocks (an unclosed one included) and the prose outside them. */
    private fun splitFences(text: String): Pair<List<String>, String> {
        val out = mutableListOf<String>()
        val prose = StringBuilder()
        var inFence = false
        val fence = StringBuilder()
        text.lines().forEach { line ->
            if (line.trimStart().startsWith("```")) {
                if (inFence) out += fence.toString().also { fence.clear() }
                inFence = !inFence
            } else if (inFence) {
                fence.append(line).append('\n')
            } else {
                prose.append(line).append('\n')
            }
        }
        if (inFence) out += fence.toString()
        return out to prose.toString()
    }

    private fun linkTargets(text: String): List<String> = LINK.findAll(text).map { it.groupValues[1].trim() }.toList()

    private fun isRelative(target: String) = !target.startsWith("http://") && !target.startsWith("https://") &&
        !target.startsWith("mailto:") && !target.startsWith("#")

    /** GitHub-style heading anchors, as in EvaluateSvodDocsConsistencyTest. */
    private fun anchorsOf(file: Path): Set<String> {
        var inFence = false
        val seen = mutableMapOf<String, Int>()
        val anchors = mutableSetOf<String>()
        Files.readAllLines(file).forEach { line ->
            if (line.trimStart().startsWith("```")) {
                inFence = !inFence
                return@forEach
            }
            if (inFence) return@forEach
            val heading = HEADING.matchEntire(line) ?: return@forEach
            val slug = heading.groupValues[1].trim().lowercase()
                .filter { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' }
                .replace(' ', '-')
            val n = seen.getOrDefault(slug, 0)
            seen[slug] = n + 1
            anchors += if (n == 0) slug else "$slug-$n"
        }
        return anchors
    }

    private fun contractPaths(): Set<String> {
        val spec = Files.readString(repoRoot.resolve("contract/openapi.yaml"))
        return Regex("""(?m)^ {2}(/api/v1/[^:]+):""").findAll(spec).map { it.groupValues[1] }.toSet()
    }

    private companion object {
        const val PAGE = "docs/layered-memory.md"
        const val EXAMPLE = "examples/layered-memory/config.json"
        const val LINK_FROM_ROOT = "](docs/layered-memory.md)"

        val SECTIONS = listOf(
            "The three layers", "Example config", "How an agent reads each layer", "Publishing changes to the org layer",
            "What Svod does not do", "Verification checklist", "Next steps",
        )

        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z-]*)""")
        val API_PATH = Regex("""/api/v1/[A-Za-z0-9_/{}-]+""")
        val TOOL_MENTION = Regex("""(`[a-z_]+`(?:\s*(?:,\s*(?:and|or)?|and|or|/)\s*`[a-z_]+`)*)\s+(?:MCP\s+)?tools?\b""")

        val STRICT_JSON = Json
        val WRITE_TOOLS = listOf("write", "edit", "move", "delete", "restore", "remember", "extract_memories", "promote")
        val ADVERTISED_TOOLS: List<String> by lazy { fetchAdvertisedToolNames() }
    }

    private fun config(): SvodConfig = STRICT_JSON.decodeFromString(SvodConfig.serializer(), exampleText)

    @Test
    fun `the page exists and has the expected sections`() {
        assertTrue(page.lines().first().startsWith("# "), "$PAGE must start with an H1")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { s -> headings.none { it.startsWith(s) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `the example config decodes strictly and is accepted by the engine`() {
        // Plain Json rejects unknown keys, so an invented key (such as a revision pin) cannot get through.
        val cfg = config()
        // ...except inside a `{vault, role}` grant entry, which AgentSettingsSerializer folds away silently.
        val grantKeys = Json.parseToJsonElement(exampleText).jsonObject.getValue("agents").jsonArray
            .flatMap { it.jsonObject["vaults"]?.jsonArray.orEmpty() }
            .filterIsInstance<JsonObject>()
            .flatMap { it.keys }.toSet()
        assertTrue(grantKeys.all { it in setOf("vault", "role") }, "$EXAMPLE grant entries may only have vault and role: $grantKeys")
        val errors = cfg.validate()
        assertTrue(errors.isEmpty(), "$EXAMPLE is rejected by the engine: $errors")
        assertEquals(listOf("org", "team", "personal"), cfg.resolvedVaults().map { it.id })
        assertEquals(setOf("org"), cfg.resolvedVaults().filter { it.readOnly }.map { it.id }.toSet())
        val alice = assertNotNull(cfg.agents.firstOrNull { it.agentId == "alice-claude" }, "alice-claude agent missing")
        assertEquals(mapOf("org" to "reader", "team" to "writer", "personal" to "maintainer"), alice.vaultRoles)
        assertTrue(!alice.writePaths.isNullOrEmpty(), "alice-claude must set writePaths")
        val bot = assertNotNull(cfg.agents.firstOrNull { it.agentId == "ci-bot" }, "ci-bot agent missing")
        assertEquals("READ_ONLY", bot.role)
        assertTrue(bot.vaultRoles.values.all { it == "reader" }, "ci-bot must only be a reader")
        // Every tool that is not a reader tool must be in the list checked against the read-only vault.
        assertEquals(
            GrantResolver.REQUIRED.filterValues { it != GrantRole.READER }.keys, WRITE_TOOLS.toSet(),
            "WRITE_TOOLS must cover every write tool",
        )
    }

    @Test
    fun `agents default to a writable vault and can store and promote memories`() {
        val cfg = config()
        val readOnlyIds = cfg.resolvedVaults().filter { it.readOnly }.map { it.id }.toSet()
        // Build the identities exactly as the engine does, so role, grants and writePaths normalisation match.
        val registry = AgentRegistry(cfg.toAgentSpecs())
        fun identity(agentId: String) = assertNotNull(registry.byAgentId(agentId), "$agentId agent missing")
        // The primary vault is the first grant, not defaultVault; it must never be the read-only org vault.
        val aliceId = identity("alice-claude")
        assertEquals("personal", aliceId.primaryVault(cfg.defaultVaultId()), "alice-claude must default to personal")
        assertEquals("team", identity("ci-bot").primaryVault(cfg.defaultVaultId()), "ci-bot must default to team")
        cfg.agents.forEach { a ->
            assertTrue(identity(a.agentId).primaryVault(cfg.defaultVaultId()) !in readOnlyIds, "${a.agentId} defaults to a read-only vault")
        }
        // remember writes memory/<type>/<hash>.md by default; promote moves out of messy/.
        assertTrue(aliceId.mayWrite("memory/fact/abcdef123456.md"), "alice-claude writePaths must allow remember's memory/ folder")
        assertTrue(aliceId.mayWrite("messy/draft.md"), "alice-claude writePaths must allow promote's messy/ source")
        assertTrue(aliceId.mayWrite("projects/alpha/note.md"))
        assertTrue(!aliceId.mayWrite("projects/beta/note.md"), "a folder outside writePaths must be refused")
        assertTrue("first entry" in page && "primary vault" in page, "$PAGE must say the first vaults entry is the primary vault")
    }

    @Test
    fun `the page embeds the same config as the example file`() {
        val block = assertNotNull(fencedBlocks(page).firstOrNull { "\"vaults\"" in it }, "$PAGE has no config block with \"vaults\"")
        val fromPage: JsonElement = Json.parseToJsonElement(block)
        val fromFile: JsonElement = Json.parseToJsonElement(exampleText)
        assertEquals(fromFile, fromPage, "the config on $PAGE differs from $EXAMPLE")
        assertTrue("](../examples/layered-memory/config.json)" in page, "$PAGE must link the example config")
    }

    @Test
    fun `the read-only org vault refuses writes for every role`() {
        val cfg = config()
        val readOnlyIds = cfg.resolvedVaults().filter { it.readOnly }.map { it.id }.toSet()
        WRITE_TOOLS.forEach {
            assertNotNull(GrantResolver.denyReadOnly("org", it, readOnlyIds), "$it must be refused on the read-only org vault")
            assertNull(GrantResolver.denyReadOnly("team", it, readOnlyIds), "$it must not be refused by readOnly on team")
        }
        assertNull(GrantResolver.denyReadOnly("org", "search", readOnlyIds), "search must work on org")
        assertNull(GrantResolver.denyReadOnly("org", "context_pack", readOnlyIds), "context_pack must work on org")
        // Even a maintainer grant is refused: the role would allow the tool, readOnly does not.
        GrantRole.entries.forEach { role ->
            val agent = AgentIdentity(
                "probe", AgentRole.WRITE, Author.SYSTEM, grantRoles = mapOf("org" to role),
            )
            WRITE_TOOLS.forEach { tool ->
                val refused = GrantResolver.deny(agent, "org", tool) ?: GrantResolver.denyReadOnly("org", tool, readOnlyIds)
                assertNotNull(refused, "role ${role.label} must not be able to $tool on org")
            }
            assertNull(GrantResolver.deny(agent, "org", "search"))
        }
    }

    @Test
    fun `every MCP tool, svod-engine subcommand and App API path the page names is real`() {
        val named = TOOL_MENTION.findAll(page)
            .flatMap { m -> INLINE_CODE.findAll(m.groupValues[1]).map { it.groupValues[1] } }
            .toSet()
        listOf("search", "context_pack").forEach {
            assertTrue(it in named, "$PAGE must name the `$it` MCP tool")
        }
        val unknown = named - ADVERTISED_TOOLS.toSet()
        assertTrue(unknown.isEmpty(), "$PAGE names MCP tools that tools/list does not advertise: $unknown")
        val counts = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools\b""", RegexOption.IGNORE_CASE).findAll(page).toList()
        assertTrue(counts.isEmpty(), "$PAGE must state no tool count: ${counts.map { it.value }}")

        val words = codeOf(page).flatMap { code -> SUBCOMMAND.findAll(code).map { it.groupValues[1] } }.distinct()
        assertTrue("doctor" in words, "$PAGE must name `svod-engine doctor`")
        val bad = words.filter {
            val cmd = parseCommand(arrayOf(it))
            cmd is Command.Unknown || cmd is Command.Run
        }
        assertTrue(bad.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $bad")
        val usage = usageText()
        val notInHelp = words.filter { "svod-engine $it" !in usage }
        assertTrue(notInHelp.isEmpty(), "$PAGE names subcommands missing from the CLI help: $notInHelp")

        val known = contractPaths()
        val unknownPaths = codeOf(page).flatMap { API_PATH.findAll(it).map { m -> m.value } }.distinct().filter { it !in known }
        assertTrue(unknownPaths.isEmpty(), "$PAGE names App API paths missing from contract/openapi.yaml: $unknownPaths")
    }

    @Test
    fun `the page makes no unsupported claims`() {
        val versions = Regex("""\b\d+\.\d+\.\d+\b""").findAll(page).map { it.value }.toList()
        assertTrue(versions.isEmpty(), "$PAGE must state no version: $versions")
        assertTrue(!page.contains("Krimto", ignoreCase = true), "$PAGE must make no claim about other products")
        val pinKeys = Regex("""(?i)pinnedRevision|pinRevision|"revision"\s*:""")
        val inConfig = fencedBlocks(page).filter { pinKeys.containsMatchIn(it) }
        assertTrue(inConfig.isEmpty(), "$PAGE must not show a revision pin key in a code block")
        val limits = section(page, "What Svod does not do", PAGE)
        assertTrue("revision" in limits, "the limits section must say there is no revision pin")
        assertTrue("one vault" in limits, "the limits section must say a call reads one vault")
    }

    @Test
    fun `every relative link and anchor resolves`() {
        val targets = linkTargets(page).filter(::isRelative)
        assertTrue(targets.isNotEmpty(), "$PAGE has no relative links")
        val broken = mutableListOf<String>()
        val anchorCache = mutableMapOf<Path, Set<String>>()
        targets.forEach { target ->
            val file = target.substringBefore('#')
            val anchor = target.substringAfter('#', "")
            val resolved = docsDir.resolve(file).normalize()
            if (!Files.exists(resolved)) {
                broken += "$target (no file)"
            } else if (anchor.isNotEmpty() && file.endsWith(".md") && anchor !in anchorCache.getOrPut(resolved) { anchorsOf(resolved) }) {
                broken += "$target (no heading '#$anchor')"
            }
        }
        assertTrue(broken.isEmpty(), "$PAGE has broken relative links: $broken")
        val own = anchorsOf(pagePath)
        val inPage = Regex("""\]\(#([^)\s]+)\)""").findAll(page).map { it.groupValues[1] }
            .filter { it !in own }.toList()
        assertTrue(inPage.isEmpty(), "$PAGE has broken in-page anchors: $inPage")
    }

    @Test
    fun `the page is linked from README, llms txt Docs, the FAQ and the examples README`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(LINK_FROM_ROOT in readme, "README must link $LINK_FROM_ROOT")
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
        val faq = Files.readString(repoRoot.resolve("docs/faq.md"))
        assertTrue("](layered-memory.md)" in faq, "docs/faq.md must link ](layered-memory.md)")
        val examples = Files.readString(repoRoot.resolve("examples/README.md"))
        assertTrue("](../docs/layered-memory.md)" in examples, "examples/README.md must link the guide")
    }
}
