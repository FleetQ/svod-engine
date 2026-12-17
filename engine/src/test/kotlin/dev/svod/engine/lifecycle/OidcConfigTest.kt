package dev.svod.engine.lifecycle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OidcConfigTest {

    private fun user(id: String, email: String?) = SvodConfig.UserSettings(id, id, email, "env:SVOD_KEY_$id", admin = true)

    private fun cfg(oidc: SvodConfig.OidcSettings?, users: List<SvodConfig.UserSettings> = listOf(user("a", "a@co.test"))) =
        SvodConfig(vaultPath = "/tmp/vault", localAdmin = false, users = users, oidc = oidc)

    private fun oidc(issuer: String = "https://idp.example.test", clientId: String = "svod") = SvodConfig.OidcSettings(issuer, clientId)

    @Test
    fun `a valid oidc block validates and a config without it is unchanged`() {
        assertEquals(emptyList(), cfg(oidc()).validate())
        assertEquals(emptyList(), cfg(null).validate())
        assertEquals(emptyList(), cfg(oidc("http://127.0.0.1:9000")).validate(), "http is fine for a loopback issuer")
        assertEquals(emptyList(), cfg(oidc("http://localhost:9000")).validate())
    }

    @Test
    fun `a non-https issuer is refused`() {
        assertTrue(cfg(oidc("http://idp.example.test")).validate().any { "oidc.issuer" in it })
        assertTrue(cfg(oidc("idp.example.test")).validate().any { "oidc.issuer" in it })
        assertTrue(cfg(oidc("ftp://idp.example.test")).validate().any { "oidc.issuer" in it })
    }

    @Test
    fun `a blank clientId is refused`() {
        assertTrue(cfg(oidc(clientId = " ")).validate().any { "oidc.clientId" in it })
    }

    @Test
    fun `duplicate emails are refused case-insensitively only when oidc is set`() {
        val dup = listOf(user("a", "Maria@Co.test"), user("b", "maria@co.test"))
        assertTrue(cfg(oidc(), dup).validate().any { "unique" in it && "email" in it })
        assertEquals(emptyList(), cfg(null, dup).validate())
    }

    @Test
    fun `oidc round-trips and its absence is not serialized`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val text = """{"vaultPath":"/tmp/v","oidc":{"issuer":"https://idp.example.test","clientId":"svod"}}"""
        val parsed = json.decodeFromString(SvodConfig.serializer(), text)
        assertEquals("email", parsed.oidc?.emailClaim)
        assertEquals(true, parsed.oidc?.requireEmailVerified)
        assertEquals(null, json.decodeFromString(SvodConfig.serializer(), """{"vaultPath":"/tmp/v"}""").oidc)
    }
}
