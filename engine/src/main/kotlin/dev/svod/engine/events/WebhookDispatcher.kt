package dev.svod.engine.events

import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.lifecycle.SvodNode
import dev.svod.engine.security.Secrets
import dev.svod.engine.sync.RemoteGuard
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Opt-in outbound webhooks. Subscribes to the [EventBus] and POSTs a small metadata-only JSON body
 * (type, ts, vault, path, agent, commit; never note text) to each configured URL whose `events` list
 * names the event type. With a `secretRef` the body is signed: `X-Svod-Signature: sha256=‹hex›`
 * (HMAC-SHA256 of the raw body).
 *
 * Best effort and never on the write path: the bus collector only does a non-blocking `trySend` into a
 * bounded per-hook queue (oldest dropped), and one worker per hook delivers on `Dispatchers.IO`. A
 * delivery is retried on I/O errors, 429 and 5xx up to [maxAttempts] with doubling backoff; other 4xx
 * are not retried. Failures are logged as warnings without the URL query or any secret. Redirects are
 * not followed.
 */
class WebhookDispatcher(
    private val scope: CoroutineScope,
    private val eventBus: EventBus,
    private val hooks: List<SvodConfig.WebhookSettings>,
    private val guard: RemoteGuard,
    private val http: HttpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(10))
        .build(),
    private val maxAttempts: Int = 3,
    private val backoffMillis: Long = 500,
) {
    private val log = org.slf4j.LoggerFactory.getLogger(WebhookDispatcher::class.java)
    private val jobs = mutableListOf<Job>()

    private class Active(val index: Int, val hook: SvodConfig.WebhookSettings, val secret: ByteArray?) {
        val queue = Channel<SvodEvent>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    }

    fun start() {
        val active = hooks.mapIndexedNotNull { i, h ->
            val secret = try {
                // A blank secret cannot key an HMAC (SecretKeySpec refuses it): treat it as unresolved.
                h.secretRef?.let { Secrets.resolve(it).also { s -> require(s.isNotEmpty()) }.toByteArray(Charsets.UTF_8) }
            } catch (_: Exception) {
                log.warn("webhook #{} skipped: its secretRef could not be resolved", i)
                return@mapIndexedNotNull null
            }
            Active(i, h, secret)
        }
        if (active.isEmpty()) return
        // UNDISPATCHED: the collector subscribes before start() returns, so no later event is missed.
        jobs += scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            eventBus.events.collect { ev ->
                for (a in active) if (ev.type in a.hook.events) a.queue.trySend(ev)
            }
        }
        for (a in active) jobs += scope.launch(Dispatchers.IO) { for (ev in a.queue) deliver(a, ev) }
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    private suspend fun deliver(a: Active, ev: SvodEvent) {
        val body = bodyFor(a.hook, ev).toByteArray(Charsets.UTF_8)
        val deliveryId = UUID.randomUUID().toString()
        var wait = backoffMillis
        for (attempt in 1..maxAttempts) {
            val retry = try {
                guard.check(a.hook.url)
                val req = HttpRequest.newBuilder(URI.create(a.hook.url.trim()))
                    .timeout(Duration.ofSeconds(a.hook.timeoutSeconds.toLong()))
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "svod-engine/${SvodNode.ENGINE_VERSION}")
                    .header("X-Svod-Event", ev.type)
                    .header("X-Svod-Delivery", deliveryId)
                    .apply { a.secret?.let { header("X-Svod-Signature", "sha256=" + hmacHex(it, body)) } }
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build()
                // sendAsync + await: stop() cancels an in-flight request instead of waiting out its timeout.
                val code = http.sendAsync(req, HttpResponse.BodyHandlers.discarding()).await().statusCode()
                when {
                    code in 200..299 -> return
                    code == 429 || code >= 500 -> {
                        log.warn("webhook #{} ({}) attempt {}/{}: HTTP {}", a.index, ev.type, attempt, maxAttempts, code)
                        true
                    }
                    else -> {
                        log.warn("webhook #{} ({}): HTTP {}, not retried", a.index, ev.type, code)
                        false
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: RemoteGuard.Refused) {
                // RemoteGuard messages never contain the URL.
                log.warn("webhook #{} ({}): refused by denyPrivateRemotes: {}", a.index, ev.type, e.message)
                false
            } catch (e: Exception) {
                log.warn("webhook #{} ({}) attempt {}/{}: {}", a.index, ev.type, attempt, maxAttempts, e.javaClass.simpleName)
                true
            }
            if (!retry || attempt == maxAttempts) return
            delay(wait)
            wait *= 2
        }
    }

    private fun bodyFor(hook: SvodConfig.WebhookSettings, ev: SvodEvent): String {
        val d: JsonObject = ev.data
        fun str(k: String) = (d[k] as? JsonPrimitive)?.contentOrNull
        val vault = str("vault")
        val path = str("path")
        // Only an agent id: `author` is a person's display name (App API) or "external" (file watcher).
        val agent = str("agentId")
        // sync.finished reports its commit as `head` (empty when there is none) and its outcome as `status`.
        val commit = str("commit") ?: str("head")?.takeIf { it.isNotEmpty() }
        val status = str("status")?.takeIf { ev.type == EventTypes.SYNC_FINISHED }
        if (hook.format == "slack") {
            val text = buildString {
                append("Svod: ").append(ev.type)
                vault?.let { append(" in ").append(slackEscape(it)) }
                path?.let { append(" · ").append(slackEscape(it)) }
                agent?.let { append(" · by ").append(slackEscape(it)) }
                status?.let { append(" · ").append(slackEscape(it)) }
            }
            return buildJsonObject { put("text", text) }.toString()
        }
        return buildJsonObject {
            put("type", ev.type)
            put("ts", ev.ts)
            vault?.let { put("vault", it) }
            path?.let { put("path", it) }
            agent?.let { put("agent", it) }
            commit?.let { put("commit", it) }
            status?.let { put("status", it) }
        }.toString()
    }

    /** Slack reads `<!channel>`, `<@U…>` and `<url|label>` as markup; an agent-chosen path must not ping anyone. */
    private fun slackEscape(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun hmacHex(key: ByteArray, data: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data).joinToString("") { "%02x".format(it) }
    }
}
