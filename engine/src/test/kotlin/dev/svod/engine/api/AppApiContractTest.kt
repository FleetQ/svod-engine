package dev.svod.engine.api

import com.atlassian.oai.validator.OpenApiInteractionValidator
import com.atlassian.oai.validator.model.Request
import com.atlassian.oai.validator.model.SimpleResponse
import dev.svod.engine.core.Author
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.lifecycle.SvodNode
import io.swagger.v3.parser.OpenAPIV3Parser
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.eclipse.jgit.api.Git
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Contract test: every App API response is validated against contract/openapi.yaml, and the
 * spec's declared paths are all exercised. The contract is the source of truth — this fails
 * if the server drifts from it.
 */
class AppApiContractTest {

    private val specPath: Path = Paths.get(System.getProperty("user.dir")).parent.resolve("contract/openapi.yaml")
    private val validator: OpenApiInteractionValidator =
        OpenApiInteractionValidator.createForSpecificationUrl(specPath.toUri().toString()).build()

    private fun validate(template: String, method: Request.Method, status: Int, body: String) {
        val resp = SimpleResponse.Builder(status).withContentType("application/json").withBody(body).build()
        val report = validator.validateResponse(template, method, resp)
        assertTrue(!report.hasErrors(), "contract violation on $method $template ($status): ${report.messages}")
    }

    @Test
    fun `every GET endpoint response conforms to the contract`() = runBlocking {
        ApiFixture.create().use { fx ->
            // seed content so tree/search/graph/tags are non-trivial
            fx.engine.write("vault/a.md", "---\ntags: [demo]\ncontradicts: vault/b.md\n---\n# A\nhello [[b]] world", null, Author("ui", "ui@svod.local"))
            fx.engine.write("vault/b.md", "# B\nbody", null, Author("ui", "ui@svod.local"))
            fx.index.waitIdle()

            val ap = "/api/v1"
            validate("/health", Request.Method.GET, 200, fx.get("/health").body())
            validate("/ready", Request.Method.GET, 200, fx.get("/ready").body())
            validate("$ap/tree", Request.Method.GET, 200, fx.get("$ap/tree").body())
            validate("$ap/file", Request.Method.GET, 200, fx.get("$ap/file?path=${ApiFixture.enc("vault/a.md")}").body())
            validate("$ap/file/history", Request.Method.GET, 200, fx.get("$ap/file/history?path=${ApiFixture.enc("vault/a.md")}").body())
            validate("$ap/file/links", Request.Method.GET, 200, fx.get("$ap/file/links?path=${ApiFixture.enc("vault/a.md")}").body())
            val linksOfB = fx.get("$ap/file/links?path=${ApiFixture.enc("vault/b.md")}").body()
            validate("$ap/file/links", Request.Method.GET, 200, linksOfB)
            assertTrue("\"relatedFrom\":[{\"relation\":\"contradicts\",\"path\":\"vault/a.md\"}]" in linksOfB, linksOfB)
            validate("$ap/file/blame", Request.Method.GET, 200, fx.get("$ap/file/blame?path=${ApiFixture.enc("vault/a.md")}").body())
            validate("$ap/file/blame", Request.Method.GET, 404, fx.get("$ap/file/blame?path=${ApiFixture.enc("vault/missing.md")}").body())
            validate("$ap/changes", Request.Method.GET, 200, fx.get("$ap/changes?max=1").body())
            validate("$ap/changes", Request.Method.GET, 400, fx.get("$ap/changes?since=garbage").body())
            validate("$ap/search", Request.Method.GET, 200, fx.get("$ap/search?q=hello").body())
            // memory typing/lifecycle search params conform too
            validate("$ap/search", Request.Method.GET, 200, fx.get("$ap/search?type=policy&includeAll=true").body())
            validate("$ap/search", Request.Method.GET, 200, fx.get("$ap/search?q=hello&status=active").body())
            validate("$ap/graph", Request.Method.GET, 200, fx.get("$ap/graph").body())
            validate("$ap/tags", Request.Method.GET, 200, fx.get("$ap/tags").body())
            validate("$ap/settings", Request.Method.GET, 200, fx.get("$ap/settings").body())
            validate("$ap/index/status", Request.Method.GET, 200, fx.get("$ap/index/status").body())
            validate("$ap/metrics", Request.Method.GET, 200, fx.get("$ap/metrics").body())
            validate("$ap/conflicts", Request.Method.GET, 200, fx.get("$ap/conflicts").body())
        }
    }

    @Test
    fun `search reports lifecycle-withheld matches and conforms to the contract`() = runBlocking {
        ApiFixture.create().use { fx ->
            val ui = Author("ui", "ui@svod.local")
            fx.engine.write("memory/fact/live.md", "---\ntype: fact\nstatus: active\n---\nwithheldneedle current", null, ui)
            fx.engine.write("memory/fact/gone.md", "---\ntype: fact\nstatus: revoked\n---\nwithheldneedle revoked", null, ui)
            fx.index.waitIdle()
            val ap = "/api/v1"

            val hidden = fx.get("$ap/search?q=withheldneedle")
            assertEquals(200, hidden.statusCode(), hidden.body())
            validate("$ap/search", Request.Method.GET, 200, hidden.body())
            assertTrue(Regex("\"withheld\":\\{\"revoked\":1}").containsMatchIn(hidden.body().replace(" ", "")), hidden.body())

            val clean = fx.get("$ap/search?q=current")
            assertEquals(200, clean.statusCode(), clean.body())
            validate("$ap/search", Request.Method.GET, 200, clean.body())
            assertTrue("\"withheld\"" !in clean.body(), clean.body())
        }
    }

    @Test
    fun `write, conflict, move and delete responses conform to the contract`() = runBlocking {
        ApiFixture.create().use { fx ->
            val ap = "/api/v1"
            // create
            val created = fx.put("$ap/file?path=${ApiFixture.enc("n/x.md")}", """{"content":"# X\nbody"}""")
            assertEquals(200, created.statusCode())
            validate("$ap/file", Request.Method.PUT, 200, created.body())

            // conflict (stale expectedRevision = null on an existing file) → 409
            val conflict = fx.put("$ap/file?path=${ApiFixture.enc("n/x.md")}", """{"content":"# X2"}""")
            assertEquals(409, conflict.statusCode())
            validate("$ap/file", Request.Method.PUT, 409, conflict.body())

            // move (link-aware) → MoveResult
            val rev = Regex("\"revision\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            val moved = fx.post("$ap/file/move", """{"from":"n/x.md","to":"n/y.md","expectedRevision":"$rev"}""")
            assertEquals(200, moved.statusCode())
            validate("$ap/file/move", Request.Method.POST, 200, moved.body())

            // delete
            val yRev = Regex("\"revision\":\"([^\"]+)\"").find(fx.get("$ap/file?path=${ApiFixture.enc("n/y.md")}").body())!!.groupValues[1]
            val deleted = fx.delete("$ap/file?path=${ApiFixture.enc("n/y.md")}&expectedRevision=$yRev")
            assertEquals(200, deleted.statusCode())
            validate("$ap/file", Request.Method.DELETE, 200, deleted.body())
        }
    }

    /**
     * 0.36.0: a conflict can be settled without writing content. `acceptIncoming` on a quarantined
     * file needs an explicit acknowledgeSecrets and lands in the audit trail; `keepMine` just clears.
     */
    @Test
    fun `quarantined conflicts can be accepted with acknowledgement or kept, and the override is audited`(): Unit = runBlocking {
        ApiFixture(scanSecrets = true).use { fx ->
            val ap = "/api/v1"
            val key = "-----BEGIN " + "PRIVATE KEY-----\nMIIabc\n-----END " + "PRIVATE KEY-----"
            fx.conflicts.record("leak.md", base = null, ours = null, theirs = key, reasons = listOf("incoming file quarantined"),
                theirsBlob = "0".repeat(40), quarantined = true)
            fx.conflicts.record("other.md", base = null, ours = "mine", theirs = "theirs", reasons = listOf("body"), theirsBlob = "1".repeat(40))

            val listed = fx.get("$ap/conflicts")
            validate("$ap/conflicts", Request.Method.GET, 200, listed.body())
            assertTrue("\"quarantined\":true" in listed.body(), listed.body())

            val refused = fx.post("$ap/conflicts/resolve", """{"path":"leak.md","resolution":"acceptIncoming"}""")
            assertEquals(422, refused.statusCode(), refused.body())
            assertTrue("secrets_detected" in refused.body() && "private-key" in refused.body(), refused.body())
            assertEquals(2, fx.conflicts.all().size, "nothing cleared without the acknowledgement")

            val accepted = fx.post("$ap/conflicts/resolve", """{"path":"leak.md","resolution":"acceptIncoming","acknowledgeSecrets":true}""")
            assertEquals(200, accepted.statusCode(), accepted.body())
            validate("$ap/conflicts/resolve", Request.Method.POST, 200, accepted.body())
            assertTrue("\"remainingConflicts\":1" in accepted.body(), accepted.body())
            assertEquals(dev.svod.engine.sync.ConflictStore.Choice.incoming, fx.conflicts.resolution("leak.md", "0".repeat(40)))
            val audit = fx.audit.entries().single { it.outcome == "secret-override" }
            assertEquals("leak.md", audit.path)
            assertTrue(audit.detail!!.contains("private-key"), audit.detail)

            val kept = fx.post("$ap/conflicts/resolve", """{"path":"other.md","resolution":"keepMine"}""")
            assertEquals(200, kept.statusCode(), kept.body())
            validate("$ap/conflicts/resolve", Request.Method.POST, 200, kept.body())
            assertTrue(fx.conflicts.isEmpty())
            assertEquals(dev.svod.engine.sync.ConflictStore.Choice.ours, fx.conflicts.resolution("other.md", "1".repeat(40)))

            assertEquals(404, fx.post("$ap/conflicts/resolve", """{"path":"gone.md","resolution":"keepMine"}""").statusCode())
            assertEquals(400, fx.post("$ap/conflicts/resolve", """{"path":"x.md","resolution":"whatever"}""").statusCode())
        }
    }

    @Test
    fun `conflicts expose 3-way merge data and resolve commits then clears`() = runBlocking {
        ApiFixture.create().use { fx ->
            val ap = "/api/v1"
            val author = Author("ui", "ui@svod.local")
            fx.engine.write("vault/c.md", "ours body", null, author)
            fx.conflicts.record("vault/c.md", base = "base body", ours = "ours body", theirs = "theirs body", reasons = listOf("body"))

            // GET surfaces base/ours/theirs (what a 3-way merge UI needs) and conforms to the contract.
            val listed = fx.get("$ap/conflicts")
            assertEquals(200, listed.statusCode())
            validate("$ap/conflicts", Request.Method.GET, 200, listed.body())
            assertTrue(listed.body().contains("base body") && listed.body().contains("theirs body"),
                "3-way data must be exposed: ${listed.body()}")

            // Resolve: the merged content is committed through the writer and the conflict clears.
            val resolved = fx.post("$ap/conflicts/resolve", """{"path":"vault/c.md","content":"merged body"}""")
            assertEquals(200, resolved.statusCode())
            validate("$ap/conflicts/resolve", Request.Method.POST, 200, resolved.body())

            assertTrue(fx.conflicts.isEmpty(), "conflict cleared after resolve")
            assertTrue(fx.get("$ap/conflicts").body().contains("\"conflicts\":[]"))
            val content = Regex("\"content\":\"([^\"]*)\"").find(fx.get("$ap/file?path=${ApiFixture.enc("vault/c.md")}").body())!!.groupValues[1]
            assertEquals("merged body", content)
        }
    }

    @Test
    fun `import endpoint imports an obsidian vault and conforms to the contract`() = runBlocking {
        ApiFixture.create().use { fx ->
            val ap = "/api/v1"
            val src = Files.createTempDirectory("obs-src-")
            Files.writeString(src.resolve("hello.md"), "# Hello\n[[world]]\n")
            Files.write(src.resolve("pic.bin"), byteArrayOf(1, 2, 3))

            val resp = fx.post("$ap/import", """{"source":"${src.toString().replace("\\", "\\\\")}"}""")
            assertEquals(200, resp.statusCode())
            validate("$ap/import", Request.Method.POST, 200, resp.body())
            assertTrue(resp.body().contains("hello.md") && resp.body().contains("pic.bin"), resp.body())

            // a bad source is a 400 that also conforms
            val bad = fx.post("$ap/import", """{"source":"/nonexistent/path/xyz"}""")
            assertEquals(400, bad.statusCode())
            validate("$ap/import", Request.Method.POST, 400, bad.body())
        }
    }

    @Test
    fun `import endpoint imports a mem0 export and conforms to the contract`() = runBlocking {
        ApiFixture.create().use { fx ->
            val ap = "/api/v1"
            val dir = Files.createTempDirectory("mem0-src-")
            val file = dir.resolve("export.json")
            Files.writeString(file, """{"results":[{"id":"m-1","memory":"Likes tea","categories":["drinks"]}]}""")
            fun esc(p: Path) = p.toString().replace("\\", "\\\\")

            val resp = fx.post("$ap/import", """{"source":"${esc(file)}","format":"mem0"}""")
            assertEquals(200, resp.statusCode(), resp.body())
            validate("$ap/import", Request.Method.POST, 200, resp.body())
            assertTrue(resp.body().contains("mem0/m-1.md"), resp.body())

            // mem0 with a directory, an invalid export, and an unknown format are 400s that conform
            val notFile = fx.post("$ap/import", """{"source":"${esc(dir)}","format":"mem0"}""")
            assertEquals(400, notFile.statusCode())
            validate("$ap/import", Request.Method.POST, 400, notFile.body())

            val junk = dir.resolve("junk.json")
            Files.writeString(junk, """{"items":[]}""")
            val invalid = fx.post("$ap/import", """{"source":"${esc(junk)}","format":"mem0"}""")
            assertEquals(400, invalid.statusCode())
            validate("$ap/import", Request.Method.POST, 400, invalid.body())

            val unknown = fx.post("$ap/import", """{"source":"${esc(dir)}","format":"evernote"}""")
            assertEquals(400, unknown.statusCode())
            validate("$ap/import", Request.Method.POST, 400, unknown.body())
        }
    }

    @Test
    fun `import endpoint imports a notion export and conforms to the contract`() = runBlocking {
        ApiFixture.create().use { fx ->
            val ap = "/api/v1"
            val dir = Files.createTempDirectory("notion-src-")
            Files.writeString(dir.resolve("Team Wiki 0123456789abcdef0123456789abcdef.md"), "# Team Wiki\n")
            fun esc(p: Path) = p.toString().replace("\\", "\\\\")

            val resp = fx.post("$ap/import", """{"source":"${esc(dir)}","format":"notion"}""")
            assertEquals(200, resp.statusCode(), resp.body())
            validate("$ap/import", Request.Method.POST, 200, resp.body())
            assertTrue(resp.body().contains("notion/Team Wiki.md"), resp.body())

            // notion needs a directory: a file source is a 400 that conforms
            val file = dir.resolve("Team Wiki 0123456789abcdef0123456789abcdef.md")
            val notDir = fx.post("$ap/import", """{"source":"${esc(file)}","format":"notion"}""")
            assertEquals(400, notDir.statusCode())
            validate("$ap/import", Request.Method.POST, 400, notDir.body())
        }
    }

    @Test
    fun `ops endpoints (sync config, backup, reindex) conform to the contract`() = runBlocking {
        ApiFixture.create().use { fx ->
            val ap = "/api/v1"
            fx.engine.write("vault/a.md", "# A\nbody", null, Author("ui", "ui@svod.local"))
            fx.index.waitIdle()

            // sync/config: a standalone fixture (no peers, no backup) still conforms.
            val cfg = fx.get("$ap/sync/config")
            assertEquals(200, cfg.statusCode())
            validate("$ap/sync/config", Request.Method.GET, 200, cfg.body())
            assertTrue("\"syncBranch\":null" in cfg.body().replace(" ", ""), "syncBranch is present even when unset: ${cfg.body()}")

            // sync/now: no peers ⇒ 200 SyncAck with ok=false (a no-op, not an error).
            val syncNow = fx.post("$ap/sync/now", "")
            assertEquals(200, syncNow.statusCode())
            validate("$ap/sync/now", Request.Method.POST, 200, syncNow.body())
            assertTrue(syncNow.body().contains("\"ok\":false"), syncNow.body())
            // async opt-in on a vault without two-way sync: still the SyncAck no-op, not a 202.
            val syncNowAsync = fx.post("$ap/sync/now?wait=false", "")
            assertEquals(200, syncNowAsync.statusCode())
            validate("$ap/sync/now", Request.Method.POST, 200, syncNowAsync.body())
            // sync/status (0.35.0): an unsynced vault answers synced=false, idle.
            val status = fx.get("$ap/sync/status")
            assertEquals(200, status.statusCode())
            validate("$ap/sync/status", Request.Method.GET, 200, status.body())
            assertTrue(status.body().contains("\"synced\":false") && status.body().contains("\"running\":false"), status.body())

            // backup/now: no backup remote configured ⇒ 409 Error (not a 200, not a 500).
            val backup = fx.post("$ap/backup/now", "")
            assertEquals(409, backup.statusCode())
            validate("$ap/backup/now", Request.Method.POST, 409, backup.body())

            // settings/backup: a credential-free remote is accepted; returns the SyncConfig.
            val setOk = fx.put("$ap/settings/backup", """{"remote":"https://git.example.com/backup.git","enabled":true}""")
            assertEquals(200, setOk.statusCode())
            validate("$ap/settings/backup", Request.Method.PUT, 200, setOk.body())

            // settings/backup: an inline-credential remote is rejected (422, conforms).
            val setBad = fx.put("$ap/settings/backup", """{"remote":"https://user:secret@git.example.com/backup.git","enabled":true}""")
            assertEquals(422, setBad.statusCode())
            validate("$ap/settings/backup", Request.Method.PUT, 422, setBad.body())

            // settings/backup: syncBranch is stored and echoed; an unsafe name is a 422 (conforms).
            val setBranch = fx.put("$ap/settings/backup", """{"remote":"https://git.example.com/backup.git","enabled":true,"syncEnabled":true,"syncBranch":"main"}""")
            assertEquals(200, setBranch.statusCode())
            validate("$ap/settings/backup", Request.Method.PUT, 200, setBranch.body())
            for (bad in listOf("a..b", "-x", "a b", "HEAD", "")) {
                val r = fx.put("$ap/settings/backup", """{"remote":"https://git.example.com/backup.git","enabled":true,"syncBranch":"$bad"}""")
                assertEquals(422, r.statusCode(), "syncBranch '$bad'")
                validate("$ap/settings/backup", Request.Method.PUT, 422, r.body())
            }

            // maintenance/reindex: full HEAD reconcile ack (conforms).
            val reindex = fx.post("$ap/maintenance/reindex", "")
            assertEquals(200, reindex.statusCode())
            validate("$ap/maintenance/reindex", Request.Method.POST, 200, reindex.body())
        }
    }

    @Test
    fun `external sources endpoints register, sync and remove, conforming to the contract`() = runBlocking {
        ApiFixture.create().use { fx ->
            val ap = "/api/v1"
            // an external project dir outside the vault
            val ext = Files.createTempDirectory("ext-proj-")
            Files.writeString(ext.resolve("note.md"), "# Note\nfrom another project\n")
            val extJson = ext.toString().replace("\\", "\\\\")

            // list: empty, conforms
            val empty = fx.get("$ap/sources")
            assertEquals(200, empty.statusCode())
            validate("$ap/sources", Request.Method.GET, 200, empty.body())

            // register
            val reg = fx.post("$ap/sources", """{"path":"$extJson","into":"projects/demo"}""")
            assertEquals(200, reg.statusCode())
            validate("$ap/sources", Request.Method.POST, 200, reg.body())
            val id = Regex("\"id\":\"([^\"]+)\"").find(reg.body())!!.groupValues[1]

            // a relative path is rejected (422, conforms)
            val badReg = fx.post("$ap/sources", """{"path":"relative/path"}""")
            assertEquals(422, badReg.statusCode())
            validate("$ap/sources", Request.Method.POST, 422, badReg.body())

            // sync the one source → note.md created under the prefix
            val synced = fx.post("$ap/sources/$id/sync", "")
            assertEquals(200, synced.statusCode())
            validate("$ap/sources/{id}/sync", Request.Method.POST, 200, synced.body())
            assertTrue(synced.body().contains("projects/demo/note.md"), synced.body())

            // sync-all conforms too
            val syncAll = fx.post("$ap/sources/sync", "")
            assertEquals(200, syncAll.statusCode())
            validate("$ap/sources/sync", Request.Method.POST, 200, syncAll.body())

            // resolve conforms (keepVault on a clean path is a harmless re-baseline)
            val resolved = fx.post("$ap/sources/$id/resolve", """{"path":"projects/demo/note.md","strategy":"keepVault"}""")
            assertEquals(200, resolved.statusCode())
            validate("$ap/sources/{id}/resolve", Request.Method.POST, 200, resolved.body())
            val badStrategy = fx.post("$ap/sources/$id/resolve", """{"path":"projects/demo/note.md","strategy":"merge"}""")
            assertEquals(400, badStrategy.statusCode())

            // PATCH toggles a setting and conforms; the response carries autoSync + watching.
            val patched = fx.patch("$ap/sources/$id", """{"autoSync":true}""")
            assertEquals(200, patched.statusCode())
            validate("$ap/sources/{id}", Request.Method.PATCH, 200, patched.body())
            assertTrue(patched.body().contains("\"autoSync\":true"), patched.body())

            // remove → 204
            val removed = fx.delete("$ap/sources/$id")
            assertEquals(204, removed.statusCode())
        }
    }

    @Test
    fun `embedder + index control endpoints conform to the contract`() = runBlocking {
        ApiFixture.create().use { fx ->
            val ap = "/api/v1"
            // index control: pause / resume / reembed all return the IndexStatus shape.
            for (op in listOf("pause", "resume", "reembed")) {
                val r = fx.post("$ap/index/$op", "")
                assertEquals(200, r.statusCode(), op)
                validate("$ap/index/$op", Request.Method.POST, 200, r.body())
            }
            // index/status now carries keywordReady + embedding (extended schema).
            val status = fx.get("$ap/index/status")
            assertTrue(status.body().contains("keywordReady") && status.body().contains("embedding"), status.body())

            // No embedder control wired in this fixture ⇒ 501, conforming to the Error schema.
            val put = fx.put("$ap/embedder", """{"provider":"none"}""")
            assertEquals(501, put.statusCode())
            validate("$ap/embedder", Request.Method.PUT, 501, put.body())
            val test = fx.post("$ap/embedder/test", """{"provider":"none"}""")
            assertEquals(501, test.statusCode())
            validate("$ap/embedder/test", Request.Method.POST, 501, test.body())

            // No embedder control wired ⇒ 501; and the 200 EmbedderModels shape conforms to the schema.
            val models = fx.post("$ap/embedder/models", """{"provider":"none"}""")
            assertEquals(501, models.statusCode())
            validate("$ap/embedder/models", Request.Method.POST, 501, models.body())
            validate(
                "$ap/embedder/models", Request.Method.POST, 200,
                """{"provider":"local-ollama","models":[{"id":"bge-m3","dimension":1024},{"id":"nomic-embed-text"}]}""",
            )
        }
    }

    @Test
    fun `memory review, rule book and dashboard responses conform to the contract`() = runBlocking {
        ApiFixture.create().use { fx ->
            val ui = Author("ui", "ui@svod.local")
            fx.engine.write("memory/fact/p.md", "---\ntype: fact\nstatus: provisional\nconfidence: 0.7\ncreated: 2026-09-01T00:00:00Z\n---\nA fact.", null, ui)
            fx.engine.write("memory/fact/sup.md", "---\ntype: fact\nstatus: revoked\nsuperseded_by: memory/fact/p.md\n---\nOld.", null, ui)
            fx.engine.write("memory/policy/a.md", "---\ntype: policy\nstatus: active\nsubject: tests\n---\nWrite tests first.", null, ui)
            fx.index.waitIdle()
            val ap = "/api/v1/memory"

            validate("$ap/review", Request.Method.GET, 200, fx.get("$ap/review").body())
            fx.engine.write("memory/fact/cause.md", "---\ntype: fact\nstatus: provisional\nreview_cause: 'review-required,personal-data:email'\n---\nHeld.", null, ui)
            fx.index.waitIdle()
            val caused = fx.get("$ap/review").body()
            assertTrue("\"reviewCauses\":[\"review-required\",\"personal-data:email\"]" in caused, caused)
            validate("$ap/review", Request.Method.GET, 200, caused)
            assertTrue("reviewCauses:" in Files.readString(specPath), "the contract declares the field")
            validate("$ap/rulebook", Request.Method.GET, 200, fx.get("$ap/rulebook?types=policy,preference&limit=5").body())
            validate("$ap/dashboard", Request.Method.GET, 200, fx.get("$ap/dashboard").body())
            fx.engine.write("memory/policy/b.md", "---\ntype: policy\nstatus: active\n---\nWrite the tests first.", null, ui)
            fx.index.waitIdle()
            val clusters = fx.get("$ap/clusters")
            assertTrue("memory/policy/b.md" in clusters.body(), clusters.body())
            validate("$ap/clusters", Request.Method.GET, 200, clusters.body())
            val badClusters = fx.get("$ap/clusters?minSimilarity=2")
            assertEquals(400, badClusters.statusCode())
            validate("$ap/clusters", Request.Method.GET, 400, badClusters.body())

            val approved = fx.post("$ap/review", """{"path":"memory/fact/p.md","action":"approve"}""")
            assertEquals(200, approved.statusCode(), approved.body())
            validate("$ap/review", Request.Method.POST, 200, approved.body())
            val stale = fx.post("$ap/review", """{"path":"memory/fact/p.md","action":"reopen","expectedRevision":"0000000"}""")
            assertEquals(409, stale.statusCode(), stale.body())
            validate("$ap/review", Request.Method.POST, 409, stale.body())
            val superseded = fx.post("$ap/review", """{"path":"memory/fact/sup.md","action":"approve"}""")
            assertEquals(409, superseded.statusCode(), superseded.body())
            validate("$ap/review", Request.Method.POST, 409, superseded.body())
            val bad = fx.post("$ap/review", """{"path":"memory/fact/p.md","action":"maybe"}""")
            assertEquals(400, bad.statusCode())
            validate("$ap/review", Request.Method.POST, 400, bad.body())
            val missing = fx.post("$ap/review", """{"path":"memory/fact/none.md","action":"approve"}""")
            assertEquals(404, missing.statusCode())
            validate("$ap/review", Request.Method.POST, 404, missing.body())

            fx.index.waitIdle()
            val decided = fx.get("$ap/review/decided")
            assertEquals(200, decided.statusCode(), decided.body())
            assertTrue("memory/fact/p.md" in decided.body(), decided.body())
            validate("$ap/review/decided", Request.Method.GET, 200, decided.body())
        }
    }

    @Test
    fun `an own-agent approval refusal conforms to the contract`() = runBlocking {
        ApiFixture(apiConfig = AppApiServer.Config(memorySeparateReviewer = true)).use { fx ->
            val path = "memory/fact/own.md"
            // The keyless local UI is the reviewer here; its author is the configured uiAuthor.
            fx.engine.write(path, "---\ntype: fact\nstatus: provisional\n---\nA fact.", null, Author("ui", "ui@svod.local", agent = "bot"))
            val refused = fx.post("/api/v1/memory/review", """{"path":"$path","action":"approve"}""")
            assertEquals(403, refused.statusCode(), refused.body())
            assertTrue("own_agent_proposal" in refused.body(), refused.body())
            validate("/api/v1/memory/review", Request.Method.POST, 403, refused.body())
            assertTrue("own_agent_proposal" in Files.readString(specPath), "the contract names the error code")
        }
    }

    @Test
    fun `folder approvers in the queue and the not-approver refusal conform to the contract`() = runBlocking {
        val users = listOf(SvodConfig.UserSettings("ivan", "Ivan", keyRef = "env:K", grants = listOf(SvodConfig.VaultGrant("default", "EDITOR"))))
        ApiFixture(apiConfig = AppApiServer.Config(memoryApprovers = mapOf("memory" to users.map { it.userId }))).use { fx ->
            val path = "memory/fact/barred.md"
            fx.engine.write(path, "---\ntype: fact\nstatus: provisional\n---\nA fact.", null, Author("ui", "ui@svod.local"))
            fx.index.waitIdle()
            val queue = fx.get("/api/v1/memory/review")
            assertTrue("\"approvers\":[\"ivan\"]" in queue.body() && "\"canReview\":true" in queue.body(), queue.body())
            validate("/api/v1/memory/review", Request.Method.GET, 200, queue.body())
        }
        // The fixture's caller is the keyless admin; a refusal needs a person with a key.
        val vault = Files.createTempDirectory("svod-contract-approvers-")
        val keyFile = Files.createTempFile("svod-contract-key-", ".key").also { Files.writeString(it, "k-maria") }
        val node = SvodNode.start(SvodConfig(
            vaultPath = vault.toString(), appApiPort = 0, mcpPort = 0,
            embedder = SvodConfig.EmbedderSettings(provider = "none"),
            reranker = SvodConfig.RerankerSettings(provider = "none"),
            users = users + SvodConfig.UserSettings("maria", "Maria", keyRef = "file:$keyFile", grants = listOf(SvodConfig.VaultGrant("default", "EDITOR"))),
            memory = SvodConfig.MemorySettings(approvers = mapOf("memory" to listOf("ivan"))),
        ))
        try {
            val path = "memory/fact/barred.md"
            node.engine.write(path, "---\ntype: fact\nstatus: provisional\n---\nA fact.", null, Author("ui", "ui@svod.local"))
            val refused = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${node.appApiPort}/api/v1/memory/review"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer k-maria")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"path":"$path","action":"approve"}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(403, refused.statusCode(), refused.body())
            assertTrue("not_approver" in refused.body(), refused.body())
            validate("/api/v1/memory/review", Request.Method.POST, 403, refused.body())
            val spec = Files.readString(specPath)
            assertTrue("not_approver" in spec, "the contract names the error code")
            // v1.40.0 shipped contract 0.47.0 without this feature, so a contract version cannot say when it was added.
            for (field in listOf("approvers", "canReview")) {
                val line = spec.lines().single { it.trim().startsWith("$field: {") }
                assertTrue("Added after engine v1.40.0" in line, line)
            }
            assertTrue("`error: not_approver` (added after engine v1.40.0)" in spec, "the 403 says when it was added")
        } finally {
            node.close()
            vault.toFile().deleteRecursively()
            Files.deleteIfExists(keyFile)
        }
    }

    @Test
    fun `defer replies and a deferred queue row conform to the contract`() = runBlocking {
        ApiFixture.create().use { fx ->
            val ui = Author("ui", "ui@svod.local")
            fx.engine.write("memory/fact/p.md", "---\ntype: fact\nstatus: provisional\n---\nA fact.", null, ui)
            fx.engine.write("memory/fact/on.md", "---\ntype: fact\nstatus: active\n---\nActive.", null, ui)
            val until = java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(7).toString()
            val rp = "/api/v1/memory/review"

            val deferred = fx.post(rp, """{"path":"memory/fact/p.md","action":"defer","until":"$until"}""")
            assertEquals(200, deferred.statusCode(), deferred.body())
            validate(rp, Request.Method.POST, 200, deferred.body())
            fx.index.waitIdle()
            val queue = fx.get(rp)
            assertTrue("\"deferredUntil\":\"$until\"" in queue.body(), queue.body())
            validate(rp, Request.Method.GET, 200, queue.body())
            val refused = fx.post(rp, """{"path":"memory/fact/on.md","action":"defer","until":"$until"}""")
            assertEquals(409, refused.statusCode(), refused.body())
            assertTrue("not_waiting" in refused.body(), refused.body())
            validate(rp, Request.Method.POST, 409, refused.body())

            val spec = Files.readString(specPath).replace("\r\n", "\n")
            assertTrue("enum: [approve, decline, reopen, defer]" in spec)
            assertTrue("not_waiting" in spec, "the contract names the error code")
            for ((schema, field) in listOf("MemoryReviewAction" to "until", "MemoryReviewItem" to "deferredUntil")) {
                val line = spec.substringAfter("\n    $schema:\n").lines().first { it.trim().startsWith("$field: {") }
                assertTrue("Added after engine v1.41.0" in line, line)
                assertTrue("format: date" in line, line)
            }
        }
    }

    /**
     * 0.35.0: POST /sync/now answers 202 + SyncRunStatus at once when the client opts in
     * (`?wait=false` or `Prefer: respond-async`), GET /sync/status follows the cycle, and without the
     * opt-in the old synchronous SyncAck answer is unchanged (older macOS apps).
     */
    @Test
    fun `sync now async mode and sync status conform to the contract on a synced vault`() = runBlocking {
        val bare = Files.createTempDirectory("svod-contract-bare-").also { Git.init().setBare(true).setDirectory(it.toFile()).call().close() }
        val dir = Files.createTempDirectory("svod-contract-synced-")
        val node = SvodNode.start(SvodConfig(
            vaults = listOf(SvodConfig.VaultSettings("v", dir.toString(),
                backup = SvodConfig.BackupSettings(bare.toString(), enabled = true, syncEnabled = true))),
            appApiPort = 0, mcpPort = 0,
            embedder = SvodConfig.EmbedderSettings(provider = "none"),
            reranker = SvodConfig.RerankerSettings(provider = "none"),
        ))
        val http = HttpClient.newHttpClient()
        fun send(method: String, path: String, prefer: String? = null): HttpResponse<String> {
            val b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${node.appApiPort}$path"))
                .method(method, if (method == "POST") HttpRequest.BodyPublishers.ofString("") else HttpRequest.BodyPublishers.noBody())
            prefer?.let { b.header("Prefer", it) }
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString())
        }
        suspend fun awaitIdle(): String {
            var body = ""
            withTimeout(30_000) { while (true) { body = send("GET", "/api/v1/sync/status").body(); if (body.contains("\"running\":false")) break; delay(50) } }
            return body
        }
        try {
            val ap = "/api/v1"
            val accepted = send("POST", "$ap/sync/now?wait=false")
            assertEquals(202, accepted.statusCode(), accepted.body())
            validate("$ap/sync/now", Request.Method.POST, 202, accepted.body())
            assertTrue(accepted.body().contains("\"synced\":true"), accepted.body())

            val idle = awaitIdle()
            validate("$ap/sync/status", Request.Method.GET, 200, idle)
            assertTrue(idle.contains("\"syncStatus\":\"inSync\""), idle)

            val preferred = send("POST", "$ap/sync/now", prefer = "respond-async")
            assertEquals(202, preferred.statusCode(), preferred.body())
            validate("$ap/sync/now", Request.Method.POST, 202, preferred.body())
            awaitIdle()

            // No opt-in: the old synchronous answer, unchanged.
            val waited = send("POST", "$ap/sync/now")
            assertEquals(200, waited.statusCode(), waited.body())
            validate("$ap/sync/now", Request.Method.POST, 200, waited.body())
            assertTrue(waited.body().contains("\"ok\":true"), waited.body())
        } finally {
            node.shutdown()
        }
    }

    @Test
    fun `revert responses conform to the contract`() = runBlocking {
        ApiFixture.create().use { fx ->
            val ap = "/api/v1"
            val p = ApiFixture.enc("r/x.md")
            val v1 = fx.put("$ap/file?path=$p", """{"content":"# one"}""")
            val rev1 = Regex("\"revision\":\"([^\"]+)\"").find(v1.body())!!.groupValues[1]
            val v2 = fx.put("$ap/file?path=$p", """{"content":"# two","expectedRevision":"$rev1"}""")
            val rev2 = Regex("\"revision\":\"([^\"]+)\"").find(v2.body())!!.groupValues[1]
            val commit1 = fx.engine.history("r/x.md").last().commit
            val stale = fx.post("$ap/file/revert", """{"path":"r/x.md","revision":"$commit1","expectedRevision":"$rev1"}""")
            assertEquals(409, stale.statusCode())
            validate("$ap/file/revert", Request.Method.POST, 409, stale.body())
            val ok = fx.post("$ap/file/revert", """{"path":"r/x.md","revision":"$commit1","expectedRevision":"$rev2"}""")
            assertEquals(200, ok.statusCode(), ok.body())
            validate("$ap/file/revert", Request.Method.POST, 200, ok.body())
        }
    }

    @Test
    fun `audit recalls and recalled entries conform to the contract`() = runBlocking {
        ApiFixture.create().use { fx ->
            val ap = "/api/v1/audit"
            val empty = fx.get("$ap/recalls?path=a.md")
            assertEquals(200, empty.statusCode(), empty.body())
            validate("$ap/recalls", Request.Method.GET, 200, empty.body())
            fx.audit.record("scribe", "context_pack", "recalled", paths = listOf("a.md"))
            val one = fx.get("$ap/recalls?path=a.md")
            assertTrue("\"agentId\":\"scribe\"" in one.body(), one.body())
            validate("$ap/recalls", Request.Method.GET, 200, one.body())
            validate(ap, Request.Method.GET, 200, fx.get(ap).body())
            val bad = fx.get("$ap/recalls")
            assertEquals(400, bad.statusCode(), bad.body())
            validate("$ap/recalls", Request.Method.GET, 400, bad.body())
        }
    }

    @Test
    fun `every path declared in the contract is implemented`() {
        val openApi = OpenAPIV3Parser().read(specPath.toString())
        val declared = openApi.paths.keys.toSet()
        val implemented = setOf(
            "/health", "/ready", "/api/v1/tree", "/api/v1/trash", "/api/v1/file", "/api/v1/file/move", "/api/v1/file/restore", "/api/v1/file/revert",
            "/api/v1/file/history", "/api/v1/file/diff", "/api/v1/file/revision", "/api/v1/file/links",
            "/api/v1/file/blame",
            "/api/v1/changes",
            "/api/v1/search", "/api/v1/graph",
            "/api/v1/graph/communities", "/api/v1/graph/community", "/api/v1/graph/status", "/api/v1/graph/rebuild",
            "/api/v1/tags", "/api/v1/settings", "/api/v1/index/status",
            "/api/v1/vaults", "/api/v1/vaults/{id}", "/api/v1/agents", "/api/v1/agents/{id}",
            "/api/v1/users", "/api/v1/users/{id}", "/api/v1/users/{id}/key", "/api/v1/me", "/api/v1/secrets", "/api/v1/stats",
            "/api/v1/audit", "/api/v1/audit/recalls",
            "/api/v1/lint",
            "/api/v1/update/check", "/api/v1/update/apply",
            "/api/v1/metrics", "/api/v1/conflicts", "/api/v1/conflicts/resolve",
            "/api/v1/import", "/api/v1/events",
            "/api/v1/sync/config", "/api/v1/sync/now", "/api/v1/sync/status", "/api/v1/backup/now",
            "/api/v1/settings/backup", "/api/v1/maintenance/reindex",
            "/api/v1/sources", "/api/v1/sources/{id}", "/api/v1/sources/{id}/sync", "/api/v1/sources/{id}/resolve", "/api/v1/sources/sync",
            "/api/v1/embedder", "/api/v1/embedder/test", "/api/v1/embedder/models",
            "/api/v1/index/reembed", "/api/v1/index/pause", "/api/v1/index/resume",
            "/api/v1/memory/capture", "/api/v1/memory/sessions", "/api/v1/memory/sessions/mark-distilled",
            "/api/v1/memory/proposals", "/api/v1/memory/proposals/{id}", "/api/v1/memory/dashboard",
            "/api/v1/memory/review", "/api/v1/memory/review/decided", "/api/v1/memory/rulebook", "/api/v1/memory/clusters",
        )
        assertEquals(declared, implemented, "contract paths and implemented routes must match exactly")
        assertTrue(Files.exists(specPath), "contract file present")
    }
}
