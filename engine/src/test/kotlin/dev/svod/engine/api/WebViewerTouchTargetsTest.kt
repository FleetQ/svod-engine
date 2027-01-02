package dev.svod.engine.api

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * On touch screens (pointer: coarse) the reference viewer's small controls (review and conflict
 * actions, both Refresh buttons, the header Engine URL and API key fields, tag chips) must be at
 * least 44px tall (WCAG 2.5.5 / 2.5.8). The desktop rules stay as they are. There is no browser in
 * the test sandbox, so this checks the stylesheet text.
 */
class WebViewerTouchTargetsTest {

    private fun viewerDir(): Path {
        val projectDir = System.getProperty("svod.projectDir")
        assertNotNull(projectDir, "the svod.projectDir system property must be set by engine/build.gradle.kts")
        val dir = Paths.get(projectDir, "..", "examples", "web-viewer").normalize()
        assertTrue(Files.isDirectory(dir), "the reference viewer folder must exist at $dir")
        return dir
    }

    private fun css(): String = Files.readString(viewerDir().resolve("style.css"))

    /**
     * Start index, body and closing-brace index of the `@media (pointer: coarse)` block that follows
     * the tap-target comment.
     */
    private fun touchBlock(css: String): Triple<Int, String, Int> {
        val marker = css.indexOf("44px tap targets")
        assertTrue(marker >= 0, "style.css must have a commented touch tap-target block")
        val start = css.indexOf("@media (pointer: coarse)", marker)
        assertTrue(start >= 0, "the tap-target comment must be followed by an @media (pointer: coarse) block")
        val open = css.indexOf('{', start)
        assertTrue(open >= 0, "the @media (pointer: coarse) block must open with '{'")
        var depth = 0
        var i = open
        while (i < css.length) {
            when (css[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) break }
            }
            i++
        }
        assertTrue(depth == 0, "the @media (pointer: coarse) block must be closed")
        return Triple(start, css.substring(open + 1, i), i)
    }

    /** Declarations of the rule in [block] whose selector list is exactly [selector]. */
    private fun rule(block: String, selector: String): String {
        // The selector must start a rule (block start, or after `;`, `{`, `}` or a comment's `/`), so
        // `.chips` does not match `.result .chips` and `.tag-chip` does not match `button.tag-chip`.
        val match = Regex("(?:^|[;{}/])\\s*" + Regex.escape(selector) + "\\s*\\{").find(block)
        assertNotNull(match, "the touch block must have a rule for '$selector'")
        val open = match.range.last
        return block.substring(open + 1, block.indexOf('}', open))
    }

    @Test
    fun `small buttons get 44px tap targets on touch screens`() {
        val (_, block) = touchBlock(css())
        val buttons = rule(block, ".review-actions button, .review-tools button, .conflict-actions button")
        assertTrue(buttons.contains("min-height: 44px"), "review, refresh and conflict buttons are at least 44px tall")
        assertTrue(buttons.contains("font-size: 14px"), "the touch buttons use the body text size")
        val rows = rule(block, ".review-actions, .conflict-actions")
        assertTrue(rows.contains("flex-wrap: wrap"), "the larger action buttons wrap on narrow phones")
    }

    @Test
    fun `tag chips and header fields get 44px tap targets on touch screens`() {
        val (_, block) = touchBlock(css())
        val chip = rule(block, ".tag-chip")
        assertTrue(chip.contains("min-height: 44px"), "tag chips are at least 44px tall")
        assertTrue(rule(block, ".chips").contains("gap: 8px"), "neighbouring chips keep space between them")
        val endpoint = rule(block, ".endpoint")
        assertTrue(endpoint.contains("min-height: 44px"), "the Engine URL and API key fields are at least 44px tall")
        assertTrue(endpoint.contains("font-size: 16px"), "16px stops iOS Safari zooming in on focus")
    }

    @Test
    fun `audit filters get 44px tap targets on touch screens`() {
        val (_, block) = touchBlock(css())
        val filters = rule(block, ".audit-filters input, .audit-filters select, .audit-filters button")
        assertTrue(filters.contains("min-height: 44px"), "the audit filter fields and button are at least 44px tall")
        assertTrue(filters.contains("font-size: 16px"), "16px stops iOS Safari zooming in on focus")
    }

    @Test
    fun `search form, merge editor and offline Retry get touch sizes on touch screens`() {
        val (_, block) = touchBlock(css())
        val search = rule(block, ".search-form input, .search-form select, .search-form button")
        assertTrue(search.contains("min-height: 44px"), "the search fields, mode select and Search button are at least 44px tall")
        assertTrue(search.contains("font-size: 16px"), "16px stops iOS Safari zooming in on focus")
        assertTrue(rule(block, ".search-form, .search-row").contains("gap: 8px"), "the larger search controls keep space between them")
        assertTrue(rule(block, ".merge-edit").contains("font-size: 16px"), "16px stops iOS Safari zooming in on the merge editor")
        val retry = rule(block, ".offline button")
        assertTrue(retry.contains("min-height: 44px"), "the offline Retry button is at least 44px tall")
        assertTrue(retry.contains("font-size: 16px"), "the offline Retry button uses a touch-size label")
    }

    @Test
    fun `review filters get 44px tap targets on touch screens`() {
        val (_, block, end) = touchBlock(css())
        val filters = rule(block, ".review-filters select, .review-filters button")
        assertTrue(filters.contains("min-height: 44px"), "the review filter selects and Clear button are at least 44px tall")
        assertTrue(filters.contains("font-size: 16px"), "16px stops iOS Safari zooming in on focus")
        assertTrue(css().substring(end + 1).isBlank(), "the touch block stays the last rule")
    }

    @Test
    fun `bulk review controls get 44px tap targets on touch screens`() {
        val (_, block) = touchBlock(css())
        for (selector in listOf(".review-bulk button", ".review-bulk label", ".review-pick")) {
            assertTrue(rule(block, selector).contains("min-height: 44px"), "$selector is at least 44px tall")
        }
    }

    @Test
    fun `the vault picker gets a 44px tap target on touch screens`() {
        val (_, block, end) = touchBlock(css())
        val picker = rule(block, ".vault-picker")
        assertTrue(picker.contains("min-height: 44px"), "the vault picker is at least 44px tall")
        assertTrue(picker.contains("font-size: 16px"), "16px stops iOS Safari zooming in on focus")
        assertTrue(css().substring(end + 1).isBlank(), "the touch block stays the last rule")
    }

    @Test
    fun `the Copy link button gets a 44px tap target on touch screens`() {
        val (_, block) = touchBlock(css())
        val copy = rule(block, "button.ghost.linkish.copy-link")
        assertTrue(copy.contains("padding: 12px 0"), "the same 44px hit area as the back link")
        assertTrue(copy.contains("margin: -12px 0 -12px 12px"), "the pane head's layout is left alone")
        assertTrue(css().contains("button.ghost.linkish.copy-link[hidden] { display: none; }"), "hidden stays hidden")
    }

    @Test
    fun `the desktop layout is unchanged`() {
        val css = css().replace("\r\n", "\n") // a CRLF checkout must not hide the multi-line merge-edit rule
        val (_, block, end) = touchBlock(css)
        assertFalse(block.contains("!important"), "the touch block wins by source order, not !important")
        assertTrue(css.substring(end + 1).isBlank(), "the touch block sits after every other rule")
        for (desktop in listOf(
            ".review-actions button, .review-tools button { margin: 0; padding: 4px 12px; font-size: 12px; }",
            ".conflict-actions button { margin: 0; padding: 4px 12px; font-size: 12px; }",
            "--header-h: 52px;",
            ".search-form button { align-self: flex-start; margin-top: 2px; }",
            ".search-row { display: flex; gap: 6px; }",
            "font-family: var(--mono); font-size: 12px; line-height: 1.5;\n}\n.merge-edit:focus",
        )) assertTrue(css.contains(desktop), "the desktop rule '$desktop' stays as it was")
    }
}
