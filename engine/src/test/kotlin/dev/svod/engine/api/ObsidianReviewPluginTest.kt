package dev.svod.engine.api

import dev.svod.engine.core.Author
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The example Obsidian review plugin (examples/obsidian-review-plugin): its files, and the HTTP calls it makes. */
class ObsidianReviewPluginTest {

    private val UI = Author("ui", "ui@svod.local")
    private val repoRoot: Path =
        Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir")).toAbsolutePath().parent
    private val dir: Path = repoRoot.resolve("examples/obsidian-review-plugin")
    private val mainJs: String by lazy { Files.readString(dir.resolve("main.js")) }

    @Test
    fun `manifest has the fields Obsidian needs`() {
        val m = Json.parseToJsonElement(Files.readString(dir.resolve("manifest.json"))).jsonObject
        listOf("id", "name", "version", "minAppVersion", "description", "author", "isDesktopOnly").forEach {
            assertTrue(it in m, "manifest.json lacks $it")
        }
        val id = m["id"]!!.jsonPrimitive.content
        assertTrue(Regex("[a-z]+(-[a-z]+)*").matches(id) && "obsidian" !in id, "bad plugin id $id")
        assertTrue(Files.exists(dir.resolve("styles.css")))
    }

    @Test
    fun `main js is a dependency-free CommonJS plugin that uses requestUrl with a bearer key`() {
        val requires = Regex("""require\(\s*["']([^"']+)["']\s*\)""").findAll(mainJs).map { it.groupValues[1] }.toList()
        assertEquals(listOf("obsidian"), requires)
        assertTrue(Regex("""module\.exports\s*=\s*class\s+\w+\s+extends\s+Plugin""").containsMatchIn(mainJs))
        assertTrue("requestUrl" in mainJs)
        assertTrue(!Regex("""\bfetch\(|XMLHttpRequest|innerHTML""").containsMatchIn(mainJs), "no fetch, XHR or innerHTML")
        assertTrue("Authorization" in mainJs && "Bearer " in mainJs)
        assertTrue("expectedRevision" in mainJs)
    }

    @Test
    fun `a waiting row says who changed it last and how long it has waited`() {
        val row = mainJs.substringAfter("renderRow(item, done) {").substringBefore("openNote(path) {")
        for (needle in listOf("item.agent", "item.author", "item.waitDays", "last change by ", "waiting less than a day", "waiting 1 day", "!done")) {
            assertTrue(needle in row, "renderRow must contain: $needle")
        }
    }

    @Test
    fun `a waiting row has an optional reason that is sent only when not blank`() {
        val row = mainJs.substringAfter("renderRow(item, done) {").substringBefore("openNote(path) {")
        for (needle in listOf("svod-review-reason", "this.reasons.get(item.path)", "this.reasons.set(item.path")) {
            assertTrue(needle in row, "renderRow must contain: $needle")
        }
        assertTrue("if (reason && reason.trim()) body.reason = reason.trim();" in mainJs)
        assertTrue("this.reasons.delete(item.path)" in mainJs)
        val refresh = mainJs.substringAfter("async refresh() {").substringBefore("renderRow(item, done) {")
        for (needle in listOf("settings.engineUrl", "settings.vaultId", "this.reasons.clear()")) {
            assertTrue(needle in refresh, "refresh must drop reasons typed for another engine or vault: $needle")
        }
        assertTrue(".svod-review-reason" in Files.readString(dir.resolve("styles.css")))
    }

    @Test
    fun `an own-agent refusal shows the server's message, not the key hint`() {
        val act = mainJs.substringAfter("async act(item, action, revision) {").substringBefore("class SvodSettingTab")
        val own = act.indexOf("own_agent_proposal")
        val generic = act.indexOf("res.status === 401 || res.status === 403")
        assertTrue(own in 0 until generic, "handled before the generic 401/403 branch")
        val branch = act.substring(own, generic)
        assertTrue("res.status === 403" in act.substring(0, own), "only for a 403")
        assertTrue("new Notice(res.json.message" in branch, branch)
    }

    @Test
    fun `a not-approver refusal shows the server's message, not the key hint`() {
        val act = mainJs.substringAfter("async act(item, action, revision) {").substringBefore("class SvodSettingTab")
        val barred = act.indexOf("not_approver")
        val generic = act.indexOf("res.status === 401 || res.status === 403")
        assertTrue(barred in 0 until generic, "handled before the generic 401/403 branch")
        assertTrue("new Notice(res.json.message" in act.substring(barred, generic), act)
    }

    private fun assertInOrder(source: String, vararg needles: String) {
        var from = 0
        for (needle in needles) {
            val at = source.indexOf(needle, from)
            assertTrue(at >= 0, "missing or out of order: $needle\n$source")
            from = at + needle.length
        }
    }

    @Test
    fun `the queue shows a loading text and ignores an outdated response`() {
        val refresh = mainJs.substringAfter("async refresh() {").substringBefore("renderRow(item, done) {")
        assertInOrder(
            refresh,
            "const seq = ++this.refreshSeq", "this.rowControls.clear()", "btn.disabled = true",
            "Loading the review queue...", "client.list()",
            "catch (e)", "seq !== this.refreshSeq", "loading.remove()", "btn.disabled = false", "unreachable(e)",
            "seq !== this.refreshSeq", "loading.remove()", "btn.disabled = false", "res.status === 401",
        )
        assertTrue("role: \"status\"" in refresh, refresh)
    }

    @Test
    fun `a decision in progress locks its row and cannot be sent twice`() {
        val act = mainJs.substringAfter("async act(item, action, revision) {").substringBefore("class SvodSettingTab")
        assertInOrder(
            act,
            "if (this.busy.has(item.path)) return;", "this.setBusy(item.path, true)", "client.review(",
            "finally", "this.setBusy(item.path, false)", "await this.refresh()",
        )
        val row = mainJs.substringAfter("renderRow(item, done) {").substringBefore("openNote(path) {")
        assertInOrder(row, "this.rowControls.set(item.path", "this.busy.has(item.path)", "disabled = true")
        val setBusy = mainJs.substringAfter("  setBusy(path, on) {").substringBefore("async act(")
        assertTrue("this.rowControls.get(path)" in setBusy && "disabled = on" in setBusy, setBusy)
    }

    @Test
    fun `an unreachable engine is reported for a decision and for Show change`() {
        assertTrue("function unreachable(e)" in mainJs)
        val act = mainJs.substringAfter("async act(item, action, revision) {").substringBefore("class SvodSettingTab")
        assertInOrder(act, "catch (e)", "new Notice(unreachable(e)", "may not have been saved", "return;", "finally")
        val change = mainJs.substringAfter("async showChange(path, el, btn) {").substringBefore("  setBusy(path, on) {")
        assertInOrder(
            change,
            "btn.disabled = true", "\"Loading...\"", "try {", "client.history(", "client.diff(",
            "el.empty()", "createDiv", "catch (e)", "el.setText(unreachable(e))", "finally", "btn.disabled = false",
        )
    }

    @Test
    fun `disabled plugin buttons look disabled`() {
        val css = Files.readString(dir.resolve("styles.css"))
        assertTrue(".svod-review-buttons button:disabled" in css, css)
        assertTrue(".svod-review-reason:disabled" in css, css)
    }

    @Test
    fun `the review route accepts a reason`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/x.md"
            fx.engine.write(path, "---\ntype: fact\nstatus: provisional\n---\nFirst.", null, UI)
            val r = fx.post("/api/v1/memory/review", """{"path":"$path","action":"decline","reason":"out of date"}""")
            assertEquals(200, r.statusCode(), r.body())
        }
    }

    private fun pluginPaths(): List<String> =
        Regex("""["'](/api/v1/[a-z/]+)["']""").findAll(mainJs).map { it.groupValues[1] }.toSet().toList()

    @Test
    fun `every API path the plugin calls is a real route`(): Unit = runBlocking {
        val paths = pluginPaths()
        assertTrue(paths.size >= 3, "expected the review, history and diff routes, got $paths")
        ApiFixture.create().use { fx ->
            paths.forEach { p ->
                val r = fx.get("$p?path=x.md&from=a&to=b")
                assertTrue(!(r.statusCode() == 404 && "unknown_route" in r.body()), "$p is not a route")
            }
        }
    }

    @Test
    fun `the review flow works without an Origin header`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            val path = "memory/fact/x.md"
            fx.engine.write(path, "---\ntype: fact\nstatus: provisional\n---\nFirst.", null, UI)
            val first = fx.engine.read(path)!!.revision
            fx.engine.write(path, "---\ntype: fact\nstatus: provisional\n---\nSecond.", first, UI)
            fx.index.waitIdle()

            val list = Json.parseToJsonElement(fx.get("/api/v1/memory/review?limit=100").body()).jsonObject
            val item = list["items"]!!.jsonArray.single().jsonObject
            val revision = item["revision"]!!.jsonPrimitive.content

            val commits = Json.parseToJsonElement(fx.get("/api/v1/file/history?path=$path&max=2").body())
                .jsonObject["commits"]!!.jsonArray
            assertEquals(2, commits.size)
            val to = commits[0].jsonObject["commit"]!!.jsonPrimitive.content
            val from = commits[1].jsonObject["commit"]!!.jsonPrimitive.content
            val diff = Json.parseToJsonElement(fx.get("/api/v1/file/diff?path=$path&from=$from&to=$to").body())
                .jsonObject["diff"]!!.jsonPrimitive.content
            assertTrue("+Second." in diff && "-First." in diff, diff)

            val stale = fx.post("/api/v1/memory/review", """{"path":"$path","action":"approve","expectedRevision":"$first"}""")
            assertEquals(409, stale.statusCode())
            val ok = fx.post("/api/v1/memory/review", """{"path":"$path","action":"approve","expectedRevision":"$revision"}""")
            assertEquals(200, ok.statusCode(), ok.body())
            assertEquals("active",Json.parseToJsonElement(ok.body()).jsonObject["status"]!!.jsonPrimitive.content)
        }
    }
}
