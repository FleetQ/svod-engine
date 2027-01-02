package dev.svod.engine.api

import dev.svod.engine.index.MarkdownChunker
import dev.svod.engine.index.NoneEmbedder
import dev.svod.engine.memory.VaultLint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Rules pane's "Add a rule" form (examples/web-viewer): a create-only PUT of a provisional note,
 * then an approval of the returned revision. There is no JS test runner by design (ADR-0008), so this
 * checks the served files and the two endpoints the script calls.
 */
class WebViewerAddRuleTest {

    private val url = "/api/v1/memory/rulebook?types=policy,preference,procedure&limit=200"
    private val path = "memory/policy/rule-0123456789abcd.md"

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun page(file: String): String =
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = viewerDir().toString())).use { fx ->
            val r = fx.get(file)
            assertEquals(200, r.statusCode())
            r.body()
        }

    private fun section(text: String, from: String, to: String): String {
        val start = text.indexOf(from)
        assertTrue(start >= 0, "missing '$from'")
        val end = text.indexOf(to, start + from.length)
        assertTrue(end > start, "missing '$to' after '$from'")
        return text.substring(start, end)
    }

    private fun assertContains(text: String, vararg needles: String) {
        for (needle in needles) assertTrue(text.contains(needle), "expected '$needle' in:\n$text")
    }

    /** The shape `ruleNote` in app.js builds. */
    private fun note(subject: String, text: String) =
        "---\ntype: policy\nstatus: provisional\nsubject: ${Json.encodeToString(String.serializer(), subject)}\n" +
            "created: \"2026-01-01T00:00:00.000Z\"\n---\n$text\n"

    private fun createBody(content: String) = buildJsonObject { put("content", content) }.toString()

    private fun json(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject

    @Test
    fun `the rules pane has a labelled add-rule form`() {
        val pane = section(page("/"), "<section class=\"rules-pane\"", "</section>")
        val add = section(pane, "<details id=\"ruleAdd\"", "</details>")
        assertTrue(pane.indexOf("id=\"rulesMsg\"") < pane.indexOf("id=\"ruleAdd\""))
        assertTrue(pane.indexOf("id=\"ruleAdd\"") < pane.indexOf("id=\"rulesList\""))
        assertFalse(add.substringBefore(">").contains("open"), "closed until asked for")
        assertContains(add, ">Add a rule</summary>", "<form id=\"ruleForm\"", "Agents get the rule as soon as you save and approve it.")
        val type = section(add, "<select id=\"ruleType\"", "</select>")
        for (value in listOf("policy", "preference", "procedure")) assertContains(type, "<option value=\"$value\">")
        for (id in listOf("ruleType", "ruleSubject", "ruleText")) assertContains(add, "<label for=\"$id\"")
        assertContains(section(add, "<input id=\"ruleSubject\"", ">"), "maxlength=\"200\"")
        assertContains(section(add, "<textarea id=\"ruleText\"", ">"), "required")
        assertContains(section(add, "id=\"ruleSave\"", "</button>"), "Save and approve")
        assertContains(section(add, "<p id=\"ruleFormMsg\"", ">"), "role=\"status\"")
    }

    @Test
    fun `the script creates a provisional note and approves the returned revision`() {
        val rules = section(page("/app.js"), "// ── rules ", "// ── sync conflicts ")
        val build = section(rules, "function ruleNote(", "\n  }\n")
        assertContains(build, "status: provisional", "JSON.stringify(", "new Date().toISOString()", "\"[\$1]\"","text.trim()")
        assertContains(rules, "`memory/\${type}/rule-\${ruleHash(")
        assertFalse(rules.contains("crypto.subtle."), "missing on plain-http pages")

        val save = section(rules, "async function saveRule(", "\n  }\n")
        assertContains(
            save,
            "if (ruleSaving) return;", "if (!text)", "const engine = base, vault = vaultId, key = apiKey;",
            "method: \"PUT\"", "body: JSON.stringify({ content: ruleNote(type, ruleSubject.value, text) })",
            "postReview(path, \"approve\", revision)", "r.status === 409", "nothing was overwritten", "linkButton(",
            "if (!r.ok) { // a 422", "errorText(r", "r.status === 401 || r.status === 403", "could not be confirmed",
            "waits in Memory review", "it is not active", "ruleForm.reset()", "loadRules();", "loadReview();", "finally {",
        )
        assertFalse(save.contains("expectedRevision"), "leaving it out is what makes the PUT create-only")
        assertFalse(save.contains("innerHTML"), "paths and engine messages are put on the page as text")
        val put = save.indexOf("method: \"PUT\"")
        val approve = save.indexOf("postReview(")
        assertTrue(save.indexOf("if (moved())", put) in put until approve, "the connection is checked before approving")
        assertContains(section(save, "finally {", "}"), "ruleSaving = false;", "setRuleBusy(false);")
        assertContains(rules, "$(\"ruleForm\")", "ruleForm.addEventListener(\"submit\", saveRule)")
        assertContains(rules, "\"No active policies, preferences or procedures.\"", "Add a rule")
    }

    @Test
    fun `the draft is kept, cleared and counted like other typed work`() {
        val js = page("/app.js")
        val reset = section(js, "function resetVaultState(", "function hasUnsavedWork()")
        assertContains(section(reset, "if (!keepDrafts) {", "\n    }\n"), "ruleForm.reset();", "ruleFormMsg.textContent = \"\";")
        assertContains(section(js, "function hasUnsavedWork()", "\n  }\n"), "ruleText.value.trim()", "ruleSubject.value.trim()")
        assertContains(section(js, "$(\"vaultPicker\").addEventListener", "picker.value = vaultId;"), "unsaved rule")

        val css = page("/style.css")
        val touch = css.substring(css.lastIndexOf("@media (pointer: coarse)"))
        assertContains(
            touch,
            ".rule-add summary { min-height: 44px; }",
            ".rule-form input, .rule-form select, .rule-form textarea, .rule-form button { min-height: 44px; font-size: 16px; }",
        )
        assertTrue(touch.trimEnd().endsWith("}\n}"), "the touch block is still the last rule")
    }

    @Test
    fun `a note in the form's shape is listed only after approval, and passes lint`() = runBlocking {
        ApiFixture.create().use { fx ->
            val subject = "He said \"no\": # Кирилица \\ done"
            val text = "Never deploy on Friday.\n\nAsk first."
            val created = fx.put("/api/v1/file?path=${ApiFixture.enc(path)}", createBody(note(subject, text)))
            assertEquals(200, created.statusCode(), created.body())
            fx.index.waitIdle()
            fun items() = json(fx.get(url).body())["items"]!!.jsonArray.map { it.jsonObject }
            assertTrue(items().isEmpty(), "a provisional rule is not in the rulebook")

            val revision = json(created.body())["revision"]!!.jsonPrimitive.content
            val action = Json.encodeToString(MemoryReviewActionDto.serializer(), MemoryReviewActionDto(path, "approve", revision))
            val approved = fx.post("/api/v1/memory/review", action)
            assertEquals(200, approved.statusCode(), approved.body())
            fx.index.waitIdle()

            val item = items().single()
            assertEquals(path, item["path"]!!.jsonPrimitive.content)
            assertEquals(subject, item["subject"]!!.jsonPrimitive.content)
            assertTrue(fx.engine.read(path)!!.text.contains("$text\n"))
            assertEquals("active", MarkdownChunker.parse(fx.engine.read(path)!!.text).status)
            val findings = VaultLint.run(fx.engine, 180, requireApproved = "memory")
            assertTrue(findings.none { it.path == path }, "$findings")
        }
    }

    @Test
    fun `a second create-only PUT answers 409 and changes nothing`() = runBlocking {
        ApiFixture.create().use { fx ->
            val request = "/api/v1/file?path=${ApiFixture.enc(path)}"
            assertEquals(200, fx.put(request, createBody(note("deploys", "First."))).statusCode())
            val before = fx.engine.read(path)!!
            val bytes = Files.readAllBytes(fx.root.resolve(path))

            val again = fx.put(request, createBody(note("deploys", "Second.")))
            assertEquals(409, again.statusCode(), again.body())
            assertContentEquals(bytes, Files.readAllBytes(fx.root.resolve(path)))
            assertEquals(before.revision, fx.engine.read(path)!!.revision)
        }
    }

    @Test
    fun `a rule holding a secret is refused and not stored`() = runBlocking {
        ApiFixture(scanSecrets = true).use { fx ->
            val secret = "AKIA" + "IOSFODNN7EXAMPLE"
            val r = fx.put("/api/v1/file?path=${ApiFixture.enc(path)}", createBody(note("keys", "Use $secret here.")))
            assertEquals(422, r.statusCode(), r.body())
            assertTrue(json(r.body())["message"]!!.jsonPrimitive.content.isNotBlank())
            assertNull(fx.engine.read(path))
        }
    }
}
