package dev.svod.engine.security

import java.net.URI
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OidcVerifierTest {

    companion object {
        const val ISSUER = "https://idp.example.test"
        const val CLIENT = "svod-client"
        private val b64 = Base64.getUrlEncoder().withoutPadding()

        fun newKey(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

        fun jwks(vararg keys: Pair<String, KeyPair>): String = keys.joinToString(",", """{"keys":[""", "]}") { (kid, kp) ->
            val pub = kp.public as RSAPublicKey
            val n = b64.encodeToString(pub.modulus.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
            val e = b64.encodeToString(pub.publicExponent.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
            """{"kty":"RSA","use":"sig","alg":"RS256","kid":"$kid","n":"$n","e":"$e"}"""
        }

        fun token(
            kp: KeyPair, kid: String? = "k1", alg: String = "RS256",
            claims: String = claims(),
        ): String {
            val header = """{"alg":"$alg"${if (kid != null) ""","kid":"$kid"""" else ""}}"""
            val signingInput = b64.encodeToString(header.toByteArray()) + "." + b64.encodeToString(claims.toByteArray())
            val sig = Signature.getInstance("SHA256withRSA").apply { initSign(kp.private); update(signingInput.toByteArray()) }.sign()
            return signingInput + "." + b64.encodeToString(sig)
        }

        fun claims(
            iss: String = ISSUER, aud: String = "\"$CLIENT\"", exp: Long = System.currentTimeMillis() / 1000 + 600,
            nbf: Long? = null, email: String? = "maria@co.test", verified: String? = "true",
        ): String = buildString {
            append("""{"iss":"$iss","aud":$aud,"exp":$exp""")
            if (nbf != null) append(""","nbf":$nbf""")
            if (email != null) append(""","email":"$email"""")
            if (verified != null) append(""","email_verified":$verified""")
            append("}")
        }
    }

    private val good = newKey()
    private val other = newKey()
    private val now get() = System.currentTimeMillis() / 1000

    private fun verifier(
        fetched: MutableList<URI> = mutableListOf(), jwksUri: String? = "$ISSUER/jwks", requireVerified: Boolean = true,
        clock: () -> Long = System::currentTimeMillis, doc: () -> String = { jwks("k1" to good) },
    ) = OidcVerifier(ISSUER, CLIENT, jwksUri, "email", requireVerified, { fetched += it; if (it.path.endsWith("openid-configuration")) """{"jwks_uri":"$ISSUER/disc-jwks"}""" else doc() }, clock)

    @Test
    fun `a valid token returns its email`() {
        assertEquals("maria@co.test", verifier().verify(token(good)))
        assertEquals("maria@co.test", verifier().verify(token(good, claims = claims(aud = """["other","$CLIENT"]"""))))
    }

    @Test
    fun `bad tokens are rejected`() {
        val v = verifier()
        assertNull(v.verify(token(other)), "signed by an unknown key")
        assertNull(v.verify(token(good, alg = "none")))
        assertNull(v.verify(token(good, alg = "HS256")))
        assertNull(v.verify(token(good, kid = null)))
        assertNull(v.verify(token(good, kid = "nope")))
        assertNull(v.verify(token(good, claims = claims(iss = "https://evil.example"))))
        assertNull(v.verify(token(good, claims = claims(aud = "\"someone-else\""))))
        assertNull(v.verify(token(good, claims = claims(exp = now - 3600))))
        assertNull(v.verify(token(good, claims = claims(nbf = now + 3600))))
        assertNull(v.verify(token(good, claims = claims(verified = "false"))))
        assertNull(v.verify(token(good, claims = claims(verified = null))))
        assertNull(v.verify(token(good, claims = claims(email = null))))
        assertNull(v.verify("garbage"))
        assertNull(v.verify("a.b.c"))
        val t = token(good).split('.')
        assertNull(v.verify(t[0] + "." + b64.encodeToString(claims(email = "boss@co.test").toByteArray()) + "." + t[2]), "tampered payload")
    }

    @Test
    fun `unverified email is accepted only when not required`() {
        assertEquals("maria@co.test", verifier(requireVerified = false).verify(token(good, claims = claims(verified = null))))
    }

    @Test
    fun `clock skew of 60 seconds is tolerated`() {
        val v = verifier()
        assertEquals("maria@co.test", v.verify(token(good, claims = claims(exp = now - 30))))
        assertEquals("maria@co.test", v.verify(token(good, claims = claims(nbf = now + 30))))
    }

    @Test
    fun `jwks is discovered from the issuer when no uri is configured`() {
        val fetched = mutableListOf<URI>()
        assertEquals("maria@co.test", verifier(fetched, jwksUri = null).verify(token(good)))
        assertEquals(listOf("$ISSUER/.well-known/openid-configuration", "$ISSUER/disc-jwks"), fetched.map { it.toString() })
    }

    @Test
    fun `keys are cached and an unknown kid refetches at most once per 30 seconds`() {
        var t = 1_000_000_000_000L
        val fetched = mutableListOf<URI>()
        val v = verifier(fetched, clock = { t })
        assertEquals("maria@co.test", v.verify(token(good)))
        assertEquals("maria@co.test", v.verify(token(good)))
        assertEquals(1, fetched.size, "second call uses the cache")
        assertNull(v.verify(token(good, kid = "rotated")))
        assertEquals(1, fetched.size, "the first load was under 30 s ago, so no refetch yet")
        t += 31_000
        assertNull(v.verify(token(good, kid = "rotated")))
        assertEquals(2, fetched.size, "an unknown kid refetches once")
        assertNull(v.verify(token(good, kid = "rotated")))
        assertEquals(2, fetched.size, "but not again within 30 s")
        t += 31_000
        assertNull(v.verify(token(good, kid = "rotated")))
        assertEquals(3, fetched.size)
    }

    @Test
    fun `a failing identity provider is asked at most once per 30 seconds`() {
        var t = 1_000_000_000_000L
        var calls = 0
        val v = OidcVerifier(ISSUER, CLIENT, null, "email", true, { calls++; error("down") }, { t })
        repeat(20) { assertNull(v.verify(token(good))) }
        assertEquals(1, calls, "a failed load must not be retried on every request")
        t += 31_000
        repeat(5) { assertNull(v.verify(token(good))) }
        assertEquals(2, calls)

        // a stale cache whose refresh fails is rate-limited too
        var up = true
        var fetches = 0
        val w = OidcVerifier(ISSUER, CLIENT, "$ISSUER/jwks", "email", true, { fetches++; if (up) jwks("k1" to good) else error("down") }, { t })
        assertEquals("maria@co.test", w.verify(token(good)))
        up = false
        t += 11 * 60_000
        repeat(10) { assertNull(w.verify(token(good))) }
        assertEquals(2, fetches)
    }

    @Test
    fun `a failing fetcher means null, not an exception`() {
        val v = OidcVerifier(ISSUER, CLIENT, "$ISSUER/jwks", "email", true, { error("down") })
        assertNull(v.verify(token(good)))
    }
}
