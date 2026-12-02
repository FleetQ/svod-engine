package dev.svod.engine.api

import dev.svod.engine.core.Author
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.PathItem
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.parser.OpenAPIV3Parser
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Keeps the Claude Code hook scripts in dist/hooks/ and their guide honest. Each script declares the
 * App API calls it makes in `# svod-api: METHOD path fields=a,b` header lines; those routes and fields
 * are checked against contract/openapi.yaml, AppApiServer and a live engine. Static apart from the
 * ApiFixture calls: no bash, curl or jq is run.
 */
class ClaudeCodeHooksDocTest {

    private val engineDir: Path = Paths.get(System.getProperty("svod.projectDir") ?: System.getProperty("user.dir")).toAbsolutePath()
    private val repoRoot: Path = engineDir.parent

    private data class ApiUse(val script: String, val method: String, val path: String, val fields: List<String>)

    private fun scriptText(name: String): String {
        val p = repoRoot.resolve("dist/hooks").resolve(name)
        assertTrue(Files.exists(p), "dist/hooks/$name does not exist")
        return Files.readString(p)
    }

    private fun uses(name: String): List<ApiUse> =
        HEADER.findAll(scriptText(name)).map {
            ApiUse(name, it.groupValues[1], it.groupValues[2], it.groupValues[3].split(',').map(String::trim).filter(String::isNotEmpty))
        }.toList()

    private fun allUses(): List<ApiUse> = SCRIPTS.keys.flatMap { uses(it) }

    // ---- contract helpers ----

    private val openApi: OpenAPI by lazy {
        val spec = repoRoot.resolve("contract/openapi.yaml")
        assertNotNull(OpenAPIV3Parser().read(spec.toString()), "contract/openapi.yaml does not parse")
    }

    private fun operation(method: String, path: String): Operation? {
        val item: PathItem = openApi.paths[path] ?: return null
        return item.readOperationsMap()[PathItem.HttpMethod.valueOf(method)]
    }

    private fun resolve(s: Schema<*>?): Schema<*>? {
        val ref = s?.`$ref` ?: return s
        return openApi.components.schemas[ref.substringAfterLast('/')]
    }

    /** Property names (all, and required ones) of [s] and every schema nested under it. */
    private fun walk(s: Schema<*>?, props: MutableSet<String>, required: MutableSet<String>, seen: MutableSet<Schema<*>> = mutableSetOf()) {
        val r = resolve(s) ?: return
        if (!seen.add(r)) return
        r.required?.let(required::addAll)
        r.properties?.forEach { (name, child) ->
            props += name
            walk(child, props, required, seen)
        }
        walk(r.items, props, required, seen)
    }

    private fun requestFields(op: Operation): Pair<Set<String>, Set<String>> {
        val props = mutableSetOf<String>(); val req = mutableSetOf<String>()
        walk(op.requestBody?.content?.get("application/json")?.schema, props, req)
        return props to req
    }

    private fun responseFields(op: Operation): Pair<Set<String>, Set<String>> {
        val props = mutableSetOf<String>(); val req = mutableSetOf<String>()
        walk(op.responses?.get("200")?.content?.get("application/json")?.schema, props, req)
        return props to req
    }

    private fun keys(e: JsonElement, into: MutableSet<String> = mutableSetOf()): Set<String> {
        when (e) {
            is JsonObject -> e.forEach { (k, v) -> into += k; keys(v, into) }
            is JsonArray -> e.forEach { keys(it, into) }
            is JsonPrimitive -> Unit
        }
        return into
    }

    // ---- tests ----

    @Test
    fun `hook scripts exist and declare their API use`() {
        SCRIPTS.forEach { (name, expected) ->
            val text = scriptText(name)
            assertTrue(text.startsWith("#!/usr/bin/env bash\n") || text.startsWith("#!/bin/bash\n"), "$name must start with a bash shebang")
            val declared = uses(name)
            assertTrue(declared.isNotEmpty(), "$name declares no '# svod-api:' header")
            assertEquals(expected, declared.map { "${it.method} ${it.path}" }.toSet(), "$name declares the wrong API calls")
            // Comment lines (the headers, prose that names a route or says "ends with exit 0") are not code.
            val code = text.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
            declared.forEach { u ->
                assertTrue(u.fields.isNotEmpty(), "$name: ${u.method} ${u.path} declares no fields")
                assertTrue(code.contains(u.path), "$name declares ${u.path} but never calls it")
            }
            // Hooks are best-effort: every way out of a script is a plain `exit 0`.
            val exits = EXIT.findAll(code).map { it.groupValues[1] }.toList()
            assertTrue(exits.isNotEmpty(), "$name has no 'exit 0'")
            assertTrue(exits.all { it == "0" }, "$name exits with something other than 0: $exits")
        }
    }

    @Test
    fun `declared routes exist in the contract and the server`() {
        val server = Files.readString(engineDir.resolve("src/main/kotlin/dev/svod/engine/api/AppApiServer.kt"))
        allUses().forEach { u ->
            val op = assertNotNull(operation(u.method, u.path), "${u.script}: ${u.method} ${u.path} is not in contract/openapi.yaml")
            assertTrue(server.contains("""${u.method.lowercase()}("${u.path}")"""), "${u.script}: ${u.method} ${u.path} is not routed in AppApiServer")
            val known = requestFields(op).first + responseFields(op).first
            val unknown = u.fields.filterNot { it in known }
            assertTrue(unknown.isEmpty(), "${u.script}: fields $unknown are not in the contract for ${u.method} ${u.path}")
        }
    }

    @Test
    fun `declared fields round-trip against a live engine`(): Unit = runBlocking {
        ApiFixture.create().use { fx ->
            fx.engine.write(
                "memory/policy/hooks.md",
                "---\ntype: policy\nstatus: active\ntitle: Hook rule\n---\nKeep hooks best-effort.",
                null, Author("ui", "ui@svod.local"),
            )
            fx.index.waitIdle()

            allUses().forEach { u ->
                val op = assertNotNull(operation(u.method, u.path))
                val (reqProps, _) = requestFields(op)
                val (_, respRequired) = responseFields(op)
                val sent = mutableSetOf<String>()
                val resp = when (u.method) {
                    "GET" -> fx.get(if (u.path == "/api/v1/changes") "${u.path}?max=5" else u.path)
                    "POST" -> {
                        val body = buildJsonObject {
                            u.fields.filter { it in reqProps }.forEach { f ->
                                sent += f
                                when (f) {
                                    "startedAt" -> put(f, 1_000L)
                                    "endedAt" -> put(f, 2_000L)
                                    "sessionId" -> put(f, "hook-test-session")
                                    else -> put(f, "hook test $f")
                                }
                            }
                        }
                        fx.post(u.path, body.toString())
                    }
                    else -> error("unexpected method ${u.method}")
                }
                assertEquals(200, resp.statusCode(), "${u.method} ${u.path}: ${resp.body()}")
                val live = keys(Json.parseToJsonElement(resp.body()))
                // The seed fills every declared field except those the server omits when null (agent: no
                // Svod-Agent trailer on a UI write); those must at least be optional in the contract.
                val missing = u.fields.filter { it !in sent && it !in live && (it in respRequired || it !in ABSENT_WHEN_NULL) }
                assertTrue(missing.isEmpty(), "${u.script}: ${u.method} ${u.path} answered without $missing: ${resp.body()}")
                if (u.path == "/api/v1/memory/rulebook") {
                    val items = Json.parseToJsonElement(resp.body()).jsonObject["items"]!!.jsonArray
                    assertTrue(items.any { it.jsonObject["path"]!!.jsonPrimitive.content == "memory/policy/hooks.md" }, resp.body())
                }
                if (u.path == "/api/v1/changes") {
                    // SessionStart passes the saved head as `since`, and falls back to the latest changes when
                    // the engine answers 400 for a head it does not know.
                    val head = Json.parseToJsonElement(resp.body()).jsonObject["head"]!!.jsonPrimitive.content
                    val same = fx.get("${u.path}?max=5&since=$head")
                    assertEquals(200, same.statusCode(), same.body())
                    assertTrue(Json.parseToJsonElement(same.body()).jsonObject["changes"]!!.jsonArray.isEmpty(), same.body())
                    val unknown = fx.get("${u.path}?max=5&since=${"0".repeat(40)}")
                    assertEquals(400, unknown.statusCode(), "an unknown saved head must answer 400: ${unknown.body()}")
                }
            }
        }
    }

    @Test
    fun `guide matches the scripts`() {
        val guidePath = repoRoot.resolve(GUIDE)
        assertTrue(Files.exists(guidePath), "$GUIDE does not exist")
        val guide = Files.readString(guidePath)
        EVENTS.keys.forEach { assertTrue(guide.contains(it), "$GUIDE does not name the $it hook event") }

        val settings = FENCE.findAll(guide).map { it.groupValues[2] }
            .mapNotNull { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
            .firstOrNull { it["hooks"] is JsonObject }
        assertNotNull(settings, "$GUIDE has no ```json block with a \"hooks\" object")
        val hooks = settings["hooks"]!!.jsonObject
        EVENTS.forEach { (event, script) ->
            val entries = assertNotNull(hooks[event], "settings block does not register $event").jsonArray
            val commands = entries.flatMap { e -> e.jsonObject["hooks"]!!.jsonArray.map { it.jsonObject["command"]!!.jsonPrimitive.content } }
            assertTrue(commands.any { it.startsWith("bash ") && it.endsWith("/$script") }, "$event must run 'bash …/$script', got $commands")
        }

        SCRIPTS.keys.forEach { name ->
            val text = scriptText(name)
            SVOD_VAR.findAll(text).map { it.value }.toSet().forEach { v ->
                assertTrue(guide.contains(v), "$name reads $v but $GUIDE does not document it")
            }
        }
        allUses().forEach { u -> assertTrue(guide.contains(u.path), "$GUIDE does not mention ${u.path}") }
    }

    @Test
    fun `README links the guide`() {
        val lines = Files.readAllLines(repoRoot.resolve("README.md"))
        val start = lines.indexOfFirst { it.trim() == "### Connecting an LLM agent" }
        assertTrue(start >= 0, "README.md has no '### Connecting an LLM agent' section")
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") || lines[it].startsWith("### ") } ?: lines.size
        val section = lines.subList(start, end).joinToString("\n")
        assertTrue(section.contains("]($GUIDE)"), "'### Connecting an LLM agent' does not link $GUIDE")
    }

    private companion object {
        const val GUIDE = "docs/claude-code-hooks.md"

        val SCRIPTS = linkedMapOf(
            "svod-session-start.sh" to setOf("GET /api/v1/memory/rulebook", "GET /api/v1/changes"),
            "svod-capture.sh" to setOf("POST /api/v1/memory/capture"),
        )

        val EVENTS = linkedMapOf(
            "SessionStart" to "svod-session-start.sh",
            "Stop" to "svod-capture.sh",
            "PreCompact" to "svod-capture.sh",
            "SessionEnd" to "svod-capture.sh",
        )

        /** Declared fields the seeded live responses leave out because they are null. */
        val ABSENT_WHEN_NULL = setOf("agent")

        val HEADER =Regex("""(?m)^# svod-api: (GET|POST|PUT|PATCH|DELETE) (\S+) fields=(\S+)\s*$""")
        val EXIT = Regex("""\bexit\s+(\S+)""")
        val SVOD_VAR = Regex("""\bSVOD_[A-Z0-9_]+""")
        /** A fenced code block, also one indented inside a list item. */
        val FENCE = Regex("""(?ms)^[ \t]*```(\w*)\n(.*?)^[ \t]*```""")
    }
}
