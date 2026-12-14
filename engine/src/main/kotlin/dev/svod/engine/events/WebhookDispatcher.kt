package dev.svod.engine.events

import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.lifecycle.SvodNode
import dev.svod.engine.security.Secrets
import dev.svod.engine.sync.RemoteGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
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
 * Operator-configured outbound webhooks. Subscribes to the [EventBus] and POSTs a small JSON body per
 * matching event: type, ts, vault, path, agent, commit. Never note content. The body is signed with
 * HMAC-SHA256 (`X-Svod-Signature: sha256=<hex>`) when the hook has a `secretRef`.
 *
 * Delivery is best-effort and never blocks a write: the bus collector only does a non-suspending
 * `trySend` into a bounded per-hook queue (oldest dropped when full), and one worker per hook delivers
 * from it on the IO dispatcher. Failures (IO error, 429, 5xx) are retried up to [maxAttempts] times with
 * doubling backoff; other 4xx are not. Redirects are not followed. Failures are logged without the URL
 * query or the secret.
 *
 * The delivery itself is a plain blocking function (not a suspend function with try/catch), which keeps
 * the GraalVM native image build happy.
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

    /** A hook with its resolved secret, the queue feeding it. */
    private class Target(val index: Int, val hook: SvodConfig.WebhookSettings, val secret: String?) {
        val queue = Channel<SvodEvent>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    }

    private val jobs = mutableListOf<Job>()
    private val targets = mutableListOf<Target>()

    fun start() {
        hooks.forEachIndexed { i, hook ->
            val secret = resolveSecret(i, hook)
            if (hook.secretRef != null && secret == null) return@forEachIndexed
            targets += Target(i, hook, secret)
        }
        if (targets.isEmpty()) return
        val active = targets.toList()
        // UNDISPATCHED: subscribe to the (replay = 0) bus before start() returns, so no event published
        // right after startup is missed.
        jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) { collectEvents(active) }
        for (t in active) jobs += scope.launch(Dispatchers.IO) { work(t) }
    }

    fun stop() {
        for (j in jobs) j.cancel()
        jobs.clear()
        for (t in targets) t.queue.close()
        targets.clear()
    }

    private fun resolveSecret(index: Int, hook: SvodConfig.WebhookSettings): String? {
        val ref = hook.secretRef ?: return null
        return try {
            Secrets.resolve(ref).takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }.also { if (it == null) log.warn("webhook #{} skipped: its secretRef could not be resolved", index) }
    }

    private suspend fun collectEvents(active: List<Target>) {
        eventBus.events.collect { ev ->
            for (t in active) if (ev.type in t.hook.events) t.queue.trySend(ev)
        }
    }

    private suspend fun work(t: Target) {
        // runInterruptible: stop() interrupts an in-flight POST or backoff sleep instead of letting it run on.
        for (ev in t.queue) runInterruptible { deliver(t.index, t.hook, t.secret, ev) }
    }

    /** Blocking: POST [ev] to [hook] with retries. Never throws. */
    internal fun deliver(index: Int, hook: SvodConfig.WebhookSettings, secret: String?, ev: SvodEvent) {
        val body = bodyFor(hook, ev).toByteArray(Charsets.UTF_8)
        val deliveryId = UUID.randomUUID().toString()
        var attempt = 0
        while (attempt < maxAttempts) {
            attempt++
            val retry = attemptOnce(index, hook, secret, ev, body, deliveryId, attempt)
            if (!retry) return
            if (attempt < maxAttempts) {
                try {
                    Thread.sleep(backoffMillis shl (attempt - 1))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    /** One POST; true when it failed in a way worth retrying. */
    private fun attemptOnce(
        index: Int, hook: SvodConfig.WebhookSettings, secret: String?, ev: SvodEvent,
        body: ByteArray, deliveryId: String, attempt: Int,
    ): Boolean {
        try {
            guard.check(hook.url)
            val builder = HttpRequest.newBuilder(URI.create(hook.url.trim()))
                .timeout(Duration.ofSeconds(hook.timeoutSeconds.toLong()))
                .header("Content-Type", "application/json")
                .header("User-Agent", "svod-engine/${SvodNode.ENGINE_VERSION}")
                .header("X-Svod-Event", ev.type)
                .header("X-Svod-Delivery", deliveryId)
            if (secret != null) builder.header("X-Svod-Signature", "sha256=" + sign(secret, body))
            val res = http.send(builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.discarding())
            val code = res.statusCode()
            if (code in 200..299) return false
            log.warn("webhook #{} got HTTP {} for {} (attempt {}/{})", index, code, ev.type, attempt, maxAttempts)
            return code == 429 || code >= 500
        } catch (e: RemoteGuard.Refused) {
            log.warn("webhook #{} refused: {}", index, e.message)
            return false
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } catch (e: Exception) {
            log.warn("webhook #{} failed for {} (attempt {}/{}): {}", index, ev.type, attempt, maxAttempts, e.javaClass.simpleName)
            return true
        }
    }

    internal fun bodyFor(hook: SvodConfig.WebhookSettings, ev: SvodEvent): String {
        val vault = str(ev.data, "vault")
        val path = str(ev.data, "path")
        // Only an agent id: a person's commit carries their display name as `author`, which is not an agent
        // and is personal data a third-party endpoint should not receive.
        val agent = str(ev.data, "agentId")
        val commit = str(ev.data, "commit")
        val obj = if (hook.format == "slack") {
            val parts = listOfNotNull(vault?.let { "vault $it" }, path?.let { "path $it" }, agent?.let { "agent $it" })
                .map(::slackEscape)
            buildJsonObject { put("text", "Svod: ${ev.type}" + if (parts.isEmpty()) "" else " (" + parts.joinToString(", ") + ")") }
        } else {
            buildJsonObject {
                put("type", ev.type)
                put("ts", ev.ts)
                vault?.let { put("vault", it) }
                path?.let { put("path", it) }
                agent?.let { put("agent", it) }
                commit?.let { put("commit", it) }
            }
        }
        return obj.toString()
    }

    private fun str(o: JsonObject, key: String): String? = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    /** Slack reads `<...>` as a link or mention (`<!channel>`); escape the control characters it documents. */
    private fun slackEscape(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    companion object {
        fun sign(secret: String, body: ByteArray): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            return mac.doFinal(body).joinToString("") { "%02x".format(it) }
        }
    }
}
