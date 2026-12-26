package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.NoneEmbedder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** POST /api/v1/file/move with `toVault`: a move between two vaults of one App API. */
class CrossVaultMoveApiTest {
    private fun json(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject
    private val ui = Author("Ui", "ui@example.test")

    private class Env(val port: Int, val engines: Map<String, SvodEngine>) {
        private val http = HttpClient.newHttpClient()
        fun send(method: String, path: String, body: String? = null, key: String? = null): HttpResponse<String> {
            val b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).header("Content-Type", "application/json")
            if (key != null) b.header("Authorization", "Bearer $key")
            b.method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString())
        }
    }

    private fun run(config: AppApiServer.Config, users: UserRegistry?, body: suspend Env.() -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val roots = listOf("a", "b").associateWith { Files.createTempDirectory("svod-xmove-$it-") }
        val engines = roots.mapValues { (_, root) -> SvodEngine.open(root, scope) }
        val indexes = roots.mapValues { (_, root: Path) -> IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start() }
        fun view(id: String) = object : VaultView {
            override val id = id
            override val name = id
            override val engine = engines.getValue(id)
            override val index = indexes.getValue(id)
            override val conflicts = null
            override fun syncStatus(): SyncStatusDto? = null
        }
        val views = mapOf("a" to view("a"), "b" to view("b"))
        val router = object : VaultRouter {
            override fun ids() = listOf("a", "b")
            override fun defaultId() = "a"
            override fun resolve(id: String?): VaultView? = if (id == null) views["a"] else views[id]
            override fun all() = views.values.toList()
        }
        val running = if (users == null) AppApiServer(vaults = router, eventBus = EventBus(), config = config).start(0)
        else AppApiServer(vaults = router, eventBus = EventBus(), config = config, users = users).start(0)
        try {
            runBlocking { Env(running.port, engines).body() }
        } finally {
            running.stop()
            indexes.values.forEach { it.close() }
            engines.values.forEach { it.close() }
        }
    }

    private suspend fun Env.seed(): String {
        val a = engines.getValue("a")
        assertTrue(a.write("n.md", "# N\nbody", null, ui) is WriteOutcome.Success)
        assertTrue(a.write("ref.md", "see [[n]]", null, ui) is WriteOutcome.Success)
        return a.read("n.md")!!.revision
    }

    @Test
    fun `local principal moves a note into another vault`() = run(AppApiServer.Config(), null) {
        val rev = seed()
        val r = send("POST", "/api/v1/file/move?vault=a", """{"from":"n.md","to":"in/n.md","expectedRevision":"$rev","toVault":"b"}""")
        assertEquals(200, r.statusCode(), r.body())
        val o = json(r.body())
        assertEquals("in/n.md", o["path"]!!.jsonPrimitive.content)
        assertEquals("b", o["toVault"]!!.jsonPrimitive.content)
        assertEquals(".trash/n.md", o["sourceTrashPath"]!!.jsonPrimitive.content)
        assertEquals(listOf("ref.md"), o["rewrittenBacklinks"]!!.jsonArray.map { it.jsonPrimitive.content })

        val read = send("GET", "/api/v1/file?vault=b&path=in/n.md")
        assertEquals(200, read.statusCode(), read.body())
        assertEquals("# N\nbody", json(read.body())["content"]!!.jsonPrimitive.content)
        assertEquals(404, send("GET", "/api/v1/file?vault=a&path=n.md").statusCode())
        assertEquals("see [[b:in/n]]", engines.getValue("a").read("ref.md")!!.text)
    }

    @Test
    fun `renaming a note linked from another vault does not approve agent text there`() = run(AppApiServer.Config(), null) {
        val a = engines.getValue("a")
        val b = engines.getValue("b")
        val bot = Author("bot", "bot@agents.svod.local")
        suspend fun put(e: SvodEngine, path: String, text: String, by: Author) =
            assertTrue(e.write(path, text, e.read(path)?.revision, by) is WriteOutcome.Success, path)
        suspend fun unapproved() = dev.svod.engine.memory.VaultLint.run(a, 180, requireApproved = "rules")
            .filter { it.kind == dev.svod.engine.memory.VaultLint.Kind.UNAPPROVED }.map { it.path to it.detail }

        put(b, "foo.md", "linked", ui)
        put(a, "rules/a.md", "---\ntype: policy\nstatus: provisional\n---\napproved text\n", bot)
        dev.svod.engine.memory.MemoryReview.apply(a, "rules/a.md", dev.svod.engine.memory.MemoryReview.Action.APPROVE, null, ui)
        assertEquals(emptyList(), unapproved())
        put(a, "rules/a.md", a.read("rules/a.md")!!.text.replace("approved text", "agent text, see [[b:foo#H|it]]"), bot)
        val flagged = listOf("rules/a.md" to "text changed after approval, not by a person")
        assertEquals(flagged, unapproved())

        // A person's rename in vault b: vault a's note is rewritten in that person's name, as a plain write.
        val renamed = send("POST", "/api/v1/file/move?vault=b", """{"from":"foo.md","to":"C# bar.md","expectedRevision":"${b.read("foo.md")!!.revision}"}""")
        assertEquals(200, renamed.statusCode(), renamed.body())
        assertTrue("agent text, see [[b:C# bar#H|it]]" in a.read("rules/a.md")!!.text, a.read("rules/a.md")!!.text)
        assertEquals("ui@svod.local", a.history("rules/a.md", 1).single().authorEmail)
        assertEquals(flagged, unapproved())
    }

    @Test
    fun `a binary attachment arrives byte for byte`() = run(AppApiServer.Config(), null) {
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x00, 0xFF.toByte(), 0x80.toByte())
        val a = engines.getValue("a")
        assertTrue(a.writeBytes("img.png", png, null, ui) is WriteOutcome.Success)
        val r = send("POST", "/api/v1/file/move?vault=a", """{"from":"img.png","to":"img.png","expectedRevision":"${a.blobId(png)}","toVault":"b"}""")
        assertEquals(200, r.statusCode(), r.body())
        assertTrue(png.contentEquals(engines.getValue("b").readBytes("img.png")!!))
        assertEquals(a.blobId(png), json(r.body())["revision"]!!.jsonPrimitive.content)
        assertNull(a.readBytes("img.png"))
    }

    @Test
    fun `stale revision is 409 and an existing target is 409, nothing moves`() = run(AppApiServer.Config(), null) {
        val rev = seed()
        val stale = send("POST", "/api/v1/file/move?vault=a", """{"from":"n.md","to":"n.md","expectedRevision":"0000000000000000000000000000000000000000","toVault":"b"}""")
        assertEquals(409, stale.statusCode(), stale.body())
        assertTrue(engines.getValue("b").write("n.md", "theirs", null, ui) is WriteOutcome.Success)
        val taken = send("POST", "/api/v1/file/move?vault=a", """{"from":"n.md","to":"n.md","expectedRevision":"$rev","toVault":"b"}""")
        assertEquals(409, taken.statusCode(), taken.body())
        assertEquals("# N\nbody", engines.getValue("a").read("n.md")!!.text)
        assertEquals("theirs", engines.getValue("b").read("n.md")!!.text)
    }

    @Test
    fun `without toVault the response keeps its old shape`() = run(AppApiServer.Config(), null) {
        val rev = seed()
        val r = send("POST", "/api/v1/file/move?vault=a", """{"from":"n.md","to":"m.md","expectedRevision":"$rev"}""")
        assertEquals(200, r.statusCode(), r.body())
        val o = json(r.body())
        assertFalse("toVault" in o, r.body())
        assertFalse("sourceTrashPath" in o, r.body())
    }

    @Test
    fun `target grants decide 404 and 403`() = run(
        AppApiServer.Config(localAdmin = false),
        UserRegistry(listOf(
            UserRegistry.UserSpec("k-only-a", "onlya", "Only A", "onlya@example.test", grants = mapOf("a" to VaultRole.EDITOR)),
            UserRegistry.UserSpec("k-read-b", "readb", "Read B", "readb@example.test", grants = mapOf("a" to VaultRole.EDITOR, "b" to VaultRole.READER)),
            UserRegistry.UserSpec("k-both", "both", "Both", "both@example.test", grants = mapOf("a" to VaultRole.EDITOR, "b" to VaultRole.EDITOR)),
        )),
    ) {
        val rev = seed()
        val body = """{"from":"n.md","to":"n.md","expectedRevision":"$rev","toVault":"b"}"""
        val hidden = send("POST", "/api/v1/file/move?vault=a", body, "k-only-a")
        assertEquals(404, hidden.statusCode(), hidden.body())
        val unknown = send("POST", "/api/v1/file/move?vault=a", body.replace("\"b\"", "\"zzz\""), "k-only-a")
        assertEquals(unknown.body(), hidden.body())
        val forbidden = send("POST", "/api/v1/file/move?vault=a", body, "k-read-b")
        assertEquals(403, forbidden.statusCode(), forbidden.body())
        assertNull(engines.getValue("b").read("n.md"))
        assertEquals("# N\nbody", engines.getValue("a").read("n.md")!!.text)

        val ok = send("POST", "/api/v1/file/move?vault=a", body, "k-both")
        assertEquals(200, ok.statusCode(), ok.body())
        assertEquals("Both", engines.getValue("b").history("n.md", 1).single().authorName)
    }
}
