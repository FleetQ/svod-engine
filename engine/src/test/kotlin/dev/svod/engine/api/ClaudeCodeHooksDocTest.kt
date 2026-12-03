package dev.svod.engine.api

import dev.svod.engine.core.Author
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.media.ArraySchema
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.parser.OpenAPIV3Parser
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Claude Code hook scripts in dist/hooks/ talk to the App API with curl + jq. Each script declares
 * what it uses in `# svod-api: METHOD path fields=a,b,...` header lines; this test ties those lines to
 * contract/openapi.yaml, to AppApiServer and to a live engine, and keeps docs/claude-code-hooks.md and
 * the README in step with the scripts. It never runs bash, curl or jq.
 */
class ClaudeCodeHooksDocTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir")).toAbsolutePath()
    private val repoRoot: Path = engineDir.parent
    private val guidePath: Path = repoRoot.resolve(GUIDE)

    private data class ApiUse(val script: String, val method: String, val path: String, val fields: List<String>)

    private val scriptTexts = mutableMapOf<String, String>()

    private fun script(name: String): String = scriptTexts.getOrPut(name) {
        val p = repoRoot.resolve(name)
        assertTrue(Files.isRegularFile(p), "$name does not exist")
        Files.readString(p)
    }

    private fun uses(name: String): List<ApiUse> = script(name).lines().mapNotNull { line ->
        HEADER.matchEntire(line.trim())?.let { m ->
            ApiUse(name, m.groupValues[1], m.groupValues[2], m.groupValues[3].split(',').map { it.trim() }.filter { it.isNotEmpty() })
        }
    }

    private fun allUses(): List<ApiUse> = SCRIPTS.flatMap { uses(it) }

    /** The script's code: every line except comments (the shebang and the `# svod-api:` headers included). */
    private fun body(name: String): String = script(name).lines().filterNot { it.trim().startsWith("#") }.joinToString("\n")

    private val openApi: OpenAPI by lazy {
        OpenAPIV3Parser().read(repoRoot.resolve("contract/openapi.yaml").toString()) ?: error("contract/openapi.yaml did not parse")
    }

    private fun operation(method: String, path: String): Operation? {
        val item = openApi.paths[path] ?: return null
        return when (method) {
            "GET" -> item.get
            "POST" -> item.post
            "PUT" -> item.put
            "PATCH" -> item.patch
            "DELETE" -> item.delete
            else -> null
        }
    }

    /** Property names of a schema, walking `$ref`s, nested objects and array items. */
    private class Props {
        val all = mutableSetOf<String>()
        val required = mutableSetOf<String>()
        val types = mutableMapOf<String, String>()
    }

    private fun walk(s: Schema<*>?, out: Props, seen: MutableSet<String> = mutableSetOf()) {
        if (s == null) return
        val ref = s.`$ref`
        if (ref != null) {
            val name = ref.substringAfterLast('/')
            if (seen.add(name)) walk(openApi.components.schemas[name], out, seen)
            return
        }
        s.properties?.forEach { (k, v) ->
            out.all += k
            if (s.required?.contains(k) == true) out.required += k
            v.type?.let { out.types.putIfAbsent(k, it) }
            walk(v, out, seen)
        }
        if (s is ArraySchema) walk(s.items, out, seen)
    }

    private fun requestProps(op: Operation): Props =
        Props().also { walk(op.requestBody?.content?.get("application/json")?.schema, it) }

    private fun responseProps(op: Operation): Props =
        Props().also { walk(op.responses?.get("200")?.content?.get("application/json")?.schema, it) }

    private fun keys(e: JsonElement, out: MutableSet<String> = mutableSetOf()): Set<String> {
        when (e) {
            is JsonObject -> e.forEach { (k, v) -> out += k; keys(v, out) }
            is JsonArray -> e.forEach { keys(it, out) }
            else -> {}
        }
        return out
    }

    @Test
    fun `hook scripts exist and declare their API use`() {
        for (name in SCRIPTS) {
            val text = script(name)
            val first = text.lineSequence().first()
            assertTrue(first.startsWith("#!") && first.contains("bash"), "$name must start with a bash shebang, got '$first'")
            val declared = uses(name)
            assertTrue(declared.isNotEmpty(), "$name has no '# svod-api: METHOD path fields=...' header line")
            val code = body(name)
            for (u in declared) {
                assertTrue(code.contains(u.path), "$name declares ${u.path} but never calls it")
                val unused = u.fields.filterNot { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(code) }
                assertTrue(unused.isEmpty(), "$name declares fields it never uses for ${u.method} ${u.path}: $unused")
            }
            // Best-effort hooks: every way out of the script reports success to Claude Code.
            // Bare `exit` (status of the last command) captures "" and fails, as does any other status.
            val exits = Regex("""\bexit\b[ \t]*([^\s;)]*)""").findAll(code).map { it.groupValues[1] }.toList()
            assertTrue(exits.isNotEmpty() && exits.all { it == "0" }, "$name must only ever 'exit 0', found: $exits")
            val last = text.lines().last { it.isNotBlank() }.trim()
            assertEquals("exit 0", last, "$name must end with 'exit 0'")
        }
        assertEquals(
            setOf("GET /api/v1/memory/rulebook", "GET /api/v1/changes"),
            uses(SESSION_START).map { "${it.method} ${it.path}" }.toSet(),
        )
        assertEquals(setOf("POST /api/v1/memory/capture"), uses(CAPTURE).map { "${it.method} ${it.path}" }.toSet())

        // The transcript is read from the JSONL file by jq itself: never through argv or a raw-input pipe.
        val capture = body(CAPTURE)
        assertTrue(!Regex("""jq\s+[^\n|]*\s(-[A-Za-z]*R|--raw-input)""").containsMatchIn(capture), "$CAPTURE must not feed the transcript through 'jq -R'")
        assertTrue(capture.contains("isCompactSummary"), "$CAPTURE must drop isCompactSummary entries")
        assertTrue(capture.contains("utf8bytelength"), "$CAPTURE must size the transcript with utf8bytelength")
        assertTrue(capture.contains("--max-time"), "$CAPTURE must bound curl with --max-time")
        assertTrue(body(SESSION_START).contains("--max-time 3"), "$SESSION_START must use 'curl --max-time 3'")
    }

    @Test
    fun `declared routes exist in the contract and the server`() {
        val server = Files.readString(engineDir.resolve("src/main/kotlin/dev/svod/engine/api/AppApiServer.kt"))
        for (u in allUses()) {
            val op = operation(u.method, u.path)
            assertTrue(op != null, "${u.script}: ${u.method} ${u.path} is not an operation in contract/openapi.yaml")
            val route = "${u.method.lowercase()}(\"${u.path}\")"
            assertTrue(server.contains(route), "${u.script}: AppApiServer has no route $route")
            val known = requestProps(op).all + responseProps(op).all
            val unknown = u.fields - known
            assertTrue(unknown.isEmpty(), "${u.script}: fields of ${u.method} ${u.path} not in the contract: $unknown")
        }
    }

    @Test
    fun `declared fields round-trip against a live engine`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            fx.engine.write(
                "memory/policy/hooks.md",
                "---\ntype: policy\nstatus: active\ntitle: Hook rule\n---\nKeep hooks best-effort.",
                null,
                Author("ui", "ui@svod.local"),
            )
            fx.index.waitIdle()

            for (u in allUses()) {
                val op = operation(u.method, u.path)!!
                val response = responseProps(op)
                val live: JsonObject = when (u.method) {
                    "GET" -> {
                        val q = if (u.path == "/api/v1/changes") "?max=5" else ""
                        val r = fx.get(u.path + q)
                        assertEquals(200, r.statusCode(), "${u.method} ${u.path}: ${r.body()}")
                        Json.parseToJsonElement(r.body()).jsonObject
                    }
                    "POST" -> {
                        val request = requestProps(op)
                        val body = buildJsonObject {
                            for (f in u.fields.filter { it in request.all }) {
                                when (request.types[f]) {
                                    "integer" -> put(f, 1_700_000_000_000L)
                                    else -> put(f, "hooks-test-$f")
                                }
                            }
                        }
                        val missingRequired = request.required - u.fields.toSet()
                        assertTrue(missingRequired.isEmpty(), "${u.script} does not send required fields $missingRequired")
                        val r = fx.post(u.path, body.toString())
                        assertEquals(200, r.statusCode(), "${u.method} ${u.path}: ${r.body()}")
                        Json.parseToJsonElement(r.body()).jsonObject
                    }
                    else -> error("unexpected method ${u.method}")
                }
                val liveKeys = keys(live)
                val expected = u.fields.filter { it in response.all }
                val optional = response.all - response.required
                val missing = expected.filterNot { it in liveKeys || it in optional }
                assertTrue(missing.isEmpty(), "${u.method} ${u.path} answered without $missing: $live")
            }

            // The rule book line the session-start hook prints comes from these fields.
            val book = Json.parseToJsonElement(fx.get("/api/v1/memory/rulebook").body()).jsonObject
            val item = book["items"]!!.jsonArray.single().jsonObject
            assertEquals("memory/policy/hooks.md", item["path"]!!.jsonPrimitive.content)
            assertEquals("policy", item["type"]!!.jsonPrimitive.content)

            // The saved head, passed back as since, yields no changes until the vault moves.
            val page = Json.parseToJsonElement(fx.get("/api/v1/changes?max=20").body()).jsonObject
            val head = page["head"]!!.jsonPrimitive.contentOrNull!!
            assertTrue(page["changes"]!!.jsonArray.isNotEmpty())
            val again = fx.get("/api/v1/changes?max=20&since=$head")
            assertEquals(200, again.statusCode(), again.body())
            assertEquals(0, Json.parseToJsonElement(again.body()).jsonObject["changes"]!!.jsonArray.size)
        }
    }

    @Test
    fun `guide matches the scripts`() {
        assertTrue(Files.exists(guidePath), "$GUIDE does not exist")
        val guide = Files.readString(guidePath)
        for (event in EVENTS.keys) assertTrue(guide.contains(event), "$GUIDE does not name the $event hook event")

        val block = Regex("""```json\s*\n(.*?)\n[ \t]*```""", RegexOption.DOT_MATCHES_ALL).findAll(guide)
            .map { it.groupValues[1] }
            .firstOrNull { it.contains("\"hooks\"") }
        assertTrue(block != null, "$GUIDE has no ```json settings block with \"hooks\"")
        val hooks = Json.parseToJsonElement(block).jsonObject["hooks"]?.jsonObject
        assertTrue(hooks != null, "the settings block has no top-level hooks object")
        for ((event, scriptName) in EVENTS) {
            val entry = hooks[event]
            assertTrue(entry != null, "the settings block does not register $event")
            val commands = commandsOf(entry)
            val file = scriptName.substringAfterLast('/')
            assertTrue(commands.isNotEmpty() && commands.all { it.startsWith("bash ") && it.contains(file) }, "$event must run 'bash …/$file', got $commands")
        }

        for (name in SCRIPTS) {
            assertTrue(guide.contains(name), "$GUIDE does not name $name")
            val envs = Regex("""\bSVOD_[A-Z0-9_]+""").findAll(script(name)).map { it.value }.toSet()
            val undocumented = envs.filterNot { guide.contains(it) }
            assertTrue(undocumented.isEmpty(), "$GUIDE does not document $undocumented used by $name")
        }
        for (needle in listOf("svod-capture", "last-head", "messy/sessions/", "localAdmin", "keyRef")) {
            assertTrue(guide.contains(needle), "$GUIDE does not mention $needle")
        }
    }

    private fun commandsOf(e: JsonElement): List<String> = when (e) {
        is JsonObject -> e.flatMap { (k, v) ->
            if (k == "command" && v is JsonPrimitive) listOf(v.content) else commandsOf(v)
        }
        is JsonArray -> e.flatMap { commandsOf(it) }
        else -> emptyList()
    }

    @Test
    fun `README links the guide`() {
        val lines = Files.readString(repoRoot.resolve("README.md")).lines()
        val start = lines.indexOfFirst { it.trim() == "### Connecting an LLM agent" }
        assertTrue(start >= 0, "README has no '### Connecting an LLM agent' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("### ") || lines[it].startsWith("## ") } ?: lines.size
        val section = lines.subList(start, end).joinToString("\n")
        assertTrue(section.contains("](docs/claude-code-hooks.md)"), "README '### Connecting an LLM agent' does not link $GUIDE")
    }

    private companion object {
        const val GUIDE = "docs/claude-code-hooks.md"
        const val SESSION_START = "dist/hooks/svod-session-start.sh"
        const val CAPTURE = "dist/hooks/svod-capture.sh"
        val SCRIPTS = listOf(SESSION_START, CAPTURE)
        val EVENTS = linkedMapOf(
            "SessionStart" to SESSION_START,
            "Stop" to CAPTURE,
            "PreCompact" to CAPTURE,
            "SessionEnd" to CAPTURE,
        )
        val HEADER = Regex("""#\s*svod-api:\s+(GET|POST|PUT|PATCH|DELETE)\s+(/\S+)\s+fields=(\S+)""")
    }
}
