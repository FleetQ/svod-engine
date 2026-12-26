package dev.svod.engine.api

import dev.svod.engine.api.ApiFixture.Companion.enc
import dev.svod.engine.core.Author
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
 * The reference viewer's search pane (examples/web-viewer). There is no JS test runner by design
 * (ADR-0008: dependency-free viewer), so this serves the REAL viewer folder through the engine and
 * checks (1) the markup the script binds to, (2) that the script calls the endpoints with the
 * fields the API really uses, and (3) that the API answers those exact calls with those fields.
 */
class WebViewerSearchTest {

    private val UI = Author("ui", "ui@svod.local")
    private fun json(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    /** Temp vault + engine + index (fed by commits) + App API serving the real viewer folder. */
    private fun serve(): ApiFixture =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString()))

    @Test
    fun `the real viewer ships a search pane`() {
        serve().use { fx ->
            val root = fx.get("/")
            assertEquals(200, root.statusCode())
            val html = root.body()
            val required = listOf(
                // search pane
                "searchForm", "searchQuery", "searchMode", "searchTags", "searchPath", "searchStatus", "searchResults",
                // note view
                "note", "notePath", "noteMeta", "noteContent", "noteHistory",
                // existing ids the script still binds to
                "feed", "feedEmpty", "diff", "diffPath", "indexInfo", "endpoint", "status", "offline", "offlineUrl", "retry",
            )
            for (id in required) assertTrue(html.contains("id=\"$id\""), "index.html must contain id=\"$id\"")
            for (mode in listOf("hybrid", "keyword", "semantic")) {
                assertTrue(html.contains("value=\"$mode\""), "the mode selector must offer $mode")
            }
            assertTrue(html.contains("class=\"search-pane\""), "the search pane section is present")
        }
    }

    @Test
    fun `viewer script calls the search, file and history endpoints with the right fields`() {
        serve().use { fx ->
            val r = fx.get("/app.js")
            assertEquals(200, r.statusCode())
            val js = r.body()
            for (needle in listOf(
                "/api/v1/search", "mode=", "pathPrefix=", "tags=", "matchedKeyword", "matchedSemantic", "degraded",
                "/api/v1/file?path=", "/api/v1/file/history?path=", "epochSeconds", "lastModifiedBy",
                "/api/v1/file/diff", "/api/v1/file/revision", "showDiff", "openNote", "runSearch",
                "&quot;", "&#39;",
            )) assertTrue(js.contains(needle), "app.js must contain '$needle'")
        }
    }

    /** The served script between two declarations, so matches elsewhere in app.js do not count. */
    private fun section(js: String, from: String, to: String): String {
        val start = js.indexOf(from)
        val end = js.indexOf(to)
        assertTrue(start >= 0 && end > start, "app.js must declare '$from' before '$to'")
        return js.substring(start, end)
    }

    @Test
    fun `the search script reports hidden matches and can show them`() {
        serve().use { fx ->
            val js = fx.get("/app.js").body()
            val run = section(js, "async function runSearch", "function renderResults")
            assertTrue(run.contains("const withHidden = showHidden;"), "the flag is copied per request")
            assertTrue(run.contains("if (withHidden) parts.push(\"includeAll=true\");"), "includeAll only behind the flag")
            assertEquals(1, run.split("includeAll").size - 1, "includeAll is sent from one place")
            assertTrue(run.contains("renderResults(j, withHidden)"), "the rendered text follows the response's request")

            val render = section(js, "function renderResults", "async function openNote")
            for (needle in listOf(
                "j.withheld || {}", "hidden (", "linkButton(\"Show hidden\"", "showHidden = true;",
                "including hidden notes", "linkButton(\"Hide them\"", "No current notes match.", "No notes match.",
            )) assertTrue(render.contains(needle), "renderResults must contain '$needle'")
            assertTrue(render.contains("hits.length >= SEARCH_LIMIT"), "a full list says it may leave hidden notes out")
            assertTrue(!render.contains("searchStatus.innerHTML"), "the status line is written as text")
        }
    }

    @Test
    fun `a new search hides hidden notes again and the toggle keeps keyboard focus`() {
        serve().use { fx ->
            val js = fx.get("/app.js").body()
            val run = section(js, "async function runSearch", "function renderResults")
            assertTrue(
                Regex("""if \(e\) \{\s*e\.preventDefault\(\);\s*showHidden = false;""").containsMatchIn(run),
                "a form submit starts with the default view",
            )
            assertTrue(run.contains("searchStatus.contains(document.activeElement)"), "focus is recorded before the status changes")
            assertEquals(3, run.split("restoreSearchFocus(hadFocus)").size - 1, "success, HTTP error and network error restore focus")

            val render = section(js, "function renderResults", "async function openNote")
            assertTrue(
                Regex("""\${'$'}\("searchTags"\)\.value = chip\.dataset\.tag;\s*showHidden = false;\s*runSearch\(\);""").containsMatchIn(render),
                "picking a tag starts a new search",
            )
        }
    }

    @Test
    fun `the hidden toggle repeats the shown search and does not carry over to an edited one`() {
        serve().use { fx ->
            val js = fx.get("/app.js").body()
            val run = section(js, "async function runSearch", "function renderResults")
            assertTrue(run.contains("repeat && currentSearch ? currentSearch : {"), "a repeat does not read the form")
            assertTrue(
                run.contains("if (currentSearch && target(search) !== target(currentSearch)) showHidden = false;"),
                "another query or filter starts with the default view",
            )

            val render = section(js, "function renderResults", "async function openNote")
            for (value in listOf("true", "false")) assertTrue(
                Regex("""showHidden = $value;\s*runSearch\(null, true\);""").containsMatchIn(render),
                "the button that sets showHidden to $value repeats the shown search",
            )
        }
    }

    @Test
    fun `the API answers the viewer's show-hidden search`() = runBlocking {
        serve().use { fx ->
            fx.engine.write("memory/fact/live.md", "---\ntype: fact\nstatus: active\n---\nhiddenneedle current", null, UI)
            fx.engine.write("memory/fact/gone.md", "---\ntype: fact\nstatus: revoked\n---\nhiddenneedle revoked", null, UI)
            fx.engine.write("memory/fact/old.md", "---\ntype: fact\nstatus: active\nsuperseded_by: memory/fact/live.md\n---\nhiddenneedle old", null, UI)
            fx.index.waitIdle()
            fun paths(j: JsonObject) = j["hits"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }.toSet()

            val hidden = json(fx.get("/api/v1/search?q=hiddenneedle&mode=keyword&limit=20").body())
            assertEquals(setOf("memory/fact/live.md"), paths(hidden))
            assertEquals(
                mapOf("revoked" to "1", "superseded" to "1"),
                hidden["withheld"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content },
            )

            val all = json(fx.get("/api/v1/search?q=hiddenneedle&mode=keyword&limit=20&includeAll=true").body())
            assertEquals(setOf("memory/fact/live.md", "memory/fact/gone.md", "memory/fact/old.md"), paths(all))
            assertTrue(!all.containsKey("withheld"), "nothing is withheld with includeAll: $all")
        }
    }

    @Test
    fun `the API answers the viewer's search and open-note calls with the fields the viewer reads`() = runBlocking {
        serve().use { fx ->
            fx.engine.write("projects/alpha.md", "---\ntags: [deploy]\n---\n# Alpha\nThe rollout checklist for alpha.", null, UI)
            fx.engine.write("projects/beta.md", "---\ntags: [deploy, infra]\n---\n# Beta\nThe rollout checklist for beta.", null, UI)
            fx.engine.write("notes/gamma.md", "# Gamma\nThe rollout checklist without tags.", null, UI)
            fx.index.waitIdle()

            // The viewer's keyword query: q, mode, limit
            val kw = fx.get("/api/v1/search?q=rollout&mode=keyword&limit=20")
            assertEquals(200, kw.statusCode(), kw.body())
            val kwJson = json(kw.body())
            // `degraded` may be left out when empty; the viewer reads it as `j.degraded || []`.
            assertTrue(kwJson.containsKey("mode"), "result carries the mode: $kwJson")
            val hits = kwJson["hits"]!!.jsonArray.map { it.jsonObject }
            assertEquals(setOf("projects/alpha.md", "projects/beta.md", "notes/gamma.md"), hits.map { it["path"]!!.jsonPrimitive.content }.toSet())
            for (h in hits) {
                for (f in listOf("path", "heading", "snippet", "matchedKeyword", "matchedSemantic", "tags")) {
                    assertTrue(h.containsKey(f), "hit must carry '$f': $h")
                }
                assertEquals("true", h["matchedKeyword"]!!.jsonPrimitive.content, "a keyword hit is badged keyword")
            }

            // Tag filter, one `tags` param per tag, as the viewer sends it
            val tagged = fx.get("/api/v1/search?q=rollout&mode=keyword&limit=20&tags=deploy&tags=infra")
            assertEquals(200, tagged.statusCode())
            assertEquals(setOf("projects/beta.md"), json(tagged.body())["hits"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }.toSet())

            // Filter-only: a tag and no query (the viewer leaves q out when blank)
            val tagOnly = fx.get("/api/v1/search?mode=hybrid&limit=20&tags=deploy")
            assertEquals(200, tagOnly.statusCode())
            assertEquals(setOf("projects/alpha.md", "projects/beta.md"), json(tagOnly.body())["hits"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }.toSet())

            // Path prefix filter
            val prefixed = fx.get("/api/v1/search?q=rollout&mode=keyword&limit=20&pathPrefix=${enc("notes/")}")
            assertEquals(200, prefixed.statusCode())
            assertEquals(setOf("notes/gamma.md"), json(prefixed.body())["hits"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }.toSet())

            // Neither query nor filter: an error with a message the viewer shows
            val bad = fx.get("/api/v1/search?mode=hybrid&limit=20")
            assertEquals(400, bad.statusCode())
            assertTrue(json(bad.body()).containsKey("message"), bad.body())

            // Open note: content + lastModifiedBy
            val path = "projects/beta.md"
            val file = fx.get("/api/v1/file?path=${enc(path)}")
            assertEquals(200, file.statusCode(), file.body())
            val fileJson = json(file.body())
            assertTrue(fileJson["content"]!!.jsonPrimitive.content.contains("rollout checklist for beta"), "note content: $fileJson")
            assertTrue(fileJson.containsKey("lastModifiedBy"), "the viewer shows who last modified the note: $fileJson")

            // History: commits with commit, author, epochSeconds, message
            val hist = fx.get("/api/v1/file/history?path=${enc(path)}&max=50")
            assertEquals(200, hist.statusCode())
            val commits = json(hist.body())["commits"]!!.jsonArray.map { it.jsonObject }
            assertTrue(commits.isNotEmpty(), "a written note has history")
            for (f in listOf("commit", "author", "epochSeconds", "message")) assertTrue(commits[0].containsKey(f), "commit must carry '$f'")

            // The viewer's fallback for a commit whose diff is unavailable: the content at that revision
            val commit = commits[0]["commit"]!!.jsonPrimitive.content
            val rev = fx.get("/api/v1/file/revision?path=${enc(path)}&revision=${enc(commit)}")
            assertEquals(200, rev.statusCode())
            assertTrue(json(rev.body())["content"]!!.jsonPrimitive.content.contains("rollout checklist for beta"), "revision: ${rev.body()}")

            // After an edit, the newest commit's diff against its parent answers with `diff`
            val currentRev = fileJson["revision"]!!.jsonPrimitive.content
            val edit = fx.put(
                "/api/v1/file?path=${enc(path)}",
                """{"content":"---\ntags: [deploy, infra]\n---\n# Beta\nThe rollout checklist for beta, revised.","expectedRevision":"$currentRev"}""",
            )
            assertEquals(200, edit.statusCode(), edit.body())
            val newest = json(fx.get("/api/v1/file/history?path=${enc(path)}&max=50").body())["commits"]!!.jsonArray[0].jsonObject["commit"]!!.jsonPrimitive.content
            val diff = fx.get("/api/v1/file/diff?path=${enc(path)}&from=${enc("$newest~1")}&to=${enc(newest)}")
            assertEquals(200, diff.statusCode(), diff.body())
            assertTrue(json(diff.body())["diff"]!!.jsonPrimitive.content.contains("revised"), "diff: ${diff.body()}")
        }
    }
}
