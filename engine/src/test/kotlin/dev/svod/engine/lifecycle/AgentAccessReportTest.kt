package dev.svod.engine.lifecycle

import dev.svod.engine.mcp.AuditLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentAccessReportTest {

    private val now = 1_800_000_000L
    private val literal = "literal-" + "value-93kd"

    private fun log(vault: Path, at: Long, agent: String, tool: String, outcome: String) =
        AuditLog(AuditLog.fileFor(vault)) { at }.record(agent, tool, outcome, "secret-note.md")

    private fun config(a: Path, b: Path) = SvodConfig(
        vaults = listOf(
            SvodConfig.VaultSettings(id = "a", path = a.toString()),
            SvodConfig.VaultSettings(id = "b", path = b.toString()),
        ),
        users = listOf(SvodConfig.UserSettings(userId = "alice", name = "Alice", keyRef = "env:ALICE_KEY")),
        agents = listOf(
            SvodConfig.AgentSettings(
                token = "env:HIDDEN_VAR_NAME", agentId = "bound", role = "WRITE", name = "Bound", user = "alice",
                vaults = listOf("a", "b"), vaultRoles = mapOf("a" to "reader"), tools = listOf("read", "write"),
                writePaths = listOf("projects/x"), expiresAt = "2030-01-01T00:00:00Z",
            ),
            SvodConfig.AgentSettings(token = literal, agentId = "plain", role = "READ_ONLY"),
            SvodConfig.AgentSettings(
                token = "file:/hidden/path/token", agentId = "old", role = "WRITE",
                expiresAt = Instant.ofEpochSecond(now).toString(),
            ),
        ),
    )

    @Test
    fun `lists access, expiry, token source and last write`() {
        val a = Files.createTempDirectory("svod-access-a-")
        val b = Files.createTempDirectory("svod-access-b-")
        log(a, 1_000, "bound", "write", "ok")
        log(b, 2_000, "bound", "edit", "ok")
        log(a, 3_000, "bound", "read", "ok")
        log(a, 4_000, "bound", "write", "denied")
        log(a, 5_000, "plain", "search", "ok")
        log(a, 6_000, "bound", "extract_memories", "ok") // stored nothing: no `remember` entry with it

        val report = AgentAccessReport.build(config(a, b), now)
        assertEquals(emptyList(), report.unreadableVaults)
        val rows = report.rows.associateBy { it.agent }
        val bound = rows.getValue("bound")
        assertEquals("Bound", bound.name)
        assertEquals("WRITE", bound.role)
        assertEquals("alice", bound.user)
        assertEquals(listOf("a" to "reader", "b" to "writer"), bound.vaults)
        assertEquals(listOf("read", "write"), bound.tools)
        assertEquals(listOf("projects/x"), bound.writePaths)
        assertEquals("2030-01-01T00:00:00Z", bound.expiresAt)
        assertEquals("ok", bound.expiry)
        assertEquals("env", bound.tokenSource)
        assertEquals(2_000L, bound.lastWriteAt)
        assertEquals("b", bound.lastWriteVault)

        val plain = rows.getValue("plain")
        assertEquals(listOf("a" to "writer"), plain.vaults)
        assertNull(plain.tools)
        assertNull(plain.writePaths)
        assertNull(plain.user)
        assertEquals("never", plain.expiry)
        assertEquals("inline", plain.tokenSource)
        assertNull(plain.lastWriteAt)
        assertNull(plain.lastWriteVault)

        assertEquals("expired", rows.getValue("old").expiry)
        assertEquals("file", rows.getValue("old").tokenSource)
    }

    @Test
    fun `an unreadable audit log is named and does not hide the rest`() {
        // A regular file whose read always fails, also for root (file modes would not stop root).
        val failing = Path.of("/proc/self/mem")
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(failing))
        val a = Files.createTempDirectory("svod-access-a-")
        val b = Files.createTempDirectory("svod-access-b-")
        log(a, 1_000, "bound", "write", "ok")
        Files.createDirectories(AuditLog.fileFor(b).parent)
        Files.createSymbolicLink(AuditLog.fileFor(b), failing)

        val report = AgentAccessReport.build(config(a, b), now)
        assertEquals(listOf("b"), report.unreadableVaults)
        assertEquals(3, report.rows.size)
        assertEquals(1_000L, report.rows.first().lastWriteAt)
        assertTrue(AgentAccessReport.formatText(report).last().startsWith("warning: cannot read the audit log of vault b"))
        val summary = Json.parseToJsonElement(AgentAccessReport.formatJson(report, now)).jsonObject["summary"]!!.jsonObject
        assertEquals(listOf("b"), summary["unreadableVaults"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `expiry uses a seven day window and flags unparseable values`() {
        val at = Instant.ofEpochSecond(now)
        fun status(raw: String) = AgentAccessReport.build(
            SvodConfig(agents = listOf(SvodConfig.AgentSettings(token = "keychain:x", agentId = "x", role = "WRITE", expiresAt = raw))),
            now,
        ).rows.single()
        assertEquals("expiring", status(at.plusSeconds(7 * 86_400 - 1).toString()).expiry)
        assertEquals("ok", status(at.plusSeconds(7 * 86_400).toString()).expiry)
        assertEquals("invalid", status("next year").expiry)
        assertEquals("keychain", status("next year").tokenSource)
    }

    @Test
    fun `text and JSON hold no token value, ref or note path and create nothing`() {
        val a = Files.createTempDirectory("svod-access-a-")
        val b = Files.createTempDirectory("svod-access-b-")
        log(a, 1_000, "bound", "write", "ok")
        val report = AgentAccessReport.build(config(a, b), now)
        assertFalse(Files.exists(b.resolve(".svod")))

        val text = AgentAccessReport.formatText(report).joinToString("\n")
        val json = AgentAccessReport.formatJson(report, now)
        listOf(text, json).forEach { out ->
            listOf(literal, "HIDDEN_VAR_NAME", "/hidden/path", "secret-note").forEach { assertFalse(it in out, "$it in $out") }
        }

        val obj = Json.parseToJsonElement(json).jsonObject
        assertEquals("agents", obj["command"]!!.jsonPrimitive.content)
        assertEquals(0, obj["exitCode"]!!.jsonPrimitive.int)
        val summary = obj["summary"]!!.jsonObject
        assertEquals(3, summary["agents"]!!.jsonPrimitive.int)
        assertEquals(1, summary["expired"]!!.jsonPrimitive.int)
        assertEquals(0, summary["expiring"]!!.jsonPrimitive.int)
        assertEquals(1, summary["neverExpires"]!!.jsonPrimitive.int)
        assertEquals(1, summary["inlineTokens"]!!.jsonPrimitive.int)
        assertEquals(Instant.ofEpochSecond(now).toString(), summary["generatedAt"]!!.jsonPrimitive.content)
        val agents = obj["agents"]!!.jsonArray.map { it.jsonObject }
        assertEquals("1970-01-01T00:00:01Z", agents[0]["lastWriteAt"]!!.jsonPrimitive.content)
        assertEquals("reader", agents[0]["vaults"]!!.jsonArray[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, agents[1]["tools"])
        assertEquals(JsonNull, agents[1]["lastWriteAt"])
    }
}
