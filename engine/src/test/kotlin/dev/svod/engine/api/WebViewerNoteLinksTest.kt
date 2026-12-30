package dev.svod.engine.api

import dev.svod.engine.api.ApiFixture.Companion.enc
import dev.svod.engine.core.Author
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The linked notes under an open note in the reference viewer (examples/web-viewer). There is no JS
 * test runner by design (ADR-0008), so this serves the real viewer folder through the engine, checks
 * the markup, script and style as text, and checks that the API answers with the fields the script reads.
 */
class WebViewerNoteLinksTest {

    private val UI = Author("ui", "ui@svod.local")

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun serve(): ApiFixture =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString()))

    private fun asset(path: String): String = serve().use { it.get(path).body().replace("\r\n", "\n") }

    private fun functionBody(source: String, declaration: String): String {
        val start = source.indexOf(declaration)
        assertTrue(start >= 0, "app.js must define $declaration")
        val end = source.indexOf("\n  }\n", start)
        assertTrue(end > start, "no end for $declaration in app.js")
        return source.substring(start, end)
    }

    private fun assertContains(text: String, vararg needles: String) {
        for (needle in needles) assertTrue(text.contains(needle), "expected '$needle' in:\n$text")
    }

    @Test
    fun `the note view has a hidden linked notes region between the text and the history`() {
        val html = asset("/")
        val region = "<div id=\"noteLinks\" class=\"note-links\" role=\"region\" aria-label=\"Linked notes\" hidden></div>"
        assertContains(html, region)
        val at = html.indexOf(region)
        assertTrue(html.indexOf("id=\"noteContent\"") < at && at < html.indexOf("id=\"noteHistory\""), "region order")
    }

    @Test
    fun `links load beside the note, drop late replies and offer a retry`() {
        val js = asset("/app.js")
        val load = functionBody(js, "async function loadNoteLinks(path, seq)")
        assertContains(
            load,
            "api(`\${base}/api/v1/file/links?path=\${encodeURIComponent(path)}`)",
            "\"Could not load linked notes. \"",
            "retryButton(() => loadNoteLinks(path, seq))",
            "renderNoteLinks(path, j)",
        )
        assertEquals(3, load.split("seq !== noteSeq").size - 1, "checked after each await and on error")

        val open = functionBody(js, "async function openNote(path, from)")
        assertContains(open, "\$(\"noteLinks\")", ".hidden = true;", "loadNoteLinks(path, seq);")
        assertTrue(open.indexOf("loadNoteLinks(path, seq);") < open.indexOf("try {"), "started outside the note's own load")
        assertTrue(!open.contains("await loadNoteLinks"), "the note does not wait for its links")

        val reset = functionBody(js, "function resetVaultState(")
        assertContains(reset, "\$(\"noteLinks\").textContent = \"\";", "\$(\"noteLinks\").hidden = true;")
    }

    @Test
    fun `links are drawn as text and only a resolved note is a button`() {
        val render = functionBody(asset("/app.js"), "function renderNoteLinks(path, j)")
        assertContains(
            render,
            "j.relations || []", "j.relatedFrom || []", "j.outlinks || []", "j.backlinks || []",
            "j.crossVaultBacklinks || []",
            "\"Relations\"", "\"Named by\"", "\"Links to\"", "\"Linked from\"",
            "target.startsWith(\"#\")", "target.split(\"#\")[0]",
            "linkButton(row.note, () => openLinkedNote(row.note))",
            "not found in this vault",
            "const LIMIT = 50;", " more",
            "box.hidden = !box.childElementCount;",
        )
        assertTrue(!render.contains("innerHTML"), "note text is untrusted")
    }

    @Test
    fun `a linked note opens without a source row and takes focus`() {
        val follow = functionBody(asset("/app.js"), "function openLinkedNote(path)")
        assertContains(follow, "\".result.active, .rule-item.active, .browse-file.active\"", "openNote(path);", "\$(\"noteHeading\").focus({ preventScroll: true });")
        assertTrue(follow.indexOf("openNote(path);") < follow.indexOf(".focus("), "focus moves after the note opens")
    }

    @Test
    fun `the linked notes region hides and has 44px touch targets`() {
        val css = asset("/style.css")
        assertContains(css, ".note-links[hidden] { display: none; }")
        val touch = css.substring(css.indexOf("44px tap targets"))
        assertTrue(
            Regex("""\.note-links button\.ghost\.linkish \{[^}]*min-height: 44px""").containsMatchIn(touch),
            "a touch rule sizes the link buttons",
        )
    }

    @Test
    fun `the API answers with the link fields the viewer reads`() = runBlocking<Unit> {
        serve().use { fx ->
            fx.engine.write("b.md", "# B", null, UI)
            fx.engine.write("c.md", "# C", null, UI)
            fx.engine.write("a.md", "---\ncontradicts: b.md\nblocked_by: \"[[c]]\"\n---\nSee [[b]] and [[nowhere]].", null, UI)
            fx.index.waitIdle()

            fun links(path: String) = Json.parseToJsonElement(fx.get("/api/v1/file/links?path=${enc(path)}").body()).jsonObject
            fun text(e: JsonElement?) = if (e == null || e is JsonNull) null else e.jsonPrimitive.content

            val a = links("a.md")
            assertEquals(
                setOf(Triple("contradicts", "b.md", "b.md"), Triple("blocked_by", "c", "c.md")),
                a["relations"]!!.jsonArray.map { it.jsonObject }
                    .map { Triple(text(it["relation"]), text(it["target"]), text(it["resolved"])) }.toSet(),
            )
            val outlinks = a["outlinks"]!!.jsonArray.map { it.jsonObject }.associate { text(it["target"])!! to text(it["resolved"]) }
            assertEquals(mapOf("c" to "c.md", "b" to "b.md", "nowhere" to null), outlinks)

            val b = links("b.md")
            assertEquals(
                listOf("contradicts" to "a.md"),
                b["relatedFrom"]!!.jsonArray.map { it.jsonObject }.map { text(it["relation"]) to text(it["path"]) },
            )
            assertEquals(listOf("a.md"), b["backlinks"]!!.jsonArray.map { text(it) })
        }
    }
}
