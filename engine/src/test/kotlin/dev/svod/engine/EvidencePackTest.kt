package dev.svod.engine

import dev.svod.engine.core.Author
import dev.svod.engine.core.GitCli
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.VaultLockedException
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.lifecycle.Doctor
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.mcp.AuditLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EvidencePackTest {

    private val marker = "UNIQUE-MARKER-" + "zq81xk"
    private val fakeKey = "gh" + "p_" + ('a'..'z').joinToString("") + "0123456789"
    private val now = 1_800_000_000L

    private fun env(dir: Path) = Doctor.Env(
        env = emptyMap(),
        portFree = { _, _ -> true },
        discoveryFile = dir.resolve("discovery.json"),
        modelCacheDir = dir.resolve("models"),
    )

    private fun configFor(root: Path, vault: Path): Path {
        val cfg = SvodConfig(
            vaults = listOf(SvodConfig.VaultSettings(id = "main", path = vault.toString())),
            agents = listOf(SvodConfig.AgentSettings(token = "t", agentId = "bot", role = "WRITE")),
        )
        val p = root.resolve("config.json")
        Files.writeString(p, SvodConfig.toJson(cfg))
        return p
    }

    private fun seed(vault: Path, extra: Map<String, String> = emptyMap()) {
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking {
                val bot = Author("bot", "bot@agents.svod.local")
                val me = Author("me", "me@example.com")
                assertTrue(engine.write("x.md", "hi\n", null, bot) is WriteOutcome.Success)
                assertTrue(engine.write("dup-a.md", "---\ntype: fact\n---\nShip on Mondays.\n", null, me) is WriteOutcome.Success)
                assertTrue(engine.write("dup-b.md", "---\ntype: fact\n---\nship on mondays\n", null, me) is WriteOutcome.Success)
                extra.forEach { (p, t) -> assertTrue(engine.write(p, t, null, me) is WriteOutcome.Success) }
            }
        }
        AuditLog(AuditLog.fileFor(vault)).record("bot", "write", "ok", "x.md")
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `writes the reports, manifest and SHA256SUMS`() {
        val root = Files.createTempDirectory("svod-evidence-")
        val vault = root.resolve("vault")
        seed(vault)
        val out = root.resolve("out")
        val (lines, code) = evidencePackReport(configFor(root, vault), out, null, now, env(root))
        assertEquals(1, code, lines.joinToString("\n"))
        val bundle = Files.list(out).use { it.toList() }.single()
        assertTrue(bundle.fileName.toString().startsWith("svod-evidence-20"), bundle.toString())
        val names = Files.list(bundle).use { s -> s.map { it.fileName.toString() }.toList() }.sorted()
        assertEquals(
            listOf("SHA256SUMS", "agent-report.json", "agents.json", "audit-verify.json", "doctor.json", "lint.json", "manifest.json", "reviews.json"),
            names,
        )
        val manifest = Json.parseToJsonElement(Files.readString(bundle.resolve("manifest.json"))).jsonObject
        assertEquals("main", manifest["defaultVault"]!!.jsonPrimitive.content)
        val v = manifest["vaults"]!!.jsonArray.single().jsonObject
        assertEquals("ok", v["auditChain"]!!.jsonPrimitive.content)
        assertEquals(1, v["chained"]!!.jsonPrimitive.int)
        assertEquals(AuditLog.verify(AuditLog.fileFor(vault)).headHash, v["auditHeadHash"]!!.jsonPrimitive.content)
        val reports = manifest["reports"]!!.jsonArray.map { it.jsonObject }
        assertEquals(6, reports.size)
        val reviewsEntry = reports.single { it["file"]!!.jsonPrimitive.content == "reviews.json" }
        assertEquals("reviews", reviewsEntry["command"]!!.jsonPrimitive.content)
        assertEquals(0, reviewsEntry["exitCode"]!!.jsonPrimitive.int)
        val accessEntry = reports.single { it["file"]!!.jsonPrimitive.content == "agents.json" }
        assertEquals(0, accessEntry["exitCode"]!!.jsonPrimitive.int)
        assertFalse("\"t\"" in Files.readString(bundle.resolve("agents.json")))
        val lintEntry = reports.single { it["file"]!!.jsonPrimitive.content == "lint.json" }
        assertEquals(1, lintEntry["exitCode"]!!.jsonPrimitive.int)
        reports.forEach {
            val f = it["file"]!!.jsonPrimitive.content
            assertEquals(sha(Files.readAllBytes(bundle.resolve(f))), it["sha256"]!!.jsonPrimitive.content, f)
        }
        val sums = Files.readAllLines(bundle.resolve("SHA256SUMS"))
        assertEquals(7, sums.size)
        sums.forEach { line ->
            val (hash, name) = line.split("  ")
            assertEquals(sha(Files.readAllBytes(bundle.resolve(name))), hash, name)
        }
        assertEquals(sums.map { it.substringAfter("  ") }.sorted(), sums.map { it.substringAfter("  ") })
        val lint = Json.parseToJsonElement(Files.readString(bundle.resolve("lint.json"))).jsonObject
        assertTrue(lint["findings"]!!.jsonArray.any { it.jsonObject["check"]!!.jsonPrimitive.content == "duplicate" })
    }

    @Test
    fun `no file holds note text or a key value`() {
        val root = Files.createTempDirectory("svod-evidence-")
        val vault = root.resolve("vault")
        seed(vault, mapOf("keys.md" to "---\ntype: fact\n---\n$marker\ntoken: $fakeKey\n"))
        val out = root.resolve("out")
        evidencePackReport(configFor(root, vault), out, null, now, env(root))
        val bundle = Files.list(out).use { it.toList() }.single()
        Files.list(bundle).use { it.toList() }.forEach { f ->
            val text = Files.readString(f)
            assertFalse(marker in text, f.toString())
            assertFalse(fakeKey in text, f.toString())
        }
        val lint = Json.parseToJsonElement(Files.readString(bundle.resolve("lint.json"))).jsonObject
        val secret = lint["findings"]!!.jsonArray.map { it.jsonObject }.single { it["check"]!!.jsonPrimitive.content == "secret" }
        assertEquals("keys.md", secret["path"]!!.jsonPrimitive.content)
        assertTrue("line" in secret["message"]!!.jsonPrimitive.content)
    }

    /** One proposal by the agent `bot`, then [reviewed] written by a person. */
    private fun seedReview(vault: Path, reviewed: String) {
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking {
                val bot = Author("bot", "bot@agents.svod.local", agent = "bot")
                val proposed = engine.write("m.md", "---\nstatus: provisional\ntype: fact\n---\nbody\n", null, bot)
                assertTrue(proposed is WriteOutcome.Success)
                val me = Author("me", "me@example.com")
                assertTrue(engine.write("m.md", reviewed, proposed.revision, me) is WriteOutcome.Success)
            }
        }
    }

    private fun reviews(root: Path, vault: Path, since: String? = null): JsonObject {
        val out = Files.createTempDirectory(root, "out-")
        evidencePackReport(configFor(root, vault), out, since, now, env(root))
        val bundle = Files.list(out).use { it.toList() }.single()
        return Json.parseToJsonElement(Files.readString(bundle.resolve("reviews.json"))).jsonObject
    }

    private val approved = "---\nstatus: active\ntype: fact\nreviewed_at: \"2026-01-01T00:00:00Z\"\n---\nbody\n"

    private fun JsonObject.summary(key: String) = this["summary"]!!.jsonObject[key]!!.jsonPrimitive.content

    @Test
    fun `reviews json lists decisions and since filters them`() {
        val root = Files.createTempDirectory("svod-evidence-")
        val vault = root.resolve("vault")
        seedReview(vault, approved)

        val all = reviews(root, vault, "2000-01-01")
        assertEquals("main", all.summary("vault"))
        assertEquals("1", all.summary("approved"))
        assertEquals("true", all.summary("historyComplete"))
        val entry = all["decisions"]!!.jsonArray.single().jsonObject
        assertEquals("m.md", entry["path"]!!.jsonPrimitive.content)
        assertEquals("approved", entry["decision"]!!.jsonPrimitive.content)
        assertEquals("me", entry["reviewer"]!!.jsonPrimitive.content)
        assertEquals("bot", entry["proposedBy"]!!.jsonPrimitive.content)

        val none = reviews(root, vault, "2999-01-01")
        assertEquals("0", none.summary("approved"))
        assertTrue(none["decisions"]!!.jsonArray.isEmpty())
    }

    @Test
    fun `a decision by an unbound agent deleted from the config is not shown as a person's`() {
        val root = Files.createTempDirectory("svod-evidence-")
        val vault = root.resolve("vault")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use { engine ->
            runBlocking {
                val gone = Author("Gone", "gone@agents.svod.local")
                val proposed = engine.write("m.md", "---\nstatus: provisional\ntype: fact\n---\nbody\n", null, gone)
                assertTrue(proposed is WriteOutcome.Success)
                assertTrue(engine.write("m.md", approved, proposed.revision, gone) is WriteOutcome.Success)
            }
        }
        val entry = reviews(root, vault)["decisions"]!!.jsonArray.single().jsonObject
        assertEquals("gone", entry["decidedByAgent"]!!.jsonPrimitive.content)
        assertEquals("gone", entry["proposedBy"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a shallow clone still gives a pack and takes no proposer from a commit without parents`() {
        val root = Files.createTempDirectory("svod-evidence-")
        val origin = root.resolve("origin")
        seedReview(origin, approved)
        val vault = root.resolve("shallow")
        val clone = GitCli.run(root, "clone", "-q", "--depth", "2", origin.toUri().toString(), vault.toString())
        assertEquals(0, clone.first, clone.second)
        assertEquals("true", GitCli.run(vault, "rev-parse", "--is-shallow-repository").second)

        val report = reviews(root, vault)
        assertEquals("false", report.summary("historyComplete"))
        val entry = report["decisions"]!!.jsonArray.single().jsonObject
        assertEquals(JsonNull, entry["proposedBy"])
    }

    @Test
    fun `reviews json holds no note text or review reason`() {
        val root = Files.createTempDirectory("svod-evidence-")
        val vault = root.resolve("vault")
        seedReview(
            vault,
            "---\nstatus: active\ntype: fact\nreviewed_at: $marker\nreviewed_by: $marker\nreview_reason: $marker\n---\n$marker\n",
        )
        val out = root.resolve("out")
        evidencePackReport(configFor(root, vault), out, null, now, env(root))
        val bundle = Files.list(out).use { it.toList() }.single()
        assertTrue("\"m.md\"" in Files.readString(bundle.resolve("reviews.json")))
        Files.list(bundle).use { it.toList() }.forEach { f ->
            assertFalse(marker in Files.readString(f), f.toString())
        }
    }

    @Test
    fun `refuses unsafe targets and a locked vault`() {
        val root = Files.createTempDirectory("svod-evidence-")
        val vault = root.resolve("vault")
        seed(vault)
        val cfg = configFor(root, vault)
        assertFailsWith<IllegalArgumentException> { evidencePackReport(cfg, vault.resolve("evidence"), null, now, env(root)) }
        assertFalse(Files.exists(vault.resolve("evidence")))

        val missing = root.resolve("nope")
        val missingCfg = configFor(Files.createTempDirectory("svod-evidence-cfg-"), missing)
        assertFailsWith<IllegalArgumentException> { evidencePackReport(missingCfg, root.resolve("o2"), null, now, env(root)) }
        assertFalse(Files.exists(missing))

        val out = root.resolve("out")
        evidencePackReport(cfg, out, null, now, env(root))
        assertFailsWith<IllegalArgumentException> { evidencePackReport(cfg, out, null, now, env(root)) }

        val out3 = root.resolve("out3")
        SvodEngine.open(vault, CoroutineScope(SupervisorJob() + Dispatchers.Default)).use {
            assertFailsWith<VaultLockedException> { evidencePackReport(cfg, out3, null, now, env(root)) }
        }
        assertFalse(Files.exists(out3) && Files.list(out3).use { it.count() } > 0)
    }

    @Test
    fun `evidence-pack is parsed and listed in the usage`() {
        assertEquals(
            Command.EvidencePack(listOf("c.json", "--out", "d")),
            parseCommand(arrayOf("evidence-pack", "c.json", "--out", "d")),
        )
        assertTrue("svod-engine evidence-pack <config.json> --out <dir> [--since <date|instant>]" in usageText(), usageText())
        val help = usageText().substringAfter("svod-engine evidence-pack ").substringBefore("svod-engine ")
        assertTrue("reviews.json" in help, help)
    }
}
