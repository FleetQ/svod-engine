package dev.svod.engine.events

import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.sync.RemoteGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.cancellation.CancellationException

/**
 * Opt-in outbound webhooks (config `webhooks`). Subscribes to the [EventBus] and POSTs a small
 * metadata-only JSON body — `{type, ts, vault?, path?, agent?, commit?}`, never note text — to each
 * hook that lists the event's type; `format: slack` sends `{text}` instead. With a `secretRef` the
 * body is signed: `X-Svod-Signature: sha256=<hex HMAC-SHA256 of the body>`.
 *
 * Delivery never blocks a write: the one collector only matches the type and hands the event to a
 * bounded per-hook queue (oldest dropped when full); a worker per hook does the HTTP on
 * [Dispatchers.IO], retrying IO errors, 429 and 5xx with doubling backoff up to [maxAttempts].
 * Failures are logged as WARN with only the url's scheme and host (never its path, query or the
 * secret) and never thrown. Redirects are
 * not followed; with `denyPrivateRemotes` every request first passes [guard] (no TLS address pinning).
 */
class WebhookDispatcher(
    private val scope: CoroutineScope,
    private val eventBus: EventBus,
    private val hooks: List<SvodConfig.WebhookSettings>,
    private val guard: RemoteGuard = RemoteGuard.OFF,
    private val http: HttpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(10))
        .build(),
    private val maxAttempts: Int = 3,
    private val backoffMillis: Long = 500,
) {
    private val log = LoggerFactory.getLogger(WebhookDispatcher::class.java)
    private val jobs = mutableListOf<Job>()

    private class Active(val index: Int, val hook: SvodConfig.WebhookSettings, val secret: ByteArray?) {
        val events = hook.events.toSet()
        val queue = Channel<SvodEvent>(QUEUE_CAPACITY, BufferOverflow.DROP_OLDEST)
        /** scheme://host[:port] for logs, computed once. */
        val target = safeUrl(hook.url)
    }

    /** Resolve secrets, then subscribe; returns once the collector is subscribed. */
    @Synchronized
    fun start() {
        if (jobs.isNotEmpty()) return
        val active = hooks.mapIndexedNotNull { i, h ->
            val secret = h.secretRef?.let { ref ->
                // A blank secret cannot key an HMAC (SecretKeySpec refuses an empty key): skip the hook
                // rather than fail every delivery or send it unsigned.
                val resolved = try { dev.svod.engine.security.Secrets.resolve(ref) } catch (e: Exception) { null }
                if (resolved.isNullOrEmpty()) {
                    log.warn("webhook #{} skipped: its secretRef cannot be resolved or is empty", i)
                    return@mapIndexedNotNull null
                }
                resolved.toByteArray(Charsets.UTF_8)
            }
            Active(i, h, secret)
        }
        if (active.isEmpty()) return
        for (a in active) {
            jobs += scope.launch(Dispatchers.IO) { for (ev in a.queue) deliver(a, ev) }
        }
        // UNDISPATCHED: the SharedFlow subscription exists before start() returns, so an event
        // published right after start (e.g. engine.status ready) is not missed.
        jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            eventBus.events.collect { ev ->
                for (a in active) if (ev.type in a.events) a.queue.trySend(ev)
            }
        }
    }

    @Synchronized
    fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    private suspend fun deliver(a: Active, ev: SvodEvent) {
        val body = bodyFor(a.hook.format, ev).toString().toByteArray(Charsets.UTF_8)
        val target = a.target
        val request = try {
            HttpRequest.newBuilder(URI(a.hook.url.trim()))
                .timeout(Duration.ofSeconds(a.hook.timeoutSeconds.toLong()))
                .header("Content-Type", "application/json")
                .header("User-Agent", "svod-engine/${dev.svod.engine.lifecycle.SvodNode.ENGINE_VERSION}")
                .header("X-Svod-Event", ev.type)
                .header("X-Svod-Delivery", UUID.randomUUID().toString())
                .apply { a.secret?.let { header("X-Svod-Signature", "sha256=" + hmacHex(it, body)) } }
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build()
        } catch (e: Exception) {
            log.warn("webhook #{} ({}) {}: invalid request: {}", a.index, target, ev.type, e.javaClass.simpleName)
            return
        }
        var wait = backoffMillis
        for (attempt in 1..maxAttempts) {
            val retry: Boolean = try {
                guard.check(a.hook.url)
                val status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
                when {
                    status in 200..299 -> return
                    status == 429 || status >= 500 -> {
                        log.warn("webhook #{} ({}) {}: HTTP {} (attempt {}/{})", a.index, target, ev.type, status, attempt, maxAttempts)
                        true
                    }
                    else -> {
                        log.warn("webhook #{} ({}) {}: HTTP {}, not retried", a.index, target, ev.type, status)
                        false
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RemoteGuard.Refused) {
                log.warn("webhook #{} ({}) {}: refused by denyPrivateRemotes: {}", a.index, target, ev.type, e.message)
                false
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (e: Exception) {
                log.warn("webhook #{} ({}) {}: {} (attempt {}/{})", a.index, target, ev.type, e.javaClass.simpleName, attempt, maxAttempts)
                true
            }
            if (!retry || attempt == maxAttempts) return
            delay(wait)
            wait *= 2
        }
    }

    companion object {
        const val QUEUE_CAPACITY = 256

        /** The delivered body: metadata only, never note text. */
        internal fun bodyFor(format: String, ev: SvodEvent): JsonObject {
            fun str(key: String) = (ev.data[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val vault = str("vault")
            val path = str("path")
            val agent = str("agentId") ?: str("author")
            val commit = str("commit")
            if (format == "slack") {
                // Slack reads `<…>` as a mention or link (`<!channel>`, `<https://x|label>`): a note path is
                // agent-chosen, so escape its control characters as Slack documents.
                fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                val text = buildString {
                    append("Svod: ").append(esc(ev.type))
                    vault?.let { append(" in vault '").append(esc(it)).append('\'') }
                    path?.let { append(": ").append(esc(it)) }
                    agent?.let { append(" by ").append(esc(it)) }
                    commit?.let { append(" (commit ").append(esc(it.take(12))).append(')') }
                }
                return buildJsonObject { put("text", text) }
            }
            return buildJsonObject {
                put("type", ev.type)
                put("ts", ev.ts)
                vault?.let { put("vault", it) }
                path?.let { put("path", it) }
                agent?.let { put("agent", it) }
                commit?.let { put("commit", it) }
            }
        }

        internal fun hmacHex(secret: ByteArray, body: ByteArray): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret, "HmacSHA256"))
            return mac.doFinal(body).joinToString("") { "%02x".format(it) }
        }

        /**
         * scheme://host[:port] of [url] for logs. The path is left out too: chat webhooks (Slack)
         * carry their token in it.
         */
        private fun safeUrl(url: String): String = try {
            val u = URI(url.trim())
            "${u.scheme}://${u.host}${if (u.port >= 0) ":${u.port}" else ""}"
        } catch (_: Exception) {
            "<invalid url>"
        }
    }
}
