package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer's Rules pane (examples/web-viewer): the list of active rules; its add form is
 * covered by [WebViewerAddRuleTest]. There is no JS test runner by design (ADR-0008), so this checks
 * the served files and the endpoint the script calls.
 */
class WebViewerRulesTest {

    private val UI = Author("ui", "ui@svod.local")
    private val url = "/api/v1/memory/rulebook?types=policy,preference,procedure&limit=200"

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun serve(): ApiFixture =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString()))

    private fun page(path: String): String = serve().use { fx ->
        val r = fx.get(path)
        assertEquals(200, r.statusCode())
        r.body()
    }

    /** The text from [from] up to the next [to], so matches elsewhere do not count. */
    private fun section(text: String, from: String, to: String): String {
        val start = text.indexOf(from)
        assertTrue(start >= 0, "missing '$from'")
        val end = text.indexOf(to, start + from.length)
        assertTrue(end > start, "missing '$to' after '$from'")
        return text.substring(start, end)
    }

    /** The text of the block that opens at the first '{' after [from], by brace depth. */
    private fun block(css: String, from: Int): String {
        assertTrue(from >= 0, "the block's start exists")
        val open = css.indexOf('{', from)
        var depth = 0
        for (i in open until css.length) {
            when (css[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return css.substring(open + 1, i) }
            }
        }
        error("unbalanced braces")
    }

    @Test
    fun `the bundled viewer ships the rules pane`() {
        val html = page("/")
        for (tag in Regex("<section [^>]*>").findAll(html).map { it.value }) {
            assertFalse(Regex("=\"[^\"]*\"[^\\s>]").containsMatchIn(tag), "attributes are separated by a space: $tag")
        }
        val pane = section(html, "<section class=\"rules-pane\"", "</section>")
        for (s in listOf(
            "id=\"rules\"", "data-svod-rules", "id=\"rulesHeading\"", "id=\"rulesList\"", "id=\"rulesCount\"",
            "id=\"rulesRefresh\"", "id=\"rulesMsg\"", "aria-label=\"Refresh rules\"",
            "Active policies, preferences and procedures in this vault.",
        )) assertTrue(pane.contains(s), "the rules pane must contain '$s'")
        assertFalse(pane.contains("approved", ignoreCase = true), "a listed rule was not necessarily approved")
    }

    @Test
    fun `the script loads the rule book and opens a rule`() {
        val js = page("/app.js")
        assertTrue(js.contains(url), "app.js requests $url")
        val rules = section(js, "// ── rules ", "// ── sync conflicts ")
        for (s in listOf(
            ".title", ".type", ".subject", ".summary", ".path", ".total", "openNote(rule.path, li)", "activatable(li",
            "cache: \"no-store\"", "seq !== rulesSeq", "showLocked()", "errorText(r", "retryButton(",
            "The rules could not be loaded.", "No active policies, preferences or procedures.",
            "Policies", "Preferences", "Procedures", "procedures are left out first",
        )) assertTrue(rules.contains(s), "the rules script must contain '$s'")
        val reveal = section(js, "function revealPane", "for (const [headingId, back]")
        assertTrue(reveal.contains("from.closest(\"#rulesList\") ? \"Back to rules\""), "a rule's note links back to the rules")
        assertEquals(
            5, js.split("\".result.active, .rule-item.active, .browse-file.active\"").size - 1,
            "search, rules, linked notes, vault health and browse clear each other's active row",
        )
    }

    @Test
    fun `a rule row can retire its note`() {
        val js = page("/app.js")
        val rules = section(js, "// ── rules ", "// ── sync conflicts ")
        for (s in listOf(
            "data-rule-retire aria-label=\"Retire \${esc(rule.path)}\"",
            "closest(\"[data-rule-retire]\")",
            "open().then(() => showRetire(rule.path))",
            "return openNote(rule.path, li);",
        )) assertTrue(rules.contains(s), "the rules script must contain '$s'")
        val render = section(js, "function renderRules(j)", "function ruleGroup")
        for (s in listOf("closest(\".rule-item\")", "matches(\"[data-rule-retire]\")", "querySelector(\"[data-rule-retire]\")")) {
            assertTrue(render.contains(s), "renderRules must contain '$s'")
        }
    }

    @Test
    fun `the rules pane follows the connection and the live events`() {
        val js = page("/app.js")
        val reset = section(js, "function resetLists()", "function showLocked()")
        for (s in listOf("rulesSeq++;", "clearTimeout(rulesTimer);", "$(\"rulesCount\").textContent = \"\";", "rulesShown = null;")) {
            assertTrue(reset.contains(s), "resetLists must contain '$s'")
        }
        for ((from, to) in listOf("function showLocked()" to "function showLoading()", "function showLoading()" to "async function connect()")) {
            assertTrue(Regex("for \\(const list of \\[[^\\]]*rulesList").containsMatchIn(section(js, from, to)), "$from covers the rules list")
        }
        assertTrue(section(js, "async function connect()", "function esc(").contains("loadRules();"), "connect loads the rules")
        val events = section(js, "function onEvent(ev)", "async function refreshIndexInfo")
        for ((case, end) in listOf("case \"commit.created\":" to "break;", "case \"sync.finished\":" to "break;", "case \"index.updated\":" to "break;")) {
            assertTrue(section(events, case, end).contains("scheduleRules();"), "$case reloads the rules")
        }
        assertTrue(section(js, "$(\"vaultPicker\").addEventListener", "// ── locked").contains("loadRules();"), "a vault switch reloads the rules")
        assertTrue(js.contains("$(\"rulesRefresh\").addEventListener(\"click\""), "Refresh is wired")
    }

    @Test
    fun `the API answers the viewer's rule book call`() = runBlocking {
        serve().use { fx ->
            suspend fun note(path: String, type: String, status: String) =
                fx.engine.write(path, "---\ntype: $type\nstatus: $status\nsubject: deploys\n---\n# Rule $path\nDo it carefully.", null, UI)
            note("memory/policy/live.md", "policy", "active")
            note("memory/preference/live.md", "preference", "active")
            note("memory/procedure/live.md", "procedure", "active")
            note("memory/policy/waiting.md", "policy", "provisional")
            note("memory/policy/gone.md", "policy", "revoked")
            fx.index.waitIdle()

            fun book(): JsonObject {
                val r = fx.get(url)
                assertEquals(200, r.statusCode(), r.body())
                return Json.parseToJsonElement(r.body()).jsonObject
            }
            fun paths(j: JsonObject) = j["items"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }.toSet()
            val live = setOf("memory/policy/live.md", "memory/preference/live.md", "memory/procedure/live.md")
            val first = book()
            assertEquals(live, paths(first))
            assertEquals(3, first["total"]!!.jsonPrimitive.int)
            for (item in first["items"]!!.jsonArray.map { it.jsonObject }) {
                for (f in listOf("path", "title", "type", "subject", "summary")) assertTrue(item.containsKey(f), "a rule carries '$f': $item")
            }

            suspend fun act(path: String, action: String) {
                val body = Json.encodeToString(
                    MemoryReviewActionDto.serializer(),
                    MemoryReviewActionDto(path, action, fx.engine.read(path)!!.revision),
                )
                val r = fx.post("/api/v1/memory/review", body)
                assertEquals(200, r.statusCode(), r.body())
                fx.index.waitIdle()
            }
            act("memory/policy/waiting.md", "approve")
            assertEquals(live + "memory/policy/waiting.md", paths(book()))
            act("memory/policy/live.md", "decline")
            assertEquals(live - "memory/policy/live.md" + "memory/policy/waiting.md", paths(book()))
        }
    }

    @Test
    fun `the rules pane is laid out like the other panes and its rows are tap targets`() {
        val css = page("/style.css")
        val shared = css.lineSequence().first { it.startsWith(".search-pane, .feed-pane,") }
        assertTrue(shared.contains(".rules-pane"), "the shared pane selector covers the rules")
        for (media in listOf("@media (min-width: 1500px)", "@media (min-width: 1101px) and (max-width: 1499px)", "@media (max-width: 1100px)")) {
            assertTrue(block(css, css.indexOf(media)).contains(".rules-pane"), "$media lays out the rules pane")
        }
        val comment = css.indexOf("44px tap targets")
        assertTrue(block(css, comment).contains(".rule-item { min-height: 44px; }"), "rule rows are 44px tall on touch screens")
        assertEquals(css.indexOf("@media (pointer: coarse)", comment), css.lastIndexOf("@media"), "the touch block is still the last @media")
    }
}
