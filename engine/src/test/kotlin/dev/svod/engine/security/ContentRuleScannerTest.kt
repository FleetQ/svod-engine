package dev.svod.engine.security

import dev.svod.engine.lifecycle.SvodConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ContentRuleScannerTest {

    private val codename = ContentRuleScanner.Rule("codename", Regex("(?i)project\\s+falcon"), ContentRuleScanner.Action.REJECT, null)
    private val customer = ContentRuleScanner.Rule("customer-ref", Regex("CUST-\\d+"), ContentRuleScanner.Action.REVIEW, listOf("customers/"))

    @Test
    fun `a rule finds a match with its 1-based line number`() {
        val scanner = ContentRuleScanner(listOf(codename))
        val findings = scanner.scan("notes/x.md", "# Plan\nWe start Project Falcon soon.\n")
        assertEquals(1, findings.size)
        val f = findings.single()
        assertEquals("codename", f.rule)
        assertEquals(ContentRuleScanner.Action.REJECT, f.action)
        assertEquals(2, f.line)
        assertEquals("codename (line 2)", f.report())
    }

    @Test
    fun `paths limit a rule to folder prefixes, omitted paths apply everywhere`() {
        val scanner = ContentRuleScanner(listOf(codename, customer))
        val text = "Ref CUST-42 for project falcon\n"
        assertEquals(setOf("codename", "customer-ref"), scanner.scan("customers/acme.md", text).map { it.rule }.toSet())
        assertEquals(setOf("codename", "customer-ref"), scanner.scan("/customers/acme.md", text).map { it.rule }.toSet())
        assertEquals(listOf("codename"), scanner.scan("notes/x.md", text).map { it.rule })
        assertTrue(customer.appliesTo("customers/acme.md"))
        assertFalse(customer.appliesTo("notes/x.md"))
        assertTrue(codename.appliesTo("anything/at/all.md"))
    }

    @Test
    fun `paths match after VaultPath-style normalisation and only whole folders`() {
        assertTrue(customer.appliesTo("customers\\acme.md"), "backslashes are stored as slashes")
        assertTrue(customer.appliesTo("customers/sub\\deep.md"))
        assertTrue(customer.appliesTo("customers/acme.md/"))
        val noSlash = customer.copy(paths = listOf("customers"))
        assertTrue(noSlash.appliesTo("customers/acme.md"))
        assertTrue(noSlash.appliesTo("customers\\acme.md"))
        assertFalse(noSlash.appliesTo("customers-archive/acme.md"), "a prefix names a folder, not a string prefix")
        val text = "Ref CUST-42\n"
        assertEquals(listOf("customer-ref"), ContentRuleScanner(listOf(customer)).scan("customers\\acme.md", text).map { it.rule })
    }

    @Test
    fun `report and toString never carry the matched text`() {
        val f = ContentRuleScanner(listOf(customer)).scan("customers/a.md", "x\ny CUST-12345\n").single()
        assertFalse("CUST-12345" in f.report(), f.report())
        assertFalse("CUST-12345" in f.toString(), f.toString())
        assertEquals("customer-ref (line 2)", f.report())
    }

    @Test
    fun `every match on a line is found`() {
        val findings = ContentRuleScanner(listOf(customer)).scan("customers/a.md", "CUST-1 and CUST-2\n")
        assertEquals(2, findings.size)
        assertTrue(findings.all { it.line == 1 })
    }

    @Test
    fun `OFF and an empty list find nothing`() {
        assertFalse(ContentRuleScanner.OFF.enabled)
        assertTrue(ContentRuleScanner.OFF.scan("notes/x.md", "project falcon").isEmpty())
        val empty = ContentRuleScanner.from(emptyList())
        assertFalse(empty.enabled)
        assertTrue(empty.scan("notes/x.md", "project falcon").isEmpty())
    }

    @Test
    fun `from compiles config settings and parses the action ignoring case`() {
        val scanner = ContentRuleScanner.from(
            listOf(
                SvodConfig.ContentRuleSettings("codename", "(?i)project\\s+falcon", "Reject"),
                SvodConfig.ContentRuleSettings("customer-ref", "CUST-\\d+", "REVIEW", listOf("customers/")),
            ),
        )
        assertTrue(scanner.enabled)
        val findings = scanner.scan("customers/a.md", "project falcon\nCUST-9\n")
        assertEquals(listOf("codename" to ContentRuleScanner.Action.REJECT, "customer-ref" to ContentRuleScanner.Action.REVIEW), findings.map { it.rule to it.action })
        assertEquals(listOf(1, 2), findings.map { it.line })
    }
}
