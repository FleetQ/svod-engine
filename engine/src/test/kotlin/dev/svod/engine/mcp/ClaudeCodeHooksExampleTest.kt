package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** examples/claude-code-hooks: the settings snippet, the background wrapper and the links to them. */
class ClaudeCodeHooksExampleTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val dir = repoRoot.resolve("examples/claude-code-hooks")

    private fun read(rel: String) = Files.readString(repoRoot.resolve(rel))

    @Test
    fun `settings json has only the two session hooks, real commands and no token`() {
        val text = Files.readString(dir.resolve("settings.json"))
        assertFalse(Regex("(?i)token|bearer").containsMatchIn(text), text)
        val hooks = Json.parseToJsonElement(text).jsonObject["hooks"]!!.jsonObject
        assertEquals(setOf("SessionStart", "SessionEnd"), hooks.keys)
        assertEquals("startup|clear|compact", hooks["SessionStart"]!!.jsonArray.single().jsonObject["matcher"]!!.jsonPrimitive.content)
        fun command(event: String): String {
            val hook = hooks[event]!!.jsonArray.single().jsonObject["hooks"]!!.jsonArray.single().jsonObject
            assertEquals("command", hook["type"]!!.jsonPrimitive.content)
            assertTrue(hook["timeout"]!!.jsonPrimitive.int > 0)
            return hook["command"]!!.jsonPrimitive.content
        }
        assertEquals("svod-engine hook session-start", command("SessionStart"))
        assertTrue(parseCommand(arrayOf("hook", "session-start")) is Command.Hook)
        assertEquals("sh /ABSOLUTE/PATH/TO/session-end.sh", command("SessionEnd"))
        assertTrue("svod-engine hook session-end" in Files.readString(dir.resolve("session-end.sh")))
    }

    @Test
    fun `the setup offers the printed settings before the manual script`() {
        val setup = Files.readString(dir.resolve("README.md")).substringAfter("## Setup").substringBefore("\n## ")
        val script = setup.indexOf("session-end.sh")
        assertTrue(script >= 0, setup)
        for (expected in listOf("hook settings", "--background")) {
            assertTrue(setup.indexOf(expected) in 0 until script, "'$expected' should come before the script: $setup")
        }
    }

    @Test
    fun `the example is linked`() {
        assertTrue("(claude-code-hooks/README.md)" in read("examples/README.md"))
        assertTrue("(examples/claude-code-hooks/README.md)" in read("README.md"))
        assertTrue("(../examples/claude-code-hooks/README.md)" in read("docs/connect-clients.md"))
    }

    /** Runs the wrapper with [path] as PATH; returns the exit code once its stdout and stderr are closed. */
    private fun runScript(home: Path, path: String, input: String, env: Map<String, String> = emptyMap()): Int {
        val builder = ProcessBuilder("/bin/sh", dir.resolve("session-end.sh").toString()).redirectErrorStream(true)
        builder.environment().apply {
            clear(); put("PATH", path); put("HOME", home.toString()); putAll(env)
        }
        val process = builder.start()
        process.outputStream.use { it.write(input.toByteArray()) }
        assertEquals("", process.inputStream.readBytes().decodeToString())
        assertTrue(process.waitFor(30, TimeUnit.SECONDS))
        return process.exitValue()
    }

    @Test
    fun `session-end script returns before the engine command finishes and passes the hook input`() {
        val tmp = Files.createTempDirectory("svod-hook-script-")
        try {
            val received = tmp.resolve("received")
            val stub = Files.writeString(
                tmp.resolve("svod-engine"),
                "#!/bin/sh\nsleep 3\necho \"args: \$*\" >&2\ncat > \"$received.tmp\"\nmv \"$received.tmp\" \"$received\"\n",
            )
            stub.toFile().setExecutable(true)
            val input = """{"session_id":"s","transcript_path":"/tmp/a b/'q'.jsonl","x":"%s \n"}"""
            assertEquals(0, runScript(tmp, "$tmp:/usr/bin:/bin", input))
            assertFalse(Files.exists(received), "the script waited for svod-engine")
            val deadline = System.currentTimeMillis() + 30_000
            while (!Files.exists(received) && System.currentTimeMillis() < deadline) Thread.sleep(100)
            assertEquals(input, Files.readString(received))
            assertTrue("args: hook session-end" in Files.readString(tmp.resolve(".svod/claude-code-hook.log")))
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun `session-end script exits 0 without svod-engine and with an unwritable log`() {
        val tmp = Files.createTempDirectory("svod-hook-script-")
        try {
            assertEquals(0, runScript(tmp, "/usr/bin:/bin", "{}"))
            assertEquals(0, runScript(tmp, "/usr/bin:/bin", "{}", mapOf("SVOD_HOOK_LOG" to "/dev/null/no/log")))
        } finally {
            Thread.sleep(500) // let the background job finish before its folder goes away
            tmp.toFile().deleteRecursively()
        }
    }
}
