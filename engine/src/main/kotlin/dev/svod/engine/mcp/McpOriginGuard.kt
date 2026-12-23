package dev.svod.engine.mcp

import dev.svod.engine.api.AppApiAuth
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.httpMethod
import io.ktor.server.response.respondText
import java.net.URI

private val log = org.slf4j.LoggerFactory.getLogger("dev.svod.engine.mcp.McpOriginGuard")

/**
 * Answer 403 to a request from a browser page of another origin (DNS rebinding, cross-origin),
 * before authentication. Native clients send no `Origin` and pass. Otherwise the `Origin` must be
 * this engine's own loopback origin or the origin of [publicMcpUrl]. `Host` alone is not checked:
 * a reverse proxy forwards its public name, and every MCP request needs a bearer token anyway.
 */
internal fun Application.installMcpOriginGuard(publicMcpUrl: String?) {
    val public = publicMcpUrl?.let(::originOf)
    intercept(ApplicationCallPipeline.Plugins) {
        val origin = call.request.headers[HttpHeaders.Origin] ?: return@intercept
        if (AppApiAuth.originAllowed(call) || (public != null && originOf(origin) == public)) return@intercept
        log.warn(
            "refused MCP {} from {} with foreign Origin '{}'; behind a proxy, publicMcpUrl must name that origin",
            call.request.httpMethod.value, call.request.local.remoteAddress, origin,
        )
        call.respondText(
            """{"jsonrpc":"2.0","error":{"code":-32600,"message":"Forbidden: foreign Origin"}}""",
            ContentType.Application.Json,
            HttpStatusCode.Forbidden,
        )
        finish()
    }
}

/** `scheme://host:port` of an http(s) URL with the default port filled in; null if it is not one. */
private fun originOf(url: String): String? {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host?.lowercase() ?: return null
    val port = when {
        uri.port != -1 -> uri.port
        scheme == "http" -> 80
        scheme == "https" -> 443
        else -> return null
    }
    return "$scheme://$host:$port"
}
