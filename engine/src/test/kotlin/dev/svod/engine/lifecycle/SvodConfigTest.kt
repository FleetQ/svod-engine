package dev.svod.engine.lifecycle

import dev.svod.engine.mcp.AgentRole
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SvodConfigTest {

    private fun base() = SvodConfig(
        vaultPath = "/tmp/vault",
        agents = listOf(SvodConfig.AgentSettings("tok", "a1", "WRITE")),
    )

    private fun withExpiry(v: String?) = base().copy(agents = listOf(SvodConfig.AgentSettings("tok", "a1", "WRITE", expiresAt = v)))

    @Test
    fun `agent expiresAt must be an ISO-8601 instant`() {
        for (bad in listOf("2027-13-01", "2027-03-31")) {
            assertTrue(
                withExpiry(bad).validate().any { it.startsWith("agent 'a1' expiresAt must be an ISO-8601 instant") },
                "expected an error for '$bad'",
            )
        }
        assertEquals(emptyList(), withExpiry("2027-03-31T00:00:00Z").validate())
    }

    @Test
    fun `a past expiresAt is not a validation error and reaches the agent spec`() {
        val cfg = withExpiry("2000-01-01T00:00:00Z")
        assertEquals(emptyList(), cfg.validate())
        assertEquals(java.time.Instant.parse("2000-01-01T00:00:00Z"), cfg.toAgentSpecs().single().expiresAt)
        assertEquals(null, base().toAgentSpecs().single().expiresAt)
    }

    @Test
    fun `an unparseable expiresAt fails closed as already expired`() {
        assertEquals(java.time.Instant.EPOCH, withExpiry("garbage").toAgentSpecs().single().expiresAt)
    }

    @Test
    fun `vault readOnly parses and defaults to false`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val cfg = json.decodeFromString(
            SvodConfig.serializer(),
            """{"vaults":[{"id":"refs","path":"/tmp/refs","readOnly":true},{"id":"work","path":"/tmp/work"}]}""",
        )
        val byId = cfg.resolvedVaults().associateBy { it.id }
        assertEquals(true, byId.getValue("refs").readOnly)
        assertEquals(false, byId.getValue("work").readOnly)
        val old = json.decodeFromString(SvodConfig.serializer(), """{"vaultPath":"/tmp/v"}""")
        assertEquals(listOf(false), old.resolvedVaults().map { it.readOnly })
    }

    @Test
    fun `load errors never carry config text or a cause`() {
        val secret = "sva_do-not-print"
        fun failure(text: String): String {
            val file = Files.createTempFile("svod-cfg", ".json")
            Files.writeString(file, text)
            val e = kotlin.test.assertFailsWith<kotlinx.serialization.SerializationException> { SvodConfig.load(file) }
            Files.delete(file)
            val message = e.message.orEmpty()
            kotlin.test.assertFalse(secret in message, message)
            kotlin.test.assertNull(e.cause)
            return message
        }
        val syntax = failure("{\n  \"vaultPath\": \"$secret\" }}")
        assertTrue("line 2" in syntax && "column" in syntax, syntax)
        failure("""{"appApiPort":"$secret"}""")
        failure("""{"agents":[{"token":"$secret","agentId":"a","role":"WRITE","vaults":{"x":1}}]}""")
        val missing = failure("""{"agents":[{"token":"$secret","role":"WRITE"}]}""")
        assertTrue("agentId" in missing && "agents[0]" in missing, missing)
        val type = failure("""{"agents":[{"token":"$secret","agentId":"a","role":"WRITE","requireReview":"$secret"}]}""")
        assertTrue("requireReview" in type, type)
        // A map key is config text, not a schema name, so it is never part of the reported place.
        val key = failure("""{"agents":[{"token":"t","agentId":"a","role":"WRITE","vaultRoles":{"pastedkey":{"x":1}}}]}""")
        assertTrue("pastedkey" !in key, key)
        val entry = failure("""{"agents":[{"token":"t","agentId":"a","role":"WRITE","vaults":[{"name":"$secret"}]}]}""")
        assertTrue("agents[].vaults entry must be" in entry, entry)
    }

    @Test
    fun `a sane config validates`() {
        assertEquals(emptyList(), base().validate())
    }

    @Test
    fun `includeMessyInRecall defaults off and round-trips through JSON`() {
        assertEquals(false, base().includeMessyInRecall)
        val on = base().copy(includeMessyInRecall = true)
        val reloaded = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
            .decodeFromString(SvodConfig.serializer(), SvodConfig.toJson(on))
        assertTrue(reloaded.includeMessyInRecall, "toggle persists across serialize/deserialize")
    }

    @Test
    fun `bad port, non-loopback host, bad provider and duplicate tokens are rejected`() {
        val cfg = base().copy(
            host = "0.0.0.0",
            appApiPort = 70000,
            embedder = SvodConfig.EmbedderSettings(provider = "magic"),
            agents = listOf(
                SvodConfig.AgentSettings("dup", "a1", "WRITE"),
                SvodConfig.AgentSettings("dup", "a2", "nope"),
            ),
        )
        val errors = cfg.validate()
        assertTrue(errors.any { it.contains("loopback") }, errors.toString())
        assertTrue(errors.any { it.contains("appApiPort out of range") }, errors.toString())
        assertTrue(errors.any { it.contains("provider must be one of") }, errors.toString())
        assertTrue(errors.any { it.contains("tokens must be unique") }, errors.toString())
        assertTrue(errors.any { it.contains("role must be one of") }, errors.toString())
    }

    @Test
    fun `maps to embedder config and agent specs`() {
        val cfg = base().copy(embedder = SvodConfig.EmbedderSettings(provider = "none"))
        assertEquals(dev.svod.engine.index.EmbedderProvider.NONE, cfg.toEmbedderConfig().provider)
        val specs = cfg.toAgentSpecs()
        assertEquals(1, specs.size)
        assertEquals(AgentRole.WRITE, specs.first().role)
        assertEquals("a1@agents.svod.local", specs.first().email)
    }

    @Test
    fun `loads and round-trips JSON`() {
        val cfg = base()
        val file = Files.createTempFile("svod-config", ".json")
        Files.writeString(file, SvodConfig.toJson(cfg))
        assertEquals(cfg, SvodConfig.loadOrThrowValidated(file))
    }

    @Test
    fun `memory extraction defaults to none`() {
        val cfg = base()
        assertEquals("none", cfg.memory.extractionProvider)
        val ex = cfg.toMemoryExtractorConfig()
        assertEquals(dev.svod.engine.memory.MemoryExtractionProvider.NONE, ex.provider)
        assertEquals(20000, ex.maxTranscriptChars)
        assertEquals(false, dev.svod.engine.memory.MemoryExtractors.create(ex).isActive)
    }

    @Test
    fun `memory extraction provider parses from JSON and reuses the embedder endpoint`() {
        val file = Files.createTempFile("svod-config-extract", ".json")
        Files.writeString(
            file,
            """{"vaultPath": "/tmp/vault", "agents": [{"token": "tok", "agentId": "a1", "role": "WRITE"}],
               "embedder": {"provider": "none", "endpoint": "http://127.0.0.1:12345"},
               "memory": {"extractionProvider": "ollama", "extractionModel": "small-model"}}""",
        )
        val cfg = SvodConfig.load(file)
        assertEquals(false, cfg.memory.requireReview, "old keys keep their defaults")
        val ex = cfg.toMemoryExtractorConfig()
        assertEquals(dev.svod.engine.memory.MemoryExtractionProvider.OLLAMA, ex.provider)
        assertEquals("small-model", ex.model)
        assertEquals("http://127.0.0.1:12345", ex.endpoint)
        assertTrue(dev.svod.engine.memory.MemoryExtractors.create(ex).isActive)
    }

    @Test
    fun `agent tools allowlist parses and flows into agent specs`() {
        val file = Files.createTempFile("svod-config-tools", ".json")
        Files.writeString(
            file,
            """{"vaultPath": "/tmp/vault", "agents": [{"token": "tok", "agentId": "a1", "role": "WRITE", "tools": ["search", "remember"]}]}""",
        )
        val cfg = SvodConfig.load(file)
        assertEquals(listOf("search", "remember"), cfg.agents.single().tools)
        assertEquals(emptyList(), cfg.validate())
        val spec = cfg.toAgentSpecs().single()
        assertEquals(listOf("search", "remember"), spec.tools)
        val identity = dev.svod.engine.mcp.AgentRegistry(listOf(spec)).byAgentId("a1")!!
        assertEquals(setOf("search", "remember"), identity.tools)
    }

    @Test
    fun `unknown or empty tools allowlists are rejected, absent means all`() {
        val unknown = base().copy(agents = listOf(SvodConfig.AgentSettings("tok", "x", "WRITE", tools = listOf("search", "serch"))))
        val errors = unknown.validate()
        assertTrue(errors.any { it.startsWith("agent 'x' lists unknown tool 'serch'") }, errors.toString())
        assertEquals(1, errors.count { "unknown tool" in it }, "only the misspelt name is reported: $errors")
        val empty = base().copy(agents = listOf(SvodConfig.AgentSettings("tok", "x", "WRITE", tools = emptyList())))
        assertTrue(empty.validate().any { "agent 'x' tools must list at least one tool" in it }, empty.validate().toString())
        assertEquals(null, base().agents.single().tools)
        assertEquals(null, base().toAgentSpecs().single().tools)
        assertTrue("\"tools\"" !in SvodConfig.toJson(base()), "an absent allowlist is not written out")
    }

    @Test
    fun `agent writePaths parses and flows into the identity normalised`() {
        val file = Files.createTempFile("svod-config-writepaths", ".json")
        Files.writeString(
            file,
            """{"vaultPath": "/tmp/vault", "agents": [{"token": "tok", "agentId": "a1", "role": "WRITE", "writePaths": ["projects/x/"]}]}""",
        )
        val cfg = SvodConfig.load(file)
        assertEquals(emptyList(), cfg.validate())
        val spec = cfg.toAgentSpecs().single()
        val identity = dev.svod.engine.mcp.AgentRegistry(listOf(spec)).byAgentId("a1")!!
        assertEquals(listOf("projects/x"), identity.writePaths)
        assertTrue(identity.mayWrite("projects/x/a.md"))
        assertTrue(!identity.mayWrite("projects/xy/a.md"))
        assertEquals(null, base().toAgentSpecs().single().writePaths)
    }

    @Test
    fun `bad writePaths entries are rejected`() {
        fun errorsFor(p: List<String>) =
            base().copy(agents = listOf(SvodConfig.AgentSettings("tok", "x", "WRITE", writePaths = p))).validate()
        assertTrue(errorsFor(emptyList()).any { "agent 'x' writePaths must list at least one folder" in it })
        assertTrue(errorsFor(listOf(" ")).any { "agent 'x' writePaths must be non-blank" in it })
        assertTrue(errorsFor(listOf("projects/x ")).any { "agent 'x' writePaths must not start or end with spaces" in it })
        assertTrue(errorsFor(listOf("projects/*")).any { "agent 'x' writePaths must be folders, not globs" in it })
        assertTrue(errorsFor(listOf("projects/../x")).any { "agent 'x' writePaths must be valid vault folders" in it })
        assertTrue(errorsFor(listOf(".git")).any { "agent 'x' writePaths must be valid vault folders" in it })
    }

    @Test
    fun `a config without the new memory keys still loads`() {
        val file = Files.createTempFile("svod-config-old-memory", ".json")
        Files.writeString(
            file,
            """{"vaultPath": "/tmp/vault", "agents": [{"token": "tok", "agentId": "a1", "role": "WRITE"}],
               "memory": {"requireReview": true}}""",
        )
        val cfg = SvodConfig.load(file)
        assertTrue(cfg.memory.requireReview)
        assertEquals("none", cfg.memory.extractionProvider)
        assertEquals(cfg.embedder.ollamaEndpoint, cfg.toMemoryExtractorConfig().endpoint)
    }

    @Test
    fun `contentRules default to empty`() {
        assertEquals(emptyList(), base().contentRules)
    }

    @Test
    fun `contentRules parse from JSON`() {
        val file = Files.createTempFile("svod-config-rules", ".json")
        Files.writeString(
            file,
            """{"vaultPath": "/tmp/vault", "agents": [{"token": "tok", "agentId": "a1", "role": "WRITE"}],
               "contentRules": [
                 {"name": "codename", "pattern": "(?i)project\\s+falcon", "action": "reject"},
                 {"name": "customer-ref", "pattern": "CUST-\\d+", "action": "review", "paths": ["customers/"]}
               ]}""",
        )
        val cfg = SvodConfig.load(file)
        assertEquals(emptyList(), cfg.validate())
        val (a, b) = cfg.contentRules
        assertEquals(SvodConfig.ContentRuleSettings("codename", "(?i)project\\s+falcon", "reject", null), a)
        assertEquals(SvodConfig.ContentRuleSettings("customer-ref", "CUST-\\d+", "review", listOf("customers/")), b)
    }

    @Test
    fun `invalid contentRules are reported by validate`() {
        fun errorsFor(vararg rules: SvodConfig.ContentRuleSettings) = base().copy(contentRules = rules.toList()).validate()

        val badRegex = errorsFor(SvodConfig.ContentRuleSettings("broken", "([a-z", "reject"))
        assertTrue(badRegex.any { "'broken'" in it && "not valid regex" in it }, badRegex.toString())
        assertTrue(badRegex.none { "([a-z" in it }, "the pattern is never echoed: $badRegex")

        val badAction = errorsFor(SvodConfig.ContentRuleSettings("r1", "x", "delete"))
        assertTrue(badAction.any { "'r1'" in it && "action" in it }, badAction.toString())
        assertEquals(emptyList(), errorsFor(SvodConfig.ContentRuleSettings("r1", "x", "REVIEW")), "action ignores case")

        val blankName = errorsFor(SvodConfig.ContentRuleSettings(" ", "x", "reject"))
        assertTrue(blankName.any { "name" in it }, blankName.toString())
        val badName = errorsFor(SvodConfig.ContentRuleSettings("has space", "x", "reject"))
        assertTrue(badName.any { "name" in it }, badName.toString())
        val dup = errorsFor(SvodConfig.ContentRuleSettings("r1", "x", "reject"), SvodConfig.ContentRuleSettings("r1", "y", "review"))
        assertTrue(dup.any { "unique" in it }, dup.toString())

        val blankPattern = errorsFor(SvodConfig.ContentRuleSettings("r1", "", "reject"))
        assertTrue(blankPattern.any { "'r1'" in it && "pattern" in it }, blankPattern.toString())

        val emptyPaths = errorsFor(SvodConfig.ContentRuleSettings("r1", "x", "reject", emptyList()))
        assertTrue(emptyPaths.any { "'r1'" in it && "paths" in it }, emptyPaths.toString())
        val blankPath = errorsFor(SvodConfig.ContentRuleSettings("r1", "x", "reject", listOf("customers/", " ")))
        assertTrue(blankPath.any { "'r1'" in it && "paths" in it }, blankPath.toString())
        val globPath = errorsFor(SvodConfig.ContentRuleSettings("r1", "x", "reject", listOf("customers/*")))
        assertTrue(globPath.any { "'r1'" in it && "glob" in it }, globPath.toString())

        val matchesEmpty = errorsFor(SvodConfig.ContentRuleSettings("r1", "falcon|", "reject"))
        assertTrue(matchesEmpty.any { "'r1'" in it && "empty text" in it }, matchesEmpty.toString())
        assertTrue(matchesEmpty.none { "falcon" in it }, "the pattern is never echoed: $matchesEmpty")
    }

    @Test
    fun `webViewer is optional and bundledViewerEnabled follows localAdmin unless set`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        fun decode(s: String) = json.decodeFromString(SvodConfig.serializer(), s)
        assertEquals(null, decode("""{"vaultPath":"/tmp/v"}""").webViewer)
        assertTrue("\"webViewer\"" !in SvodConfig.toJson(base()))
        for (value in listOf(true, false)) {
            val written = SvodConfig.toJson(base().copy(webViewer = value))
            assertEquals(value, decode(written).webViewer)
        }
        assertEquals(true, base().bundledViewerEnabled())
        assertEquals(false, base().copy(localAdmin = false).bundledViewerEnabled())
        assertEquals(true, base().copy(localAdmin = false, webViewer = true).bundledViewerEnabled())
        assertEquals(false, base().copy(webViewer = false).bundledViewerEnabled())
    }

    @Test
    fun `startup refuses an invalid content rule`() {
        val file = Files.createTempFile("svod-config-bad-rule", ".json")
        Files.writeString(file, SvodConfig.toJson(base().copy(contentRules = listOf(SvodConfig.ContentRuleSettings("broken", "([a-z", "reject")))))
        val e = kotlin.runCatching { SvodConfig.loadOrThrowValidated(file) }.exceptionOrNull()
        assertTrue(e != null && "broken" in (e.message ?: ""), e.toString())
    }
}

class AdminKeyWarningTest {

    private fun warningsFor(users: List<SvodConfig.UserSettings>): List<String> {
        val logger = org.slf4j.LoggerFactory.getLogger(SvodConfig::class.java) as ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            SvodConfig(vaultPath = "/tmp/vault", users = users).toUserSpecs()
        } finally { logger.detachAppender(appender) }
        return appender.list.filter { it.level == ch.qos.logback.classic.Level.WARN }.map { it.formattedMessage }
    }

    @Test
    fun `an admin whose key file is missing gets a loud warning, a plain user a normal one`() {
        val missing = "file:/nonexistent/svod-test/user.key"
        val warnings = warningsFor(
            listOf(
                SvodConfig.UserSettings("boss", "Boss", keyRef = missing, admin = true),
                SvodConfig.UserSettings("pleb", "Pleb", keyRef = missing),
            ),
        )
        assertEquals(2, warnings.size, warnings.toString())
        assertTrue(warnings.single { "'boss'" in it }.startsWith("ADMIN user 'boss' skipped"), warnings.toString())
        assertTrue(warnings.single { "'pleb'" in it }.startsWith("user 'pleb' skipped"), warnings.toString())
    }
}
