package dev.svod.engine.lifecycle

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** dist/install.sh, run with /bin/sh against a temporary HOME and a local fake release site. */
class InstallScriptTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir"))
    private val repoRoot: Path = engineDir.toAbsolutePath().parent
    private val script = repoRoot.resolve("dist/install.sh")

    private val tmp: Path = Files.createTempDirectory("svod-install-").toRealPath()
    private val home: Path = Files.createDirectory(tmp.resolve("home"))
    private val site = Site()

    private val launcher = home.resolve(".local/bin/svod-engine")
    private val versions = home.resolve(".local/share/svod-engine")

    @AfterTest
    fun cleanUp() {
        site.close()
        tmp.toFile().deleteRecursively()
    }

    private enum class Platform(val os: String, val arch: String, val label: String, val binary: String) {
        LINUX("Linux", "x86_64", "linux-x64", "SvodEngine/bin/SvodEngine"),
        MAC("Darwin", "arm64", "macos-arm64", "SvodEngine.app/Contents/MacOS/SvodEngine"),
        ;

        val archive = "SvodEngine-$label.tar.gz"
    }

    /** The release site: `/latest` redirects to [latest]; `/download/...` serves [files]. */
    private class Site : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        val files = mutableMapOf<String, ByteArray>()
        var latest: String? = "9.9.9"
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            createContext("/") { exchange ->
                val path = exchange.requestURI.path
                requests += "${exchange.requestMethod} $path"
                val body = files[path]
                val tag = latest
                when {
                    path == "/latest" && tag != null -> {
                        exchange.responseHeaders.add("Location", "/releases/tag/v$tag")
                        exchange.sendResponseHeaders(302, -1)
                    }
                    body == null || exchange.requestMethod == "HEAD" -> exchange.sendResponseHeaders(404, -1)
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

    private class Result(val code: Int, val out: String)

    private fun exec(command: List<String>, env: Map<String, String>): Result {
        val output = Files.createTempFile(tmp, "out", ".txt")
        val builder = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).directory(tmp.toFile())
        builder.environment().apply { clear(); putAll(env) }
        val process = builder.start()
        process.outputStream.close()
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("timed out: $command\n${Files.readString(output)}")
        }
        return Result(process.exitValue(), Files.readString(output))
    }

    private fun install(
        platform: Platform = Platform.LINUX,
        os: String = platform.os,
        arch: String = platform.arch,
        env: Map<String, String> = emptyMap(),
        pathExtra: String? = null,
    ): Result {
        val stubs = Files.createDirectories(tmp.resolve("stubs"))
        executable(stubs.resolve("uname"), "#!/bin/sh\ncase \"\$1\" in -m) echo $arch ;; *) echo $os ;; esac\n")
        val path = listOfNotNull(stubs.toString(), pathExtra, "/usr/bin", "/bin").joinToString(":")
        val base = mapOf("HOME" to home.toString(), "PATH" to path, "SVOD_INSTALL_BASE_URL" to site.url)
        return exec(listOf("/bin/sh", script.toString()), base + env)
    }

    private fun executable(file: Path, text: String) {
        Files.writeString(file, text)
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    /** A release archive whose launcher prints its version, or its arguments one per line. */
    private fun archive(version: String, platform: Platform, body: String? = null): ByteArray {
        val work = Files.createTempDirectory(tmp, "pack")
        val binary = work.resolve("tree").resolve(platform.binary)
        Files.createDirectories(binary.parent)
        executable(
            binary,
            body ?: """
                #!/bin/sh
                if [ "${'$'}{1:-}" = "--version" ]; then echo "svod-engine $version (App API contract 0.0.0)"; exit 0; fi
                printf '[%s]\n' "${'$'}@"
            """.trimIndent() + "\n",
        )
        val out = work.resolve(platform.archive)
        val top = platform.binary.substringBefore('/')
        val packed = exec(
            listOf("tar", "-czf", out.toString(), "-C", work.resolve("tree").toString(), top),
            mapOf("PATH" to "/usr/bin:/bin"),
        )
        assertEquals(0, packed.code, packed.out)
        return Files.readAllBytes(out)
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun publish(
        version: String = "9.9.9",
        platform: Platform = Platform.LINUX,
        bytes: ByteArray = archive(version, platform),
        sums: String? = "0".repeat(64) + "  other.tar.gz\n" + "${sha256(bytes)}  ${platform.archive}\n",
    ) {
        site.files["/download/v$version/${platform.archive}"] = bytes
        val path = "/download/v$version/SHA256SUMS"
        if (sums == null) site.files.remove(path) else site.files[path] = sums.toByteArray()
    }

    private fun entries(dir: Path): List<String> =
        if (!Files.isDirectory(dir)) emptyList() else Files.list(dir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }

    private fun assertNothingInstalled(result: Result) {
        assertTrue(result.code != 0, result.out)
        assertFalse(Files.exists(launcher, LinkOption.NOFOLLOW_LINKS), result.out)
        assertEquals(emptyList(), entries(versions), result.out)
        assertEquals(emptyList(), entries(launcher.parent), result.out)
    }

    private fun snapshot(dir: Path): Map<String, String> = Files.walk(dir).use { s ->
        s.filter { Files.isRegularFile(it) }.toList().associate { dir.relativize(it).toString() to sha256(Files.readAllBytes(it)) }
    }

    @Test
    fun `Linux and Apple Silicon install the latest release with a launcher that passes arguments through`() {
        for (platform in Platform.entries) {
            home.toFile().deleteRecursively()
            Files.createDirectory(home)
            site.requests.clear()
            publish(platform = platform)

            val result = install(platform)

            assertEquals(0, result.code, result.out)
            assertEquals(
                listOf("HEAD /latest", "GET /download/v9.9.9/SHA256SUMS", "GET /download/v9.9.9/${platform.archive}"),
                site.requests.toList(),
            )
            assertTrue(Files.isExecutable(versions.resolve("9.9.9").resolve(platform.binary)), result.out)
            assertEquals(listOf("9.9.9"), entries(versions))
            assertEquals(listOf("svod-engine"), entries(launcher.parent))
            assertFalse(Files.isSymbolicLink(launcher))
            assertTrue(Files.isExecutable(launcher))
            val run = exec(
                listOf(launcher.toString(), "init", "a b", "it's", "\$HOME", "*", ""),
                mapOf("PATH" to "/usr/bin:/bin", "HOME" to home.toString()),
            )
            assertEquals("[init]\n[a b]\n[it's]\n[\$HOME]\n[*]\n[]\n", run.out)
            assertTrue("9.9.9" in result.out && "svod-engine init ~/svod" in result.out, result.out)
        }
    }

    @Test
    fun `a HOME with a quote and spaces still gets a working launcher`() {
        val odd = Files.createDirectory(tmp.resolve("o'dd home"))
        publish()
        val result = install(env = mapOf("HOME" to odd.toString()))
        assertEquals(0, result.code, result.out)
        val run = exec(listOf(odd.resolve(".local/bin/svod-engine").toString(), "x"), mapOf("PATH" to "/usr/bin:/bin"))
        assertEquals("[x]\n", run.out)
    }

    @Test
    fun `a missing or wrong checksum installs nothing`() {
        val bytes = archive("9.9.9", Platform.LINUX)
        val cases = mapOf(
            null to "SHA256SUMS",
            "${sha256(bytes)}  SvodEngine-linux-x64.tar.gz.sig\n" to "has no line",
            "${"0".repeat(64)}  ${Platform.LINUX.archive}\n" to "checksum mismatch",
        )
        for ((sums, message) in cases) {
            publish(bytes = bytes, sums = sums)
            val result = install()
            assertNothingInstalled(result)
            assertTrue(message in result.out, result.out)
        }
    }

    @Test
    fun `a checksum line with the binary marker is accepted`() {
        val bytes = archive("9.9.9", Platform.LINUX)
        publish(bytes = bytes, sums = "${sha256(bytes)} *${Platform.LINUX.archive}\n")
        val result = install()
        assertEquals(0, result.code, result.out)
    }

    @Test
    fun `an existing launcher is refused before any request and left alone`() {
        publish()
        Files.createDirectories(launcher.parent)
        Files.writeString(launcher, "mine\n")
        val file = install()
        assertEquals(1, file.code, file.out)
        assertTrue("nothing was changed" in file.out && "docs/upgrade.md" in file.out, file.out)
        assertEquals("mine\n", Files.readString(launcher))

        Files.delete(launcher)
        val target = tmp.resolve("nowhere")
        Files.createSymbolicLink(launcher, target)
        val link = install()
        assertEquals(1, link.code, link.out)
        assertEquals(target, Files.readSymbolicLink(launcher))
        assertFalse(Files.exists(target))

        assertEquals(emptyList(), site.requests.toList())
        assertEquals(emptyList(), entries(versions))
    }

    @Test
    fun `existing configs keep their bytes`() {
        publish()
        val files = listOf(home.resolve("svod/config.json"), home.resolve(".config/svod/config.json"), home.resolve(".config/svod/engine.json"))
        val bytes = byteArrayOf(0, 1, 13, 10, 127)
        files.forEach { Files.createDirectories(it.parent); Files.write(it, bytes) }
        val result = install()
        assertEquals(0, result.code, result.out)
        files.forEach { assertContentEquals(bytes, Files.readAllBytes(it), it.toString()) }
        assertEquals(listOf("config.json"), entries(home.resolve("svod")))
        assertEquals(listOf("config.json", "engine.json"), entries(home.resolve(".config/svod")))
    }

    @Test
    fun `upgrade installs next to the old version and rollback works offline`() {
        publish("9.9.9")
        assertEquals(0, install().code)
        val old = snapshot(versions.resolve("9.9.9"))

        Files.delete(launcher)
        site.latest = "10.0.0"
        publish("10.0.0")
        val upgrade = install()
        assertEquals(0, upgrade.code, upgrade.out)
        assertEquals(listOf("10.0.0", "9.9.9"), entries(versions))
        assertEquals(old, snapshot(versions.resolve("9.9.9")))
        assertTrue("10.0.0" in Files.readString(launcher))

        Files.delete(launcher)
        site.requests.clear()
        val back = install(env = mapOf("SVOD_VERSION" to "v9.9.9"))
        assertEquals(0, back.code, back.out)
        assertEquals(emptyList(), site.requests.toList())
        assertTrue("/9.9.9/" in Files.readString(launcher))
        assertEquals(old, snapshot(versions.resolve("9.9.9")))
    }

    @Test
    fun `a version folder that reports another version is not reused or changed`() {
        publish()
        assertEquals(0, install().code)
        Files.delete(launcher)
        val binary = versions.resolve("9.9.9").resolve(Platform.LINUX.binary)
        executable(binary, "#!/bin/sh\necho 'svod-engine 10.0.0 (App API contract 0.0.0)'\n")
        val before = snapshot(versions)

        val result = install()

        assertTrue(result.code != 0, result.out)
        assertFalse(Files.exists(launcher, LinkOption.NOFOLLOW_LINKS))
        assertEquals(before, snapshot(versions))
    }

    @Test
    fun `unsupported platforms are refused and pointed to the Releases page`() {
        publish()
        for ((os, arch) in listOf("Darwin" to "x86_64", "Linux" to "aarch64")) {
            val result = install(os = os, arch = arch)
            assertNothingInstalled(result)
            assertTrue("https://github.com/FleetQ/svod-engine/releases" in result.out, result.out)
        }
        assertEquals(emptyList(), site.requests.toList())
    }

    @Test
    fun `a malformed version or an insecure base URL is refused before any request`() {
        publish()
        for (version in listOf("../x", "v", "1.0/../..", "1.0 x")) {
            val result = install(env = mapOf("SVOD_VERSION" to version))
            assertNothingInstalled(result)
            assertTrue("version" in result.out, result.out)
        }
        val port = site.url.substringAfterLast(':')
        for (url in listOf("http://example.invalid", "http://127.0.0.1:$port@example.invalid", "http://localhost:$port", "file:///tmp")) {
            val result = install(env = mapOf("SVOD_INSTALL_BASE_URL" to url))
            assertNothingInstalled(result)
            assertTrue("SVOD_INSTALL_BASE_URL" in result.out, result.out)
        }
        assertEquals(emptyList(), site.requests.toList())
    }

    @Test
    fun `without a usable latest redirect the script suggests SVOD_VERSION`() {
        site.latest = null
        val result = install()
        assertNothingInstalled(result)
        assertTrue("SVOD_VERSION" in result.out, result.out)
        assertEquals(listOf("HEAD /latest"), site.requests.toList())
    }

    @Test
    fun `an archive whose launcher does not run installs nothing`() {
        publish(bytes = archive("9.9.9", Platform.LINUX, body = "#!/bin/sh\nexit 3\n"))
        assertNothingInstalled(install())
        publish(bytes = archive("1.2.3", Platform.LINUX))
        assertNothingInstalled(install())
    }

    @Test
    fun `the PATH line is printed only when needed and no profile is touched`() {
        publish()
        val profiles = listOf(".profile", ".bashrc", ".zshrc").map { home.resolve(it) }
        Files.writeString(profiles[0], "keep\n")
        val export = "export PATH=\"\$HOME/.local/bin:\$PATH\""

        val missing = install()
        assertEquals(0, missing.code, missing.out)
        assertTrue(export in missing.out, missing.out)

        Files.delete(launcher)
        val present = install(pathExtra = launcher.parent.toString())
        assertEquals(0, present.code, present.out)
        assertFalse("export PATH" in present.out, present.out)

        assertEquals("keep\n", Files.readString(profiles[0]))
        profiles.drop(1).forEach { assertFalse(Files.exists(it), it.toString()) }
    }

    private fun read(rel: String) = Files.readString(repoRoot.resolve(rel))

    @Test
    fun `README shows the one-command install before the table and the docs link it`() {
        val readme = read("README.md")
        val section = readme.substringAfter("\n## Download & install\n").substringBefore("\n### ")
        val command = "curl -fsSL https://raw.githubusercontent.com/FleetQ/svod-engine/main/dist/install.sh | sh"
        val at = section.indexOf(command)
        val table = section.indexOf("| OS | Download | Run |")
        assertTrue(at >= 0 && table > at, "README must show `$command` before the download table")
        assertTrue("\n#### Install with one command (macOS and Linux)\n" in section)
        val rows = section.lines().filter { it.startsWith("|") }.joinToString("\n")
        Platform.entries.forEach { assertTrue("`${it.archive}`" in rows, "${it.archive} is not in the README table") }

        val link = "](../README.md#install-with-one-command-macos-and-linux)"
        listOf("docs/solo-local-quickstart.md", "docs/quickstart-reviewed-memory.md").forEach {
            val before = read(it).substringAfter("\n## Before you start\n").substringBefore("\n## ")
            assertTrue(link in before, "$it 'Before you start' must link the one-command install")
        }
        val upgrade = read("docs/upgrade.md")
        for (heading in listOf("Upgrade", "Roll back")) {
            val part = upgrade.substringAfter("\n## $heading\n").substringBefore("\n## ")
            assertTrue(link in part, "docs/upgrade.md '$heading' must link the installer")
        }
        assertTrue("SVOD_VERSION" in upgrade.substringAfter("\n## Roll back\n"))
    }
}
