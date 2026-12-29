package dev.svod.engine.mcp

import dev.svod.engine.Command
import dev.svod.engine.parseCommand
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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

/** examples/claude-code-hooks: the settings snippet and the background SessionEnd wrapper. */
class ClaudeCodeHooksExampleTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val dir: Path = repoRoot.resolve("examples/claude-code-hooks")

    private fun read(rel: String) = Files.readString(repoRoot.resolve(rel))

    @Test
    fun `settings json wires only SessionStart and SessionEnd to real commands and holds no token`() {
        val text = Files.readString(dir.resolve("settings.json"))
        assertFalse(Regex("(?i)token|bearer").containsMatchIn(text), text)
        val hooks = Json.parseToJsonElement(text).jsonObject["hooks"]!!.jsonObject
        assertEquals(setOf("SessionStart", "SessionEnd"), hooks.keys)
        fun entries(event: String) = hooks[event]!!.jsonArray.map { it.jsonObject }
        fun commands(event: String): List<String> = entries(event).flatMap { entry: JsonObject ->
            entry["hooks"]!!.jsonArray.map { it.jsonObject }.onEach { assertTrue("timeout" in it, "$event needs a timeout") }
                .map { it["command"]!!.jsonPrimitive.content }
        }
        assertEquals("startup|clear|compact", entries("SessionStart").single()["matcher"]!!.jsonPrimitive.content)
        assertEquals(listOf("svod-engine hook session-start"), commands("SessionStart"))
        assertTrue(parseCommand(arrayOf("hook", "session-start")) !is Command.Unknown)
        assertEquals(listOf("sh /ABSOLUTE/PATH/TO/session-end.sh"), commands("SessionEnd"))
        assertTrue("svod-engine hook session-end" in Files.readString(dir.resolve("session-end.sh")))
    }

    @Test
    fun `the example README is linked`() {
        assertTrue(Files.isRegularFile(dir.resolve("README.md")))
        assertTrue("](claude-code-hooks/README.md)" in read("examples/README.md"))
        assertTrue("](examples/claude-code-hooks/README.md)" in read("README.md"))
        assertTrue("](../examples/claude-code-hooks/README.md)" in read("docs/connect-clients.md"))
    }

    private fun start(path: String, work: Path, input: String): Process {
        val pb = ProcessBuilder("/bin/sh", dir.resolve("session-end.sh").toString()).redirectErrorStream(true)
        pb.environment()["PATH"] = path
        pb.environment()["HOME"] = work.toString()
        pb.environment().remove("SVOD_HOOK_LOG")
        val p = pb.start()
        p.outputStream.use { it.write(input.toByteArray()) }
        return p
    }

    private val input = """{"session_id":"abc","transcript_path":"/tmp/a b/'quoted'.jsonl","note":"100% \n"}"""

    @Test
    fun `session-end sh returns before the engine command finishes and passes the hook input on`() {
        val work = Files.createTempDirectory("svod-hook-sh-")
        val bin = Files.createDirectory(work.resolve("bin"))
        val stub = bin.resolve("svod-engine")
        Files.writeString(
            stub,
            "#!/bin/sh\ncat > '$work/stdin.tmp'\nprintf '%s' \"\$*\" > '$work/args'\nmv '$work/stdin.tmp' '$work/stdin'\n" +
                "sleep 5\necho done > '$work/done'\n",
        )
        stub.toFile().setExecutable(true)
        val p = start("$bin:/usr/bin:/bin", work, input)
        // Reading to the end also proves that the background command holds none of the script's pipes.
        val output = p.inputStream.readBytes().decodeToString()
        assertTrue(p.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, p.exitValue(), output)
        assertFalse(Files.exists(work.resolve("done")), "the script waited for the engine command")
        val deadline = System.currentTimeMillis() + 30_000
        while (!Files.exists(work.resolve("done")) && System.currentTimeMillis() < deadline) Thread.sleep(100)
        assertEquals(input, Files.readString(work.resolve("stdin")))
        assertEquals("hook session-end", Files.readString(work.resolve("args")))
        assertTrue(Files.exists(work.resolve(".svod/claude-code-hook.log")))
    }

    @Test
    fun `session-end sh exits 0 without svod-engine`() {
        val work = Files.createTempDirectory("svod-hook-sh-")
        val p = start("/usr/bin:/bin", work, input)
        p.inputStream.readBytes()
        assertTrue(p.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, p.exitValue())
    }
}
