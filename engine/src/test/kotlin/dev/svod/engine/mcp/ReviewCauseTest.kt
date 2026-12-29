package dev.svod.engine.mcp

import dev.svod.engine.core.SvodEngine
import dev.svod.engine.events.EventBus
import dev.svod.engine.index.IndexService
import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.lifecycle.SvodConfig
import dev.svod.engine.memory.Classification
import dev.svod.engine.memory.ExtractedMemory
import dev.svod.engine.memory.MemoryAdjudicator
import dev.svod.engine.memory.MemoryExtractor
import dev.svod.engine.memory.SelfContainmentScanner
import dev.svod.engine.security.ContentRuleScanner
import dev.svod.engine.security.PersonalDataScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The `review_cause` frontmatter line: why the engine held a note for review. */
class ReviewCauseTest {

    private class FixedAdjudicator(private val verdict: Classification) : MemoryAdjudicator {
        override fun adjudicate(incoming: String, candidate: String, type: String) =
            MemoryAdjudicator.Verdict(verdict, 0.88, "stub")
    }

    private class Fixture(
        requireReview: Boolean = false,
        adjudicator: MemoryAdjudicator? = null,
        rules: List<SvodConfig.ContentRuleSettings> = emptyList(),
        personal: Boolean = false,
        selfContainment: Boolean = false,
        extractor: MemoryExtractor? = null,
    ) : AutoCloseable {
        val root: Path = Files.createTempDirectory("svod-review-cause-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine: SvodEngine = SvodEngine.open(root, scope)
        val index: IndexService = IndexService(root, root.resolve(".svod").resolve("index"), NoneEmbedder).start()
        val registry = AgentRegistry(listOf(WRITE_AGENT))
        private val audit = AuditLog(root.resolve(".svod").resolve("audit").resolve("audit.log"))
        val tools = if (extractor == null) SvodTools(
            engine, index, audit, RateLimiter.default(), EventBus(), adjudicator, requireReview = requireReview,
            personalDataScanner = PersonalDataScanner(personal), contentRuleScanner = ContentRuleScanner.from(rules),
            selfContainmentScanner = SelfContainmentScanner(selfContainment),
        ) else SvodTools(
            engine, index, audit, RateLimiter.default(), EventBus(), requireReview = requireReview, extractor = extractor,
        )

        init { engine.onCommit { index.onCommit(it) } }

        val agent: AgentIdentity get() = registry.byAgentId("scribe")!!

        fun remember(content: String, status: String? = null, mayReplace: Boolean = true): ToolResult = runBlocking {
            index.waitIdle()
            tools.remember(agent, content, "fact", "infra", null, null, status, null, null, mayReplace = mayReplace)
        }

        fun write(path: String, content: String): ToolResult = runBlocking { tools.write(agent, path, content, null) }

        fun edit(path: String, old: String, new: String): ToolResult =
            runBlocking { tools.edit(agent, path, old, new, false, null) }

        fun text(path: String): String = runBlocking { engine.read(path)!!.text }
        fun cause(path: String): Any? = MarkdownChunker.parse(text(path)).frontmatter["review_cause"]
        fun status(path: String): String? = MarkdownChunker.parse(text(path)).status

        override fun close() { index.close(); engine.close() }
    }

    private val US = "Prod DB is in us-east-1."
    private val EU = "Prod DB is in eu-west-1."

    private fun path(r: ToolResult) = r.data["path"]!!.jsonPrimitive.content

    @Test
    fun `a fact held because review is required`() {
        Fixture(requireReview = true).use { fx ->
            assertEquals("review-required", fx.cause(path(fx.remember(US))))
        }
    }

    @Test
    fun `a caller's provisional status`() {
        Fixture(requireReview = true).use { fx ->
            assertEquals("requested", fx.cause(path(fx.remember(US, status = "provisional"))))
        }
    }

    @Test
    fun `a memory that does not wait records nothing`() {
        Fixture().use { fx -> assertNull(fx.cause(path(fx.remember(US)))) }
    }

    @Test
    fun `an extracted memory`() {
        val extractor = object : MemoryExtractor {
            override val isActive = true
            override suspend fun extract(transcript: String, maxMemories: Int) =
                listOf(ExtractedMemory("Deploys happen on Tuesdays only.", "policy", "deploy"))
        }
        Fixture(requireReview = true, extractor = extractor).use { fx ->
            val r = runBlocking { fx.tools.extractMemories(fx.agent, "user: we deploy on Tuesdays", null) }
            val p = r.data["memories"]!!.jsonArray.single().jsonObject["path"]!!.jsonPrimitive.content
            assertEquals("extracted", fx.cause(p))
        }
    }

    @Test
    fun `uncertain, contradiction and no-replace`() {
        Fixture().use { fx ->
            fx.remember(US)
            assertEquals("uncertain", fx.cause(path(fx.remember(EU))))
        }
        Fixture(requireReview = true, adjudicator = FixedAdjudicator(Classification.CONTRADICTION)).use { fx ->
            fx.remember(US, status = "active")
            assertEquals("review-required,contradiction", fx.cause(path(fx.remember(EU))))
        }
        Fixture(adjudicator = FixedAdjudicator(Classification.UPDATE)).use { fx ->
            fx.remember(US)
            assertEquals("no-replace", fx.cause(path(fx.remember(EU, mayReplace = false))))
        }
    }

    @Test
    fun `gate and self-containment causes name rules only`() {
        val rules = listOf(SvodConfig.ContentRuleSettings("customer-ref", "CUST-\\d+", "review"))
        Fixture(rules = rules, personal = true, selfContainment = true).use { fx ->
            val p = path(fx.remember("He asked CUST-4711 to mail jane.doe@example.org yesterday."))
            assertEquals(
                "personal-data:email,content-rule:customer-ref,self-containment:leading-pronoun,self-containment:relative-time",
                fx.cause(p),
            )
        }
    }

    @Test
    fun `write and edit record the current findings and keep other causes`() {
        Fixture(personal = true).use { fx ->
            fx.write("notes/a.md", "Mail jane.doe@example.org today.\n")
            assertEquals("personal-data:email", fx.cause("notes/a.md"))

            fx.write("notes/b.md", "---\nreview_cause: requested,personal-data:iban\n---\nMail jane.doe@example.org.\n")
            assertEquals("requested,personal-data:email", fx.cause("notes/b.md"))
            fx.edit("notes/b.md", "jane.doe@example.org", "+44 20 7946 0958")
            assertEquals("requested,personal-data:phone", fx.cause("notes/b.md"))
        }
    }

    @Test
    fun `a header that cannot be patched or read still records the cause`() {
        Fixture(personal = true).use { fx ->
            fx.write("notes/block.md", "---\nstatus: >\n  active\n---\nMail jane.doe@example.org.\n")
            assertEquals("personal-data:email", fx.cause("notes/block.md"))
            fx.write("notes/broken.md", "---\n: [\n---\nMail jane.doe@example.org.\n")
            assertEquals("personal-data:email", fx.cause("notes/broken.md"))
        }
    }

    @Test
    fun `a rule does not fire on its own name in the recorded cause`() {
        val rules = listOf(SvodConfig.ContentRuleSettings("internal", "internal", "review"))
        Fixture(rules = rules).use { fx ->
            fx.write("notes/a.md", "# A\nThis is internal.\n")
            assertEquals("content-rule:internal", fx.cause("notes/a.md"))

            val r = fx.edit("notes/a.md", "This is internal.", "This is public.")
            assertEquals("ok", r.status, r.data.toString())
            assertNull(r.data["contentRules"], r.data.toString())
            assertEquals("content-rule:internal", fx.cause("notes/a.md"), "kept until a person decides")
            assertEquals("provisional", fx.status("notes/a.md"))
        }
    }

    @Test
    fun `an agent cannot hide rejected text in review_cause`() {
        val rules = listOf(
            SvodConfig.ContentRuleSettings("codename", "(?i)project\\s+falcon", "reject"),
            SvodConfig.ContentRuleSettings("customer-ref", "CUST-\\d+", "reject"),
        )
        Fixture(rules = rules).use { fx ->
            for (value in listOf(
                "Project Falcon", "content-rule:CUST-4711", "personal-data:CUST-4711",
                "self-containment:CUST-4711", "requested,content-rule:CUST-4711",
            )) {
                val r = fx.write("notes/a.md", "---\nreview_cause: $value\n---\nText.\n")
                assertEquals("blocked", r.status, value)
            }
        }
    }
}
