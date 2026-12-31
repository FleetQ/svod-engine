package dev.svod.engine.security

import dev.svod.engine.core.Author
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.core.WriteOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecretScannerTest {

    private val scanner = SecretScanner(enabled = true)

    // Fixtures are assembled at runtime so this source file holds no committed secret literal.
    // (We deliberately exercise the non-AWS/non-GitHub rules here so the repo's own pre-commit
    //  secret hook stays happy; the AWS/GitHub rules share the identical code path.)
    @Test
    fun `detects high-confidence secrets`() {
        val jwt = "jwt ey" + "Jhdrhdrhdr.ey" + "Jbodybodyb.signaturepartx"
        val assign = "api_key = \"" + "abcd1234efgh5678ijkl9012mnop\""
        assertTrue(scanner.scan(BEGIN_RSA + "\nMIIabc\n" + END_RSA).any { it.rule == "private-key" })
        assertTrue(scanner.scan(jwt).any { it.rule == "jwt" })
        assertTrue(scanner.scan(assign).any { it.rule == "private-key-assignment" })
    }

    @Test
    fun `prose and normal markdown are clean`() {
        assertEquals(emptyList(), scanner.scan("# Notes\nThe secret to good tea is patience and water just off the boil."))
        assertEquals(emptyList(), scanner.scan("My password manager keeps tokens; I love writing about API design."))
    }

    // ---- private-key: a real key, not the bare header line (08.10.2026: a session note quoting the
    //      header in a code review sat quarantined for 4 days) ----

    @Test
    fun `the private-key header alone in prose is not a key`() {
        // What the quarantined session note held: the header quoted as a string, on two lines, no body, no END.
        val review = "Redaction check: the scrubber must catch\n" + BEGIN + "\nbefore the note is written.\n" +
            "Also the inline form `" + BEGIN + "` and " + BEGIN_RSA + " blocks are covered.\n"
        assertEquals(emptyList(), scanner.scan(review).filter { it.rule == "private-key" })
        assertEquals(emptyList(), scanner.scan(BEGIN).filter { it.rule == "private-key" })
        assertEquals(emptyList(), scanner.scan(BEGIN + "\n" + END).filter { it.rule == "private-key" })
        assertEquals(emptyList(), scanner.scan(BEGIN + " and " + END + " lines").filter { it.rule == "private-key" })
    }

    @Test
    fun `a real PEM private key is caught at its BEGIN line`() {
        val pem = pem("PRIVATE KEY", realKeyDer())
        val note = "# Server\nsome text\n$pem\nmore text\n"
        assertEquals(listOf(SecretScanner.Finding("private-key", 3)), scanner.scan(note).filter { it.rule == "private-key" })
    }

    @Test
    fun `a key body without its END line is still caught`() {
        val truncated = pem("RSA PRIVATE KEY", realKeyDer()).lines().take(4).joinToString("\n")
        assertTrue(scanner.scan("pasted:\n$truncated\n").any { it.rule == "private-key" && it.line == 2 })
    }

    @Test
    fun `a short BEGIN-END block is caught`() {
        assertTrue(scanner.scan(BEGIN + "\nMIIabc\n" + END).any { it.rule == "private-key" })
        assertTrue(scanner.scan(BEGIN + "MIIabcDEFghiJKLmnoPQR" + END).any { it.rule == "private-key" })
    }

    @Test
    fun `an encrypted PEM with headers and an OpenSSH key are caught`() {
        val body = pem("RSA PRIVATE KEY", realKeyDer()).lines()
        val encrypted = (listOf(body.first(), "Proc-Type: 4,ENCRYPTED", "DEK-Info: AES-128-CBC,0123456789ABCDEF", "") + body.drop(1)).joinToString("\n")
        assertTrue(scanner.scan(encrypted).any { it.rule == "private-key" && it.line == 1 })
        val openssh = pem("OPENSSH PRIVATE KEY", realKeyDer(), width = 70)
        assertTrue(scanner.scan(openssh).any { it.rule == "private-key" })
    }

    @Test
    fun `a key inlined with escaped newlines (service-account JSON) is caught`() {
        val b64 = java.util.Base64.getEncoder().encodeToString(realKeyDer())
        val json = "{\"private_key\": \"" + BEGIN + "\\n" + b64.chunked(64).joinToString("\\n") + "\\n" + END + "\\n\"}"
        assertEquals(1, json.lines().size)
        assertTrue(scanner.scan(json).any { it.rule == "private-key" && it.line == 1 })
    }

    @Test
    fun `disabled scanner finds nothing`() {
        assertEquals(emptyList(), SecretScanner(enabled = false).scan("-----BEGIN PRIVATE KEY-----\nx"))
    }

    @Test
    fun `engine refuses to commit a leaked secret`() = runBlocking {
        val root = Files.createTempDirectory("svod-secret-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        SvodEngine.open(root, scope, SecretScanner(enabled = true)).use { e ->
            val secret = "token ey" + "Jhdrhdrhdr.ey" + "Jbodybodyb.signaturepartx"
            val out = e.write("notes/creds.md", secret, expectedRevision = null, author = Author("a", "a@x"))
            assertTrue(out is WriteOutcome.Blocked, "got $out")
            assertTrue((out as WriteOutcome.Blocked).findings.any { it.contains("jwt") })
            // nothing was committed
            assertNull(e.read("notes/creds.md"))
            assertEquals(emptyList(), e.history("notes/creds.md"))
        }
    }

    @Test
    fun `detects LLM-provider, payment and package-registry tokens`() {
        val cases = mapOf(
            "openai-api-key" to "sk-" + "proj-" + alnum(48),
            "anthropic-api-key" to "sk-" + "ant-" + "api03-" + alnum(90),
            "stripe-live-key" to "sk_" + "live_" + alnum(30),
            "github-fine-grained-token" to "github_" + "pat_" + alnum(22) + "_" + alnum(59),
            "gitlab-token" to "gl" + "pat-" + alnum(20),
            "npm-token" to "npm" + "_" + alnum(36),
            "huggingface-token" to "hf" + "_" + alnum(34),
        )
        cases.forEach { (rule, token) ->
            val findings = scanner.scan("# Setup\nexport KEY=$token\n")
            assertTrue(findings.any { it.rule == rule && it.line == 2 }, "$rule not found: $findings")
        }
        // The other OpenAI shapes and Stripe restricted keys.
        val legacy = "sk-" + alnum(20) + "T3Blbk" + "FJ" + alnum(20)
        listOf("sk-" + "svcacct-" + alnum(40), "sk-" + "admin-" + alnum(40), legacy).forEach { token ->
            assertTrue(scanner.scan(token).any { it.rule == "openai-api-key" }, "openai-api-key not found in $token")
        }
        assertTrue(scanner.scan("rk_" + "live_" + alnum(30)).any { it.rule == "stripe-live-key" })
    }

    @Test
    fun `an Anthropic key is not reported as an OpenAI key`() {
        val rules = scanner.scan("sk-" + "ant-" + "admin01-" + alnum(64)).map { it.rule }
        assertTrue("anthropic-api-key" in rules, "got $rules")
        assertTrue("openai-api-key" !in rules, "got $rules")
    }

    @Test
    fun `near-miss prose and test-mode keys are clean`() {
        listOf(
            "sk_" + "test_" + alnum(24),
            "pk_" + "live_" + alnum(24),
            "Stripe live keys start with sk_live_ and OpenAI project keys with sk-proj-.",
            "Use a github_pat_ or glpat- token; npm_ and hf_ prefixes mark registry tokens.",
            "The function npm_install_handler and hf_model_loader live in the setup script.",
            "short ones: sk-" + "proj-abc, gl" + "pat-xyz, npm" + "_abc123, hf" + "_abc123",
        ).forEach { text -> assertEquals(emptyList(), scanner.scan(text), "false positive in: $text") }
    }

    @Test
    fun `engine refuses to commit an Anthropic key`() = runBlocking {
        val root = Files.createTempDirectory("svod-secret-ant-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        SvodEngine.open(root, scope, SecretScanner(enabled = true)).use { e ->
            val note = "# Config\nANTHROPIC_API_KEY=" + "sk-" + "ant-" + "api03-" + alnum(90) + "\n"
            val out = e.write("notes/llm.md", note, expectedRevision = null, author = Author("a", "a@x"))
            assertTrue(out is WriteOutcome.Blocked, "got $out")
            assertTrue((out as WriteOutcome.Blocked).findings.any { it.contains("anthropic-api-key") })
            assertNull(e.read("notes/llm.md"))
            assertEquals(emptyList(), e.history("notes/llm.md"))
        }
    }

    // ---- webhooks, SendGrid and curl credentials ----

    private val password = "s3cr" + "etPa55w"
    private val sendGridKey = "S" + "G." + alnum(22) + "." + alnum(43)
    private val slackWebhook = "https://hooks." + "slack.com/services/T" + alnum(8) + "/B" + alnum(8) + "/" + alnum(24)
    private fun discordWebhook(host: String = "discord.com", api: String = "api") =
        "https://$host/$api/web" + "hooks/" + "123456789012345678/" + alnum(68)

    @Test
    fun `detects SendGrid keys and Slack and Discord webhook URLs`() {
        val cases = listOf(
            "sendgrid-api-key" to sendGridKey,
            "slack-webhook" to slackWebhook,
            "discord-webhook" to discordWebhook(),
            "discord-webhook" to discordWebhook("discordapp.com"),
            "discord-webhook" to discordWebhook("canary.discord.com"),
            "discord-webhook" to discordWebhook("ptb.discord.com"),
            "discord-webhook" to discordWebhook(api = "api/v10"),
        )
        cases.forEach { (rule, value) ->
            assertEquals(listOf(SecretScanner.Finding(rule, 2)), scanner.scan("# Setup\nURL=$value\n"), value)
        }
    }

    @Test
    fun `detects a literal password given to curl`() {
        val cred = "admin:$password"
        val url = "https://api.example.com/v1"
        listOf(
            "curl -u $cred $url",
            "curl -su $cred $url",
            "curl -u$cred $url",
            "curl --user $cred $url",
            "curl --user=$cred $url",
            "curl -u '$cred' $url",
            "curl -u \"$cred\" $url",
            "curl -s -X POST -H 'Accept: application/json' -u $cred $url",
            "curl $url -u $cred",
            "Run `curl -u $cred` first.",
            "curl -su'$cred' $url",
        ).forEach { command ->
            assertEquals(listOf(SecretScanner.Finding("curl-user-password", 2)), scanner.scan("# Api\n$command\n"), command)
        }
    }

    @Test
    fun `placeholders, variables and look-alikes are not reported`() {
        val url = "https://api.example.com"
        listOf(
            "curl -u \"\$USER:\$PASSWORD\" $url",
            "curl -u \$API_USER:\$API_TOKEN2 $url",
            "curl -u admin:\${TOKEN_V2} $url",
            "curl -u <user>:<token> $url",
            "curl -u {user}:{token} $url",
            "curl -u user:password $url",
            "curl -u elastic:changeme $url",
            "curl -u admin:YOUR_API_TOKEN $url",
            "curl -u admin:******** $url",
            "curl -u admin:s3cr3t**** $url",
            "curl -u admin:%API_TOKEN2% $url",
            "curl -u \"\${ES_AUTH:-elastic1234}\" $url",
            "curl -u \$env:API_CRED2 $url",
            "curl -u \"\$env:JIRA_AUTH_V2\" $url",
            "curl --user=\$env:API_CRED2 $url",
            "curl.exe -u \$env:API_CRED2 $url",
            jsonLine("curl -u \"\$env:JIRA_AUTH_V2\" $url"),
            "curl -u admin $url",
            "curl -u admin:a1b2c3 $url",
            "curl $url | sort -u key:$password",
            "curl -A agent $url and docker run -u 1000:1000 image",
            "https://hooks." + "slack.com/services/T00000000/B00000000/" + "X".repeat(24),
            "https://hooks." + "slack.com/services/T00000000/B00000000/" + "x".repeat(24),
            "Webhooks live under https://discord.com/api/webhooks/ and https://hooks.slack.com/services/ paths.",
            "SendGrid keys start with SG. and have two dots.",
        ).forEach { text -> assertEquals(emptyList(), scanner.scan(text), "false positive in: $text") }
    }

    @Test
    fun `engine refuses to commit a curl password and does not echo it`() = runBlocking {
        val root = Files.createTempDirectory("svod-secret-curl-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        SvodEngine.open(root, scope, SecretScanner(enabled = true)).use { e ->
            val note = "# Api\ncurl -u admin:$password https://api.example.com\n"
            val out = e.write("notes/curl.md", note, expectedRevision = null, author = Author("a", "a@x"))
            assertTrue(out is WriteOutcome.Blocked, "got $out")
            val findings = (out as WriteOutcome.Blocked).findings
            assertTrue(findings.any { it.contains("curl-user-password") }, "$findings")
            assertTrue(findings.none { password in it }, "$findings")
            assertNull(e.read("notes/curl.md"))
            assertEquals(emptyList(), e.history("notes/curl.md"))
        }
    }

    @Test
    fun `redacting a curl command keeps everything but the password`() {
        val marker = mark("curl-user-password")
        assertRedacted("curl -u admin:$password https://api.example.com", "curl -u admin:$marker https://api.example.com")
        assertRedacted("curl --user='admin:$password' x", "curl --user='admin:$marker' x")
        // Redaction reads the whole text, so a match may start at a `curl` on an earlier line: nothing between is lost.
        assertRedacted("curl example.com\nthen run -u app:$password", "curl example.com\nthen run -u app:$marker")
        val out = scanner.redact(jsonLine("first\ncurl -u admin:$password\r\nend"))
        assertEquals(jsonLine("first\ncurl -u admin:$marker\r\nend"), out)
    }

    @Test
    fun `scan finds nothing in a redacted curl transcript`() {
        val marker = mark("curl-user-password")
        // The text after an escaped newline is not part of the password.
        val placeholder = jsonLine("curl https://x.example -u elastic:changeme\npython3 a.py")
        assertEquals(emptyList(), scanner.scan(placeholder))
        assertRedacted(placeholder, placeholder)

        listOf<(String) -> String>(
            { "curl https://x.example -u admin:$it\npython3 a.py" },
            { "curl -u \"admin:$it\" https://x.example/v1" },
            { "curl -u 'admin:$it'\npython3 a.py" },
            { "curl -u CORP\\admin:$it https://x.example/v1" },
            { "curl -u a:$it https://x.example --next -u b:$it https://y.example" },
            { "curl -u a:$it x\ncurl -u b:$it y\npython3 a.py" },
        ).forEach { command ->
            val dirty = command(password)
            val clean = command(marker)
            assertRedacted(dirty, clean)
            assertRedacted(jsonLine(dirty), jsonLine(clean))
            assertRedacted(jsonLine(jsonLine(dirty)), jsonLine(jsonLine(clean)))
        }
    }

    @Test
    fun `a marker longer than the password does not push the next password out of reach`() {
        val marker = mark("curl-user-password")
        fun command(cred: String) = "curl -u a:$cred https://x.example/${"p".repeat(450)} --next -u b:$cred https://y.example"
        // With a placeholder of the same length first, the scan reaches the second password.
        val second = command(password).replaceFirst(password, "changemeplz")
        assertEquals(listOf(SecretScanner.Finding("curl-user-password", 1)), scanner.scan(second))
        assertRedacted(command(password), command(marker))
    }

    @Test
    fun `a webhook URL with JSON-escaped slashes is redacted`() {
        listOf("slack-webhook" to slackWebhook, "discord-webhook" to discordWebhook()).forEach { (rule, url) ->
            assertRedacted(jsonLine("x $url y").replace("/", "\\/"), jsonLine("x ${mark(rule)} y"))
            assertRedacted(jsonLine(jsonLine("x $url y").replace("/", "\\/")), jsonLine(jsonLine("x ${mark(rule)} y")))
        }
    }

    // ---- redact: used for captured session transcripts ----

    private fun mark(rule: String) = "[redacted:$rule]"

    /** One token per single-token rule id, built at runtime. */
    private fun tokens(): Map<String, String> = mapOf(
        "aws-access-key-id" to "AK" + "IA" + "ABCDEFGH23456789",
        "github-token" to "gh" + "p_" + alnum(36),
        "slack-token" to "xo" + "xb-" + alnum(24),
        "google-api-key" to "AI" + "za" + alnum(35),
        "jwt" to "ey" + "Jhdrhdrhdr.ey" + "Jbodybodyb.signaturepartx",
        "openai-api-key" to "sk-" + "proj-" + alnum(48),
        "anthropic-api-key" to "sk-" + "ant-" + "api03-" + alnum(90),
        "stripe-live-key" to "sk_" + "live_" + alnum(30),
        "github-fine-grained-token" to "github_" + "pat_" + alnum(60),
        "gitlab-token" to "gl" + "pat-" + alnum(20),
        "npm-token" to "npm" + "_" + alnum(36),
        "huggingface-token" to "hf" + "_" + alnum(34),
        "sendgrid-api-key" to sendGridKey,
        "slack-webhook" to slackWebhook,
        "discord-webhook" to discordWebhook(),
    )

    private fun assertRedacted(input: String, expected: String) {
        val out = scanner.redact(input)
        assertEquals(expected, out)
        assertEquals(emptyList(), scanner.scan(out))
    }

    @Test
    fun `every rule id is redacted and the surrounding text is kept`() {
        val value = alnum(32)
        val cases = tokens().mapValues { (rule, token) -> "before $token after" to "before ${mark(rule)} after" } + mapOf(
            "private-key" to ("before\n" + pem("PRIVATE KEY", realKeyDer()) + "\nafter" to "before\n${mark("private-key")}\nafter"),
            "private-key-assignment" to
                ("x api_key = \"$value\" y" to "x api_key = \"${mark("private-key-assignment")}\" y"),
            "curl-user-password" to
                ("x curl -u admin:$password y" to "x curl -u admin:${mark("curl-user-password")} y"),
        )
        assertEquals(SecretScanner.RULE_NAMES.toSet(), cases.keys)
        cases.values.forEach { (input, expected) -> assertRedacted(input, expected) }
    }

    private fun jsonLine(text: String) =
        kotlinx.serialization.json.buildJsonObject { put("text", kotlinx.serialization.json.JsonPrimitive(text)) }.toString()

    private fun assertJsonLines(out: String) =
        out.lines().forEach { kotlinx.serialization.json.Json.parseToJsonElement(it) }

    @Test
    fun `JSON-escaped secrets are redacted and each line still parses`() {
        tokens().forEach { (rule, token) ->
            val out = scanner.redact(jsonLine("first\n$token") + "\n" + jsonLine("tab\t$token\r\nend"))
            assertTrue(token !in out, "$rule left in $out")
            assertEquals(2, out.split(mark(rule)).size - 1, out)
            assertJsonLines(out)
        }

        val value = alnum(32)
        val assigned = scanner.redact(jsonLine("{\"api_key\": \"$value\"}"))
        assertTrue(value !in assigned && mark("private-key-assignment") in assigned, assigned)
        assertJsonLines(assigned)

        val key = pem("RSA PRIVATE KEY", realKeyDer())
        val once = jsonLine("key:\n$key\ndone")
        for (input in listOf(once, jsonLine(once))) {
            val out = scanner.redact(input)
            assertNoKeyMaterial(out, key)
            assertTrue(mark("private-key") in out, out)
            assertJsonLines(out)
        }
    }

    private fun assertNoKeyMaterial(out: String, key: String) =
        key.lines().filter { !it.startsWith(DASHES) }.forEach { assertTrue(it !in out, "key material left: $out") }

    @Test
    fun `private keys lose all key material`() {
        val key = pem("RSA PRIVATE KEY", realKeyDer())
        val lines = key.lines()
        val marker = mark("private-key")

        assertRedacted("a\n$key\nb", "a\n$marker\nb")
        val encrypted = (listOf(lines.first(), "Proc-Type: 4,ENCRYPTED", "DEK-Info: AES-128-CBC,0123456789ABCDEF", "") + lines.drop(1))
            .joinToString("\n")
        assertRedacted("$encrypted\nb", "$marker\nb")
        assertRedacted(lines.take(4).joinToString("\n") + "\nThen some prose.", "$marker\nThen some prose.")
        assertRedacted(lines.joinToString("\n") { "    $it" }, "    $marker")

        val quoted = "the `$BEGIN_RSA` header, then $key"
        assertRedacted(quoted, "the `$BEGIN_RSA` header, then $marker")
        assertRedacted("$BEGIN_RSA and ${lines.joinToString("\\n")}", "$BEGIN_RSA and $marker")
    }

    @Test
    fun `a private key as tools and encoders print it loses all key material`() {
        val key = pem("RSA PRIVATE KEY", realKeyDer())
        val lines = key.lines()
        val marker = mark("private-key")

        assertRedacted("KEY=${lines.joinToString(" ")} end", "KEY=$marker end")
        val listing = lines.mapIndexed { i, l -> "     ${i + 1}\u2192$l" }.joinToString("\n")
        val shapes = listOf(
            listing,
            lines.mapIndexed { i, l -> "${i + 1}\t$l" }.joinToString("\n"),
            lines.joinToString("\n") { "> $it" },
            lines.joinToString("\n") { "-$it" },
            lines.joinToString("\n") { "+$it" },
        )
        for (shape in shapes) {
            for (input in listOf(shape, jsonLine(shape), jsonLine(jsonLine(shape)))) {
                val out = scanner.redact("$input\nafter")
                assertNoKeyMaterial(out, key)
                assertTrue(marker in out && out.endsWith("\nafter") && "END RSA" !in out, out)
            }
            assertJsonLines(scanner.redact(jsonLine(shape)))
        }
        assertNoKeyMaterial(scanner.redact(jsonLine(listing).replace("\u2192", "\\u2192")), key)

        // Slashes, plus and padding signs escaped by the encoder, also inside a second JSON string.
        val body = "aB3/dE5+gH7jK9m/".repeat(4)
        val escaped = listOf<(String) -> String>(
            { it.replace("/", "\\/") },
            { it.replace("+", "\\u002B").replace("=", "\\u003d") },
        )
        for (escape in escaped) {
            val once = "{\"k\":\"$BEGIN\\n" + escape("$body\\n$body\\naB3dE5gH7jK9mN==") + "\\n$END\\n\"}"
            assertEquals("{\"k\":\"$marker\\n\"}", scanner.redact(once))
            assertEquals(jsonLine("{\"k\":\"$marker\\n\"}"), scanner.redact(jsonLine(once)))
        }
    }

    @Test
    fun `whatever the scan reports as a key is redacted`() {
        val marker = mark("private-key")
        // An END marker after other text on its line.
        assertRedacted("$BEGIN\nMIIabc\n# $END\nafter", "$marker\nafter")
        // A short inline key, then a line that starts with a long word.
        assertRedacted("$BEGIN MIIabcDEFghiJKLmnoPQR\nInternationalization is next", "$marker is next")
    }

    @Test
    fun `a quoted header followed by labelled lines keeps the text after it`() {
        // A conversation: each turn looks like a PEM header line, and two commit ids follow on their own lines.
        val turns = "$BEGIN\nUser: is it caught?\nAssistant: yes\nUser: and now?\nAssistant: these commits\n" +
            "0123456789abcdef".repeat(3).take(40) + "\n" + "fedcba9876543210".repeat(3).take(40) + "\ndone"
        for (input in listOf(turns, jsonLine(turns))) assertEquals(input, scanner.redact(input))

        // The labelled line ends its JSON string; the next field holds a long one-word line.
        val record = "{\"text\":\"$BEGIN\\nNote: only the header\",\"stdout\":\"files\\nsrc/main/kotlin/dev/svod/SecretScanner\\n\"}"
        for (input in listOf(record, jsonLine(record))) assertEquals(input, scanner.redact(input))
    }

    @Test
    fun `a token after a unicode escape or a terminal color code is redacted`() {
        tokens().forEach { (rule, token) ->
            for (before in listOf("\\u201c", "\\\\u201c", "\\u001b[32m", "\u001b[01;31m\u001b[K")) {
                assertRedacted("x $before$token y", "x $before${mark(rule)} y")
            }
        }
    }

    @Test
    fun `a bare header in prose is unchanged and a long body does not overflow`() {
        listOf(
            "the scrubber must catch\n$BEGIN\nbefore the note is written.",
            "Also the inline form `$BEGIN` and $BEGIN_RSA blocks are covered.",
            "$BEGIN\n$END",
            "$BEGIN and $END lines",
            BEGIN,
        ).forEach { assertEquals(it, scanner.redact(it)) }

        val long = BEGIN + "\n" + (alnum(64) + "\n").repeat(100_000) + END
        assertEquals(mark("private-key"), scanner.redact(long))
    }

    @Test
    fun `redact leaves clean text and a disabled scanner's input unchanged`() {
        val clean = "# Notes\r\nThe secret to good tea is patience.\n"
        assertEquals(clean, scanner.redact(clean))
        val dirty = "token " + tokens().getValue("github-token") + "\n" + pem("PRIVATE KEY", realKeyDer())
        assertEquals(dirty, SecretScanner(enabled = false).redact(dirty))
    }

    private companion object {
        /** A mixed-case alphanumeric run of [n] chars, for token bodies built at runtime. */
        fun alnum(n: Int): String = "aB3dE5gH7jK9mN2pQ4sT6vW8yZ".repeat(n / 26 + 1).take(n)

        // Built at runtime: no literal key header or key material is committed.
        const val DASHES = "-----"
        val BEGIN = DASHES + "BEGIN " + "PRIVATE KEY" + DASHES
        val END = DASHES + "END " + "PRIVATE KEY" + DASHES
        val BEGIN_RSA = DASHES + "BEGIN RSA " + "PRIVATE KEY" + DASHES
        val END_RSA = DASHES + "END RSA " + "PRIVATE KEY" + DASHES

        fun realKeyDer(): ByteArray =
            java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair().private.encoded

        fun pem(kind: String, der: ByteArray, width: Int = 64): String {
            val b64 = java.util.Base64.getEncoder().encodeToString(der)
            return (listOf(DASHES + "BEGIN " + kind + DASHES) + b64.chunked(width) + (DASHES + "END " + kind + DASHES)).joinToString("\n")
        }
    }
}
