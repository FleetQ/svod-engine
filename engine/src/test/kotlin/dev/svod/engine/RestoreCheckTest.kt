package dev.svod.engine

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.lifecycle.BackupConfig
import dev.svod.engine.lifecycle.BackupConfigStore
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.sync.BackupService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.eclipse.jgit.api.Git
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RestoreCheckTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val author = Author("tester", "t@svod.test")

    private fun bareRemote(): Path = Files.createTempDirectory("svod-rc-bare-").also {
        Git.init().setBare(true).setDirectory(it.toFile()).call().close()
    }

    private fun write(vault: Path, vararg notes: Pair<String, String>) {
        SvodEngine.open(vault, scope).use { engine ->
            runBlocking {
                notes.forEach { (p, t) -> assertTrue(engine.write(p, t, null, author) is WriteOutcome.Success) }
            }
        }
    }

    private fun seededVault(): Path = Files.createTempDirectory("svod-rc-vault-").also {
        write(it, "top.md" to "# Top\n\nhello", "sub/deep.md" to "# Deep\n\nnested")
    }

    private fun backUp(vault: Path, remote: Path) {
        val settings = SvodConfig.BackupSettings(remote.toString())
        val service = BackupService(listOf(BackupService.Binding("team", vault, settings, null)))
        assertEquals("ok", runBlocking { service.backupNow("team") }.status)
    }

    private fun config(vault: Path, remote: String?, id: String = "team") = SvodConfig(
        vaults = listOf(SvodConfig.VaultSettings(id = id, path = vault.toString(), backup = remote?.let { SvodConfig.BackupSettings(it) })),
    )

    private fun findings(line: String): List<JsonObject> =
        Json.parseToJsonElement(line).jsonObject["findings"]!!.jsonArray.map { it.jsonObject }

    private fun JsonObject.str(key: String) = this[key]!!.jsonPrimitive.content

    private fun List<JsonObject>.check(name: String, vault: String = "team") =
        single { it.str("check") == name && it.str("vault") == vault }

    private fun tempCopies(): Set<String> = Files.list(Paths.get(System.getProperty("java.io.tmpdir"))).use { s ->
        s.map { it.fileName.toString() }.filter { it.startsWith("svod-restore-check-") }.toList().toSet()
    }

    @Test
    fun `a backed up vault restores, opens and matches the live vault`() {
        val vault = seededVault()
        val bare = bareRemote()
        backUp(vault, bare)
        val (count, head) = SvodEngine.open(vault, scope).use { e -> runBlocking { e.list().size to e.head() } }
        val refsBefore = Git.open(bare.toFile()).use { g -> g.repository.refDatabase.refs.map { "${it.name} ${it.objectId?.name}" } }
        val tempBefore = tempCopies()

        val (lines, code) = restoreCheckReport(config(vault, bare.toString()), json = true)

        assertEquals(0, code, lines.joinToString("\n"))
        val f = findings(lines.single())
        assertEquals("ok", f.check("backup-ref").str("level"))
        val open = f.check("restore-open")
        assertEquals("ok", open.str("level"))
        assertTrue("$count notes" in open.str("message"), open.str("message"))
        assertTrue(head!!.take(12) in open.str("message"), open.str("message"))
        assertEquals("ok", f.check("restore-lint").str("level"))
        assertEquals("ok", f.check("backup-fresh").str("level"))
        assertEquals(tempBefore, tempCopies(), "the temp folder must be deleted")
        assertEquals(refsBefore, Git.open(bare.toFile()).use { g -> g.repository.refDatabase.refs.map { "${it.name} ${it.objectId?.name}" } })
        assertEquals(head, SvodEngine.open(vault, scope).use { e -> runBlocking { e.head() } })
    }

    @Test
    fun `lint findings warn with counts only and keep exit 0`() {
        val vault = seededVault()
        write(vault, "secret-note.md" to "see [[no-such-target-zq81]]\n")
        val bare = bareRemote()
        backUp(vault, bare)
        val (lines, code) = restoreCheckReport(config(vault, bare.toString()), json = true)
        assertEquals(0, code, lines.joinToString("\n"))
        val lint = findings(lines.single()).check("restore-lint")
        assertEquals("warn", lint.str("level"))
        assertFalse("no-such-target-zq81" in lines.single(), lines.single())
    }

    @Test
    fun `it runs while the live vault is locked`() {
        val vault = seededVault()
        val bare = bareRemote()
        backUp(vault, bare)
        SvodEngine.open(vault, scope).use {
            assertEquals(0, restoreCheckReport(config(vault, bare.toString())).second)
        }
    }

    @Test
    fun `a backup ref that was never pushed fails`() {
        val vault = seededVault()
        val (lines, code) = restoreCheckReport(config(vault, bareRemote().toString()), json = true)
        assertEquals(1, code, lines.joinToString("\n"))
        val ref = findings(lines.single()).check("backup-ref")
        assertEquals("fail", ref.str("level"))
        assertTrue("backup ref refs/svod/backup/team not found on the remote" in ref.str("message"), ref.str("message"))
    }

    @Test
    fun `credentials in the resolved remote never reach the output`() {
        val vault = seededVault()
        val secret = Files.createTempFile("svod-rc-remote-", ".secret")
        Files.writeString(secret, "https://user:s3cr3t@127.0.0.1:1/x.git\n")
        for (json in listOf(false, true)) {
            val (lines, code) = restoreCheckReport(config(vault, "file:$secret"), json = json)
            val out = lines.joinToString("\n")
            assertEquals(1, code, out)
            assertTrue("backup-ref" in out && "fail" in out, out)
            assertFalse("s3cr3t" in out, out)
        }
    }

    @Test
    fun `a write after the backup warns that the backup is behind`() {
        val vault = seededVault()
        val bare = bareRemote()
        backUp(vault, bare)
        write(vault, "later.md" to "# Later")
        val (lines, code) = restoreCheckReport(config(vault, bare.toString()), json = true)
        assertEquals(0, code, lines.joinToString("\n"))
        val fresh = findings(lines.single()).check("backup-fresh")
        assertEquals("warn", fresh.str("level"))
        assertTrue("1 commit behind the live HEAD" in fresh.str("message"), fresh.str("message"))
    }

    @Test
    fun `unbacked and synced vaults are skipped, and a named unbacked vault fails`() {
        val plain = seededVault()
        val synced = seededVault()
        val cfg = SvodConfig(
            vaults = listOf(
                SvodConfig.VaultSettings(id = "plain", path = plain.toString()),
                SvodConfig.VaultSettings(
                    id = "synced", path = synced.toString(),
                    backup = SvodConfig.BackupSettings(bareRemote().toString(), syncEnabled = true),
                ),
            ),
        )
        val (lines, code) = restoreCheckReport(cfg, json = true)
        assertEquals(0, code, lines.joinToString("\n"))
        val f = findings(lines.single())
        assertEquals("warn", f.check("backup-config", "plain").str("level"))
        assertTrue("no backup configured" in f.check("backup-config", "plain").str("message"))
        assertEquals("warn", f.check("backup-config", "synced").str("level"))
        assertTrue("svod-engine clone" in f.check("backup-config", "synced").str("message"))
        val summary = Json.parseToJsonElement(lines.single()).jsonObject["summary"]!!.jsonObject
        assertEquals(2, summary["skipped"]!!.jsonPrimitive.int)

        val (named, namedCode) = restoreCheckReport(cfg, vaultId = "plain")
        assertEquals(1, namedCode, named.joinToString("\n"))
        assertTrue(named.any { it.startsWith("vault plain: backup-config fail ") }, named.joinToString("\n"))
        assertFalse(named.any { "synced" in it }, named.joinToString("\n"))
        assertFailsWith<IllegalArgumentException> { restoreCheckReport(cfg, vaultId = "nope") }
    }

    @Test
    fun `the remote saved in backup json wins over config json`() {
        val vault = seededVault()
        val backedUp = bareRemote()
        backUp(vault, backedUp)
        BackupConfigStore(vault).save(BackupConfig(remote = backedUp.toString()))
        val (lines, code) = restoreCheckReport(config(vault, bareRemote().toString()))
        assertEquals(0, code, lines.joinToString("\n"))
    }

    @Test
    fun `json output is one object with the same exit code as the text`() {
        val vault = seededVault()
        val cfg = config(vault, bareRemote().toString())
        val (text, textCode) = restoreCheckReport(cfg)
        assertTrue(text.first().startsWith("vault team: backup-ref fail "), text.joinToString("\n"))
        assertTrue(text.last().startsWith("restore-check: "), text.joinToString("\n"))
        val (lines, code) = restoreCheckReport(cfg, json = true)
        assertEquals(textCode, code)
        val obj = Json.parseToJsonElement(lines.single()).jsonObject
        assertEquals("restore-check", obj.str("command"))
        assertEquals(code, obj["exitCode"]!!.jsonPrimitive.int)
        val summary = obj["summary"]!!.jsonObject
        assertEquals(listOf(1, 0, 1, 0), listOf("vaults", "ok", "failed", "skipped").map { summary[it]!!.jsonPrimitive.int })
        findings(lines.single()).forEach {
            assertEquals(setOf("check", "vault", "level", "path", "message", "fix"), it.keys)
        }
    }
}
