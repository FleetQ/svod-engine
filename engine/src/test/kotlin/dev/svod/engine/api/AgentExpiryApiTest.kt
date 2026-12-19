package dev.svod.engine.api

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** GET /agents shows `expiresAt` when an agent has one, and omits the key otherwise. */
class AgentExpiryApiTest {

    private val admin = object : AgentAdmin {
        override fun list() = AgentsView(
            listOf(
                AgentSpecView("temp", null, "WRITE", emptyList(), "env:T", null, expiresAt = "2027-03-31T00:00:00Z"),
                AgentSpecView("forever", null, "WRITE", emptyList(), "env:F", null),
            ),
            7518,
        )
        override suspend fun create(req: CreateAgentRequest) = throw UnsupportedOperationException()
        override suspend fun update(id: String, req: UpdateAgentRequest) = throw UnsupportedOperationException()
        override suspend fun delete(id: String) = throw UnsupportedOperationException()
    }

    @Test
    fun `agents list carries expiresAt only where set`() {
        val body = ApiFixture().use { fx ->
            val server = AppApiServer(
                vaults = SingleVaultRouter(fx.engine, fx.index, null, { null }),
                eventBus = fx.eventBus,
                config = AppApiServer.Config(),
                agentAdmin = admin,
            ).start(0)
            try {
                HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.port}/api/v1/agents")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(),
                ).body()
            } finally { server.stop() }
        }.replace(" ", "")
        assertTrue("\"expiresAt\":\"2027-03-31T00:00:00Z\"" in body, body)
        assertEquals(1, Regex("\"expiresAt\"").findAll(body).count(), body)
    }
}
