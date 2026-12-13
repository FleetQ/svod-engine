package dev.svod.engine.events

import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.lifecycle.SvodNode
import dev.svod.engine.security.Secrets
import dev.svod.engine.sync.RemoteGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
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

/**
 * Opt-in outbound webhooks ([SvodConfig.webhooks]). Subscribes to the [EventBus] and POSTs each subscribed
 * event to its hook as a small JSON body carrying metadata only — `type`, `ts`, `vault`, `path`, `agent`
 * (the agent id, else the author) and `commit`; never note text. With `format: slack` the body is
 * `{"text": …}` for a Slack incoming webhook. With a `secretRef` the body is signed:
 * `X-Svod-Signature: sha256=<hex HMAC-SHA256 of the raw body>`.
 *
 * Delivery never blocks a write: the bus collector only matches the type and offers the event to a bounded
 * per-hook queue (oldest dropped when full); one worker per hook does the network IO. 429, 5xx and IO
 * errors are retried with doubling backoff up to [maxAttempts]; other statuses are final. Redirects are not
 * followed. With `denyPrivateRemotes` every attempt first passes [RemoteGuard.check] (https, public DNS host);
 * unlike git transport there is no connect-time address pinning, so DNS rebinding is a documented limit.
 * Failures are logged as WARN naming the hook by index and host only (a URL path or query may hold a
 * token), never the secret, and nothing is thrown. Best-effort, like the bus itself: nothing is persisted.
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
    private val secretResolver: (String) -> String = Secrets::resolve,
) {
    private val log = LoggerFactory.getLogger(WebhookDispatcher::class.java)
    private val jobs = mutableListOf<Job>()

    private class Active(val hook: SvodConfig.WebhookSettings, val secret: ByteArray?, val label: String) {
        val events = hook.events.toSet()
        val queue = Channel<SvodEvent>(QUEUE_CAPACITY, BufferOverflow.DROP_OLDEST)
    }

    /** Resolves secrets once and starts the collector and one worker per usable hook. Never throws for a bad hook. */
    @Synchronized
    fun start() {
        if (jobs.isNotEmpty()) return
        val active = hooks.mapIndexedNotNull { i, h ->
            val label = "webhook #$i (${hostOf(h.url)})"
            val secret = h.secretRef?.let { ref ->
                val resolved = runCatching { secretResolver(ref) }.getOrNull()
                if (resolved.isNullOrEmpty()) {
                    log.warn("{} skipped: its secretRef could not be resolved", label)
                    return@mapIndexedNotNull null
                }
                resolved.toByteArray(Charsets.UTF_8)
            }
            Active(h, secret, label)
        }
        if (active.isEmpty()) return
        for (a in active) {
            jobs += scope.launch(Dispatchers.IO) { for (ev in a.queue) deliver(a, ev) }
        }
        // UNDISPATCHED: subscribed before start() returns, so no event published after it is missed.
        jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            eventBus.events.collect { ev -> for (a in active) if (ev.type in a.events) a.queue.trySend(ev) }
        }
        log.info("webhooks: {} hook(s) active", active.size)
    }

    @Synchronized
    fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    private suspend fun deliver(a: Active, ev: SvodEvent) {
        val body = (if (a.hook.format == "slack") slackBody(ev) else jsonBody(ev)).toString().toByteArray(Charsets.UTF_8)
        val request = try {
            HttpRequest.newBuilder(URI(a.hook.url.trim()))
                .timeout(Duration.ofSeconds(a.hook.timeoutSeconds.toLong()))
                .header("Content-Type", "application/json")
                .header("User-Agent", "svod-engine/${SvodNode.ENGINE_VERSION}")
                .header("X-Svod-Event", ev.type)
                .header("X-Svod-Delivery", UUID.randomUUID().toString())
                .apply { a.secret?.let { header("X-Svod-Signature", "sha256=" + hmacHex(it, body)) } }
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build()
        } catch (_: Exception) {
            log.warn("{}: {} not delivered: the url is not usable", a.label, ev.type)
            return
        }
        var wait = backoffMillis
        for (attempt in 1..maxAttempts) {
            val failure: String = try {
                guard.check(a.hook.url)
                // Async + await: stop() cancels an in-flight request instead of leaving it blocking an IO thread.
                val code = http.sendAsync(request, HttpResponse.BodyHandlers.discarding()).await().statusCode()
                when {
                    code in 200..299 -> return
                    code == 429 || code >= 500 -> "HTTP $code"
                    else -> {
                        log.warn("{}: {} refused with HTTP {} (not retried)", a.label, ev.type, code)
                        return
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RemoteGuard.Refused) {
                log.warn("{}: {} not delivered: {}", a.label, ev.type, e.message)
                return
            } catch (e: Exception) {
                e.javaClass.simpleName
            }
            if (attempt == maxAttempts) {
                log.warn("{}: {} not delivered after {} attempt(s): {}", a.label, ev.type, attempt, failure)
                return
            }
            delay(wait)
            wait *= 2
        }
    }

    companion object {
        const val QUEUE_CAPACITY = 256

        /** The JSON body: metadata only, whatever else the event carries. */
        fun jsonBody(ev: SvodEvent): JsonObject = buildJsonObject {
            put("type", ev.type)
            put("ts", ev.ts)
            for (k in listOf("vault", "path")) str(ev.data, k)?.let { put(k, it) }
            (str(ev.data, "agentId") ?: str(ev.data, "author"))?.let { put("agent", it) }
            str(ev.data, "commit")?.let { put("commit", it) }
        }

        /**
         * A Slack incoming-webhook body: one line of the same metadata. Values are escaped (`&`, `<`, `>`) so
         * an agent-chosen note path such as `notes/<!channel>.md` cannot become a mention or a spoofed link.
         */
        fun slackBody(ev: SvodEvent): JsonObject {
            val d = jsonBody(ev)
            fun s(k: String) = (d[k] as? JsonPrimitive)?.content
                ?.replace("&", "&amp;")?.replace("<", "&lt;")?.replace(">", "&gt;")
            val text = buildString {
                append("Svod ").append(ev.type)
                s("path")?.let { append(": ").append(it) }
                s("vault")?.let { append(" in ").append(it) }
                s("agent")?.let { append(" by ").append(it) }
                s("commit")?.let { append(" (").append(it.take(12)).append(')') }
            }
            return buildJsonObject { put("text", text) }
        }

        fun hmacHex(secret: ByteArray, body: ByteArray): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret, "HmacSHA256"))
            return mac.doFinal(body).joinToString("") { "%02x".format(it) }
        }

        private fun str(data: JsonObject, key: String): String? =
            (data[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        /** Only the host, for logs: a webhook's path or query may carry its token. */
        private fun hostOf(url: String): String = runCatching { URI(url.trim()).host }.getOrNull() ?: "invalid url"
    }
}
