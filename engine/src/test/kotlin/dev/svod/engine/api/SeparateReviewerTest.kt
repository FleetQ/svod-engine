package dev.svod.engine.api

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.memory.MemoryReview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
import kotlin.test.assertTrue

/** `memory.separateReviewer`: the person whose agent wrote a memory cannot approve it. */
class SeparateReviewerTest {

    private val maria = Author("Мария", "maria@co")
    private val mariaBot = Author("Мария", "maria@co", agent = "maria-bot")
    private val ivanBot = Author("Иван", "ivan@co", agent = "ivan-bot")
    private val path = "memory/fact/x.md"

    private class Fixture(separate: Boolean) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val root: Path = Files.createTempDirectory("svod-reviewer-")
        val secrets: Path = Files.createTempDirectory("svod-reviewer-secrets-")
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        private val view = object : VaultView {
            override val id = "a"
            override val name = "a"
            override val engine = this@Fixture.engine
            override val index = this@Fixture.index
            override val conflicts = null
            override fun syncStatus(): SyncStatusDto? = null
        }
        private val router = object : VaultRouter {
            override fun ids() = listOf("a")
            override fun defaultId() = "a"
            override fun resolve(id: String?): VaultView? = if (id == null || id == "a") view else null
            override fun all() = listOf<VaultView>(view)
        }

        private fun user(id: String, key: String, admin: Boolean = false): SvodConfig.UserSettings {
            val f = secrets.resolve("$id.key")
            Files.writeString(f, key)
            val grants = if (admin) emptyList() else listOf(SvodConfig.VaultGrant("a", "EDITOR"))
            return SvodConfig.UserSettings(id, id, "$id@co", "file:$f", admin, grants)
        }

        private val config = SvodConfig(
            vaults = listOf(SvodConfig.VaultSettings("a", root.toString())),
            users = listOf(user("maria", "k-maria"), user("ivan", "k-ivan"), user("boss", "k-boss", admin = true)),
        )
        private val running = AppApiServer(
            vaults = router, eventBus = EventBus(),
            config = AppApiServer.Config(memorySeparateReviewer = separate),
            users = UserRegistry(config.toUserSpecs()),
        ).start(0)
        private val http = HttpClient.newHttpClient()

        fun review(action: String, path: String, key: String?): HttpResponse<String> {
            val b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${running.port}/api/v1/memory/review"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""{"path":"$path","action":"$action"}"""))
            if (key != null) b.header("Authorization", "Bearer $key")
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString())
        }

        override fun close() {
            running.stop()
            index.close()
            engine.close()
            scope.cancel()
            root.toFile().deleteRecursively()
            secrets.toFile().deleteRecursively()
        }
    }

    private fun note(text: String, status: String = "provisional") = "---\ntype: fact\nstatus: $status\n---\n$text"

    private suspend fun Fixture.put(text: String, author: Author, at: String = path) {
        val o = engine.write(at, text, engine.read(at)?.revision, author)
        assertTrue(o is WriteOutcome.Success, "$o")
    }

    private suspend fun Fixture.status() = MarkdownChunker.parse(engine.read(path)!!.text).status

    private fun HttpResponse<String>.field(name: String) =
        Json.parseToJsonElement(body()).jsonObject[name]!!.jsonPrimitive.content

    private fun assertRefused(r: HttpResponse<String>, agent: String) {
        assertEquals(403, r.statusCode(), r.body())
        assertEquals("own_agent_proposal", r.field("error"))
        val message = r.field("message")
        for (needle in listOf("'$agent'", "another person", "declin")) assertTrue(needle in message, message)
    }

    private fun assertOk(r: HttpResponse<String>) = assertEquals(200, r.statusCode(), r.body())

    @Test
    fun `the agent's own person cannot approve, another person can`(): Unit = runBlocking {
        Fixture(separate = true).use { fx ->
            fx.put(note("From the bot."), mariaBot)
            val before = fx.engine.read(path)!!.revision
            assertRefused(fx.review("approve", path, "k-maria"), "maria-bot")
            assertEquals(before, fx.engine.read(path)!!.revision, "nothing was written")
            assertEquals(1, fx.engine.history(path).size)
            assertOk(fx.review("approve", path, "k-ivan"))
            assertEquals("active", fx.status())
        }
    }

    @Test
    fun `decline and reopen still work, and an earlier contribution keeps counting`(): Unit = runBlocking {
        Fixture(separate = true).use { fx ->
            fx.put(note("From the bot."), mariaBot)
            fx.put(note("Corrected by hand."), maria)
            assertOk(fx.review("decline", path, "k-maria"))
            assertOk(fx.review("reopen", path, "k-maria"))
            assertOk(fx.review("approve", path, "k-ivan"))
            assertOk(fx.review("reopen", path, "k-maria"))
            assertRefused(fx.review("approve", path, "k-maria"), "maria-bot")
        }
    }

    @Test
    fun `the email is matched ignoring case`(): Unit = runBlocking {
        Fixture(separate = true).use { fx ->
            fx.put(note("From the bot."), mariaBot.copy(email = "Maria@CO"))
            assertRefused(fx.review("approve", path, "k-maria"), "maria-bot")
        }
    }

    @Test
    fun `an email configured with stray spaces is matched`(): Unit = runBlocking {
        Fixture(separate = true).use { fx ->
            // git stores the trimmed email, the reviewer keeps the configured one.
            fx.put(note("From the bot."), mariaBot.copy(email = " maria@co "))
            val r = MemoryReview.apply(
                fx.engine, path, MemoryReview.Action.APPROVE, null, maria.copy(email = " maria@co "), separateReviewer = true,
            )
            assertEquals(MemoryReview.ReviewOutcome.OwnAgentProposal(path, "maria-bot"), r)
        }
    }

    @Test
    fun `a person's own edit and an unbound agent do not block`(): Unit = runBlocking {
        Fixture(separate = true).use { fx ->
            fx.put(note("Unbound."), Author("Scribe", "scribe@agents.svod.local"))
            fx.put(note("Edited by Maria."), maria)
            assertOk(fx.review("approve", path, "k-maria"))
        }
    }

    @Test
    fun `when both people's agents changed a note a third person approves`(): Unit = runBlocking {
        Fixture(separate = true).use { fx ->
            fx.put(note("One."), mariaBot)
            fx.put(note("Two."), ivanBot)
            assertRefused(fx.review("approve", path, "k-maria"), "maria-bot")
            assertRefused(fx.review("approve", path, "k-ivan"), "ivan-bot")
            assertOk(fx.review("approve", path, "k-boss"))
        }
    }

    @Test
    fun `the keyless local admin is not matched`(): Unit = runBlocking {
        Fixture(separate = true).use { fx ->
            fx.put(note("From the bot."), mariaBot)
            assertOk(fx.review("approve", path, null))
        }
    }

    @Test
    fun `a superseded memory still answers superseded`(): Unit = runBlocking {
        Fixture(separate = true).use { fx ->
            fx.put("---\ntype: fact\nstatus: revoked\nsuperseded_by: memory/fact/y.md\n---\nOld.", mariaBot)
            val r = fx.review("approve", path, "k-maria")
            assertEquals(409, r.statusCode(), r.body())
            assertEquals("superseded", r.field("error"))
        }
    }

    @Test
    fun `with the option off the agent's own person approves`(): Unit = runBlocking {
        Fixture(separate = false).use { fx ->
            fx.put(note("From the bot."), mariaBot)
            assertOk(fx.review("approve", path, "k-maria"))
        }
    }
}
