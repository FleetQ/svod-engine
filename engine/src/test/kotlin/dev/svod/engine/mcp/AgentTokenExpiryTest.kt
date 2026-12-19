package dev.svod.engine.mcp

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AgentTokenExpiryTest {

    private val now = Instant.parse("2027-01-01T00:00:00Z")

    private fun registry(expiresAt: Instant?) =
        AgentRegistry(listOf(WRITE_AGENT.copy(expiresAt = expiresAt)), clock = { now })

    @Test
    fun `a token past its expiry is refused and not counted as used`() {
        val r = registry(now.minusSeconds(60))
        assertNull(r.authenticate("write-token"))
        assertNull(r.lastAuthenticatedAt)
    }

    @Test
    fun `a future or absent expiry authenticates`() {
        assertEquals("scribe", registry(now.plusSeconds(60)).authenticate("write-token")?.agentId)
        assertEquals("scribe", registry(null).authenticate("write-token")?.agentId)
    }

    @Test
    fun `the token is refused exactly at the expiry instant`() {
        assertNull(registry(now).authenticate("write-token"))
        assertNotNull(registry(now.plusMillis(1)).authenticate("write-token"))
    }

    @Test
    fun `reload picks up a new expiry`() {
        val r = registry(null)
        assertNotNull(r.authenticate("write-token"))
        r.reload(listOf(WRITE_AGENT.copy(expiresAt = now.minusSeconds(1))))
        assertNull(r.authenticate("write-token"))
    }
}
