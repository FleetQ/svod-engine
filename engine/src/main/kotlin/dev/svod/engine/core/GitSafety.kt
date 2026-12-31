package dev.svod.engine.core

import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.storage.file.FileBasedConfig
import org.eclipse.jgit.util.FS
import org.eclipse.jgit.util.FS_POSIX
import org.eclipse.jgit.util.FS_Win32
import org.eclipse.jgit.util.ProcessResult
import java.io.File
import java.io.IOException
import java.io.OutputStream

/*
 * A vault or a code root is data: nothing stored in it may start a program. The user's and the system's own git
 * config stay trusted.
 */

/** Command-line `-c` wins over the repository's config. */
private val SAFE_OPTIONS = listOf("-c", "core.fsmonitor=false", "-c", "core.hooksPath=/dev/null", "-c", "log.showSignature=false")

/** Every native git call goes through this. [args] start with the subcommand. */
internal fun safeGit(dir: File, args: List<String>): ProcessBuilder =
    ProcessBuilder(listOf(GitRepo.GIT_BIN) + SAFE_OPTIONS + args)
        .directory(dir)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .apply {
            environment()["GIT_LITERAL_PATHSPECS"] = "1"
            // `git status` then does not write the index, which would trigger a post-index-change hook. Newer git
            // versions also read hooks from the config (hook.<name>.command), where core.hooksPath may not apply.
            environment()["GIT_OPTIONAL_LOCKS"] = "0"
            environment()["GIT_NO_LAZY_FETCH"] = "1"
            // No protocol has this name: it also stops a lazy fetch on a git that ignores GIT_NO_LAZY_FETCH.
            environment()["GIT_ALLOW_PROTOCOL"] = "none"
        }

/**
 * The first `filter.<name>.<clean|smudge|process>` that the repository's own config (with its includes) defines,
 * null when there is none. Throws when the config cannot be read.
 */
internal fun repoFilterSetting(gitDir: File): String? {
    val config = FileBasedConfig(File(gitDir, "config"), FS.DETECTED)
    config.load()
    for (name in config.getSubsections("filter")) {
        for (key in listOf("clean", "smudge", "process")) {
            if (config.getString("filter", name, key) != null) return "filter.$name.$key"
        }
    }
    return null
}

/** Throws unless jgit may start a shell command: it has no arguments and the repository defines no filter program. */
private fun requireTrusted(gitDir: File, args: Array<String>) {
    if (args.isNotEmpty()) throw IOException("Svod does not run a program named for a git remote")
    val setting = try {
        repoFilterSetting(gitDir)
    } catch (e: Exception) {
        throw IOException("cannot read the git config in $gitDir, so no program is run", e)
    }
    if (setting != null) throw RefusedFilterException(setting)
}

/** The repository's own config defines the filter program [setting], and it was needed. */
internal class RefusedFilterException(setting: String) : IOException(
    "the vault's own git config sets $setting; Svod does not run programs named in a vault's own config. " +
        "If you trust this filter, move it to your user git config.",
)

/** The file system jgit uses for the repository in [gitDir]: no hooks, and no program named by the repository. */
internal fun safeFs(gitDir: File): FS = if (FS.DETECTED is FS_Win32) SafeWin32Fs(gitDir) else SafePosixFs(gitDir)

private class SafePosixFs(private val gitDir: File) : FS_POSIX() {
    override fun newInstance(): FS = SafePosixFs(gitDir)

    override fun findHook(repository: Repository, hookName: String): File? = null

    override fun runHookIfPresent(
        repository: Repository, hookName: String, args: Array<String>,
        outRedirect: OutputStream, errRedirect: OutputStream, stdinArgs: String?,
    ): ProcessResult = ProcessResult(ProcessResult.Status.NOT_PRESENT)

    override fun runInShell(cmd: String, args: Array<String>): ProcessBuilder {
        requireTrusted(gitDir, args)
        return super.runInShell(cmd, args)
    }
}

private class SafeWin32Fs(private val gitDir: File) : FS_Win32() {
    override fun newInstance(): FS = SafeWin32Fs(gitDir)

    override fun findHook(repository: Repository, hookName: String): File? = null

    override fun runHookIfPresent(
        repository: Repository, hookName: String, args: Array<String>,
        outRedirect: OutputStream, errRedirect: OutputStream, stdinArgs: String?,
    ): ProcessResult = ProcessResult(ProcessResult.Status.NOT_PRESENT)

    override fun runInShell(cmd: String, args: Array<String>): ProcessBuilder {
        requireTrusted(gitDir, args)
        return super.runInShell(cmd, args)
    }
}
