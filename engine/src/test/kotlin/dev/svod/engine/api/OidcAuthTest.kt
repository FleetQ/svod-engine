package dev.svod.engine.api

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.security.OidcVerifier
import dev.svod.engine.security.OidcVerifierTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** ADR-0022: an OIDC ID token as the App API bearer, mapped by verified email to a `users[]` entry. */
class OidcAuthTest {

    private val idp = OidcVerifierTest.newKey()
    private val rogue = OidcVerifierTest.newKey()

    private class Fixture(oidc: OidcVerifier?) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val root = Files.createTempDirectory("svod-oidc-a-")
        val engine = SvodEngine.open(root, scope)
        val index = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        init { engine.onCommit { index.onCommit(it) } }
        val view = object : VaultView {
            override val id = "a"
            override val name = "a"
            override val engine = this@Fixture.engine
            override val index = this@Fixture.index
            override val conflicts = null
            override fun syncStatus(): SyncStatusDto? = null
        }
        val router = object : VaultRouter {
            override fun ids() = listOf("a")
            override fun defaultId() = "a"
            override fun resolve(id: String?): VaultView? = if (id == null || id == "a") view else null
            override fun all() = listOf(view)
        }
        val registry = UserRegistry(listOf(
            UserRegistry.UserSpec("k-editor", "maria", "Maria", "maria@co.test", grants = mapOf("a" to VaultRole.EDITOR), oidcEmail = "Maria@Co.test"),
            UserRegistry.UserSpec("k-boss", "boss", "Boss", "boss@co.test", admin = true, oidcEmail = "boss@co.test"),
            UserRegistry.UserSpec("k-noemail", "nomail", "No Mail", "nomail@users.svod.local", admin = true),
        ))
        private val running = AppApiServer(
            vaults = router, eventBus = EventBus(),
            config = AppApiServer.Config(localAdmin = false),
            users = registry, oidc = oidc,
        ).start(0)
        private val http = HttpClient.newHttpClient()

        fun req(method: String, path: String, key: String?): HttpResponse<String> {
            val b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${running.port}$path")).header("Content-Type", "application/json")
            if (key != null) b.header("Authorization", "Bearer $key")
            b.method(method, if (method == "GET") HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString("{}"))
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString())
        }

        override fun close() { running.stop(); index.close(); engine.close() }
    }

    private fun verifier() = OidcVerifier(
        OidcVerifierTest.ISSUER, OidcVerifierTest.CLIENT, "${OidcVerifierTest.ISSUER}/jwks", "email", true,
        { OidcVerifierTest.jwks("k1" to idp) },
    )

    private fun tok(email: String?, kp: java.security.KeyPair = idp, verified: String? = "true") =
        OidcVerifierTest.token(kp, claims = OidcVerifierTest.claims(email = email, verified = verified))

    @Test
    fun `a matching email gets that user and its grants`() {
        Fixture(verifier()).use { fx ->
            val me = fx.req("GET", "/api/v1/me", tok("maria@co.test"))
            assertEquals(200, me.statusCode(), me.body())
            assertTrue("\"userId\":\"maria\"" in me.body() && "\"admin\":false" in me.body(), me.body())
            assertEquals(200, fx.req("GET", "/api/v1/me", tok("MARIA@co.test")).statusCode(), "email match ignores case")
            assertEquals(200, fx.req("GET", "/api/v1/tree?vault=a", tok("maria@co.test")).statusCode())
            assertEquals(403, fx.req("GET", "/api/v1/users", tok("maria@co.test")).statusCode(), "an editor is no admin")
            assertTrue(fx.req("GET", "/api/v1/users", tok("boss@co.test")).statusCode() != 403, "an admin passes the admin table")
            assertTrue("\"admin\":true" in fx.req("GET", "/api/v1/me", tok("boss@co.test")).body())
        }
    }

    @Test
    fun `tokens that must be refused are 401`() {
        Fixture(verifier()).use { fx ->
            assertEquals(401, fx.req("GET", "/api/v1/me", tok("stranger@co.test")).statusCode(), "no such user")
            assertEquals(401, fx.req("GET", "/api/v1/me", tok("nomail@users.svod.local")).statusCode(), "a generated default email is not an OIDC identity")
            assertEquals(401, fx.req("GET", "/api/v1/me", tok("maria@co.test", kp = rogue)).statusCode(), "wrong signature")
            assertEquals(401, fx.req("GET", "/api/v1/me", tok("maria@co.test", verified = "false")).statusCode(), "unverified email")
            assertEquals(401, fx.req("GET", "/api/v1/me", tok(null)).statusCode(), "no email claim")
            assertEquals(401, fx.req("GET", "/api/v1/me", null).statusCode(), "no credential")
        }
    }

    @Test
    fun `personal keys still work and oidc off refuses tokens`() {
        Fixture(verifier()).use { fx ->
            assertEquals(200, fx.req("GET", "/api/v1/me", "k-editor").statusCode())
            assertEquals(401, fx.req("GET", "/api/v1/me", "k-wrong").statusCode())
        }
        Fixture(null).use { fx ->
            assertEquals(200, fx.req("GET", "/api/v1/me", "k-editor").statusCode())
            assertEquals(401, fx.req("GET", "/api/v1/me", tok("maria@co.test")).statusCode())
        }
    }
}
