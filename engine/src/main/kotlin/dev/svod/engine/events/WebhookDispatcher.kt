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

    private class Delivery(val event: SvodEvent)

    private class Active(val index: Int, val hook: SvodConfig.WebhookSettings, val secret: ByteArray?) {
        val queue = Channel<Delivery>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    }

    fun start() {
        val active = hooks.mapIndexedNotNull { i, h ->
            val secret = try {
                h.secretRef?.let { Secrets.resolve(it).toByteArray(Charsets.UTF_8) }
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
                for (a in active) if (ev.type in a.hook.events) a.queue.trySend(Delivery(ev))
            }
        }
        for (a in active) jobs += scope.launch(Dispatchers.IO) { for (d in a.queue) deliver(a, d.event) }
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
                val code = http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode()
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
                log.warn("webhook #{} ({}): refused by denyPrivateRemotes", a.index, ev.type)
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
        val agent = str("agentId") ?: str("author")
        val commit = str("commit")
        if (hook.format == "slack") {
            val text = buildString {
                append("Svod: ").append(ev.type)
                vault?.let { append(" in ").append(it) }
                path?.let { append(" · ").append(it) }
                agent?.let { append(" · by ").append(it) }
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
        }.toString()
    }

    private fun hmacHex(key: ByteArray, data: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data).joinToString("") { "%02x".format(it) }
    }
}
