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
 * Posts selected [EventBus] events to operator-configured URLs. The body is metadata only (type, ts,
 * vault, path, agent, commit), never note text. Delivery is best-effort: each hook has a bounded queue
 * (oldest dropped) and its own worker, so a slow or dead receiver never blocks a write. A failed
 * delivery is tried up to [maxAttempts] times in all; nothing is thrown. Logs never contain the URL query or a secret.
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
    private val log = LoggerFactory.getLogger(WebhookDispatcher::class.java)
    private val jobs = mutableListOf<Job>()

    private class Target(val index: Int, val hook: SvodConfig.WebhookSettings, val secret: String?) {
        val queue = Channel<SvodEvent>(256, BufferOverflow.DROP_OLDEST)
    }

    fun start() {
        val targets = hooks.mapIndexedNotNull { i, h ->
            val secret = try {
                h.secretRef?.let { Secrets.resolve(it).also { s -> check(s.isNotEmpty()) } }
            } catch (_: Exception) {
                log.warn("webhook #{} skipped: its secretRef cannot be resolved", i)
                return@mapIndexedNotNull null
            }
            Target(i, h, secret)
        }
        if (targets.isEmpty()) return
        for (t in targets) jobs += scope.launch(Dispatchers.IO) { for (e in t.queue) deliver(t, e) }
        jobs += scope.launch {
            eventBus.events.collect { e ->
                for (t in targets) if (e.type in t.hook.events) t.queue.trySend(e)
            }
        }
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    internal fun body(hook: SvodConfig.WebhookSettings, e: SvodEvent): String {
        fun str(k: String) = (e.data[k] as? JsonPrimitive)?.contentOrNull
        // The agent id, else the commit's author (a person's App API write, or "external" from the watcher).
        val agent = str("agentId") ?: str("author")
        if (hook.format == "slack") {
            val where = listOfNotNull(str("vault"), str("path")).joinToString(":")
            val text = "Svod: ${e.type}" + (if (where.isNotEmpty()) " $where" else "") + (agent?.let { " by $it" } ?: "")
            return buildJsonObject { put("text", slackEscape(text)) }.toString()
        }
        val obj: JsonObject = buildJsonObject {
            put("type", e.type)
            put("ts", e.ts)
            str("vault")?.let { put("vault", it) }
            str("path")?.let { put("path", it) }
            agent?.let { put("agent", it) }
            str("commit")?.let { put("commit", it) }
        }
        return obj.toString()
    }

    /** Slack treats `<...>` as a mention/link (`<!channel>`); an agent-chosen path must stay plain text. */
    private fun slackEscape(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    internal fun sign(secret: String, payload: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return "sha256=" + mac.doFinal(payload).joinToString("") { "%02x".format(it) }
    }

    private suspend fun deliver(t: Target, e: SvodEvent) {
        val payload = body(t.hook, e).toByteArray(Charsets.UTF_8)
        // The request is immutable, so it (and its signature) is built once and reused by every attempt.
        val req = try {
            HttpRequest.newBuilder(URI.create(t.hook.url.trim()))
                .timeout(Duration.ofSeconds(t.hook.timeoutSeconds.toLong()))
                .header("Content-Type", "application/json")
                .header("User-Agent", "svod-engine/${SvodNode.ENGINE_VERSION}")
                .header("X-Svod-Event", e.type)
                .header("X-Svod-Delivery", UUID.randomUUID().toString())
                .apply { t.secret?.let { header("X-Svod-Signature", sign(it, payload)) } }
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                .build()
        } catch (x: Exception) {
            log.warn("webhook #{} skipped {}: {}", t.index, e.type, x.javaClass.simpleName)
            return
        }
        var wait = backoffMillis
        for (attempt in 1..maxAttempts) {
            val retry = try {
                guard.check(t.hook.url)
                // sendAsync + await, so stop() cancels an in-flight request instead of waiting out its timeout.
                val code = http.sendAsync(req, HttpResponse.BodyHandlers.discarding()).await().statusCode()
                if (code in 200..299) return
                log.warn("webhook #{} got HTTP {} for {} (attempt {}/{})", t.index, code, e.type, attempt, maxAttempts)
                code == 429 || code >= 500
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (x: RemoteGuard.Refused) {
                log.warn("webhook #{} refused: {}", t.index, x.message)
                return
            } catch (x: Exception) {
                log.warn("webhook #{} delivery of {} failed: {} (attempt {}/{})", t.index, e.type, x.javaClass.simpleName, attempt, maxAttempts)
                true // an IO error or timeout is retried
            }
            if (!retry || attempt == maxAttempts) return
            delay(wait)
            wait *= 2
        }
    }
}
