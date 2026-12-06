package dev.svod.engine.api

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reference viewer shows when the vault is read-only and explains a refused write. There is no
 * JS test runner by design (ADR-0008), so this checks the bundled files.
 */
class WebViewerReadOnlyTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun file(name: String) = Files.readString(viewerDir().resolve(name))

    @Test
    fun `index html has a hidden read-only banner that announces itself`() {
        val tag = Regex("""<div id="readonly-banner"[^>]*>""").find(file("index.html"))?.value
        assertNotNull(tag, "the banner element exists")
        assertTrue(tag.contains("role=\"status\""), tag)
        assertTrue(tag.contains("hidden"), "starts hidden: $tag")
    }

    @Test
    fun `app js reads the vault state and unhides the banner`() {
        val js = file("app.js")
        assertTrue(js.contains("/api/v1/vaults"), "fetches the vault list")
        assertTrue(js.contains("readonly-banner"), "finds the banner")
        assertTrue(js.contains(".readOnly"), "reads the readOnly flag")
    }

    @Test
    fun `app js explains a 423 on review, resolve and restore`() {
        val js = file("app.js")
        assertTrue(Regex("""status === 423""").findAll(js).count() >= 3, "each write handler handles 423")
        assertTrue(js.contains("vault_read_only"), "names the error code")
    }

    @Test
    fun `style css styles the banner`() {
        assertTrue(file("style.css").contains("#readonly-banner"))
    }
}
