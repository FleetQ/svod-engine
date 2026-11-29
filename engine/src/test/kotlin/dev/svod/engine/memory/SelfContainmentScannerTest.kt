package dev.svod.engine.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SelfContainmentScannerTest {

    private val scanner = SelfContainmentScanner(true)

    private fun rules(content: String): List<String> = scanner.scan(content).map { it.rule }
    private fun phrases(content: String, rule: String): List<String> =
        scanner.scan(content).filter { it.rule == rule }.map { it.phrase }

    @Test
    fun `relative time in English and Bulgarian, single and multi-word`() {
        assertEquals(
            listOf(SelfContainmentScanner.Finding("relative-time", 1, "yesterday")),
            scanner.scan("Deployed the fix yesterday"),
        )
        assertEquals(listOf("вчера"), phrases("Пуснахме поправката вчера", "relative-time"))
        assertEquals(listOf("миналата седмица"), phrases("Сменихме ключа миналата седмица", "relative-time"))
        assertEquals(listOf("last  week"), phrases("Rotated last  week", "relative-time"))
    }

    @Test
    fun `a line with an absolute date is not flagged for relative time`() {
        assertTrue(rules("Also today (2026-04-27) the flag moved").isEmpty())
        assertTrue(rules("Днес, 29.11.2026, сменихме ключа").isEmpty())
        assertTrue(rules("Deployed today at 2026-11-29T10:00Z").isEmpty(), "an ISO instant anchors the line")
        assertEquals(listOf(2), scanner.scan("Seen on 2026-04-27.\nStill broken today").map { it.line })
    }

    @Test
    fun `word boundaries hold, Cyrillic included`() {
        assertTrue(rules("todays build, yesterdayish, днеска, утрешен").isEmpty())
    }

    @Test
    fun `context references`() {
        assertEquals(listOf("as discussed above"), phrases("Use port 7517 as discussed above", "context-reference"))
        assertEquals(listOf("this session"), phrases("Both happened once in this session", "context-reference"))
        assertEquals(listOf("по-горе"), phrases("Ключът е описан по-горе", "context-reference"))
        assertEquals(listOf("както обсъдихме"), phrases("Деплойваме само с PR, както обсъдихме", "context-reference"))
        assertTrue(rules("Projects with none of the above are skipped").isEmpty())
    }

    @Test
    fun `leading pronoun only on the first word of the content`() {
        assertEquals(listOf("It"), phrases("It broke after the upgrade to 1.25", "leading-pronoun"))
        assertEquals(listOf("This"), phrases("This is why the index is rebuilt", "leading-pronoun"))
        assertEquals(listOf("Той"), phrases("Той не работи на ARM", "leading-pronoun"))
        assertEquals(listOf("It"), phrases("- It needs JDK 20", "leading-pronoun"))
        assertEquals(listOf("It"), phrases("# It needs JDK 20", "leading-pronoun"))
        assertTrue(rules("This repo uses Gradle").isEmpty())
        assertTrue(rules("Italy hosts the mirror").isEmpty())
        assertTrue(rules("IT support owns the runner").isEmpty(), "the acronym IT is not the pronoun it")
        assertTrue(rules("Tested on macOS 15").isEmpty())
        assertTrue(rules("Тестовете минават").isEmpty())
        assertTrue(rules("The engine needs JDK 20.\nIt is set in build.gradle.kts").isEmpty())
        assertEquals(listOf(2), scanner.scan("\nThey moved the runner").map { it.line })
    }

    @Test
    fun `fenced code, inline code and quoted text are skipped`() {
        assertTrue(rules("Run this:\n```\necho today\nas discussed above\n```\nDone.").isEmpty())
        assertTrue(rules("The cron is named `backup-today`.").isEmpty())
        assertTrue(rules("The error reads \"unavailable for this session\" until reconnect").isEmpty())
        assertTrue(rules("Съобщението е „опитайте утре“ при лимит").isEmpty())
        assertEquals(listOf(5), scanner.scan("Run:\n```\nls\n```\nRotated yesterday").map { it.line })
        assertEquals(listOf("днес"), phrases("Пишеше „ок“ и после днес “ok”", "relative-time"), "both quote styles on one line")
        assertTrue(rules("Пишеше „днес“ и после “ok”").isEmpty())
    }

    @Test
    fun `a first line that is only quoted text still counts as the first line`() {
        assertTrue(rules("\"Connection refused\"\nIt broke after the upgrade").isEmpty())
    }

    @Test
    fun `one finding per rule per line, several rules on one line`() {
        assertEquals(
            listOf("leading-pronoun", "relative-time", "context-reference"),
            rules("They fixed it yesterday and today, as mentioned above, see above"),
        )
    }

    @Test
    fun `disabled scanner finds nothing`() {
        assertTrue(SelfContainmentScanner.OFF.scan("They fixed it yesterday, as discussed above").isEmpty())
    }

    @Test
    fun `report names rule, line and phrase`() {
        assertEquals("relative-time (line 1): 'yesterday'", scanner.scan("Rotated yesterday").single().report())
    }
}
