package dev.svod.engine.api

import dev.svod.engine.index.NoneEmbedder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer's read-only Browse pane: a folder tree of the vault. There is no JS test
 * runner by design (ADR-0008), so this checks the served files.
 */
class WebViewerBrowseTest {

    private val selector = "\".result.active, .rule-item.active, .browse-file.active\""

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun page(path: String): String =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString())).use { fx ->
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

    private fun browseScript(js: String) = section(js, "// ── browse ", "// ── vault health ")

    @Test
    fun `the bundled viewer ships the browse pane between review and rules`() {
        val html = page("/")
        val pane = section(html, "<section class=\"browse-pane\"", "</section>")
        for (s in listOf(
            "id=\"browse\"", "data-svod-browse", "aria-labelledby=\"browseHeading\"", "id=\"browseHeading\"",
            "id=\"browseList\"", "id=\"browseCount\"", "id=\"browseTypes\"", "id=\"browseMsg\"",
            "id=\"browseRefresh\"", "aria-label=\"Refresh browse\"",
        )) assertTrue(pane.contains(s), "the browse pane must contain '$s'")
        val at = html.indexOf("<section class=\"browse-pane\"")
        assertTrue(at > html.indexOf("<section class=\"review-pane\""), "after the review section")
        assertTrue(at < html.indexOf("<section class=\"health-pane\""), "before the panes that follow review")
        assertTrue(at < html.indexOf("<section class=\"rules-pane\""), "before rules")
        val search = section(html, "<section class=\"search-pane\"", "</section>")
        assertTrue(search.indexOf("href=\"#browse\"") > search.indexOf("</form>"), "the search pane links to the tree")
    }

    @Test
    fun `the script draws the tree and opens a note`() {
        val js = page("/app.js")
        val browse = browseScript(js)
        for (s in listOf(
            "/api/v1/tree", "cache: \"no-store\"", "seq !== browseSeq", "showLocked()", "errorText(r", "retryButton(",
            "createElement(\"details\")", "createElement(\"summary\")", "dataset.folder", "dataset.path", ".memoryType",
            "activatable(li", "openNote(node.path, li)", "BROWSE_PAGE = 200", "Show more", "details.isConnected",
            "without a type", "No notes yet.", "backFor.noteHeading.row", "scrollTop", selector, "500",
            "rowFor(focusedPath) || more || folder?.querySelector(\"summary\") || $(\"browseRefresh\")).focus(",
            "if (held) retry.focus(",
        )) assertTrue(browse.contains(s), "the browse script must contain '$s'")
        assertFalse(browse.contains("innerHTML"), "paths and types are untrusted text")
        val rules = section(js, "// ── rules ", "// ── sync conflicts ")
        assertFalse(rules.contains("browseList"), "the browse script is outside the rules block")

        val reveal = section(js, "function revealPane", "for (const [headingId, back]")
        assertTrue(reveal.contains("from.closest(\"#browseList\") ? \"Back to browse\""), "a note links back to the tree")
        val backClick = section(js, "for (const [headingId, back]", "function setConnected")
        assertTrue(backClick.indexOf("closest(\"details:not([open])\")") in 0 until backClick.indexOf("scrollIntoView"),
            "closed folders open before the row is scrolled to")
    }

    @Test
    fun `the browse pane follows the connection, the vault and the live events`() {
        val js = page("/app.js")
        val reset = section(js, "function resetLists()", "function showLocked()")
        for (s in listOf(
            "browseSeq++;", "clearTimeout(browseTimer);", "browseShown = null;",
            "$(\"browseCount\").textContent = \"\";", "$(\"browseTypes\").textContent = \"\";",
        )) assertTrue(reset.contains(s), "resetLists must contain '$s'")
        for ((from, to) in listOf("function showLocked()" to "function showLoading()", "function showLoading()" to "async function connect()")) {
            assertTrue(Regex("for \\(const list of \\[[^\\]]*browseList").containsMatchIn(section(js, from, to)), "$from covers the tree")
        }
        assertTrue(section(js, "function showLocked()", "function showLoading()").contains("if (held) list.querySelector(\".empty button\").focus("),
            "a focused folder hands focus to the key button")
        val vault = section(js, "function resetVaultState(", "function hasUnsavedWork()")
        assertTrue(vault.contains("browseMsg.textContent = \"\";"), "the message is per vault")
        assertTrue(section(vault, "if (!keepDrafts) {", "}").contains("browseOpen.clear();"), "open folders are per vault")
        assertTrue(section(js, "async function connect()", "function esc(").contains("loadBrowse();"), "connect loads the tree")
        assertTrue(section(js, "$(\"vaultPicker\").addEventListener", "// ── locked").contains("loadBrowse();"), "a vault switch reloads it")
        assertTrue(
            Regex("\\$\\(\"browseRefresh\"\\)\\.addEventListener\\(\"click\",[^\\n]*browseMsg\\.textContent = \"\";[^\\n]*loadBrowse\\(\\)")
                .containsMatchIn(js),
            "Refresh clears the message and loads",
        )
        val events = section(js, "function onEvent(ev)", "async function refreshIndexInfo")
        assertTrue(events.indexOf("return;") < events.indexOf("scheduleBrowse();"), "another vault's events are left out first")
        for (case in listOf("case \"commit.created\":", "case \"sync.finished\":", "case \"index.updated\":")) {
            assertTrue(section(events, case, "break;").contains("scheduleBrowse();"), "$case reloads the tree")
        }
    }

    @Test
    fun `the browse pane is laid out like the other panes and its rows are tap targets`() {
        val css = page("/style.css")
        val shared = css.lineSequence().first { it.startsWith(".search-pane, .feed-pane,") }
        assertTrue(shared.contains(".browse-pane"), "the shared pane selector covers the tree")
        for (media in listOf("@media (min-width: 1500px)", "@media (min-width: 1101px) and (max-width: 1499px)", "@media (max-width: 1100px)")) {
            assertTrue(block(css, css.indexOf(media)).contains(".browse-pane"), "$media lays out the tree")
        }
        for (media in listOf("@media (min-width: 1500px)", "@media (min-width: 1101px) and (max-width: 1499px)")) {
            assertTrue(block(css, css.indexOf(media)).contains(".browse-pane { scroll-margin-top: var(--header-h); }"), "$media")
        }
        val comment = css.indexOf("44px tap targets")
        val touch = block(css, comment)
        for (s in listOf(".browse-file", ".browse-folder summary", ".browse-link")) {
            assertTrue(Regex(Regex.escape(s) + "[^{}]*\\{[^}]*min-height: 44px").containsMatchIn(touch), "$s is 44px tall")
        }
        assertEquals(css.indexOf("@media (pointer: coarse)", comment), css.lastIndexOf("@media"), "the touch block is still the last @media")
    }
}
