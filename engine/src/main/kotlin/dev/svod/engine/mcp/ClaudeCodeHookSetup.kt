package dev.svod.engine.mcp

import dev.svod.engine.lifecycle.ConfigInit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Setting up the Claude Code hooks: the settings `svod-engine hook settings` prints, and the start of
 * `hook session-end --background`. Neither edits a settings file or puts a token anywhere.
 */
object ClaudeCodeHookSetup {

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private val prettyJson = Json { prettyPrint = true; prettyPrintIndent = "  " }

    /** Characters a POSIX shell takes literally in an unquoted word. */
    private val SHELL_SAFE = Regex("""[\p{L}\p{N}_./:@%+=,-]+""")

    /** [word] as one word of a hook command. On Windows with forward slashes, which Git Bash keeps. */
    fun shellWord(word: String, windows: Boolean): String {
        val w = if (windows) word.replace('\\', '/') else word
        return if (SHELL_SAFE.matches(w)) w else "'${w.replace("'", "'\\''")}'"
    }

    /** The `hooks` settings to merge into Claude Code's settings.json; shell-form commands, no `args`. */
    fun settingsJson(launcher: String, url: String?, windows: Boolean): String {
        val engine = shellWord(launcher, windows)
        val suffix = url?.let { " --url " + shellWord(it, windows) }.orEmpty()
        fun hook(command: String, timeout: Int, matcher: String? = null): JsonObject = buildJsonObject {
            if (matcher != null) put("matcher", matcher)
            putJsonArray("hooks") {
                addJsonObject { put("type", "command"); put("command", "$engine $command$suffix"); put("timeout", timeout) }
            }
        }
        val settings = buildJsonObject {
            putJsonObject("hooks") {
                putJsonArray("SessionStart") { add(hook("hook session-start", 30, "startup|clear|compact")) }
                putJsonArray("SessionEnd") { add(hook("hook session-end --background", 10)) }
            }
        }
        return prettyJson.encodeToString(JsonObject.serializer(), settings)
    }

    /**
     * Starts this engine's `hook session-end` with the hook input on its stdin and returns without waiting for it.
     * Its output replaces the log (`SVOD_HOOK_LOG`). The child inherits the environment, which holds the token.
     * Never throws: a failure is one line on [err].
     */
    fun startSessionEnd(url: String?, input: InputStream, err: PrintStream) {
        try {
            val bytes = input.readNBytes(ClaudeCodeHook.MAX_HOOK_INPUT_BYTES + 1)
            val process = start(url)
            // A child that stops early (no token) closes the pipe; it has logged why.
            try {
                process.outputStream.use { it.write(bytes) }
            } catch (_: IOException) {
            }
        } catch (e: Exception) {
            err.println("svod-engine hook: could not start the background process (${e.javaClass.simpleName})")
        }
    }

    private fun start(url: String?): Process {
        val launcher = ConfigInit.resolveLauncher()
        val plainJvm = launcher == ConfigInit.DEFAULT_LAUNCHER
        val engine = if (plainJvm) {
            listOf(Paths.get(System.getProperty("java.home"), "bin", "java").toString(), "dev.svod.engine.MainKt")
        } else {
            listOf(launcher)
        }
        val command = engine + listOf("hook", "session-end") + url?.let { listOf("--url", it) }.orEmpty()
        val log = openLog()

        fun builder(words: List<String>) = ProcessBuilder(words).redirectErrorStream(true).apply {
            redirectOutput(if (log == null) ProcessBuilder.Redirect.DISCARD else ProcessBuilder.Redirect.to(log))
            if (plainJvm) environment()["CLASSPATH"] = System.getProperty("java.class.path")
            // So that an app-image launcher started by itself behaves like a fresh start.
            environment().remove("_JPACKAGE_LAUNCHER")
        }

        if (!System.getProperty("os.name").startsWith("windows", ignoreCase = true)) {
            try {
                return builder(listOf("nohup") + command).start()
            } catch (_: IOException) {
                // No nohup: start the engine directly.
            }
        }
        return builder(command).start()
    }

    /** The emptied log file, or null when it cannot be opened. */
    private fun openLog(): File? = runCatching {
        val path = System.getenv("SVOD_HOOK_LOG")?.takeIf { it.isNotEmpty() }?.let { Paths.get(it) }
            ?: Paths.get(System.getProperty("user.home"), ".svod", "claude-code-hook.log")
        path.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        Files.newOutputStream(path).close()
        path.toFile()
    }.getOrNull()
}
