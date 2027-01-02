package dev.svod.engine.mcp

import dev.svod.engine.lifecycle.ConfigInit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `svod-engine hook settings`: the Claude Code settings it prints. */
class ClaudeCodeHookSetupTest {

    private fun hooks(launcher: String, url: String? = null, windows: Boolean = false): JsonObject {
        val root = Json.parseToJsonElement(ClaudeCodeHookSetup.settingsJson(launcher, url, windows)).jsonObject
        assertEquals(setOf("hooks"), root.keys)
        return root["hooks"]!!.jsonObject
    }

    private fun entry(hooks: JsonObject, event: String) = hooks[event]!!.jsonArray.single().jsonObject

    private fun hook(hooks: JsonObject, event: String) = entry(hooks, event)["hooks"]!!.jsonArray.single().jsonObject

    private fun command(hooks: JsonObject, event: String) = hook(hooks, event)["command"]!!.jsonPrimitive.content

    @Test
    fun `settings hold exactly the two session hooks with the launcher in a shell command`() {
        val hooks = hooks("/opt/svod/bin/svod-engine")
        assertEquals(setOf("SessionStart", "SessionEnd"), hooks.keys)
        assertEquals("startup|clear|compact", entry(hooks, "SessionStart")["matcher"]!!.jsonPrimitive.content)
        assertEquals(setOf("hooks"), entry(hooks, "SessionEnd").keys)
        for ((event, timeout) in listOf("SessionStart" to 30, "SessionEnd" to 10)) {
            assertEquals(setOf("type", "command", "timeout"), hook(hooks, event).keys)
            assertEquals("command", hook(hooks, event)["type"]!!.jsonPrimitive.content)
            assertEquals(timeout, hook(hooks, event)["timeout"]!!.jsonPrimitive.int)
        }
        assertEquals("/opt/svod/bin/svod-engine hook session-start", command(hooks, "SessionStart"))
        assertEquals("/opt/svod/bin/svod-engine hook session-end --background", command(hooks, "SessionEnd"))
    }

    @Test
    fun `the bare fallback launcher stays bare and a url is added only when given`() {
        val bare = hooks(ConfigInit.DEFAULT_LAUNCHER)
        assertEquals("svod-engine hook session-start", command(bare, "SessionStart"))
        assertEquals("svod-engine hook session-end --background", command(bare, "SessionEnd"))
        val url = "http://127.0.0.1:9000/mcp"
        val withUrl = hooks(ConfigInit.DEFAULT_LAUNCHER, url)
        assertEquals("svod-engine hook session-start --url $url", command(withUrl, "SessionStart"))
        assertEquals("svod-engine hook session-end --background --url $url", command(withUrl, "SessionEnd"))
    }

    @Test
    fun `windows paths use forward slashes and are quoted only when needed`() {
        val plain = hooks("C:\\svod\\svod-engine.exe", windows = true)
        assertEquals("C:/svod/svod-engine.exe hook session-start", command(plain, "SessionStart"))
        val spaced = hooks("C:\\Program Files\\Svod\\svod-engine.exe", windows = true)
        assertEquals("'C:/Program Files/Svod/svod-engine.exe' hook session-start", command(spaced, "SessionStart"))
    }

    @Test
    fun `a posix shell reads every quoted word back unchanged`() {
        assertEquals("svod-engine", ClaudeCodeHookSetup.shellWord("svod-engine", windows = false))
        assertEquals("'/a b/it'\\''s'", ClaudeCodeHookSetup.shellWord("/a b/it's", windows = false))
        for (word in listOf("/a b/svod", "/a/it's", "/a/\$HOME/`id`", "/a/b\\c", "~/svod", "/a;b&c|d", "/a/(x)*?", "")) {
            val quoted = ClaudeCodeHookSetup.shellWord(word, windows = false)
            val process = ProcessBuilder("/bin/sh", "-c", "printf %s $quoted").redirectErrorStream(true).start()
            val read = process.inputStream.readBytes().decodeToString()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(word, read, quoted)
        }
    }
}
