package dev.svod.engine.lifecycle

import dev.svod.engine.ServiceArgs
import dev.svod.engine.ServiceReport
import dev.svod.engine.serviceReport
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServiceFileTest {

    private val home: Path = Files.createTempDirectory("svod-service-home")
    private val work: Path = Files.createTempDirectory("svod-service-cfg")
    private val initial = ConfigInit.write(work, "none")
    private val token = initial.token

    // Absolute on whatever host runs the test; it does not have to exist.
    private val launcher = home.resolve("app dir").resolve("SvodEngine").toString()

    private fun config(config: SvodConfig, name: String = "c.json"): Path =
        work.resolve(name).also { Files.writeString(it, SvodConfig.toJson(config)) }

    private fun report(
        os: String,
        configPath: Path = initial.configPath,
        install: Boolean = false,
        launcher: String = this.launcher,
    ): ServiceReport = serviceReport(ServiceArgs(configPath.toString(), install), os, home, launcher)

    private fun filesUnderHome(): List<Path> = Files.walk(home).use { s -> s.filter { it != home }.toList() }

    /** The plist's top dict as key → value element, parsed without loading the external DTD (no network). */
    private fun plistDict(xml: String): Map<String, Element> {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))
        val dict = children(doc.documentElement).single()
        return children(dict).chunked(2).associate { (k, v) -> k.textContent to v }
    }

    private fun children(e: Element): List<Element> =
        (0 until e.childNodes.length).mapNotNull { e.childNodes.item(it) as? Element }

    @Test
    fun `launchd plist escapes XML and keeps the keys of the sample`() {
        val exe = "/Applications/a b & <c> \"d\" 'e'/SvodEngine"
        val cfg = "/Users/x/<cfg> & \"more\"/config.json"
        val xml = ServiceFile.plist(exe, cfg, home)
        val dict = plistDict(xml)
        assertEquals(listOf(exe, cfg), children(dict.getValue("ProgramArguments")).map { it.textContent })
        assertEquals("dev.svod.engine", dict.getValue("Label").textContent)
        assertEquals("true", dict.getValue("RunAtLoad").tagName)
        val keepAlive = children(dict.getValue("KeepAlive"))
        assertEquals(listOf("SuccessfulExit", "false"), listOf(keepAlive[0].textContent, keepAlive[1].tagName))
        assertEquals("Background", dict.getValue("ProcessType").textContent)
        assertEquals("5", dict.getValue("ThrottleInterval").textContent)
        val logs = home.resolve("Library").resolve("Logs").resolve("svod")
        assertEquals(logs.resolve("engine.out.log").toString(), dict.getValue("StandardOutPath").textContent)
        assertEquals(logs.resolve("engine.err.log").toString(), dict.getValue("StandardErrorPath").textContent)
        assertFalse("JAVA_HOME" in xml)
        assertFalse("EnvironmentVariables" in xml)
    }

    @Test
    fun `systemd unit quotes and escapes ExecStart`() {
        val exe = "/opt/a b/\$x/100%/q\"q\\w/SvodEngine"
        val cfg = "/home/u/\$y/50%/q\"q\\w/config.json"
        val lines = ServiceFile.unit(exe, cfg).lines()
        assertEquals(
            "ExecStart=\"/opt/a b/\$x/100%%/q\\\"q\\\\w/SvodEngine\" \"/home/u/\$\$y/50%%/q\\\"q\\\\w/config.json\"",
            lines.single { it.startsWith("ExecStart=") },
        )
        listOf("[Unit]", "[Service]", "[Install]", "Restart=on-failure", "RestartSec=5", "SuccessExitStatus=143", "WantedBy=default.target", "Environment=LC_ALL=C.UTF-8")
            .forEach { assertTrue(it in lines, "$it missing in $lines") }
        assertTrue(lines.any { it.startsWith("Description=") })
    }

    @Test
    fun `print mode puts only the file on stdout and writes nothing`() {
        for ((os, start) in listOf("Mac OS X" to "<?xml", "Linux" to "[Unit]")) {
            val r = report(os)
            assertEquals(0, r.code, "${r.stderr}")
            assertTrue(r.stdout.startsWith(start), r.stdout)
            assertTrue(r.stdout.endsWith("\n"))
            assertTrue(launcher in r.stdout)
            assertTrue(initial.configPath.toAbsolutePath().normalize().toString() in r.stdout)
            assertTrue(r.stderr.any { "--install" in it }, "${r.stderr}")
        }
        assertTrue(report("Mac OS X").stderr.any { "mkdir -p" in it && "Logs" in it })
        assertFalse(report("Linux").stderr.any { "mkdir" in it })
        assertEquals(emptyList(), filesUnderHome())
    }

    @Test
    fun `refusals are one line, exit 2 and write nothing`() {
        val relative = config(initial.config.copy(vaultPath = "vault", vaults = emptyList()), "relative.json")
        val newline = config(initial.config, "a\nb.json")
        val control = config(initial.config, "a\u0001b.json")
        val cases = listOf(
            report("Linux", install = true, launcher = ConfigInit.DEFAULT_LAUNCHER),
            report("Linux", install = true, launcher = "$launcher\nExecStartPre=x"),
            report("Linux", newline, install = true),
            report("Mac OS X", control, install = true),
            report("Linux", relative, install = true),
            report("Windows 11", install = true),
            report("FreeBSD", install = true),
            report("Linux", install = true, launcher = home.resolve("o'brien").resolve("SvodEngine").toString()),
        )
        cases.forEach { r ->
            assertEquals(2, r.code, "${r.stderr}")
            assertEquals("", r.stdout)
            assertEquals(1, r.stderr.size, "${r.stderr}")
            assertFalse('\n' in r.stderr.single(), r.stderr.single())
        }
        assertTrue("README" in cases[0].stderr.single())
        assertTrue("relative" in cases[4].stderr.single())
        assertTrue("README" in cases[5].stderr.single())
        assertEquals(emptyList(), filesUnderHome())
    }

    @Test
    fun `env and relative file refs are warned about and a literal token never appears`() {
        val agent = initial.config.agents.single()
        val absolute = "file:" + work.resolve("abs-token").toAbsolutePath()
        val path = config(
            initial.config.copy(
                agents = listOf(
                    agent,
                    agent.copy(agentId = "b", token = "env:SVOD_TEST_TOKEN"),
                    agent.copy(agentId = "c", token = "file:tokens/c"),
                    agent.copy(agentId = "d", token = absolute),
                ),
            ),
        )
        for (os in listOf("Mac OS X", "Linux")) {
            for (install in listOf(false, true)) {
                val r = report(os, path, install)
                assertEquals(0, r.code, "${r.stderr}")
                val warnings = r.stderr.filter { it.startsWith("warning:") }.joinToString("\n")
                assertTrue("env:SVOD_TEST_TOKEN" in warnings, warnings)
                assertTrue("file:tokens/c" in warnings, warnings)
                assertFalse(absolute in warnings, warnings)
                assertFalse(token in r.stdout)
                assertFalse(r.stderr.any { token in it })
            }
        }
        filesUnderHome().filter { Files.isRegularFile(it) }.forEach { assertFalse(token in Files.readString(it)) }
    }

    @Test
    fun `other relative paths in the config are warned about and absolute ones are not`() {
        val viewer = work.resolve("viewer").toAbsolutePath().toString()
        val path = config(
            initial.config.copy(
                webViewerPath = viewer,
                embedder = initial.config.embedder.copy(onnxLocalPath = "models/e5"),
                mcpTls = SvodConfig.TlsSettings("tls/mcp.p12", "pw-literal", "svod", "pw-literal"),
            ),
        )
        for (os in listOf("Mac OS X", "Linux")) {
            val r = report(os, path)
            assertEquals(0, r.code, "${r.stderr}")
            val warning = r.stderr.single { it.startsWith("warning:") }
            assertTrue("mcpTls.keystorePath 'tls/mcp.p12'" in warning, warning)
            assertTrue("embedder.onnxLocalPath 'models/e5'" in warning, warning)
            assertFalse("webViewerPath" in warning, warning)
            assertFalse(r.stderr.any { "pw-literal" in it })
        }
    }

    @Test
    fun `install writes the file once and never overwrites it`() {
        val cases = listOf(
            Triple("Mac OS X", home.resolve("Library/LaunchAgents/dev.svod.engine.plist"), listOf("launchctl bootstrap gui/\$(id -u) ")),
            Triple(
                "Linux",
                home.resolve(".config/systemd/user/svod.service"),
                listOf("systemctl --user daemon-reload", "systemctl --user enable --now svod", "loginctl enable-linger"),
            ),
        )
        for ((os, target, commands) in cases) {
            val printed = report(os).stdout
            val r = report(os, install = true)
            assertEquals(0, r.code, "${r.stderr}")
            assertEquals(printed, Files.readString(target))
            assertTrue("$target" in r.stdout, r.stdout)
            commands.forEach { assertTrue(it in r.stdout, r.stdout) }
            assertTrue("started by hand" in r.stdout, r.stdout)

            Files.writeString(target, "mine")
            val again = report(os, install = true)
            assertEquals(2, again.code)
            assertEquals("", again.stdout)
            assertTrue("$target" in again.stderr.single(), "${again.stderr}")
            assertContentEquals("mine".toByteArray(), Files.readAllBytes(target))
        }
        assertTrue(Files.isDirectory(home.resolve("Library/Logs/svod")))
    }

    @Test
    fun `install does not write through a dangling symlink`() {
        val target = home.resolve(".config/systemd/user/svod.service")
        Files.createDirectories(target.parent)
        val elsewhere = home.resolve("elsewhere")
        // Creating a symlink needs a privilege on some Windows hosts.
        if (runCatching { Files.createSymbolicLink(target, elsewhere) }.isFailure) return
        assertEquals(2, report("Linux", install = true).code)
        assertFalse(Files.exists(elsewhere))
    }
}
