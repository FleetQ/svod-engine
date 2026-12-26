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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SeparateReviewerConfigTest {

    @Test
    fun `the option defaults to false and loads from JSON`() {
        assertFalse(SvodConfig(vaultPath = "x").memory.separateReviewer)
        val file = Files.createTempFile("svod-reviewer-", ".json")
        try {
            Files.writeString(file, """{"vaultPath":"x","memory":{"separateReviewer":true}}""")
            assertTrue(SvodConfig.load(file).memory.separateReviewer)
            Files.writeString(file, """{"vaultPath":"x","memory":{}}""")
            assertFalse(SvodConfig.load(file).memory.separateReviewer)
        } finally {
            Files.delete(file)
        }
    }

    @Test
    fun `a started node refuses the approval over HTTP`() {
        val vault = Files.createTempDirectory("svod-reviewer-vault-")
        val secrets = Files.createTempDirectory("svod-reviewer-keys-")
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
                memory = SvodConfig.MemorySettings(separateReviewer = true),
            ),
        )
        try {
            val path = "memory/fact/x.md"
            runBlocking {
                node.engine.write(path, "---\ntype: fact\nstatus: provisional\n---\nA.", null, Author("maria", "maria@co", agent = "maria-bot"))
            }
            val http = HttpClient.newHttpClient()
            fun approve(key: String) = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${node.appApiPort}/api/v1/memory/review"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer $key")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"path":"$path","action":"approve"}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            val refused = approve("k-maria")
            assertEquals(403, refused.statusCode(), refused.body())
            assertTrue("own_agent_proposal" in refused.body(), refused.body())
            val ok = approve("k-ivan")
            assertEquals(200, ok.statusCode(), ok.body())
        } finally {
            node.close()
            vault.toFile().deleteRecursively()
            secrets.toFile().deleteRecursively()
        }
    }
}
