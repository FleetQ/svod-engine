package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.events.EventBus
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.mcp.McpFixture
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer's vault picker. There is no browser in the test sandbox, so the viewer's part
 * is checked on its served text; the API calls it relies on run against a real two-vault server.
 */
class WebViewerVaultsTest {

    private fun viewerDir(): Path = Paths.get(System.getProperty("user.dir")).parent.resolve("examples/web-viewer")

    private fun viewerFile(name: String): String = Files.readString(viewerDir().resolve(name)).replace("\r\n", "\n")

    private val js by lazy { viewerFile("app.js") }

    /** The body of a function in app.js, from its declaration to the function's closing brace. */
    private fun functionBody(declaration: String): String {
        val start = js.indexOf(declaration)
        assertTrue(start >= 0, "app.js must define $declaration")
        val end = js.indexOf("\n  }\n", start)
        assertTrue(end > start, "no end for $declaration in app.js")
        return js.substring(start, end)
    }

    /** A listener registration, up to its closing `});`. */
    private fun listener(declaration: String): String {
        val start = js.indexOf(declaration)
        assertTrue(start >= 0, "app.js must register $declaration")
        val end = js.indexOf("\n  });", start)
        assertTrue(end > start, "no end for $declaration")
        return js.substring(start, end)
    }

    private fun assertContains(body: String, vararg needles: String) {
        for (n in needles) assertTrue(n in body, "must contain: $n\n--- in ---\n$body")
    }

    private val guard = "if (base !== engine || vaultId !== vault) return"

    @Test
    fun `the header holds a hidden, named vault picker shown only for several vaults`() {
        val page = viewerFile("index.html")
        val header = page.substring(page.indexOf("<header"), page.indexOf("</header>"))
        val tag = Regex("""<select[^>]*id="vaultPicker"[^>]*>""").find(header)?.value
        assertNotNull(tag, "the header must hold <select id=\"vaultPicker\">")
        assertContains(tag, "aria-label=\"Vault\"", " hidden")
        assertContains(functionBody("function drawVaultPicker("), "vaults.length > 1", "\"multi-vault\"")
        assertContains(functionBody("function showLocked("), "hideVaultPicker()")
    }

    @Test
    fun `every per-vault request carries the chosen vault through one helper`() {
        assertContains(functionBody("function api("), "send(withVault(url), opts)")
        assertContains(functionBody("function withVault("), "if (!vaultId) return url", "\"vault=\" + encodeURIComponent(vaultId)")
        assertContains(functionBody("async function loadVaults("), "send(`\${base}/api/v1/vaults`", "cache: \"no-store\"")
        assertContains(functionBody("async function loadVaultCount("),
            "send(`\${base}/api/v1/memory/review?limit=1&vault=\${encodeURIComponent(id)}`")
        val send = functionBody("function send(")
        val direct = Regex("""\bfetch\(""").findAll(js.replace(send, "").replace("// fetch()", "")).count()
        assertEquals(1, direct, "only the open /ready check may call fetch() directly")
        assertContains(js, "await fetch(`\${base}/ready`")
    }

    @Test
    fun `the choice is remembered per engine and connect loads vaults before the lists`() {
        assertContains(js, "\"svod.vault:\" + base", "sessionStorage.setItem(vaultStoreKey(), ")
        val load = functionBody("async function loadVaults(")
        assertContains(load, "showLocked()", "sessionStorage.getItem(vaultStoreKey())", "resetVaultState(")
        val connect = functionBody("async function connect(")
        val at = connect.indexOf("await loadVaults()")
        assertTrue(at >= 0, "connect() must await loadVaults()")
        for (later in listOf("refreshIndexInfo()", "loadReview()", "connectWs()")) {
            assertTrue(connect.indexOf(later) > at, "$later must follow loadVaults()")
        }
        assertContains(connect, "const seq = ++connectSeq", "seq !== connectSeq")
    }

    @Test
    fun `settling on a vault resets state, also when requests went to the unnamed default before`() {
        val load = functionBody("async function loadVaults(")
        // Any change of vaultId counts, so "" → a remembered vault cannot keep the default vault's state.
        assertContains(load, "const changed = next !== vaultId;", "if (changed) {",
            "const sameVault = !vaultId && next === defaultId;", "resetVaultState(sameVault);", "if (!sameVault) showLoading();",
            "if (changed && currentSearch) runSearch(null, true);")
        assertTrue("if (vaultId && !has(vaultId))" !in load, "the reset must not depend on a vault having been named")
        val reset = load.indexOf("resetVaultState(sameVault)")
        val assign = load.indexOf("vaultId = next;")
        assertTrue(reset in 0 until assign, "state is dropped before the new vault is used")
        assertTrue(load.indexOf("runSearch(null, true)") > assign, "an early search is repeated in the settled vault")
        // Typed work on the unnamed default vault keeps the viewer there instead of being discarded.
        assertContains(load, "vaultId || (hasUnsavedWork() ? defaultId : \"\")", "[current, sessionStorage.getItem(")
        val body = functionBody("function resetVaultState(")
        val drafts = body.substring(body.indexOf("if (!keepDrafts) {")).substringBefore("\n    }")
        assertContains(drafts, "reviewEdits.clear()", "conflictDrafts.clear()")
        for (always in listOf("reviewBusy.clear()", "searchSeq++", "noteSeq++", "diffSeq++")) {
            assertTrue(always !in drafts, "$always must run on every reset")
        }
    }

    @Test
    fun `a vault list of the previous engine or key is ignored`() {
        val connect = functionBody("async function connect(")
        assertTrue(connect.indexOf("vaultSeq++") in 0 until connect.indexOf("await "),
            "connect() must drop a list in flight before it first waits")
        for (change in listOf("endpointEl.addEventListener(\"change\"", "keyEl.addEventListener(\"change\"")) {
            val body = listener(change)
            assertTrue("connect();" in body && "await " !in body, "$change must reach connect() without waiting")
        }
        val load = functionBody("async function loadVaults(")
        val check = "if (seq !== vaultSeq) return false;"
        assertTrue(load.indexOf(check) in 0 until load.indexOf("showLocked()"), "checked before a late 401 can lock the viewer")
        val last = load.lastIndexOf(check)
        assertTrue(last > load.lastIndexOf("await "), "checked again after the body was read")
        for (effect in listOf("hideVaultPicker()", "resetVaultState(", "vaultId = next;", "drawVaultPicker()")) {
            assertTrue(load.indexOf(effect) > last, "$effect must follow the last check")
        }
    }

    @Test
    fun `a failed list keeps a known picker, and a search cleared offline is repeated on connect`() {
        assertContains(functionBody("async function loadVaults("), "if (!vaults.some((v) => v.id === vaultId)) hideVaultPicker();")
        // The kept picker must never list what only the previous key could read.
        assertContains(listener("keyEl.addEventListener(\"change\""), "hideVaultPicker()")
        val connect = functionBody("async function connect(")
        val repeat = connect.indexOf("if (currentSearch && !searchStatus.textContent) runSearch(null, true);")
        assertTrue(repeat > connect.indexOf("await loadVaults()"), "the search is repeated once the vault is settled")
    }

    @Test
    fun `the tagline makes room for the picker on narrow headers`() {
        assertContains(viewerFile("style.css"), "@media (max-width: 900px) { :root.multi-vault .tag { display: none; } }")
    }

    @Test
    fun `a reply for a vault that is no longer chosen touches nothing`() {
        for (declaration in listOf(
            "async function act(", "async function saveAndApprove(", "async function resolveConflict(",
            "async function restoreTrash(", "async function showRevert(",
        )) {
            val body = functionBody(declaration)
            assertContains(body, "vault = vaultId")
            val request = Regex("""await (api|postReview)\(""").findAll(body).first().range.first
            assertTrue(body.indexOf("vault = vaultId") < request, "$declaration captures the vault before its request")
            assertTrue("vaultId !== vault" in body.substring(request) || "current()" in body.substring(request),
                "$declaration compares the vault after its request")
        }
        val click = listener("\$(\"revertBtn\").addEventListener(\"click\"")
        assertContains(click, "revertTarget.vault !== vaultId", guard)
        assertContains(functionBody("async function showRevert("), "revertTarget = { engine, vault, ")

        val save = functionBody("async function saveAndApprove(")
        assertTrue(save.indexOf(guard) in 0 until save.indexOf("await act(path, \"approve\", saved"),
            "the vault is checked before the approve")
        // The stale reply must leave the busy marks of the new vault alone.
        assertTrue(save.indexOf(guard) < save.indexOf("reviewBusy.delete(path)"))
        val resolve = functionBody("async function resolveConflict(")
        assertTrue(resolve.indexOf(guard) in 0 until resolve.indexOf("window.confirm("),
            "checked before asking about secrets and retrying")
        assertTrue(resolve.lastIndexOf(guard) < resolve.indexOf("conflictBusy.delete(path)"))
    }

    @Test
    fun `switching asks before discarding work and clears the previous vault's state`() {
        val change = listener("\$(\"vaultPicker\").addEventListener(\"change\"")
        assertContains(change, "window.confirm(", "picker.value = vaultId", "resetVaultState()", "showLoading()")
        assertContains(functionBody("function hasUnsavedWork("),
            "reviewEdits", "conflictDrafts", "reviewReasons", ".trim()", "bulkRunning")
        assertTrue(change.indexOf("window.confirm(") < change.indexOf("resetVaultState()"))
        val reset = functionBody("function resetVaultState(")
        assertContains(reset,
            "reviewed.clear()", "reviewEdits.clear()", "reviewBusy.clear()", "conflictBusy.clear()", "trashBusy.clear()",
            "conflictDrafts.clear()", "openConflict = null", "reviewMsg.textContent = \"\"", "conflictMsg.textContent = \"\"",
            "trashMsg.textContent = \"\"", "auditMsg.textContent = \"\"", "hideRevert()", "noteSeq++", "diffSeq++",
            "searchSeq++", "\$(\"note\").classList.add(\"hidden\")", "diffPath", "removeAttribute(\"aria-busy\")",
            "searchResults", "searchStatus", "feed.replaceChildren(", "shownCommits.clear()", "feedWatching",
        )
        assertContains(listener("endpointEl.addEventListener(\"change\""), "resetVaultState()", "hideVaultPicker()", "vaultId = \"\"")
    }

    @Test
    fun `events of another vault are not drawn and vault names are never markup`() {
        val onEvent = functionBody("function onEvent(")
        val tagged = onEvent.indexOf("ev.data.vault !== vaultId")
        assertTrue(tagged >= 0, "onEvent() must compare the event's vault")
        assertTrue(tagged < onEvent.indexOf("addItem(ev)"))
        val branch = onEvent.substring(tagged, onEvent.indexOf("return;", tagged))
        assertContains(branch, "scheduleVaultCount(ev.data.vault)")
        for (forbidden in listOf("addItem", "scheduleReview", "scheduleConflicts", "scheduleTrash", "refreshIndexInfo")) {
            assertTrue(forbidden !in branch, "another vault's event must not call $forbidden")
        }
        for (declaration in listOf("function drawVaultPicker(", "function labelVaultPicker(")) {
            assertTrue("innerHTML" !in functionBody(declaration), "$declaration must not use innerHTML")
        }
        assertContains(functionBody("function drawVaultPicker("), "document.createElement(\"option\")")
        assertContains(functionBody("function labelVaultPicker("), ".textContent = ", "waiting")
    }

    private class Fx : AutoCloseable {
        val main = McpFixture(vaultId = "main")
        val team = McpFixture(vaultId = "team")
        private val secrets = Files.createTempDirectory("svod-vaults-secrets-")
        private fun keyRef(id: String, value: String) =
            secrets.resolve("user-$id.key").also { Files.writeString(it, value) }.let { "file:$it" }
        private val config = SvodConfig(
            vaults = listOf(SvodConfig.VaultSettings("main", main.root.toString()), SvodConfig.VaultSettings("team", team.root.toString())),
            defaultVault = "main",
            users = listOf(
                SvodConfig.UserSettings("boss", "Boss Person", "boss@co", keyRef("boss", "k-admin"), admin = true),
                SvodConfig.UserSettings("tess", "Tess", "tess@co", keyRef("tess", "k-team"), grants = listOf(SvodConfig.VaultGrant("team", "EDITOR"))),
            ),
        )
        private fun view(id: String, fx: McpFixture) = object : VaultView {
            override val id = id
            override val name = id
            override val engine = fx.engine
            override val index = fx.index
            override val conflicts = null
            override fun syncStatus(): SyncStatusDto? = null
        }
        private val views = mapOf("main" to view("main", main), "team" to view("team", team))
        private val router = object : VaultRouter {
            override fun ids() = listOf("main", "team")
            override fun defaultId() = "main"
            override fun resolve(id: String?): VaultView? = views[id ?: "main"]
            override fun all() = views.values.toList()
        }
        private val running = AppApiServer(
            vaults = router, eventBus = EventBus(),
            config = AppApiServer.Config(localAdmin = false),
            users = UserRegistry(config.toUserSpecs()),
        ).start(0)
        private val http = HttpClient.newHttpClient()

        init {
            main.engine.onCommit { main.index.onCommit(it) }
            team.engine.onCommit { team.index.onCommit(it) }
        }

        fun get(path: String, key: String = "k-admin"): HttpResponse<String> = http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:${running.port}$path"))
                .header("Authorization", "Bearer $key").GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )

        override fun close() { running.stop(); main.close(); team.close() }
    }

    private fun obj(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject

    @Test
    fun `the calls the picker makes work against a two-vault server`(): Unit = runBlocking {
        Fx().use { fx ->
            val author = Author("ui", "ui@svod.local")
            for (n in 1..2) {
                fx.team.engine.write("memory/fact/w$n.md", "---\ntype: fact\nstatus: provisional\n---\nzebra fact $n", null, author)
            }
            // Search hides provisional memories, so it looks for an ordinary note.
            fx.team.engine.write("notes/z.md", "# Z\nzebra note", null, author)
            fx.team.index.waitIdle()

            val rows = obj(fx.get("/api/v1/vaults").body())["vaults"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("main", "team"), rows.map { it["id"]!!.jsonPrimitive.content })
            assertEquals(listOf("main", "team"), rows.map { it["name"]!!.jsonPrimitive.content })
            assertEquals(listOf(true, false), rows.map { it["default"]!!.jsonPrimitive.boolean })

            val count = obj(fx.get("/api/v1/memory/review?limit=1&vault=team").body())
            assertEquals(2, count["total"]!!.jsonPrimitive.int)
            assertEquals(1, count["items"]!!.jsonArray.size)
            assertEquals(0, obj(fx.get("/api/v1/memory/review?limit=1&vault=main").body())["total"]!!.jsonPrimitive.int)

            assertTrue("notes/z.md" in fx.get("/api/v1/search?q=zebra&mode=keyword&vault=team").body())
            assertTrue("notes/z.md" !in fx.get("/api/v1/search?q=zebra&mode=keyword&vault=main").body())

            // A person with a grant on the non-default vault only: the list names it alone.
            val own = obj(fx.get("/api/v1/vaults", "k-team").body())["vaults"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("team"), own.map { it["id"]!!.jsonPrimitive.content })
            assertEquals(404, fx.get("/api/v1/memory/review", "k-team").statusCode())
            assertEquals(200, fx.get("/api/v1/memory/review?vault=team", "k-team").statusCode())
        }
    }
}
