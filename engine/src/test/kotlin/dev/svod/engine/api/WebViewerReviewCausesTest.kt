package dev.svod.engine.api

import dev.svod.engine.index.NoneEmbedder
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** "Why it waits" in the viewer, checked in the served source (no JS test runner, ADR-0008). */
class WebViewerReviewCausesTest {

    private val js: String by lazy {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        ApiFixture(NoneEmbedder, apiConfig = AppApiServer.Config(webViewerPath = dir.toString())).use { fx ->
            val r = fx.get("/app.js")
            assertEquals(200, r.statusCode())
            r.body().replace("\r\n", "\n")
        }
    }

    private fun block(declaration: String, closing: String): String {
        val start = js.indexOf(declaration)
        assertTrue(start >= 0, "app.js must define $declaration")
        val end = js.indexOf(closing, start)
        assertTrue(end > start, "no end for $declaration in app.js")
        return js.substring(start, end)
    }

    @Test
    fun `every cause code has a label`() {
        val labels = block("const REVIEW_CAUSES = {", "\n  };")
        for (code in listOf(
            "review-required", "requested", "extracted", "uncertain", "contradiction", "no-replace", "import",
            "self-containment", "personal-data", "content-rule",
        )) assertTrue("\"$code\": \"" in labels, "no label for $code")
    }

    @Test
    fun `a waiting row shows its causes, escaped, and tolerates a missing field`() {
        val row = block("function reviewRow(", "\n  }\n")
        assertTrue("!done && Array.isArray(it.reviewCauses) ? it.reviewCauses : []" in row, row)
        assertTrue("Why it waits: \${causes.map((c) => esc(causeText(c))).join(\" · \")}" in row, row)
        assertTrue("return cause;" in block("function causeText(", "\n  }\n"), "an unknown code is shown as sent")
    }
}
