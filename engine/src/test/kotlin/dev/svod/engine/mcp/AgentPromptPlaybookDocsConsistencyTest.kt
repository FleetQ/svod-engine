package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps docs/agent-prompt-playbook.md honest: every tool and argument its snippets name is advertised by the live
 * tools/list, the read-only snippet only names tools a READ_ONLY agent is offered, links resolve, and README, llms.txt
 * and docs/connect-clients.md link to it.
 */
class AgentPromptPlaybookDocsConsistencyTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val docsDir: Path = repoRoot.resolve("docs")
    private val pagePath: Path = repoRoot.resolve(PAGE)

    private val page: String by lazy {
        assertTrue(Files.exists(pagePath), "$PAGE does not exist")
        Files.readString(pagePath)
    }

    private fun section(text: String, heading: String, name: String, level: String = "## "): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith(level) && it.removePrefix(level).trim().startsWith(heading) }
        assertTrue(start >= 0, "$name has no '$level$heading' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") || lines[it].startsWith("### ") } ?: lines.size
        return lines.slice(start until end).joinToString("\n")
    }

    /** The body of the first ```text fence of a page section. */
    private fun textBlock(heading: String): String {
        val m = TEXT_FENCE.find(section(page, heading, PAGE))
        assertTrue(m != null, "$PAGE '## $heading' has no ```text block")
        return m.groupValues[1]
    }

    private fun codeOf(text: String): List<String> {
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
        out += INLINE_CODE.findAll(prose).map { it.groupValues[1] }
        return out
    }

    private fun backticked(text: String): List<String> = INLINE_CODE.findAll(text).map { it.groupValues[1] }.toList()

    private fun isRelative(target: String) = !target.startsWith("http://") && !target.startsWith("https://") &&
        !target.startsWith("mailto:") && !target.startsWith("#")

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

    private companion object {
        const val PAGE = "docs/agent-prompt-playbook.md"
        const val LINK_FROM_ROOT = "](docs/agent-prompt-playbook.md)"

        val SECTIONS = listOf("Where to put the snippet", "Read-only agent", "Reviewed-write agent", "Multi-vault agent", "Cite sources")
        val WRITE_TOOLS = setOf("write", "edit", "delete", "restore", "move", "promote", "remember", "extract_memories")

        /** Result words the snippets name that are not tool names or arguments. */
        val RESULT_WORDS = setOf("rate_limited")

        val TEXT_FENCE = Regex("""(?ms)^```text\n(.*?)^```""")
        val LINK = Regex("""\]\(([^)\s]+)\)""")
        val HEADING = Regex("""#{1,6}\s+(.*?)(?:\s+#+)?\s*""")
        val INLINE_CODE = Regex("`([^`\n]+)`")
        val SUBCOMMAND = Regex("""svod-engine\s+([a-z][a-z0-9-]*)""")
        val IDENT = Regex("""^[a-z][a-z0-9]*(?:_[a-z0-9]+)+$|^[a-z]+(?:[A-Z][a-z0-9]*)+$""")

        /** Tool name -> inputSchema.properties keys, as a stateless tools/list shows them to the agent with [token]. */
        fun fetch(token: String): Map<String, Set<String>> = runBlocking {
            McpFixture().use { fx ->
                val server = SvodMcpServer(fx.tools, fx.registry).start(0)
                try {
                    HttpClient(ClientCIO).use { http ->
                        val meta = """"_meta":{"${McpProtocol.META_PROTOCOL_VERSION}":"${McpProtocol.V2026_07_28}",""" +
                            """"${McpProtocol.META_CLIENT_INFO}":{"name":"docs-test","version":"1.0.0"},""" +
                            """"${McpProtocol.META_CLIENT_CAPABILITIES}":{}}"""
                        val res = http.post("http://127.0.0.1:${server.port}/mcp") {
                            header(HttpHeaders.Authorization, "Bearer $token")
                            header(McpProtocol.HEADER_PROTOCOL_VERSION, McpProtocol.V2026_07_28)
                            header(McpProtocol.HEADER_METHOD, "tools/list")
                            contentType(ContentType.Application.Json)
                            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{$meta}}""")
                        }
                        Json.parseToJsonElement(res.bodyAsText()).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
                            .associate { t ->
                                val o = t.jsonObject
                                o["name"]!!.jsonPrimitive.content to
                                    (o["inputSchema"]?.jsonObject?.get("properties")?.jsonObject?.keys.orEmpty())
                            }
                    }
                } finally { server.stop() }
            }
        }

        val WRITE_TOOL_LIST: Map<String, Set<String>> by lazy { fetch(WRITE_AGENT.token) }
        val READ_TOOL_LIST: Map<String, Set<String>> by lazy { fetch(READ_AGENT.token) }
    }

    @Test
    fun `the page exists and has the expected sections`() {
        val first = page.lines().first()
        assertTrue(first.startsWith("# ") && "prompt playbook" in first, "$PAGE must start with an H1 containing 'prompt playbook'")
        val headings = page.lines().filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
        val missing = SECTIONS.filter { s -> headings.none { it.contains(s, ignoreCase = true) } }
        assertTrue(missing.isEmpty(), "$PAGE is missing '## ' sections: $missing")
    }

    @Test
    fun `every tool and argument the snippets name is advertised`() {
        val tools = WRITE_TOOL_LIST.keys
        val args = WRITE_TOOL_LIST.values.flatten().toSet()
        // Backticked words in the prose and inside the ```text snippets (the fence bodies are not prose).
        val snippets = TEXT_FENCE.findAll(page).map { it.groupValues[1] }.toList()
        val tokens = (backticked(page.replace(TEXT_FENCE, "")) + snippets.flatMap { backticked(it) })
            .map { it.substringBefore('=').substringBefore(' ').trim() }
            .filter { IDENT.matches(it) && it !in RESULT_WORDS }
        assertTrue(tokens.isNotEmpty(), "$PAGE names no tool or argument")
        val unknown = tokens.filter { it !in tools && it !in args }.distinct()
        assertTrue(unknown.isEmpty(), "$PAGE names tools or arguments that tools/list does not advertise: $unknown")
        listOf("context_pack", "expectedRevision").forEach {
            assertTrue(it in tokens, "$PAGE must name `$it`")
        }
        listOf("context_pack", "search", "read", "write", "remember", "promote").forEach {
            assertTrue(it in tools, "tools/list no longer advertises $it")
        }
        listOf("expectedRevision", "mode", "type").forEach {
            assertTrue(it in args, "tools/list no longer advertises the argument $it")
        }
    }

    @Test
    fun `the read-only snippet names only tools a READ_ONLY agent is offered`() {
        val offered = READ_TOOL_LIST.keys
        val named = backticked(textBlock("Read-only agent")).map { it.substringBefore('=').substringBefore(' ').trim() }
            .filter { it in WRITE_TOOL_LIST.keys }.toSet()
        assertTrue(named.isNotEmpty(), "$PAGE read-only snippet names no tool")
        assertTrue((named - offered).isEmpty(), "$PAGE read-only snippet names tools a READ_ONLY agent is not offered: ${named - offered}")
        assertTrue("context_pack" in named && "search" in named, "$PAGE read-only snippet must name context_pack and search, names: $named")
        assertTrue(named.none { it in WRITE_TOOLS }, "$PAGE read-only snippet names write tools: ${named.filter { it in WRITE_TOOLS }}")
        assertTrue(WRITE_TOOLS.none { it in offered }, "a READ_ONLY agent is offered write tools: ${WRITE_TOOLS.filter { it in offered }}")
    }

    @Test
    fun `the reviewed-write snippet covers recall, remember and review`() {
        val block = textBlock("Reviewed-write agent")
        val names = backticked(block).toSet()
        assertTrue("context_pack" in names || "search" in names, "$PAGE reviewed-write snippet must name context_pack or search")
        listOf("remember", "read", "write", "expectedRevision").forEach {
            assertTrue(it in names, "$PAGE reviewed-write snippet must name `$it`")
        }
        assertTrue("provisional" in block, "$PAGE reviewed-write snippet must mention 'provisional'")
        assertTrue("person approves" in block, "$PAGE reviewed-write snippet must say a person approves")
        assertTrue("rate_limited" in block && "denied" in block, "$PAGE reviewed-write snippet must say to stop on rate_limited / denied")
    }

    @Test
    fun `the multi-vault snippet uses the vault argument`() {
        val block = textBlock("Multi-vault agent")
        assertTrue("vault" in backticked(block), "$PAGE multi-vault snippet must name `vault`")
        listOf("search", "context_pack").forEach {
            assertTrue("vault" in WRITE_TOOL_LIST[it].orEmpty(), "tools/list: $it has no 'vault' argument")
        }
    }

    @Test
    fun `Cite sources tells the agent to cite note path and commit`() {
        val s = section(page, "Cite sources", PAGE)
        listOf("context_pack", "path", "commit").forEach { assertTrue(it in s, "$PAGE 'Cite sources' must mention '$it'") }
    }

    @Test
    fun `Where to put the snippet names AGENTS md, CLAUDE md and export-rules`() {
        val s = section(page, "Where to put the snippet", PAGE)
        listOf("AGENTS.md", "CLAUDE.md", "svod-engine export-rules", "<!-- svod:rules:begin -->").forEach {
            assertTrue(it in s, "$PAGE 'Where to put the snippet' must mention '$it'")
        }
        val words = codeOf(page).flatMap { code -> SUBCOMMAND.findAll(code).map { it.groupValues[1] } }.distinct()
        val bad = words.filter {
            val cmd = parseCommand(arrayOf(it))
            cmd is Command.Unknown || cmd is Command.Run
        }
        assertTrue(bad.isEmpty(), "$PAGE names svod-engine subcommands that do not exist: $bad")
    }

    @Test
    fun `any tool count on the page equals tools-list`() {
        val count = WRITE_TOOL_LIST.size
        val wrong = Regex("""(\d+)(?:[\s-]+MCP)?[\s-]+tools\b""", RegexOption.IGNORE_CASE).findAll(page)
            .filter { it.groupValues[1].toInt() != count }.map { "'${it.value}'" }.toList()
        assertTrue(wrong.isEmpty(), "$PAGE tool counts must be $count (tools/list): $wrong")
    }

    @Test
    fun `the page holds no token`() {
        assertTrue("Bearer " !in page, "$PAGE must not contain a Bearer header")
        assertTrue("friday-" !in page, "$PAGE must not contain a token")
    }

    @Test
    fun `every relative link on the page resolves`() {
        val targets = LINK.findAll(page).map { it.groupValues[1].trim() }.filter(::isRelative).toList()
        listOf("connect-clients.md", "layered-memory.md", "quickstart-reviewed-memory.md").forEach { f ->
            assertTrue(targets.any { it.substringBefore('#') == f }, "$PAGE must link $f")
        }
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
    }

    @Test
    fun `the page is linked from README, llms txt Docs and connect-clients`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        assertTrue(
            LINK_FROM_ROOT in section(readme, "Ready-to-paste system prompt", "README", "#### "),
            "README '#### Ready-to-paste system prompt' must link $LINK_FROM_ROOT",
        )
        val llms = Files.readString(repoRoot.resolve("llms.txt"))
        assertTrue(LINK_FROM_ROOT in section(llms, "Docs", "llms.txt"), "llms.txt '## Docs' must link $LINK_FROM_ROOT")
        val connect = Files.readString(docsDir.resolve("connect-clients.md"))
        assertTrue("](agent-prompt-playbook.md)" in connect, "docs/connect-clients.md must link agent-prompt-playbook.md")
    }
}
