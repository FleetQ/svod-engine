package dev.svod.engine.lifecycle

import dev.svod.engine.core.Author
import dev.svod.engine.core.BatchEntry
import dev.svod.engine.core.BatchResult
import dev.svod.engine.core.SvodEngine
import dev.svod.engine.security.SecretScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path

/**
 * `svod-engine init --demo`: a small linked sample vault. Besides linked project notes it holds one
 * `status: provisional` note (it waits in Memory review) and one deliberate duplicate pair (`lint` reports it).
 * The notes are Kotlin constants, not a classpath resource, so a native image needs no extra metadata.
 */
object DemoVault {
    const val START_PATH = "demo/start-here.md"
    const val PROVISIONAL_PATH = "demo/memory/cache-ttl.md"
    val DUPLICATE_PATHS = listOf("demo/projects/atlas/release-freeze.md", "demo/projects/atlas/standup-notes.md")

    private const val DUPLICATE_BODY =
        "# Release freeze\n\nNo deploys on Fridays after noon. Urgent fixes need a second reviewer.\n"

    val NOTES: Map<String, String> = linkedMapOf(
        START_PATH to """
            ---
            tags: [demo]
            ---
            # Start here

            This is a sample vault. Atlas is a made-up project with three linked notes:

            - [[demo/projects/atlas/architecture]] describes the pieces.
            - [[demo/projects/atlas/deploy-runbook]] describes a release.
            - [[demo/projects/atlas/release-freeze]] holds the freeze rule.

            One note waits for your decision: [[demo/memory/cache-ttl]].
        """.trimIndent() + "\n",
        "demo/projects/atlas/architecture.md" to """
            ---
            tags: [demo, atlas]
            ---
            # Atlas architecture

            Atlas has a web front end, a small API and a nightly report job.
            The API keeps recent answers in a cache. Releases follow [[demo/projects/atlas/deploy-runbook]].
        """.trimIndent() + "\n",
        "demo/projects/atlas/deploy-runbook.md" to """
            ---
            tags: [demo, atlas, runbook]
            ---
            # Atlas deploy runbook

            1. Check that the main branch is green.
            2. Roll out to one instance and watch it for ten minutes.
            3. Roll out to the rest.

            Mind the rule in [[demo/projects/atlas/release-freeze]]. Background: [[demo/projects/atlas/architecture]].
        """.trimIndent() + "\n",
        DUPLICATE_PATHS[0] to DUPLICATE_BODY,
        DUPLICATE_PATHS[1] to DUPLICATE_BODY,
        PROVISIONAL_PATH to """
            ---
            type: fact
            status: provisional
            tags: [demo, atlas]
            ---
            # Cache lifetime

            The Atlas API cache may keep answers for five minutes. An agent proposed this; approve or decline it
            in Memory review. See [[demo/projects/atlas/architecture]].
        """.trimIndent() + "\n",
    )

    /**
     * Writes [NOTES] into [vault] as one commit (the vault is created and git-initialised). [vault] must be
     * absent or an empty directory; anything else is refused and left untouched. A seed that fails part-way
     * (or does not write every note) removes what it created again, so a retry is not refused as non-empty.
     */
    fun seed(vault: Path, secretScanning: Boolean): BatchResult {
        requireSeedable(vault)
        val existed = Files.exists(vault)
        try {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val result = SvodEngine.open(vault, scope, SecretScanner(secretScanning)).use { engine ->
                runBlocking {
                    engine.writeBatch(
                        NOTES.map { (path, text) -> BatchEntry.Text(path, text) },
                        Author("svod-demo", "demo@svod.localhost"),
                        message = "demo: seed sample notes",
                    )
                }
            }
            check(result.written.size == NOTES.size) {
                "demo seed wrote ${result.written.size} of ${NOTES.size} notes (skipped ${result.skipped}, conflicts ${result.conflicts})"
            }
            return result
        } catch (e: Exception) {
            runCatching { removeSeeded(vault, existed) }
            throw e
        }
    }

    /** Refuses a [vault] that exists and is not an empty directory: seeding never touches existing content. */
    fun requireSeedable(vault: Path) {
        require(!Files.exists(vault) || (Files.isDirectory(vault) && Files.list(vault).use { !it.findAny().isPresent })) {
            "vault $vault already exists and is not empty; not seeding"
        }
    }

    /** Depth-first removal of everything a failed [seed] created under [vault] (and [vault] itself unless it [existed]). */
    private fun removeSeeded(vault: Path, existed: Boolean) {
        if (!Files.exists(vault)) return
        Files.walk(vault).use { stream ->
            stream.sorted(Comparator.reverseOrder())
                .filter { !existed || it != vault }
                .forEach { Files.deleteIfExists(it) }
        }
    }
}
