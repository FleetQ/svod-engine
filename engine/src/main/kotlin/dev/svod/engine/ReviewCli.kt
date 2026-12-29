package dev.svod.engine

import dev.svod.engine.api.ErrorDto
import dev.svod.engine.api.FileContentDto
import dev.svod.engine.api.MemoryReviewActionDto
import dev.svod.engine.api.MemoryReviewListDto
import dev.svod.engine.api.MemoryReviewResultDto
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.memory.MemoryReview
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.file.Paths
import java.time.Duration

/*
 * `svod-engine review`: a terminal client of the running engine's App API for the Memory review queue. It opens no
 * vault and adds no write path: approve and decline post the revision `show` printed, so text changed since is refused.
 */

private const val REVIEW_USAGE = "usage: svod-engine review <config.json> list [--vault ID] [--url URL]\n" +
    "       svod-engine review <config.json> show <path> [--vault ID] [--url URL]\n" +
    "       svod-engine review <config.json> approve|decline <path> --revision REV [--reason TEXT] [--vault ID] [--url URL]"

private class ReviewArgs(val configPath: String, val action: String, val path: String?, val options: Map<String, String>) {
    val vault: String? get() = options["--vault"]
    val url: String? get() = options["--url"]
}

private val DECISIONS = setOf("approve", "decline")

/** The argument after `show`, `approve` and `decline` is the path, taken literally. */
private fun parseReviewArgs(argv: List<String>): ReviewArgs {
    // In a C locale the JVM decodes each non-ASCII byte of an argument as U+FFFD; a reason would be stored like that.
    require(argv.none { '\uFFFD' in it }) {
        "an argument holds characters this locale cannot decode; set LC_ALL=C.UTF-8 and run it again"
    }
    require(argv.size >= 2 && !argv[0].startsWith("-")) { "a config file and list, show, approve or decline are needed" }
    val action = argv[1]
    require(action == "list" || action == "show" || action in DECISIONS) { "the action must be list, show, approve or decline" }
    val path = if (action == "list") null else requireNotNull(argv.getOrNull(2)) { "$action needs the note's path" }
    val allowed = setOf("--vault", "--url") + if (action in DECISIONS) setOf("--revision", "--reason") else emptySet()
    val options = LinkedHashMap<String, String>()
    var i = if (path == null) 2 else 3
    while (i < argv.size) {
        val name = argv[i]
        require(name in allowed) { "unknown option or argument for $action: ${oneLine(name)}" }
        val value = argv.getOrNull(i + 1)?.takeIf { it.isNotBlank() && !it.startsWith("--") }
        require(value != null) { "$name needs a value" }
        require(options.put(name, value) == null) { "$name is given twice" }
        i += 2
    }
    require(action !in DECISIONS || "--revision" in options) {
        "$action needs --revision: read the note with `svod-engine review <config.json> show <path>` and use the revision it prints"
    }
    return ReviewArgs(argv[0], action, path, options)
}

private fun isLoopbackHost(host: String): Boolean {
    val h = host.lowercase().removePrefix("[").removeSuffix("]")
    return h == "localhost" || h == "::1" || h == "0:0:0:0:0:0:0:1" || Regex("127(\\.\\d{1,3}){3}").matches(h)
}

/** The App API base URL that [config] says the engine listens on. */
internal fun reviewBaseUrl(config: SvodConfig): String {
    val tls = config.appApiTls != null
    val bare = config.host.removePrefix("[").removeSuffix("]")
    val wildcard = bare == "0.0.0.0" || bare == "::" || bare == "0:0:0:0:0:0:0:0"
    val host = when {
        tls && (wildcard || isLoopbackHost(bare)) -> "localhost"
        wildcard -> "127.0.0.1"
        ':' in bare -> "[$bare]"
        else -> bare
    }
    require(config.appApiPort != 0) { "appApiPort is 0 (a random port); pass --url" }
    return checkedBaseUrl("${if (tls) "https" else "http"}://$host:${config.appApiPort}")
}

/** [text] (`--url` or the config's address) without a trailing slash, if the key and note text may be sent there. */
private fun checkedBaseUrl(text: String): String {
    val uri = runCatching { URI(text) }.getOrNull()
    val scheme = uri?.scheme?.lowercase()
    require(
        uri != null && (scheme == "http" || scheme == "https") && !uri.host.isNullOrEmpty() &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null,
    ) { "the engine URL must be http(s)://host[:port] without user, query or fragment" }
    require(scheme == "https" || isLoopbackHost(uri.host)) {
        "plain http to another machine would send the key and the note text unencrypted; use https"
    }
    return text.trimEnd('/')
}

/** The engine refused or could not be reached: exit code 1. */
private class ReviewFailure(message: String) : Exception(message)

private class ReviewClient(private val base: String, private val apiKey: String?, private val configPath: String) {
    private val http = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    fun send(pathAndQuery: String, body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create(base + pathAndQuery)).timeout(Duration.ofSeconds(60))
        if (body != null) request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
        if (apiKey != null) {
            try {
                request.header("Authorization", "Bearer $apiKey")
            } catch (_: IllegalArgumentException) {
                // The JDK's message quotes the value, which is the key.
                throw ReviewFailure("SVOD_API_KEY holds characters that cannot be sent in a header")
            }
        }
        return try {
            http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        } catch (e: IOException) {
            val causes = generateSequence<Throwable>(e) { it.cause }.take(10).toList()
            throw ReviewFailure(
                when {
                    causes.any { it is javax.net.ssl.SSLException } ->
                        "TLS failed for $base (${e.message}); pass --url with the host name in the certificate"
                    causes.any { it is ConnectException || it is HttpConnectTimeoutException } ->
                        "cannot connect to $base; start the engine first: svod-engine ${shellQuote(configPath)}"
                    causes.any { it is HttpTimeoutException } ->
                        "no answer from $base in time" + if (body != null) "; run list to see whether it was applied" else ""
                    else -> "cannot talk to the engine at $base: ${e.message ?: e.javaClass.simpleName}"
                },
            )
        }
    }
}

private val reviewJson = Json { ignoreUnknownKeys = true }

private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, body: String): T? =
    try {
        reviewJson.decodeFromString(serializer, body)
    } catch (_: IllegalArgumentException) { // SerializationException is one
        null
    }

private fun <T> ok(serializer: kotlinx.serialization.KSerializer<T>, response: HttpResponse<String>, keySent: Boolean): T {
    val status = response.statusCode()
    if (status == 200) {
        return decode(serializer, response.body())
            ?: throw ReviewFailure("unexpected answer from the server; is the URL the engine's App API?")
    }
    if (status == 401) {
        throw ReviewFailure(
            if (keySent) "the engine did not accept the key in SVOD_API_KEY (401)"
            else "the engine needs a personal API key (401): set SVOD_API_KEY",
        )
    }
    val message = decode(ErrorDto.serializer(), response.body())?.let {
        if (it.error == "not_found") "not found: ${it.message}" else it.message
    }
    throw ReviewFailure(message ?: "the server answered HTTP $status")
}

/** Combining grapheme joiner and the Hangul fillers: they print as nothing or a blank but are not format characters. */
private val INVISIBLE = setOf(0x034F, 0x115F, 0x1160, 0x3164, 0xFFA0)

/**
 * Whether [codePoint] could hide text or move the cursor: controls, line and paragraph separators and format
 * characters (bidi, zero-width, BOM, tags), and the invisible characters Unicode files under other categories. ZWNJ, ZWJ
 * and the variation selectors U+FE00 to U+FE0F stay, which emoji and some scripts need.
 */
private fun unsafe(codePoint: Int): Boolean =
    Character.isISOControl(codePoint) || codePoint == 0x2028 || codePoint == 0x2029 ||
        codePoint in 0xE0100..0xE01EF || // variation selectors supplement: can carry a whole hidden text
        codePoint in INVISIBLE ||
        (Character.getType(codePoint) == Character.FORMAT.toInt() && codePoint != 0x200C && codePoint != 0x200D)

/** [s] with unsafe characters as visible `\uXXXX`; with [body], newlines and tabs stay and CRLF is a newline. */
private fun sanitize(s: String, body: Boolean): String = buildString {
    val text = if (body) s.replace("\r\n", "\n") else s
    text.codePoints().forEach { cp ->
        if (unsafe(cp) && !(body && (cp == '\n'.code || cp == '\t'.code))) {
            for (unit in Character.toChars(cp)) append("\\u%04x".format(unit.code))
        } else {
            appendCodePoint(cp)
        }
    }
}

private fun oneLine(s: String): String = sanitize(s, body = false)

private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

/** The command line for [words] after `svod-engine review`, or null when one holds a character a shell copy would lose. */
private fun reviewCommand(vararg words: Pair<String, Boolean>): String? {
    if (words.any { (word, _) -> word.codePoints().anyMatch(::unsafe) }) return null
    return "svod-engine review " + words.joinToString(" ") { (word, quoted) -> if (quoted) shellQuote(word) else word }
}

private fun value(s: String) = s to true
private fun word(s: String) = s to false

/** `--vault` and `--url` as given, so that a printed command reaches the same queue. */
private fun target(args: ReviewArgs): Array<Pair<String, Boolean>> =
    listOf("--vault", "--url").flatMap { name ->
        args.options[name]?.let { listOf(word(name), value(it)) } ?: emptyList()
    }.toTypedArray()

private fun vaultQuery(args: ReviewArgs, first: String): String =
    args.vault?.let { "${first}vault=${URLEncoder.encode(it, Charsets.UTF_8)}" } ?: ""

private fun listLines(client: ReviewClient, args: ReviewArgs, keySent: Boolean): List<String> {
    val response = client.send("/api/v1/memory/review?limit=${MemoryReview.MAX_LIMIT}" + vaultQuery(args, "&"))
    val queue = ok(MemoryReviewListDto.serializer(), response, keySent)
    if (queue.total == 0) return listOf("review: nothing awaits review")
    val lines = ArrayList<String>()
    lines += "review: ${queue.total} awaiting review, ${queue.items.size} shown"
    for (item in queue.items) {
        val fields = listOfNotNull(
            item.waitDays?.let { "${it}d" } ?: "-",
            item.agent ?: item.author ?: "-",
            item.type ?: "-",
            "needs-review".takeIf { item.needsReview },
            item.path,
            item.title,
        )
        lines += "  " + fields.joinToString("  ", transform = ::oneLine)
    }
    val show = reviewCommand(value(args.configPath), word("show"), word("<path>"), *target(args))
    if (show != null) lines += "read one with: $show"
    return lines
}

private fun showLines(client: ReviewClient, args: ReviewArgs, keySent: Boolean): List<String> {
    // One read, so the text and the revision belong together.
    val response = client.send("/api/v1/file?path=${URLEncoder.encode(args.path, Charsets.UTF_8)}" + vaultQuery(args, "&"))
    val file = ok(FileContentDto.serializer(), response, keySent)
    val lines = ArrayList<String>()
    lines += "path: ${oneLine(file.path)}"
    lines += "revision: ${oneLine(file.revision)}"
    lines += "---- note starts (each of its lines begins with \"| \") ----"
    sanitize(file.content, body = true).removeSuffix("\n").split("\n").forEach { lines += "| $it" }
    lines += "---- note ends ----"
    for (action in listOf("approve", "decline")) {
        val command = reviewCommand(
            value(args.configPath), word(action), value(file.path), word("--revision"), value(file.revision), *target(args),
        )
        if (command == null) {
            lines += "no ready command: the path or an argument holds hidden characters"
            break
        }
        lines += "$action:"
        lines += "  $command"
    }
    return lines
}

private fun decideLines(client: ReviewClient, args: ReviewArgs, keySent: Boolean): List<String> {
    val path = args.path!!
    val request = MemoryReviewActionDto(path, args.action, args.options.getValue("--revision"), args.options["--reason"])
    val response = client.send(
        "/api/v1/memory/review" + vaultQuery(args, "?"),
        reviewJson.encodeToString(MemoryReviewActionDto.serializer(), request),
    )
    if (response.statusCode() == 409 && decode(ErrorDto.serializer(), response.body()) == null) {
        // A revision conflict: its body holds the new text, which is not printed here; `show` does that.
        throw ReviewFailure(
            "${oneLine(path)} changed since it was shown, so it was not ${args.action}d; run show again and read the new text",
        )
    }
    val result = ok(MemoryReviewResultDto.serializer(), response, keySent)
    return listOf(oneLine("review: ${args.action}d ${result.path}: status ${result.status}, commit ${result.commit}"))
}

/**
 * Runs `svod-engine review` with [argv] and returns the lines to print and the exit code: 0 done, 1 refused by the
 * engine or the engine unreachable, 2 usage or config error. [apiKey] is `SVOD_API_KEY`; it is never printed.
 */
internal fun reviewReport(argv: List<String>, apiKey: String? = null): Pair<List<String>, Int> {
    fun usageError(message: String) = listOf("svod-engine review: ${oneLine(message)}") to 2
    val args = try {
        parseReviewArgs(argv)
    } catch (e: IllegalArgumentException) {
        return (usageError(e.message.orEmpty()).first + REVIEW_USAGE.split("\n")) to 2
    }
    val base = try {
        // Only the address comes from the config. A shared engine's config is owner-only, so with --url it is not read.
        args.url?.let(::checkedBaseUrl) ?: reviewBaseUrl(SvodConfig.loadOrThrowValidated(Paths.get(args.configPath)))
    } catch (_: kotlinx.serialization.SerializationException) {
        // The parser's message quotes the config text, which may hold a token.
        return usageError("cannot parse ${args.configPath}; run svod-engine doctor")
    } catch (e: IllegalArgumentException) {
        return usageError(e.message.orEmpty())
    } catch (e: IllegalStateException) {
        return usageError(e.message.orEmpty())
    } catch (e: IOException) {
        return usageError("cannot read ${e.message}")
    }
    val key = apiKey?.trim()?.takeIf { it.isNotEmpty() }
    return try {
        val client = ReviewClient(base, key, args.configPath)
        when (args.action) {
            "list" -> listLines(client, args, key != null)
            "show" -> showLines(client, args, key != null)
            else -> decideLines(client, args, key != null)
        } to 0
    } catch (e: ReviewFailure) {
        listOf("svod-engine review: ${oneLine(e.message.orEmpty())}") to 1
    }
}
