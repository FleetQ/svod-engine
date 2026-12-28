package dev.svod.engine

import dev.svod.engine.api.ErrorDto
import dev.svod.engine.api.FileContentDto
import dev.svod.engine.api.MemoryReviewActionDto
import dev.svod.engine.api.MemoryReviewListDto
import dev.svod.engine.api.MemoryReviewResultDto
import dev.svod.engine.core.VaultPath
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.memory.MemoryReview
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration

/** The parsed arguments of `svod-engine review`. */
internal data class ReviewArgs(
    val config: String,
    val verb: String,
    val path: String? = null,
    val revision: String? = null,
    val reason: String? = null,
    val vault: String? = null,
    val url: String? = null,
)

private const val REVIEW_USAGE =
    "usage: svod-engine review <config.json> list|show <path>|approve <path> --revision REV|" +
        "decline <path> --revision REV [--reason TEXT] [--vault <id>] [--url URL]"

private val REVIEW_OPTIONS = setOf("--vault", "--url", "--revision", "--reason")

/** Throws [IllegalArgumentException] on a usage error. The argument after show, approve or decline is always the path. */
internal fun parseReviewArgs(argv: List<String>): ReviewArgs {
    // Without a UTF-8 locale the JVM decodes other letters to U+FFFD, and a --reason would be committed that way.
    require(argv.none { '\uFFFD' in it }) {
        "an argument holds characters this locale cannot read; set LC_ALL=C.UTF-8 (or another UTF-8 locale) and run it again"
    }
    val config = requireNotNull(argv.getOrNull(0)?.takeIf { !it.startsWith("-") }) { REVIEW_USAGE }
    val verb = requireNotNull(argv.getOrNull(1)?.takeIf { it in setOf("list", "show", "approve", "decline") }) { REVIEW_USAGE }
    // In vault form: the review API compares and stores the path as sent, so `/memory/x.md` must not reach it.
    val path = if (verb == "list") null else VaultPath.of(requireNotNull(argv.getOrNull(2)) { "$verb needs a path\n$REVIEW_USAGE" }).value
    val decides = verb == "approve" || verb == "decline"
    val values = HashMap<String, String>()
    var i = if (path == null) 2 else 3
    while (i < argv.size) {
        val name = argv[i]
        require(name in REVIEW_OPTIONS && name !in values) { REVIEW_USAGE }
        require(decides || (name != "--revision" && name != "--reason")) { "$name is only for approve and decline\n$REVIEW_USAGE" }
        val value = argv.getOrNull(i + 1)?.takeIf { it.isNotBlank() && it !in REVIEW_OPTIONS }
        values[name] = requireNotNull(value) { "$name needs a value\n$REVIEW_USAGE" }
        i += 2
    }
    require(!decides || "--revision" in values) {
        "$verb needs --revision: run `svod-engine review ${printable(config)} show <path>` first; it prints the command"
    }
    return ReviewArgs(config, verb, path, values["--revision"], values["--reason"], values["--vault"], values["--url"])
}

private val WILDCARD_HOSTS = setOf("0.0.0.0", "::", "0:0:0:0:0:0:0:0", "*")
private val IPV4_LOOPBACK = Regex("""127(\.\d{1,3}){3}""")

/** Literal names only: resolving a host here would let DNS decide where the key may travel unencrypted. */
private fun isLoopbackHost(host: String): Boolean =
    host.equals("localhost", ignoreCase = true) || IPV4_LOOPBACK.matches(host) || host == "::1" || host == "0:0:0:0:0:0:0:1"

/** The App API's base URL without a trailing slash: [url] when given, else the address the config binds. */
internal fun reviewBaseUrl(config: SvodConfig, url: String?): String {
    val base = url?.trim()?.trimEnd('/') ?: run {
        val tls = config.appApiTls != null
        var host = config.host.removeSurrounding("[", "]")
        val wildcard = host.isBlank() || host in WILDCARD_HOSTS
        // A certificate names a host, seldom an address. An IPv6 loopback stays: Java resolves localhost to 127.0.0.1.
        if (tls && (wildcard || (isLoopbackHost(host) && ':' !in host))) host = "localhost" else if (wildcard) host = "127.0.0.1"
        if (':' in host) host = "[$host]"
        "${if (tls) "https" else "http"}://$host:${config.appApiPort}"
    }
    val uri = runCatching { URI(base) }.getOrNull()
    val scheme = uri?.scheme?.lowercase()
    require(
        uri != null && (scheme == "http" || scheme == "https") && !uri.host.isNullOrEmpty() &&
            (uri.port == -1 || uri.port in 1..65535) &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null,
    ) { "not a usable engine URL; pass --url as http(s)://host[:port], with a port from 1 to 65535 and without user, query or fragment" }
    require(scheme == "https" || isLoopbackHost(uri.host.removeSurrounding("[", "]"))) {
        "plain http to ${printable(uri.host)} would send the key and the note text unencrypted; use https"
    }
    return base
}

/** Characters drawn as nothing or as a blank although Unicode does not class them as format characters. */
private fun isInvisible(cp: Int): Boolean =
    cp in 0xE0000..0xE0FFF || // tags and variation selectors 17-256, which can spell out hidden text
        cp in 0xFE00..0xFE0D || cp in 0x180B..0x180D || cp == 0x180F || // other variation selectors
        cp == 0x034F || cp == 0x115F || cp == 0x1160 || cp == 0x3164 || cp == 0xFFA0 ||
        cp == 0x17B4 || cp == 0x17B5 || cp == 0x2800 || // Khmer inherent vowels, blank Braille cell
        cp == 0x2065 || cp in 0xFFF0..0xFFF8 // unassigned, but ignored when drawn

/**
 * [s] with control characters, line separators and invisible characters (bidi, zero-width, BOM, tags, variation
 * selectors, blank fillers) as visible `\uXXXX`: everything the engine sends is a client's text and could repaint the
 * terminal or hide words from the reviewer. ZWJ, ZWNJ and the text and emoji selectors (FE0E, FE0F) stay, as emoji and
 * some scripts need them. With [body], newline and tab stay and CRLF is a newline.
 */
internal fun printable(s: String, body: Boolean = false): String {
    val text = if (body) s.replace("\r\n", "\n") else s
    return buildString {
        text.codePoints().forEach { cp ->
            val hidden = Character.isISOControl(cp) || cp == 0x2028 || cp == 0x2029 || isInvisible(cp) ||
                (Character.getType(cp) == Character.FORMAT.toInt() && cp != 0x200C && cp != 0x200D)
            if (hidden && !(body && (cp == '\n'.code || cp == '\t'.code))) {
                for (c in Character.toChars(cp)) append("\\u%04x".format(c.code))
            } else {
                appendCodePoint(cp)
            }
        }
    }
}

private fun quoted(s: String): String = "'" + s.replace("'", "'\\''") + "'"

/** A command line for this run's engine, or null when a value cannot be printed exactly as it is. */
private fun command(args: ReviewArgs, verb: String, path: String, revision: String? = null): String? {
    val values = listOfNotNull(args.config, path, revision, args.vault, args.url)
    if (values.any { printable(it) != it }) return null
    return buildString {
        append("svod-engine review ${quoted(args.config)} $verb ${quoted(path)}")
        revision?.let { append(" --revision ${quoted(it)}") }
        args.vault?.let { append(" --vault ${quoted(it)}") }
        args.url?.let { append(" --url ${quoted(it)}") }
    }
}

private val reviewJson = Json { ignoreUnknownKeys = true; explicitNulls = false }

/** A refusal or failure that ends the run with exit code 1. */
private class ReviewFailed(message: String) : Exception(message)

private class ReviewClient(private val args: ReviewArgs, private val base: String, private val apiKey: String?) {
    private val http = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    private fun encoded(s: String): String = URLEncoder.encode(s, Charsets.UTF_8)

    fun <T> get(route: String, query: List<Pair<String, String>>, out: DeserializationStrategy<T>): T =
        send(route, query, null, out)

    fun <T> post(route: String, body: String, out: DeserializationStrategy<T>): T = send(route, emptyList(), body, out)

    private fun <T> send(route: String, query: List<Pair<String, String>>, body: String?, out: DeserializationStrategy<T>): T {
        val all = query + listOfNotNull(args.vault?.let { "vault" to it })
        val suffix = if (all.isEmpty()) "" else all.joinToString("&", "?") { (k, v) -> "$k=${encoded(v)}" }
        val request = HttpRequest.newBuilder(URI.create("$base$route$suffix")).timeout(Duration.ofSeconds(60))
        if (apiKey != null) {
            try {
                request.header("Authorization", "Bearer $apiKey")
            } catch (_: IllegalArgumentException) {
                // The exception's message quotes the key.
                throw ReviewFailed("SVOD_API_KEY holds characters an HTTP header cannot carry; set it to your key alone")
            }
        }
        if (body != null) request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
        val response = try {
            http.send(request.build(), HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
        } catch (e: IOException) {
            throw ReviewFailed(unreachable(e))
        }
        if (response.statusCode() != 200) throw ReviewFailed(refusal(response.statusCode(), response.body()))
        return try {
            reviewJson.decodeFromString(out, response.body())
        } catch (_: SerializationException) {
            throw ReviewFailed("unexpected answer from ${printable(base)}; is it the engine's App API?")
        }
    }

    private fun unreachable(e: IOException): String {
        val url = printable(base)
        val causes = generateSequence<Throwable>(e) { it.cause }.take(20).toList()
        if (causes.any { it is java.security.cert.CertPathBuilderException }) {
            // A JVM or app-image reads JAVA_TOOL_OPTIONS; a native binary does not, so the property names come first.
            return "the certificate of $url is not trusted; for a self-signed or private one, set the Java properties " +
                "javax.net.ssl.trustStore and javax.net.ssl.trustStorePassword to a keystore that holds it " +
                "(with the JVM build, as -D options in JAVA_TOOL_OPTIONS)"
        }
        if (causes.any { it is javax.net.ssl.SSLException }) {
            return "TLS to $url failed; pass --url with the host name in the engine's certificate"
        }
        if (e is HttpTimeoutException && e !is HttpConnectTimeoutException) {
            return "no answer from $url in time; run list to see what was applied"
        }
        return "cannot reach the engine at $url; start it with svod-engine <config.json>, or pass --url"
    }

    private fun refusal(status: Int, body: String): String {
        if (status == 401) {
            val cause = if (apiKey == null) "set SVOD_API_KEY to your personal key" else "the key in SVOD_API_KEY was not accepted"
            return "the engine refused the request (401): $cause"
        }
        val json = runCatching { reviewJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        fun field(name: String) = (json?.get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
        val error = runCatching { reviewJson.decodeFromString(ErrorDto.serializer(), body) }.getOrNull()
        if (status == 409 && error?.error != "superseded") {
            // A conflict body holds the current text, which the reviewer has not been shown: name the path only.
            val changed = field("path") ?: args.path.orEmpty()
            val again = command(args, "show", args.path.orEmpty()) ?: "show"
            return "${printable(changed)} changed since it was shown, so nothing was written; run show again: $again"
        }
        if (error == null) return "the engine answered HTTP $status"
        if (status == 409) return printable(error.message)
        return "the engine refused (HTTP $status ${printable(error.error)}): ${printable(error.message)}"
    }
}

private fun listLines(args: ReviewArgs, client: ReviewClient): List<String> {
    val list = client.get(
        "/api/v1/memory/review", listOf("limit" to MemoryReview.MAX_LIMIT.toString()), MemoryReviewListDto.serializer(),
    )
    if (list.total == 0) return listOf("review: nothing awaits review")
    val lines = ArrayList<String>()
    lines += "review: ${list.total} awaiting review, ${list.items.size} shown"
    list.items.forEach { i ->
        val who = i.agent ?: i.author ?: "?"
        val mark = if (i.needsReview) "  needs-review" else ""
        lines += "  ${i.waitDays?.let { "${it}d" } ?: "?"}  ${printable(who)}  ${printable(i.type ?: "-")}$mark  " +
            "${printable(i.path)}  ${printable(i.title)}"
    }
    val options = listOfNotNull(args.vault?.let { "--vault" to it }, args.url?.let { "--url" to it })
        .joinToString("") { (name, value) -> " $name ${quoted(printable(value))}" }
    lines += "  read one: svod-engine review ${quoted(printable(args.config))} show <path>$options"
    return lines
}

private fun showLines(args: ReviewArgs, client: ReviewClient): List<String> {
    val path = args.path!!
    // One read, so the text and the revision belong together.
    val file = client.get("/api/v1/file", listOf("path" to path), FileContentDto.serializer())
    val lines = ArrayList<String>()
    lines += "path: ${printable(file.path)}"
    lines += "revision: ${printable(file.revision)}"
    lines += "----- begin note -----"
    printable(file.content, body = true).removeSuffix("\n").split('\n').forEach { lines += "| $it" }
    lines += "----- end note -----"
    val approve = command(args, "approve", path, file.revision)
    val decline = command(args, "decline", path, file.revision)
    if (approve == null || decline == null) {
        lines += "no ready command: a value holds a control or invisible character; use the web viewer"
    } else {
        lines += "approve: $approve"
        lines += "decline: $decline"
    }
    return lines
}

private fun decisionLines(args: ReviewArgs, client: ReviewClient): List<String> {
    // Always the revision that was shown: with none, the engine would take the current one and apply to unseen text.
    val action = MemoryReviewActionDto(args.path!!, args.verb, args.revision!!, args.reason)
    val result = client.post(
        "/api/v1/memory/review", reviewJson.encodeToString(MemoryReviewActionDto.serializer(), action),
        MemoryReviewResultDto.serializer(),
    )
    return listOf("review: ${printable(result.path)} is now ${printable(result.status)} (commit ${printable(result.commit)})")
}

/**
 * Runs one `svod-engine review` call against the running engine and returns the lines and the exit code: 0 done,
 * 1 refused by the engine or engine unreachable, 2 usage or config error. It never opens the vault.
 */
internal fun reviewReport(
    argv: List<String>,
    apiKey: String? = System.getenv("SVOD_API_KEY"),
    loadConfig: (Path) -> SvodConfig = { SvodConfig.loadOrThrowValidated(it) },
): Pair<List<String>, Int> {
    fun failed(message: String?, code: Int) = listOf("svod-engine review: $message") to code
    val args: ReviewArgs
    val base: String
    try {
        args = parseReviewArgs(argv)
        base = reviewBaseUrl(loadConfig(Paths.get(args.config)), args.url)
    } catch (_: SerializationException) {
        // The parser's message quotes the config text, which may hold a token.
        return failed("cannot parse ${argv.firstOrNull()}; run svod-engine doctor", 2)
    } catch (e: IllegalArgumentException) {
        return failed(e.message, 2)
    } catch (e: IllegalStateException) {
        return failed(e.message, 2)
    } catch (e: IOException) {
        return failed("cannot read ${e.message}", 2)
    }
    val client = ReviewClient(args, base, apiKey?.trim()?.takeIf { it.isNotEmpty() })
    return try {
        when (args.verb) {
            "list" -> listLines(args, client)
            "show" -> showLines(args, client)
            else -> decisionLines(args, client)
        } to 0
    } catch (e: ReviewFailed) {
        failed(e.message, 1)
    }
}
