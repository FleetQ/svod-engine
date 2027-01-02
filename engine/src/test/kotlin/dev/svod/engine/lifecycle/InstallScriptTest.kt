package dev.svod.engine.lifecycle

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** dist/install.sh, run with /bin/sh against a local stand-in for the GitHub releases page. */
class InstallScriptTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val script: Path = repoRoot.resolve("dist/install.sh")

    private val tmp: Path = Files.createTempDirectory("svod-install-test-")
    // A space and a quote in HOME: the launcher script has to quote the path it execs.
    private val home: Path = Files.createDirectories(tmp.resolve("it's a home"))
    private val launcher: Path = home.resolve(".local/bin/svod-engine")
    private val share: Path = home.resolve(".local/share/svod-engine")
    private val site = Site()

    @AfterTest
    fun tearDown() {
        site.close()
        tmp.toFile().deleteRecursively()
    }

    private enum class Platform(val os: String, val arch: String, val archive: String, val binary: String) {
        LINUX("Linux", "x86_64", "SvodEngine-linux-x64.tar.gz", "SvodEngine/bin/SvodEngine"),
        MAC("Darwin", "arm64", "SvodEngine-macos-arm64.tar.gz", "SvodEngine.app/Contents/MacOS/SvodEngine"),
    }

    private class Site : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        val files = ConcurrentHashMap<String, ByteArray>()
        @Volatile var latest = "v9.9.9"
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            createContext("/") { exchange ->
                val path = exchange.requestURI.path
                requests += "${exchange.requestMethod} $path"
                val body = files[path]
                when {
                    path == "/latest" -> {
                        exchange.responseHeaders.add("Location", "/releases/tag/$latest")
                        exchange.sendResponseHeaders(302, -1)
                    }
                    body == null -> exchange.sendResponseHeaders(404, -1)
                    else -> {
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.write(body)
                    }
                }
                exchange.close()
            }
            start()
        }
        val url = "http://127.0.0.1:${server.address.port}"
        override fun close() = server.stop(0)
    }

    private class Result(val code: Int, val output: String)

    private fun exec(command: List<String>, env: Map<String, String>): Result {
        val out = Files.createTempFile(tmp, "out-", ".txt")
        val builder = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out.toFile())
        builder.environment().apply { clear(); putAll(env) }
        val process = builder.start()
        process.outputStream.close()
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("timed out: $command\n${Files.readString(out)}")
        }
        return Result(process.exitValue(), Files.readString(out))
    }

    private fun install(
        platform: Platform = Platform.LINUX,
        env: Map<String, String> = emptyMap(),
        os: String = platform.os,
        arch: String = platform.arch,
        extraPath: String? = null,
    ): Result {
        assertTrue(Files.exists(script), "dist/install.sh does not exist")
        val stubs = Files.createDirectories(tmp.resolve("stubs"))
        val uname = Files.writeString(stubs.resolve("uname"), "#!/bin/sh\ncase \"\$1\" in -s) echo $os ;; -m) echo $arch ;; esac\n")
        uname.toFile().setExecutable(true)
        val path = listOfNotNull(stubs.toString(), "/usr/bin", "/bin", extraPath).joinToString(":")
        val full = mapOf("HOME" to home.toString(), "PATH" to path, "SVOD_INSTALL_BASE_URL" to site.url) + env
        return exec(listOf("/bin/sh", script.toString()), full)
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun fakeLauncher(version: String) = "#!/bin/sh\n" +
        "if [ \"\$1\" = --version ]; then echo 'svod-engine $version (App API contract 0.50.0)'; exit 0; fi\n" +
        "for a in \"\$@\"; do printf '[%s]\\n' \"\$a\"; done\n"

    private fun archive(platform: Platform, body: String): ByteArray {
        val root = Files.createTempDirectory(tmp, "image-")
        val binary = root.resolve(platform.binary)
        Files.createDirectories(binary.parent)
        Files.writeString(binary, body)
        binary.toFile().setExecutable(true)
        val out = tmp.resolve("${root.fileName}.tar.gz")
        val tar = exec(
            listOf("tar", "-czf", out.toString(), "-C", root.toString(), platform.binary.substringBefore('/')),
            mapOf("PATH" to "/usr/bin:/bin"),
        )
        assertEquals(0, tar.code, tar.output)
        return Files.readAllBytes(out)
    }

    /** Publishes [version] for [platform]; [sums] builds SHA256SUMS from the digest, null leaves it out. */
    private fun publish(
        version: String = "9.9.9",
        platform: Platform = Platform.LINUX,
        body: String = fakeLauncher(version),
        sums: ((String) -> String)? = { "0000  other-file\n$it  ${platform.archive}\n" },
    ) {
        val bytes = archive(platform, body)
        site.files["/download/v$version/${platform.archive}"] = bytes
        val path = "/download/v$version/SHA256SUMS"
        if (sums == null) site.files.remove(path) else site.files[path] = sums(sha256(bytes)).toByteArray()
    }

    private fun entries(dir: Path): List<String> =
        if (!Files.isDirectory(dir)) emptyList()
        else Files.list(dir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }

    private fun assertNothingInstalled(result: Result) {
        assertFalse(Files.exists(launcher, LinkOption.NOFOLLOW_LINKS), "a launcher was created:\n${result.output}")
        assertEquals(emptyList(), entries(share), "a version or staging folder was left:\n${result.output}")
        assertEquals(emptyList(), entries(launcher.parent), result.output)
    }

    private fun assertRefused(result: Result, message: String) {
        assertTrue(result.code != 0, result.output)
        assertTrue(message in result.output, "expected '$message' in:\n${result.output}")
    }

    @Test
    fun `installs the right archive on each platform and the command passes arguments through`() {
        for (platform in Platform.entries) {
            home.resolve(".local").toFile().deleteRecursively()
            site.requests.clear()
            publish(platform = platform)
            val result = install(platform)
            assertEquals(0, result.code, result.output)
            assertEquals(
                listOf("HEAD /latest", "GET /download/v9.9.9/SHA256SUMS", "GET /download/v9.9.9/${platform.archive}"),
                site.requests.toList(),
            )
            assertTrue(Files.isExecutable(share.resolve("9.9.9/${platform.binary}")), result.output)
            assertEquals(listOf("9.9.9"), entries(share))
            assertEquals(listOf("svod-engine"), entries(launcher.parent))
            assertTrue(Files.isExecutable(launcher) && !Files.isSymbolicLink(launcher))
            val run = exec(
                listOf(launcher.toString(), "two words", "it's", "\$HOME", "*", ""),
                mapOf("PATH" to "/usr/bin:/bin"),
            )
            assertEquals("[two words]\n[it's]\n[\$HOME]\n[*]\n[]\n", run.output)
            assertTrue("svod-engine init ~/svod" in result.output, result.output)
            assertFalse(Files.exists(home.resolve("svod")), "the installer must not run init")
            assertFalse(Files.exists(home.resolve(".config")))
        }
    }

    @Test
    fun `a missing or wrong checksum installs nothing`() {
        publish(sums = null)
        var result = install()
        assertRefused(result, "could not download SHA256SUMS")
        assertNothingInstalled(result)

        publish(sums = { "$it  SvodEngine-windows-x64.zip\n" })
        result = install()
        assertRefused(result, "has no line for SvodEngine-linux-x64.tar.gz")
        assertNothingInstalled(result)

        publish(sums = { "${"0".repeat(64)}  SvodEngine-linux-x64.tar.gz\n" })
        result = install()
        assertRefused(result, "sha256 mismatch")
        assertNothingInstalled(result)
    }

    @Test
    fun `a checksum line with the binary marker is accepted`() {
        publish(sums = { "$it *SvodEngine-linux-x64.tar.gz\n" })
        val result = install()
        assertEquals(0, result.code, result.output)
        assertTrue(Files.isExecutable(launcher))
    }

    @Test
    fun `an existing launcher stops the script before any request`() {
        publish()
        Files.createDirectories(launcher.parent)
        Files.writeString(launcher, "mine\n")
        var result = install()
        assertEquals(1, result.code, result.output)
        assertTrue("nothing was changed" in result.output && "docs/upgrade.md" in result.output, result.output)
        assertEquals("mine\n", Files.readString(launcher))

        Files.delete(launcher)
        val target = tmp.resolve("gone")
        Files.createSymbolicLink(launcher, target)
        result = install()
        assertEquals(1, result.code, result.output)
        assertEquals(target, Files.readSymbolicLink(launcher))
        assertFalse(Files.exists(target))

        assertEquals(emptyList(), site.requests.toList())
        assertFalse(Files.exists(share))
    }

    @Test
    fun `existing config files keep their bytes`() {
        publish()
        val files = listOf("svod/config.json", ".config/svod/engine.json", ".config/svod/self-update.sh").map { name ->
            home.resolve(name).also {
                Files.createDirectories(it.parent)
                Files.write(it, byteArrayOf(0, 1, 2) + name.toByteArray())
            }
        }
        val before = files.map { Files.readAllBytes(it) }
        val result = install()
        assertEquals(0, result.code, result.output)
        files.zip(before).forEach { (file, bytes) -> assertContentEquals(bytes, Files.readAllBytes(file), "$file") }
    }

    @Test
    fun `a newer release goes next to the old one and rollback reuses the old folder offline`() {
        publish()
        assertEquals(0, install().code)
        val old = share.resolve("9.9.9/${Platform.LINUX.binary}")
        val oldBytes = Files.readAllBytes(old)
        val oldLauncher = Files.readString(launcher)

        Files.delete(launcher)
        publish("9.10.0")
        site.latest = "v9.10.0"
        var result = install()
        assertEquals(0, result.code, result.output)
        assertEquals(listOf("9.10.0", "9.9.9"), entries(share))
        assertContentEquals(oldBytes, Files.readAllBytes(old))
        assertTrue("/9.10.0/" in Files.readString(launcher))

        Files.delete(launcher)
        site.requests.clear()
        result = install(env = mapOf("SVOD_VERSION" to "v9.9.9"))
        assertEquals(0, result.code, result.output)
        assertEquals(emptyList(), site.requests.toList())
        assertEquals(oldLauncher, Files.readString(launcher))
        assertContentEquals(oldBytes, Files.readAllBytes(old))
    }

    @Test
    fun `a version folder holding another version is refused and left alone`() {
        val binary = share.resolve("9.9.9/${Platform.LINUX.binary}")
        Files.createDirectories(binary.parent)
        Files.writeString(binary, fakeLauncher("9.10.0"))
        binary.toFile().setExecutable(true)
        publish()
        val result = install()
        assertRefused(result, "does not report version 9.9.9")
        assertEquals(fakeLauncher("9.10.0"), Files.readString(binary))
        assertFalse(Files.exists(launcher))
        assertEquals(listOf("9.9.9"), entries(share))
    }

    @Test
    fun `unsupported platforms, bad versions, bad base URLs and broken archives are refused`() {
        publish()
        for ((os, arch) in listOf("Darwin" to "x86_64", "Linux" to "aarch64")) {
            val result = install(os = os, arch = arch)
            assertRefused(result, "https://github.com/FleetQ/svod-engine/releases")
            assertNothingInstalled(result)
        }
        for (version in listOf("../x", "v", "1.0/..", "1 0")) {
            val result = install(env = mapOf("SVOD_VERSION" to version))
            assertRefused(result, "not a release version")
            assertNothingInstalled(result)
        }
        for (url in listOf("http://example.invalid/releases", "http://127.0.0.1:80@example.invalid", "file:///tmp")) {
            val result = install(env = mapOf("SVOD_INSTALL_BASE_URL" to url))
            assertRefused(result, "SVOD_INSTALL_BASE_URL")
            assertNothingInstalled(result)
        }
        assertEquals(emptyList(), site.requests.toList())

        publish(body = "#!/bin/sh\nexit 1\n")
        val result = install()
        assertRefused(result, "does not run")
        assertNothingInstalled(result)
    }

    @Test
    fun `no usable latest redirect suggests SVOD_VERSION`() {
        site.latest = "nightly"
        val result = install()
        assertRefused(result, "SVOD_VERSION")
        assertNothingInstalled(result)
    }

    @Test
    fun `prints the PATH line only when needed and never touches shell profiles`() {
        publish()
        val line = "export PATH=\"\$HOME/.local/bin:\$PATH\""
        var result = install()
        assertEquals(0, result.code, result.output)
        assertTrue(line in result.output, result.output)
        assertEquals(listOf(".local"), entries(home))

        Files.delete(launcher)
        result = install(extraPath = launcher.parent.toString())
        assertEquals(0, result.code, result.output)
        assertFalse(line in result.output, result.output)
        assertEquals(listOf(".local"), entries(home))
    }

    @Test
    fun `README and the guides point at the installer`() {
        val readme = Files.readString(repoRoot.resolve("README.md"))
        val section = readme.substringAfter("\n## Download & install\n").substringBefore("\n## ")
        val command = "curl -fsSL https://raw.githubusercontent.com/FleetQ/svod-engine/main/dist/install.sh | sh"
        val at = section.indexOf(command)
        val table = section.indexOf("| OS | Download |")
        assertTrue(at >= 0 && table > at, "README '## Download & install' must show the install command before the table")
        assertTrue("#### Install with one command (macOS and Linux)" in section.substring(0, at))
        val rows = section.lines().filter { it.startsWith("|") }
        val text = Files.readString(script)
        Platform.entries.forEach { platform ->
            assertTrue(platform.archive.removePrefix("SvodEngine-").removeSuffix(".tar.gz") in text)
            assertTrue(rows.any { platform.archive in it }, "the download table must list ${platform.archive}")
        }
        val anchor = "](../README.md#install-with-one-command-macos-and-linux)"
        listOf("docs/solo-local-quickstart.md", "docs/quickstart-reviewed-memory.md", "docs/upgrade.md").forEach {
            assertTrue(anchor in Files.readString(repoRoot.resolve(it)), "$it must link the install command")
        }
    }
}
