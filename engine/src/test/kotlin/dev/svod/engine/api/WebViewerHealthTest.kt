package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer's read-only Vault health pane. There is no JS test runner by design (ADR-0008),
 * so this checks the served files and the real endpoint. The 403 for non-admins is in LintEndpointTest.
 */
class WebViewerHealthTest {

    private val viewer = run {
        val projectDir = assertNotNull(System.getProperty("svod.projectDir"), "set by engine/build.gradle.kts")
        Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
    }

    private fun file(name: String): String = Files.readString(viewer.resolve(name))

    private fun serve(): ApiFixture =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewer.toString()))

    /** From [start] up to the next line that is exactly "  }": one function or handler of app.js. */
    private fun block(js: String, start: String): String {
        val from = js.indexOf(start)
        assertTrue(from >= 0, "app.js has $start")
        val end = Regex("\n  }[);]*\n").find(js, from)
        assertNotNull(end, "$start is closed")
        return js.substring(from, end.range.last)
    }

    private fun healthSection(js: String): String {
        val from = js.indexOf("// ── vault health")
        val to = js.indexOf("// ── audit log")
        assertTrue(from >= 0 && to > from, "the vault health section comes before the audit log")
        return js.substring(from, to)
    }

    @Test
    fun `the served page ships a hidden read-only health pane and jump link`() {
        serve().use { fx ->
            val html = fx.get("/").body()
            val section = Regex("<section class=\"health-pane\"[^>]*>.*?</section>", RegexOption.DOT_MATCHES_ALL).find(html)?.value
            assertNotNull(section, "section.health-pane")
            val tag = section.substringBefore(">") + ">"
            for (s in listOf("id=\"health\"", "data-svod-health", " hidden>")) assertTrue(tag.contains(s), "$tag has $s")
            for (id in listOf("healthList", "healthCount", "healthMsg", "healthRefresh")) {
                assertTrue(section.contains("id=\"$id\""), "the pane has #$id")
            }
            assertTrue(section.contains(">Vault health</h2>"))
            assertTrue(Regex("<p id=\"healthMsg\"[^>]*role=\"status\"").containsMatchIn(section))
            assertFalse(Regex("data-[a-z]+-action").containsMatchIn(section), "read-only: no action buttons")
            assertTrue(html.contains("<a href=\"#health\" id=\"jumpHealth\" hidden>Health</a>"), "the jump link starts hidden")
        }
    }

    @Test
    fun `the pane reads the fields the lint endpoint serves`(): Unit = runBlocking {
        serve().use { fx ->
            val author = Author("ui", "ui@svod.local")
            fx.engine.write("old.md", "---\nexpires_at: 2000-01-01\n---\n# Old\nold fact", null, author)
            fx.engine.write("links.md", "# Links\nsee [[nowhere]]", null, author)
            val r = fx.get("/api/v1/lint")
            assertEquals(200, r.statusCode(), r.body())
            val findings = Json.parseToJsonElement(r.body()).jsonObject["findings"]!!.jsonArray.map { it.jsonObject }
            assertEquals(
                setOf("expired" to "old.md", "broken-link" to "links.md"),
                findings.map { it["check"]!!.jsonPrimitive.content to it["path"]!!.jsonPrimitive.content }.toSet(),
            )
            for (f in findings) for (key in listOf("check", "path", "message", "fix")) {
                assertTrue(f[key]!!.jsonPrimitive.content.isNotEmpty(), "$key in $f")
            }

            val section = healthSection(fx.get("/app.js").body())
            assertEquals(setOf("findings"), Regex("\\bj\\.(\\w+)").findAll(section).map { it.groupValues[1] }.toSet())
            assertEquals(
                setOf("check", "path", "message", "fix"),
                Regex("\\bf\\.(\\w+)").findAll(section).map { it.groupValues[1] }.toSet(),
            )
        }
    }

    @Test
    fun `every check the endpoint can return has a readable label`() {
        val map = file("app.js").substringAfter("const HEALTH_LABELS = {", "").substringBefore("};")
        val keys = Regex("\"([a-z-]+)\":").findAll(map).map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf("expired", "expiring-soon", "dangling-contradicts", "contradiction", "stale", "pending-review", "broken-link", "duplicate"),
            keys,
        )
    }

    @Test
    fun `loading follows the vault, hides for non-admins and drops stale replies`() {
        val js = file("app.js")
        val load = block(js, "async function loadHealth()")
        assertTrue(load.contains("await api(`\${base}/api/v1/lint`, { cache: \"no-store\" })"), load)
        assertTrue(load.contains("r.status === 401") && load.contains("showLocked()"))
        assertTrue(load.contains("r.status === 403 || r.status === 404") && load.contains("showHealth(false)"))
        val awaits = Regex("\\bawait ").findAll(load).count()
        assertEquals(awaits, Regex("seq !== healthSeq\\) return").findAll(load.substringBefore("} catch")).count(), "a check after each await")
        assertTrue(load.substringAfter("} catch").contains("seq !== healthSeq) return"))
        assertTrue(load.substringAfter("} catch").contains("retryButton("))
        assertFalse(load.substringAfter("} catch").contains("showHealth(true)"), "a network error does not reveal a hidden pane")
        val show = block(js, "function showHealth(visible)")
        assertTrue(show.contains("$(\"health\").hidden = !visible") && show.contains("$(\"jumpHealth\").hidden = !visible"), show)
        val section = healthSection(js)
        assertFalse(section.contains("innerHTML"), "rows are built with textContent")
        assertFalse(section.contains("method:"), "read-only: only GET")
        assertTrue(section.contains("\"No problems found.\""))
        assertTrue(section.contains("200") && section.contains("linkButton(\"Show all\""), "a long report is not cut silently")
    }

    @Test
    fun `the pane loads on connect, vault switch and Refresh, not on live events`() {
        val js = file("app.js")
        val connect = block(js, "async function connect()")
        val vaults = connect.indexOf("await loadVaults()")
        val health = connect.indexOf("if (!healthLoaded) loadHealth();")
        assertTrue(vaults >= 0 && health > vaults, "after the vault is settled, once")
        assertTrue(block(js, "$(\"vaultPicker\").addEventListener(\"change\"").contains("loadHealth();"))
        assertTrue(js.contains("$(\"healthRefresh\").addEventListener(\"click\", () => { healthMsg.textContent = \"\"; loadHealth(); });"))
        val reset = block(js, "function resetLists()")
        for (s in listOf("healthSeq++", "healthLoaded = false", "showHealth(false)", "$(\"healthRefresh\").disabled = false")) {
            assertTrue(reset.contains(s), "resetLists has $s")
        }
        assertFalse(block(js, "function onEvent(ev)").contains("Health"), "a lint run is too costly for every commit")
    }

    @Test
    fun `a finding opens its note`() {
        val js = file("app.js")
        val section = healthSection(js)
        assertTrue(section.contains("activatable(li, "))
        assertTrue(section.contains("openNote(f.path, li)"))
        assertTrue(section.contains("if (!oneColumn.matches) $(\"noteHeading\").scrollIntoView({ block: \"center\" });"))
        assertTrue(section.contains("li.className = \"result\""), "the search handler clears the active mark too")
        assertTrue(section.contains("querySelectorAll(\".result.active, .rule-item.active, .browse-file.active\")"), "a finding clears the active search, rule or tree row")
        assertTrue(block(js, "function revealPane(headingId, from)").contains("from.closest(\"#healthList\") ? \"Back to vault health\""))
    }

    @Test
    fun `the pane is laid out and the hidden attribute wins`() {
        val css = file("style.css")
        val shared = css.lineSequence().single { it.startsWith(".search-pane,") && it.contains("flex-direction: column") }
        assertTrue(shared.contains(".health-pane"), shared)
        for (query in listOf("@media (min-width: 1500px)", "@media (min-width: 1101px) and (max-width: 1499px)", "@media (max-width: 1100px) {")) {
            val media = css.substringAfter(query).substringBefore("\n}")
            assertTrue(media.contains(".health-pane"), "$query lists .health-pane")
        }
        assertTrue(css.contains(".health-pane[hidden], .jump-bar a[hidden] { display: none; }"))
    }
}
