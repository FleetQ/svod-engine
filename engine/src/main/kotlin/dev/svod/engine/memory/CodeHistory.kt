package dev.svod.engine.memory

import dev.svod.engine.core.GitRepo
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Read-only view of the git history of a code root (`lint --code-root`), over native git, so a subdirectory of a
 * repository and a worktree work too. Nothing is written.
 */
class CodeHistory private constructor(private val root: Path) {

    private val cache = HashMap<String, Long?>()

    /** Committer time of the last commit touching [ref] (relative to the code root), null when unknown. */
    fun lastChangedEpoch(ref: String): Long? {
        if (ref !in cache) {
            cache[ref] = git(root, "-c", "log.showSignature=false", "log", "-n", "1", "--format=%ct", "--", ref)?.toLongOrNull()
        }
        return cache[ref]
    }

    companion object {
        /** Set by git hooks; they would point git at another repository than the code root's. */
        private val REPO_ENV = listOf(
            "GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR", "GIT_OBJECT_DIRECTORY", "GIT_PREFIX",
            "GIT_NAMESPACE",
        )

        /**
         * Null when git is missing, [codeRoot] is in no repository with a commit, or the clone is shallow (there
         * every file seems to have changed at the boundary commit).
         */
        fun open(codeRoot: Path): CodeHistory? {
            if (git(codeRoot, "rev-parse", "--is-shallow-repository") != "false") return null
            if (git(codeRoot, "rev-parse", "--verify", "HEAD") == null) return null
            return CodeHistory(codeRoot)
        }

        /** Trimmed stdout, or null on a non-zero exit, a timeout or an exception. For short outputs only. */
        private fun git(dir: Path, vararg args: String): String? = runCatching {
            val proc = ProcessBuilder(listOf(GitRepo.GIT_BIN) + args)
                .directory(dir.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .apply {
                    REPO_ENV.forEach { environment().remove(it) }
                    environment()["GIT_LITERAL_PATHSPECS"] = "1"
                }
                .start()
            // The output is one line, far below the pipe buffer, so waiting first cannot block git.
            if (!proc.waitFor(30, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                null
            } else if (proc.exitValue() != 0) {
                null
            } else {
                proc.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }.trim()
            }
        }.getOrNull()
    }
}
