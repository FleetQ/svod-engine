package dev.svod.engine.migrate

import dev.svod.engine.core.Author
import dev.svod.engine.core.BatchEntry
import dev.svod.engine.core.BatchResult
import dev.svod.engine.core.BatchWriter
import dev.svod.engine.core.VaultPath
import dev.svod.engine.security.SecretScanner
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest

/**
 * The import dry run: classifies each batch as `SvodEngine.doBatch` (non-overwrite) would, but only reads files under
 * [root]. It takes no vault lock and writes nothing. It compares with the working-tree files, not with HEAD, because
 * the real import does, uncommitted edits included.
 *
 * It must follow `SvodEngine.doBatch`, and `doBatch` must follow it: ImportPreviewTest is the guard.
 *
 * Secrets are always looked for. With [secretScanning] on a hit is [blocked]; with it off the entry counts as
 * imported and is listed in [secretWarnings]. Only rule names and line numbers (of the note as it would be written)
 * are kept, never the matched text.
 */
class ImportPreview(private val root: Path, private val secretScanning: Boolean) : BatchWriter {

    private val scanner = SecretScanner(true)

    /** SHA-256 per path this run would have written, so a repeated path is classified as after a real write. */
    private val planned = HashMap<String, String>()
    private val plannedDirs = HashSet<String>()

    private val blockedHits = sortedMapOf<String, List<SecretScanner.Finding>>()
    private val warningHits = sortedMapOf<String, List<SecretScanner.Finding>>()
    private val differing = sortedSetOf<String>()

    val blocked: Map<String, List<SecretScanner.Finding>> get() = blockedHits
    val secretWarnings: Map<String, List<SecretScanner.Finding>> get() = warningHits
    val differs: Set<String> get() = differing

    override suspend fun importBatch(entries: List<BatchEntry>, author: Author, message: String): BatchResult {
        val written = ArrayList<String>()
        val unchanged = ArrayList<String>()
        val skipped = ArrayList<String>()
        for (e in entries) {
            val vp = VaultPath.of(e.path)
            var hits = emptyList<SecretScanner.Finding>()
            val incoming: ByteArray = when (e) {
                is BatchEntry.Text -> {
                    hits = scanner.scan(e.content)
                    if (secretScanning && hits.isNotEmpty()) {
                        blockedHits[vp.value] = hits
                        skipped.add(vp.value)
                        continue
                    }
                    e.content.toByteArray(UTF_8)
                }
                is BatchEntry.Bytes -> e.bytes
            }
            val target = vp.resolveAgainst(root)
            val hash = digest(incoming)
            val current = planned[vp.value]
                ?: if (Files.isRegularFile(target)) digest(Files.readAllBytes(target)) else null
            if (current == hash) { unchanged.add(vp.value); continue }
            if (current != null) {
                differing.add(vp.value)
                skipped.add(vp.value)
                continue
            }
            requireWritable(vp, target)
            planned[vp.value] = hash
            var dir = vp.value.substringBeforeLast('/', "")
            while (dir.isNotEmpty()) {
                plannedDirs.add(dir)
                dir = dir.substringBeforeLast('/', "")
            }
            if (hits.isNotEmpty()) warningHits[vp.value] = hits
            written.add(vp.value)
        }
        return BatchResult(written.sorted(), unchanged.sorted(), skipped.sorted(), commit = null)
    }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** The real import fails when the target is a folder or one of its parents is a file. */
    private fun requireWritable(vp: VaultPath, target: Path) {
        require(vp.value !in plannedDirs && !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            "cannot write ${vp.value}: it is a folder"
        }
        var dir = vp.value.substringBeforeLast('/', "")
        while (dir.isNotEmpty()) {
            require(dir !in planned) { "cannot write ${vp.value}: $dir is a file" }
            dir = dir.substringBeforeLast('/', "")
        }
        val base = root.normalize()
        var parent = target.parent
        while (parent != null && parent != base && parent.startsWith(base)) {
            require(!Files.exists(parent, LinkOption.NOFOLLOW_LINKS) || Files.isDirectory(parent)) {
                "cannot write ${vp.value}: ${base.relativize(parent)} is a file"
            }
            parent = parent.parent
        }
    }
}
