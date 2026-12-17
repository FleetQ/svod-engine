package dev.svod.engine.security

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.time.Duration
import java.util.Base64

/**
 * Verifies an OIDC ID token (compact JWS, RS256) from the company identity provider and returns its
 * email claim (ADR-0022). The engine is a resource server only: it never redirects, never provisions
 * a user, and never throws on bad input — an unacceptable token is simply `null`.
 *
 * Checked: signature against the issuer's JWKS (by `kid`), `alg` is RS256, `iss`, `aud` contains
 * [clientId], `exp` / `nbf` with 60 s skew, and `email_verified` when [requireEmailVerified].
 * [fetch] returns the body of a JSON document (JWKS or discovery); keys are cached 10 minutes and an
 * unknown `kid` triggers at most one refetch per 30 s.
 */
class OidcVerifier(
    private val issuer: String,
    private val clientId: String,
    private val jwksUri: String?,
    private val emailClaim: String = "email",
    private val requireEmailVerified: Boolean = true,
    private val fetch: (URI) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = org.slf4j.LoggerFactory.getLogger(OidcVerifier::class.java)
    private val json = Json { ignoreUnknownKeys = true }
    private val b64 = Base64.getUrlDecoder()

    private class KeySet(val keys: Map<String, RSAPublicKey>, val loadedAt: Long)

    @Volatile private var cache: KeySet? = null
    @Volatile private var lastFetchAttempt: Long = 0
    private val lock = Any()

    /** The email claim of a valid token, or null for anything unacceptable. */
    fun verify(token: String): String? = try {
        verifyOrThrow(token)
    } catch (e: Exception) {
        log.debug("oidc token rejected: {}", e.javaClass.simpleName)
        null
    }

    private fun verifyOrThrow(token: String): String? {
        val parts = token.split('.')
        if (parts.size != 3 || parts.any { it.isEmpty() }) return null
        val header = json.parseToJsonElement(String(b64.decode(parts[0]), Charsets.UTF_8)).jsonObject
        if (header["alg"]?.jsonPrimitive?.contentOrNull != "RS256") return null
        val kid = header["kid"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() } ?: return null
        val key = keyFor(kid) ?: return null
        val sig = Signature.getInstance("SHA256withRSA")
        sig.initVerify(key)
        sig.update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
        if (!sig.verify(b64.decode(parts[2]))) return null

        val claims = json.parseToJsonElement(String(b64.decode(parts[1]), Charsets.UTF_8)).jsonObject
        if (claims["iss"]?.jsonPrimitive?.contentOrNull != issuer) return null
        val aud = claims["aud"]
        val audOk = when (aud) {
            is JsonArray -> aud.any { (it as? JsonPrimitive)?.contentOrNull == clientId }
            is JsonPrimitive -> aud.contentOrNull == clientId
            else -> false
        }
        if (!audOk) return null
        val nowSec = clock() / 1000
        val exp = claims["exp"]?.jsonPrimitive?.longOrNull ?: return null
        if (nowSec > exp + SKEW_SECONDS) return null
        claims["nbf"]?.let { if (nowSec < (it.jsonPrimitive.longOrNull ?: return null) - SKEW_SECONDS) return null }
        if (requireEmailVerified) {
            val v = claims["email_verified"]?.jsonPrimitive
            val ok = v?.booleanOrNull == true || v?.contentOrNull.equals("true", ignoreCase = true)
            if (!ok) return null
        }
        return claims[emailClaim]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * A cached key, or one fetch — but never more than one fetch per [REFETCH_MS], whether the cache
     * is fresh, stale or empty after a failed load: a JWT-shaped bearer must not make the engine call
     * the identity provider on every request while it is down.
     */
    private fun cachedOrNull(kid: String, now: Long): Pair<RSAPublicKey?, Boolean> {
        val current = cache
        val fresh = current != null && now - current.loadedAt < CACHE_MS
        if (fresh) current!!.keys[kid]?.let { return it to true }
        return null to (now - lastFetchAttempt < REFETCH_MS)
    }

    private fun keyFor(kid: String): RSAPublicKey? {
        cachedOrNull(kid, clock()).let { (key, settled) -> if (key != null || settled) return key }
        synchronized(lock) {
            val t = clock()
            cachedOrNull(kid, t).let { (key, settled) -> if (key != null || settled) return key }
            lastFetchAttempt = t
            val fresh = runCatching { loadKeys(t) }.getOrElse {
                log.warn("oidc JWKS could not be loaded: {}", it.javaClass.simpleName)
                return null
            }
            cache = fresh
            return fresh.keys[kid]
        }
    }

    private fun loadKeys(now: Long): KeySet {
        val uri = jwksUri?.let { URI(it) } ?: run {
            val doc = json.parseToJsonElement(fetch(URI(issuer.trimEnd('/') + "/.well-known/openid-configuration"))).jsonObject
            URI(doc["jwks_uri"]!!.jsonPrimitive.content)
        }
        val keys = json.parseToJsonElement(fetch(uri)).jsonObject["keys"] as JsonArray
        val kf = KeyFactory.getInstance("RSA")
        val out = HashMap<String, RSAPublicKey>()
        for (k in keys) {
            val o = k as? JsonObject ?: continue
            if (o["kty"]?.jsonPrimitive?.contentOrNull != "RSA") continue
            val use = o["use"]?.jsonPrimitive?.contentOrNull
            if (use != null && use != "sig") continue
            val kid = o["kid"]?.jsonPrimitive?.contentOrNull ?: continue
            val n = o["n"]?.jsonPrimitive?.contentOrNull ?: continue
            val e = o["e"]?.jsonPrimitive?.contentOrNull ?: continue
            runCatching {
                out[kid] = kf.generatePublic(RSAPublicKeySpec(BigInteger(1, b64.decode(n)), BigInteger(1, b64.decode(e)))) as RSAPublicKey
            }
        }
        return KeySet(out, now)
    }

    companion object {
        private const val SKEW_SECONDS = 60L
        private const val CACHE_MS = 10 * 60 * 1000L
        private const val REFETCH_MS = 30 * 1000L

        /** The production fetcher: https only (http for a loopback host), 5 s timeout, no redirects. */
        fun httpFetcher(): (URI) -> String {
            val client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5))
                .build()
            return { uri ->
                val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.lowercase()
                val ok = uri.scheme == "https" || (uri.scheme == "http" && host in setOf("127.0.0.1", "::1", "localhost"))
                require(ok) { "identity provider documents must be fetched over https" }
                val req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build()
                val res = client.send(req, HttpResponse.BodyHandlers.ofString())
                check(res.statusCode() == 200) { "HTTP ${res.statusCode()}" }
                res.body()
            }
        }
    }
}
