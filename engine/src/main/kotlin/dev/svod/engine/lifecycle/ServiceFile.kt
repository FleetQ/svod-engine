package dev.svod.engine.lifecycle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption

/**
 * The service file of `svod-engine service`: a launchd user agent (macOS) or a systemd user unit (Linux) that starts
 * the engine with an absolute launcher and config path. It never runs launchctl, systemctl or loginctl.
 */
object ServiceFile {

    /** Also the label of dist/launchd/dev.svod.engine.plist; the app and the viewer start the engine by it. */
    const val LAUNCHD_LABEL = "dev.svod.engine"

    enum class Os { MACOS, LINUX }

    /** One service file: where it goes, what it holds, and how to enable it. [logDir] is set on macOS only. */
    data class Service(
        val os: Os,
        val target: Path,
        val content: String,
        val logDir: Path?,
        val enableCommands: List<String>,
        val enableNote: String,
        val warnings: List<String>,
    )

    private fun osOf(name: String): Os? = when {
        name.startsWith("mac", ignoreCase = true) -> Os.MACOS
        name.startsWith("linux", ignoreCase = true) -> Os.LINUX
        else -> null
    }

    /** Why no service file can be written for these, as one line, or null. */
    fun refusal(osName: String, launcher: String, configPath: String): String? = when {
        osOf(osName) == null ->
            "only macOS (launchd) and Linux (systemd) are supported; on Windows see 'Run it as a background service' in the README"
        launcher.any { it.isISOControl() } || configPath.any { it.isISOControl() } ->
            "the launcher or config path holds a control character or newline; rename the file or folder"
        !Paths.get(launcher).isAbsolute ->
            "cannot name the engine by an absolute path (plain JVM or installDist run): run this command from a release " +
                "app image or native binary, or edit the service file by hand as the README shows"
        // systemd rejects these in the program path even when they are escaped; in an argument they are fine.
        osOf(osName) == Os.LINUX && launcher.any { it in "\"'\\" } ->
            "systemd does not start a program whose path holds a quote or backslash: $launcher; rename the file or folder"
        else -> null
    }

    /**
     * The service for a loaded [config]; [configText] is its file's text, read for secret refs. Call [refusal] first.
     * Throws [IllegalArgumentException] for a relative vault path: the service starts in another folder.
     */
    fun prepare(
        config: SvodConfig,
        configPath: String,
        configText: String,
        osName: String,
        home: Path,
        launcher: String,
    ): Service {
        val os = requireNotNull(osOf(osName)) { "unsupported OS: $osName" }
        config.resolvedVaults().firstOrNull { !Paths.get(it.path).isAbsolute }?.let {
            throw IllegalArgumentException(
                "vault path '${printable(it.path)}' is relative; the service starts in another folder and could create " +
                    "an empty vault there: make it absolute in the config",
            )
        }
        val target = when (os) {
            Os.MACOS -> home.resolve("Library").resolve("LaunchAgents").resolve("$LAUNCHD_LABEL.plist")
            Os.LINUX -> home.resolve(".config").resolve("systemd").resolve("user").resolve("svod.service")
        }
        return Service(
            os = os,
            target = target,
            content = if (os == Os.MACOS) plist(launcher, configPath, home) else unit(launcher, configPath),
            logDir = if (os == Os.MACOS) logDir(home) else null,
            enableCommands = when (os) {
                Os.MACOS -> listOf("launchctl bootstrap gui/\$(id -u) ${ConfigInit.shellPath(target, windows = false)}")
                Os.LINUX -> listOf("systemctl --user daemon-reload", "systemctl --user enable --now svod", "loginctl enable-linger")
            },
            enableNote = when (os) {
                Os.MACOS -> "a LaunchAgent starts at login"
                Os.LINUX -> "enable-linger starts it at boot without a login"
            },
            warnings = warnings(configText) + listOfNotNull(relativePathWarning(config)),
        )
    }

    /** The other relative paths of [config] (keystores, model and viewer folders), which the engine opens as they are. */
    private fun relativePathWarning(config: SvodConfig): String? = listOf(
        "mcpTls.keystorePath" to config.mcpTls?.keystorePath,
        "appApiTls.keystorePath" to config.appApiTls?.keystorePath,
        "embedder.onnxLocalPath" to config.embedder.onnxLocalPath,
        "webViewerPath" to config.webViewerPath,
    ).filter { (_, path) -> path != null && !Paths.get(path).isAbsolute }
        .takeIf { it.isNotEmpty() }
        ?.joinToString(prefix = "relative paths are read from the folder the service starts in, make them absolute: ") { (field, path) ->
            "$field '${printable(path.orEmpty())}'"
        }

    private fun logDir(home: Path): Path = home.resolve("Library").resolve("Logs").resolve("svod")

    /** The launchd user agent, with the keys of dist/launchd/dev.svod.engine.plist. */
    fun plist(launcher: String, configPath: String, home: Path): String {
        fun string(s: String) = "<string>${xml(s)}</string>"
        val logs = logDir(home)
        return """
            |<?xml version="1.0" encoding="UTF-8"?>
            |<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            |<plist version="1.0">
            |<dict>
            |    <key>Label</key>
            |    ${string(LAUNCHD_LABEL)}
            |    <key>ProgramArguments</key>
            |    <array>
            |        ${string(launcher)}
            |        ${string(configPath)}
            |    </array>
            |    <key>RunAtLoad</key>
            |    <true/>
            |    <key>KeepAlive</key>
            |    <dict>
            |        <key>SuccessfulExit</key>
            |        <false/>
            |    </dict>
            |    <key>ProcessType</key>
            |    <string>Background</string>
            |    <key>ThrottleInterval</key>
            |    <integer>5</integer>
            |    <key>StandardOutPath</key>
            |    ${string(logs.resolve("engine.out.log").toString())}
            |    <key>StandardErrorPath</key>
            |    ${string(logs.resolve("engine.err.log").toString())}
            |</dict>
            |</plist>
            |
        """.trimMargin()
    }

    private fun xml(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    /** The systemd user unit. */
    fun unit(launcher: String, configPath: String): String {
        // Inside double quotes systemd reads C escapes and % specifiers; $ is expanded in arguments only.
        fun quoted(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("%", "%%") + "\""
        return """
            |[Unit]
            |Description=Svod engine
            |
            |[Service]
            |ExecStart=${quoted(launcher)} ${quoted(configPath).replace("$", "$$")}
            |# In a C locale the JVM cannot open a file whose name is not ASCII.
            |Environment=LC_ALL=C.UTF-8
            |Restart=on-failure
            |RestartSec=5
            |# A JVM stopped by SIGTERM exits 143.
            |SuccessExitStatus=143
            |
            |[Install]
            |WantedBy=default.target
            |
        """.trimMargin()
    }

    /** Warnings about secret refs the service cannot resolve as a shell would. Names refs only, never a literal value. */
    private fun warnings(configText: String): List<String> {
        fun strings(e: JsonElement): List<String> = when (e) {
            is JsonObject -> e.values.flatMap(::strings)
            is JsonArray -> e.flatMap(::strings)
            is JsonPrimitive -> if (e.isString) listOf(e.content) else emptyList()
        }
        val values = strings(Json.parseToJsonElement(configText)).distinct()
        val env = values.filter { it.startsWith("env:") }
        val relative = values.filter { it.startsWith("file:") && !Paths.get(it.removePrefix("file:")).isAbsolute }
        return listOfNotNull(
            env.takeIf { it.isNotEmpty() }?.let {
                "the service does not get your shell's variables, so these will not resolve: ${it.joinToString { r -> printable(r) }}"
            },
            relative.takeIf { it.isNotEmpty() }?.let {
                "relative file: refs are read from the folder the service starts in: ${it.joinToString { r -> printable(r) }}"
            },
        )
    }

    private fun printable(s: String): String = s.map { if (it.isISOControl()) '?' else it }.joinToString("")

    /**
     * Writes the service file, creating its folder (and the log folder on macOS). An existing file or symlink is never
     * replaced: that is an [IllegalStateException].
     */
    fun install(service: Service) {
        Files.createDirectories(service.target.parent)
        service.logDir?.let { Files.createDirectories(it) }
        try {
            Files.writeString(service.target, service.content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            throw IllegalStateException("${service.target} already exists; it was not changed")
        }
    }
}
