package dev.svod.engine.lifecycle

import dev.svod.engine.core.Author
import kotlinx.coroutines.runBlocking
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApproversConfigTest {

    private val users = listOf(SvodConfig.UserSettings("maria", "Maria", keyRef = "env:K"))

    private fun config(approvers: Map<String, List<String>>) =
        SvodConfig(vaultPath = "x", users = users, memory = SvodConfig.MemorySettings(approvers = approvers))

    @Test
    fun `the default is an empty map`() {
        assertEquals(emptyMap(), SvodConfig(vaultPath = "x").memory.approvers)
    }

    @Test
    fun `the setting loads from JSON and survives a round trip`() {
        val file = Files.createTempFile("svod-approvers-", ".json")
        try {
            Files.writeString(file, """{"vaultPath":"x","memory":{"approvers":{"security":["maria"]}}}""")
            val loaded = SvodConfig.load(file)
            assertEquals(mapOf("security" to listOf("maria")), loaded.memory.approvers)
            Files.writeString(file, SvodConfig.toJson(loaded))
            assertEquals(loaded.memory.approvers, SvodConfig.load(file).memory.approvers)
        } finally {
            Files.delete(file)
        }
    }

    @Test
    fun `a valid map has no errors`() {
        assertEquals(emptyList(), config(mapOf("security" to listOf("maria"), "security/keys/" to listOf("maria"))).validate())
    }

    @Test
    fun `invalid settings are reported`() {
        fun rejected(approvers: Map<String, List<String>>, needle: String) {
            val errors = config(approvers).validate()
            assertTrue(errors.any { "memory.approvers" in it && needle in it }, "$approvers: $errors")
        }
        val maria = listOf("maria")
        rejected(mapOf("security" to listOf("nobody")), "nobody")
        rejected(mapOf("security" to emptyList()), "at least one user")
        rejected(mapOf(" " to maria), "non-blank")
        rejected(mapOf(" security" to maria), "spaces")
        rejected(mapOf("sec*" to maria), "globs")
        rejected(mapOf("a/../b" to maria), "valid vault folders")
        rejected(mapOf(".svod" to maria), "valid vault folders")
        rejected(mapOf("security" to maria, "Security/" to maria), "same folder")
    }

    @Test
    fun `a started node enforces the map`() {
        val vault = Files.createTempDirectory("svod-approvers-vault-")
        val secrets = Files.createTempDirectory("svod-approvers-keys-")
        fun user(id: String): SvodConfig.UserSettings {
            val f = secrets.resolve("$id.key")
            Files.writeString(f, "k-$id")
            return SvodConfig.UserSettings(id, id, "$id@co", "file:$f", grants = listOf(SvodConfig.VaultGrant("default", "EDITOR")))
        }
        val node = SvodNode.start(
            SvodConfig(
                vaultPath = vault.toString(),
                appApiPort = 0,
                mcpPort = 0,
                embedder = SvodConfig.EmbedderSettings(provider = "none"),
                reranker = SvodConfig.RerankerSettings(provider = "none"),
                users = listOf(user("maria"), user("ivan")),
                memory = SvodConfig.MemorySettings(approvers = mapOf("security" to listOf("maria"))),
            ),
        )
        try {
            val path = "security/x.md"
            runBlocking { node.engine.write(path, "---\ntype: fact\nstatus: provisional\n---\nA.", null, Author("ui", "ui@svod.local")) }
            val http = HttpClient.newHttpClient()
            fun approve(key: String) = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${node.appApiPort}/api/v1/memory/review"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer $key")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"path":"$path","action":"approve"}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            val refused = approve("k-ivan")
            assertEquals(403, refused.statusCode(), refused.body())
            assertTrue("not_approver" in refused.body(), refused.body())
            val ok = approve("k-maria")
            assertEquals(200, ok.statusCode(), ok.body())
        } finally {
            node.close()
            vault.toFile().deleteRecursively()
            secrets.toFile().deleteRecursively()
        }
    }
}
