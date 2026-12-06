package dev.svod.engine.api

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.util.AttributeKey
import java.net.InetAddress
import java.net.URLDecoder

/**
 * Authentication + authorization for every call under `/api/`, in ONE place so no route can forget it
 * (ADR-0019). Three decisions per call, in order:
 *
 *  1. **Who** — `Authorization: Bearer <key>` resolves through the [UserRegistry] (on the events
 *     WebSocket also an offered `svod.key.<key>` subprotocol, see [protocolKey]). No header is the
 *     local UI (admin) only when `localAdmin` is on, the peer address is loopback, the `Host`
 *     header names a loopback host and there is no foreign `Origin` — see [hostAllowed] and
 *     [originAllowed] for why a browser on the same machine would otherwise qualify. Anything
 *     else is 401.
 *  2. **Engine admin** — the routes in [ADMIN_ROUTES] (users, agents, backup, vaults, update,
 *     sources, import, index/embedder control, stats, the agent audit trail) need `admin`; otherwise 403.
 *  3. **Vault access** — every vault-scoped route resolves its `?vault=` (default when omitted): no
 *     read grant ⇒ 404 with the same body as an unknown vault id (no enumeration); a non-GET
 *     without an EDITOR grant ⇒ 403; a non-GET on a read-only vault (`vaults[].readOnly`) ⇒ 423
 *     `vault_read_only`, except the maintenance routes in [READ_ONLY_EXEMPT].
 *
 * `/health`, `/ready` and the reference web viewer stay open (no vault data). `/metrics` lists
 * every vault, so on a shared engine (`localAdmin=false`) it needs an admin key — enforced in its
 * own route because it is not under `/api/`.
 *
 * Every request by a keyed principal, and every refusal, is one line in [ApiAuditLog], written when the request
 * completes (after its response is sent), so lines follow completion order, not arrival order; refusals
 * are also WARN-logged with the peer address and the reason, never the key.
 */
object AppApiAuth {

    val PrincipalKey: AttributeKey<Principal> = AttributeKey("svod.principal")
    /** The `userId` an audit line carries when the request was refused before anyone was identified. */
    const val ANONYMOUS = "anonymous"

    private class Rule(val methods: Set<String>?, val path: Regex) {
        fun matches(method: String, p: String) = (methods == null || method in methods) && path.matches(p)
    }

    private val ADMIN_ROUTES = listOf(
        Rule(setOf("POST", "DELETE"), Regex("^/api/v1/vaults(/.*)?$")),
        Rule(null, Regex("^/api/v1/agents(/.*)?$")),
        Rule(null, Regex("^/api/v1/users(/.*)?$")),
        Rule(null, Regex("^/api/v1/stats$")),
        Rule(setOf("GET"), Regex("^/api/v1/audit$")),
        Rule(setOf("POST"), Regex("^/api/v1/secrets$")),
        Rule(setOf("PUT"), Regex("^/api/v1/settings/backup$")),
        Rule(setOf("POST"), Regex("^/api/v1/(backup/now|sync/now|maintenance/reindex|index/(pause|resume|reembed)|graph/rebuild|import|embedder/(test|models))$")),
        Rule(setOf("PUT"), Regex("^/api/v1/embedder$")),
        Rule(null, Regex("^/api/v1/update(/.*)?$")),
        Rule(setOf("POST", "PUT", "PATCH", "DELETE"), Regex("^/api/v1/sources(/.*)?$")),
    )

    /**
     * Vault-scoped non-GET routes a read-only vault still accepts: maintenance that changes no note
     * (index, graph, embedder, backup, sync). Every other non-GET on a read-only vault is a 423.
     */
    private val READ_ONLY_EXEMPT = listOf(
        Rule(setOf("POST"), Regex("^/api/v1/(graph/rebuild|index/(pause|resume|reembed)|maintenance/reindex|embedder/(test|models)|backup/now|sync/now)$")),
        Rule(setOf("PUT"), Regex("^/api/v1/(embedder|settings/backup)$")),
    )

    /** Routes that are not scoped to one vault (no `?vault=` read check). */
    private val NON_VAULT = Regex("^/api/v1/(vaults|agents|users|me|secrets|update|events|stats)(/.*)?$")

    private val LOOPBACK_NAMES = setOf("localhost", "127.0.0.1", "::1", "0:0:0:0:0:0:0:1")
    private val log = org.slf4j.LoggerFactory.getLogger(AppApiAuth::class.java)

    /**
     * The keyless loopback path is only for software on THIS machine talking to `127.0.0.1`. A
     * browser is also on this machine, and a page whose DNS name is re-pointed at 127.0.0.1 (DNS
     * rebinding) is same-origin for it — so the request would arrive here as the local admin. The
     * one thing that page cannot forge is the `Host` header: it carries the attacker's name. A
     * keyless request must therefore name a loopback host; a keyed request is not affected.
     */
    internal fun hostAllowed(call: ApplicationCall): Boolean {
        val raw = call.request.headers[HttpHeaders.Host]?.trim()?.lowercase() ?: return false
        val host = when {
            raw.startsWith("[") -> raw.substringBefore("]").removePrefix("[")     // [::1]:port
            raw.count { it == ':' } > 1 -> raw                                     // bare IPv6
            else -> raw.substringBefore(':')                                       // name:port
        }
        return host in LOOPBACK_NAMES
    }

    /**
     * The second half of the browser threat: a WebSocket handshake carries a legitimate loopback
     * `Host` and is not subject to CORS, so `new WebSocket("ws://127.0.0.1:7619/api/v1/events")`
     * from https://evil.example would pass [hostAllowed] and, keyless, become the local admin.
     * Browsers always send `Origin` on WebSocket upgrades and on cross-site fetches; native
     * clients (the app, curl, the MCP bridges) send none. So: no `Origin`, or a loopback one (the
     * reference web viewer served by this engine), is fine — any other origin is not the local UI.
     */
    internal fun originAllowed(call: ApplicationCall): Boolean {
        val origin = call.request.headers[HttpHeaders.Origin]?.trim()?.lowercase() ?: return true
        if (origin == "null" || "://" !in origin) return false
        // Same origin as this engine: the Origin's host:port must equal the request's Host — a page
        // on another loopback PORT (a dev server on :9999) is a different origin and not the local UI.
        val originHostPort = origin.substringAfter("://").substringBefore('/')
        val requestHostPort = call.request.headers[HttpHeaders.Host]?.trim()?.lowercase() ?: return false
        return originHostPort == requestHostPort && hostAllowed(call)
    }
    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    /**
     * The path Ktor's router will actually match: empty segments dropped, each segment
     * percent-decoded. Everything below matches against THIS, never the raw request path —
     * `//api/v1/users` and `/api/v1/%75sers` both route to the users handler in Ktor 3.4.3, and
     * a raw-path check would let the first skip authentication and the second skip the admin
     * table. Null when a segment cannot be decoded.
     */
    internal fun canonicalPath(raw: String): String? {
        val segments = raw.split('/').filter { it.isNotEmpty() }.map { seg ->
            runCatching { URLDecoder.decode(seg.replace("+", "%2B"), Charsets.UTF_8) }.getOrNull() ?: return null
        }
        return "/" + segments.joinToString("/")
    }

    fun install(
        app: Application,
        users: UserRegistry?,
        localAdmin: Boolean,
        localPrincipal: Principal,
        /** `?vault=` (null ⇒ default) → the resolved vault id, or null when unknown. */
        resolveVault: (String?) -> String?,
        /** Records when a key was last used; null ⇒ no `lastUsedAt`. */
        activity: UserActivity? = null,
        /** One line per request by a keyed principal; null ⇒ no audit. */
        audit: ApiAuditLog? = null,
        /** Resolved vault id → is it read-only (`vaults[].readOnly`)? Default: never. */
        isReadOnly: (String) -> Boolean = { false },
    ) {
        if (audit != null) {
            // Monitoring runs first and wraps the whole call: after proceed() the response status
            // is final and the principal (set below, in Plugins) is on the call.
            app.intercept(ApplicationCallPipeline.Monitoring) {
                val raw = call.request.path()
                val canonical = canonicalPath(raw)
                // Everything that resolves under /api (however it was spelled), plus /metrics — the
                // one ops route that identifies a principal.
                if (!(canonical == null || canonical.startsWith("/api/") || canonical == "/metrics")) return@intercept
                var thrown: Throwable? = null
                try {
                    proceed()
                } catch (e: Throwable) {
                    thrown = e   // the request that failed is the one an admin will look for
                    throw e
                } finally {
                    val p = call.attributes.getOrNull(PrincipalKey)
                    // The status Ktor's default handler will send for the exceptions it maps; 500 for the rest.
                    val status = call.response.status()?.value ?: when (thrown) {
                        null -> 0
                        is io.ktor.server.plugins.BadRequestException -> 400
                        is io.ktor.server.plugins.NotFoundException -> 404
                        is io.ktor.server.plugins.UnsupportedMediaTypeException,
                        is io.ktor.server.plugins.CannotTransformContentToTypeException -> 415
                        is io.ktor.server.plugins.PayloadTooLargeException -> 413
                        else -> 500
                    }
                    // A refused request (401/403 before any principal) is audited as "anonymous":
                    // key guessing against a shared engine belongs in the file an admin reads after
                    // an incident, not only in the engine's own log.
                    val who = when {
                        p == null && status in setOf(400, 401, 403) -> ANONYMOUS
                        p != null && !p.local -> p.userId
                        else -> null
                    }
                    if (who != null) {
                        audit.record(
                            userId = who,
                            method = call.request.httpMethod.value,
                            path = canonical ?: raw,
                            vault = call.request.queryParameters["vault"],
                            status = status,
                            ip = runCatching { call.request.origin.remoteAddress }.getOrNull(),
                        )
                    }
                }
            }
        }
        app.intercept(ApplicationCallPipeline.Plugins) {
            val raw = call.request.path()
            val path = canonicalPath(raw)
            if (path == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorDto("bad_request", "path cannot be decoded"))
                return@intercept finish()
            }
            if (!path.startsWith("/api/")) return@intercept
            if (path != raw) {
                // Canonical differs from what was sent: `//`, `%xx` or a trailing slash. Every API
                // route is fixed ASCII segments plus `[a-z0-9_-]` ids, so nothing legitimate is lost.
                denied(call, path, "non-canonical path '$raw'")
                call.respond(HttpStatusCode.BadRequest, ErrorDto("bad_request", "API paths must be canonical (no empty or encoded segments)"))
                return@intercept finish()
            }

            val principal = authenticate(call, users, localAdmin, localPrincipal, activity)
            if (principal == null) {
                val reason = when {
                    call.request.headers[HttpHeaders.Authorization] != null || protocolKey(call) != null -> "key not accepted"
                    localAdmin && isLoopback(call) && !hostAllowed(call) -> "keyless loopback request with non-loopback Host '${call.request.headers[HttpHeaders.Host]}'"
                    localAdmin && isLoopback(call) -> "keyless loopback request from a foreign Origin '${call.request.headers[HttpHeaders.Origin]}'"
                    else -> "no key"
                }
                denied(call, path, reason)
                call.respond(HttpStatusCode.Unauthorized, ErrorDto("unauthorized", "a personal API key is required (Authorization: Bearer <key>)"))
                return@intercept finish()
            }
            call.attributes.put(PrincipalKey, principal)

            val method = call.request.httpMethod.value
            if (!principal.admin && ADMIN_ROUTES.any { it.matches(method, path) }) {
                denied(call, path, "${principal.userId} is not an admin")
                call.respond(HttpStatusCode.Forbidden, ErrorDto("forbidden", "this operation requires an engine admin"))
                return@intercept finish()
            }

            if (NON_VAULT.matches(path)) return@intercept
            // Federated search decides per vault inside the route (a user may lack the default vault).
            if (path == "/api/v1/search" && call.request.queryParameters["across"].equals("true", ignoreCase = true)) return@intercept

            val vaultId = resolveVault(call.request.queryParameters["vault"]) ?: return@intercept
            if (!principal.canRead(vaultId)) {
                // Indistinguishable from a vault that does not exist: a grant-less caller learns
                // nothing about which vault ids the engine holds.
                denied(call, path, "${principal.userId} has no grant on vault '$vaultId'")
                call.respond(HttpStatusCode.NotFound, ErrorDto("not_found", "vault"))   // byte-identical to the route's own 404
                return@intercept finish()
            }
            if (method != "GET" && !principal.canWrite(vaultId)) {
                denied(call, path, "${principal.userId} is a reader of vault '$vaultId'")
                call.respond(HttpStatusCode.Forbidden, ErrorDto("forbidden", "vault '$vaultId' is read-only for ${principal.userId}"))
                return@intercept finish()
            }
            // A read-only vault refuses every non-GET by default; only maintenance that changes no note passes.
            if (method != "GET" && isReadOnly(vaultId) && READ_ONLY_EXEMPT.none { it.matches(method, path) }) {
                denied(call, path, "vault '$vaultId' is read-only")
                call.respond(
                    HttpStatusCode.Locked,
                    ErrorDto("vault_read_only", "vault '$vaultId' is read-only: writes are refused until an admin turns read-only off"),
                )
                return@intercept finish()
            }
        }
    }

    /** The value of the key is never logged — only that a request from [ip] was refused, and why. */
    private fun denied(call: ApplicationCall, path: String, reason: String) {
        log.warn("auth refused: {} {} from {}: {}", call.request.httpMethod.value, path,
            runCatching { call.request.origin.remoteAddress }.getOrNull() ?: "?", reason)
    }

    internal fun authenticate(
        call: ApplicationCall, users: UserRegistry?, localAdmin: Boolean, localPrincipal: Principal,
        activity: UserActivity? = null,
    ): Principal? {
        val header = call.request.headers[HttpHeaders.Authorization]
        if (header != null) {
            val key = header.trim().let { if (it.startsWith("Bearer ", ignoreCase = true)) it.substring(7).trim() else it }
            return users?.authenticate(key)?.also { activity?.touch(it.userId) }
        }
        protocolKey(call)?.let { key -> return users?.authenticate(key)?.also { activity?.touch(it.userId) } }
        return if (localAdmin && isLoopback(call) && hostAllowed(call) && originAllowed(call)) localPrincipal else null
    }

    /** The subprotocol a browser offers next to [protocolKey]'s; the events route answers with it. */
    const val EVENTS_PROTOCOL = "svod.events"
    private const val KEY_PROTOCOL_PREFIX = "svod.key."

    /**
     * A browser cannot set `Authorization` on a WebSocket, so the events stream also takes the key
     * as an offered subprotocol: `new WebSocket(url, ["svod.events", "svod.key.<key>"])`. Only on
     * `/api/v1/events` — every other route has a header. Keys are base64url, which is a valid
     * subprotocol token. Not logged: [denied] prints the reason, never a header.
     */
    internal fun protocolKey(call: ApplicationCall): String? {
        if (canonicalPath(call.request.path()) != "/api/v1/events") return null
        val offered = call.request.headers.getAll(HttpHeaders.SecWebSocketProtocol) ?: return null
        return offered.asSequence().flatMap { it.split(',') }.map { it.trim() }
            .firstOrNull { it.startsWith(KEY_PROTOCOL_PREFIX) }
            ?.removePrefix(KEY_PROTOCOL_PREFIX)?.takeIf { it.isNotEmpty() }
    }

    /**
     * Only the socket's peer ADDRESS decides, and only when it is an IP literal — `remoteHost`
     * is a reverse-DNS name on both Netty and CIO, and `InetAddress.getByName` on a name is a
     * forward lookup: a blocking resolver call on every keyless request, and a check an attacker
     * with a PTR record and a 127.0.0.1 A record can pass. A literal never touches DNS.
     */
    private fun isLoopback(call: ApplicationCall): Boolean {
        val addr = runCatching { call.request.origin.remoteAddress }.getOrNull() ?: return false
        if (addr in LOOPBACK_NAMES) return true
        if (!IPV4.matches(addr) && ':' !in addr) return false
        return runCatching { InetAddress.getByName(addr).isLoopbackAddress }.getOrDefault(false)
    }
}
