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
    fun `the host of a secret remote never reaches the output when it cannot be resolved`() {
        val secret = Files.createTempFile("svod-rc-remote-", ".secret")
        Files.writeString(secret, "https://user:s3cr3t@hidden-host-zq81.invalid/x.git\n")
        val out = restoreCheckReport(config(seededVault(), "file:$secret")).first.joinToString("\n")
        assertTrue("cannot fetch" in out, out)
        assertFalse("hidden-host-zq81" in out, out)
    }

    @Test
    fun `a backup that could not be read is not answered with run a backup`() {
        // The live vault may be a fresh, empty one: a backup would force-push it over the only good copy.
        val (lines, code) = restoreCheckReport(config(seededVault(), "https://127.0.0.1:1/x.git"), json = true)
        assertEquals(1, code, lines.joinToString("\n"))
        val fix = findings(lines.single()).check("backup-ref").str("fix")
        assertFalse("run a backup" in fix, fix)
    }

    @Test
    fun `an inline password holding an at sign is cut whole from the output`() {
        val out = restoreCheckReport(config(seededVault(), "https://user:p@s3cr3t@127.0.0.1:1/x.git")).first.joinToString("\n")
        assertTrue("backup-ref fail" in out && "https://127.0.0.1:1/x.git" in out, out)
        assertFalse("s3cr3t" in out, out)
    }

    @Test
    fun `a relative remote path is resolved against the live vault as the backup does`() {
        val vault = seededVault()
        val relative = vault.relativize(bareRemote())
        backUp(vault, relative)
        val (lines, code) = restoreCheckReport(config(vault, relative.toString()), json = true)
        assertEquals(0, code, lines.joinToString("\n"))
        assertEquals("ok", findings(lines.single()).check("backup-fresh").str("level"))
    }

    @Test
    fun `the resolved remote URL never reaches the output when the server refuses`() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { it.sendResponseHeaders(404, -1); it.close() }
        server.start()
        try {
            val url = "127.0.0.1:${server.address.port}/hidden-repo.git"
            val secret = Files.createTempFile("svod-rc-remote-", ".secret")
            Files.writeString(secret, "http://user:s3cr3t@$url\n")
            val (lines, code) = restoreCheckReport(config(seededVault(), "file:$secret"))
            val out = lines.joinToString("\n")
            assertEquals(1, code, out)
            assertTrue("cannot fetch" in out, out)
            assertFalse("s3cr3t" in out || "hidden-repo" in out, out)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a vault whose gitignore does not list svod restores with a warning, counting only notes`() {
        val vault = Files.createTempDirectory("svod-rc-own-ignore-")
        Files.writeString(vault.resolve(".gitignore"), "*.log\n")
        Files.write(vault.resolve("picture.png"), byteArrayOf(1, 2, 3))
        write(vault, "top.md" to "# Top\n\nhello")
        // What another process's PID in the committed lock file looks like to the restored copy.
        Files.writeString(vault.resolve(".svod/lock"), "0\n")
        Git.open(vault.toFile()).use { g ->
            g.add().addFilepattern(".").call()
            g.commit().setMessage("lock").setAuthor("t", "t@svod.test").setCommitter("t", "t@svod.test").setSign(false).call()
        }
        val bare = bareRemote()
        backUp(vault, bare)
        val (lines, code) = restoreCheckReport(config(vault, bare.toString()), json = true)
        assertEquals(0, code, lines.joinToString("\n"))
        val open = findings(lines.single()).check("restore-open")
        assertEquals("warn", open.str("level"))
        assertTrue(": 1 notes" in open.str("message"), open.str("message"))
    }

    @Test
    fun `a note that is not UTF-8 does not fail the check`() {
        val vault = seededVault()
        Files.write(vault.resolve("latin1.md"), byteArrayOf('c'.code.toByte(), 0xE9.toByte(), '\n'.code.toByte()))
        write(vault) // opening commits the file
        val bare = bareRemote()
        backUp(vault, bare)
        val (lines, code) = restoreCheckReport(config(vault, bare.toString()), json = true)
        assertEquals(0, code, lines.joinToString("\n"))
        val f = findings(lines.single())
        assertEquals("ok", f.check("restore-open").str("level"))
        assertEquals("warn", f.check("restore-lint").str("level"))
    }

    @Test
    fun `a backup with a linked svod folder is not opened through the link`() {
        val outside = Files.createTempDirectory("svod-rc-outside-")
        val vault = Files.createTempDirectory("svod-rc-linked-")
        Files.writeString(vault.resolve("top.md"), "# Top\n")
        Files.createSymbolicLink(vault.resolve(".svod"), outside)
        Git.init().setDirectory(vault.toFile()).call().use { g ->
            g.add().addFilepattern(".").call()
            g.commit().setMessage("init").setAuthor("t", "t@svod.test").setCommitter("t", "t@svod.test").setSign(false).call()
        }
        val bare = bareRemote()
        backUp(vault, bare)
        val (lines, code) = restoreCheckReport(config(vault, bare.toString()), json = true)
        assertEquals(1, code, lines.joinToString("\n"))
        val open = findings(lines.single()).check("restore-open")
        assertTrue(".svod is a symbolic link" in open.str("message"), open.str("message"))
        assertFalse(Files.exists(outside.resolve("lock")), "nothing may be written through the link")
    }

    @Test
    fun `an unreadable backup json fails its vault and the others are still checked`() {
        val broken = seededVault()
        Files.writeString(broken.resolve(".svod/backup.json"), "{\"remote\": \"zq81-quoted\", ")
        val good = seededVault()
        val bare = bareRemote()
        backUp(good, bare)
        val cfg = SvodConfig(
            vaults = listOf(
                SvodConfig.VaultSettings(id = "broken", path = broken.toString()),
                SvodConfig.VaultSettings(id = "team", path = good.toString(), backup = SvodConfig.BackupSettings(bare.toString())),
            ),
        )
        val (lines, code) = restoreCheckReport(cfg, json = true)
        assertEquals(1, code, lines.joinToString("\n"))
        val f = findings(lines.single())
        assertEquals("fail", f.check("backup-config", "broken").str("level"))
        assertEquals("ok", f.check("restore-open").str("level"))
        assertFalse("zq81-quoted" in lines.single(), lines.single())
    }

    @Test
    fun `a live vault without the backup commit is not told to run a backup`() {
        val lost = seededVault()
        val bare = bareRemote()
        backUp(lost, bare)
        val gone = Files.createTempDirectory("svod-rc-gone-").resolve("vault")
        // Other content than seededVault(): the same writes within one second would give the same commit ids.
        val recreated = Files.createTempDirectory("svod-rc-vault-").also { write(it, "other.md" to "# Other") }
        for (live in listOf(recreated, gone)) {
            val (lines, code) = restoreCheckReport(config(live, bare.toString()), json = true)
            assertEquals(0, code, lines.joinToString("\n"))
            val fresh = findings(lines.single()).check("backup-fresh")
            assertEquals("warn", fresh.str("level"))
            assertTrue(fresh.str("fix").startsWith("do not run a backup yet"), fresh.str("fix"))
        }
    }

    @Test
    fun `a missing vault folder fails instead of counting as not backed up`() {
        val gone = Files.createTempDirectory("svod-rc-gone-").resolve("vault")
        val (lines, code) = restoreCheckReport(config(gone, null), json = true)
        assertEquals(1, code, lines.joinToString("\n"))
        val f = findings(lines.single()).check("backup-config")
        assertEquals("fail", f.str("level"))
        assertTrue("vault folder not found" in f.str("message"), f.str("message"))
        assertFalse(Files.exists(gone), "the check must not create the vault folder")

        // What an unmounted disk leaves behind: the mount point, empty.
        val unmounted = Files.createTempDirectory("svod-rc-unmounted-")
        assertEquals(1, restoreCheckReport(config(unmounted, null)).second)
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
