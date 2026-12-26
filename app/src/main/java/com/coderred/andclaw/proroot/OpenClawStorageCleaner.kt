package com.coderred.andclaw.proroot

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes

/** Reclaims OpenClaw installer leftovers. Callers must have stopped the gateway. */
internal class OpenClawStorageCleaner(
    private val prorootManager: ProrootManager,
    private val appVersion: Int,
    private val log: (String) -> Unit,
) {
    /**
     * Removes plugin copies nothing uses, abandoned temporary Codex workspaces and, once per app
     * version, the npm download cache.
     * No new removal starts after [budgetMs], so what is left waits for the next call.
     */
    fun reclaim(
        runtime: ExecutionRuntime,
        lifetime: StartupCommandLifetime?,
        budgetMs: Long = Long.MAX_VALUE,
        nanoTime: () -> Long = System::nanoTime,
    ) {
        val startedAt = nanoTime()
        fun expired() = (nanoTime() - startedAt) / 1_000_000 >= budgetMs
        val root = prorootManager.rootfsDir
        val copies = OpenClawPluginInstallStateStore.reclaimableNpmProjects(root)
            .map { "$NPM_PROJECTS/$it" }
            .filter { holdsData(File(root, it)) }
        for ((index, copy) in copies.withIndex()) {
            if (expired()) {
                log("${copies.size - index} unused OpenClaw plugin copies are left for the next start")
                return
            }
            try {
                removeCopy(copy, runtime, lifetime)
            } catch (error: IOException) {
                log("WARNING: Could not empty $copy: ${error.message}")
            }
        }
        for (batch in abandonedWorkspaces(root).chunked(WORKSPACES_PER_REMOVAL)) {
            if (expired()) {
                log("Abandoned temporary Codex workspaces are left for the next start")
                return
            }
            try {
                removeWorkspaces(batch, runtime, lifetime)
            } catch (error: IOException) {
                log("WARNING: Could not empty temporary Codex workspaces: ${error.message}")
            }
        }
        if (!expired()) removeNpmCacheOncePerAppVersion(runtime, lifetime)
    }

    /**
     * OpenClaw gives every short Codex turn a private home, renames it before deleting it and
     * reports nothing when the deletion fails. With the gateway stopped, none of them is in use.
     */
    private fun abandonedWorkspaces(root: File): List<String> {
        val parent = File(root, TEMP_WORKSPACES)
        if (!Files.isDirectory(parent.toPath(), NOFOLLOW_LINKS)) return emptyList()
        return parent.list().orEmpty().filter(abandonedWorkspace::matches).sorted()
            .map { "$TEMP_WORKSPACES/$it" }
            .filter { Files.isDirectory(File(root, it).toPath(), NOFOLLOW_LINKS) && holdsData(File(root, it)) }
    }

    private fun removeWorkspaces(paths: List<String>, runtime: ExecutionRuntime, lifetime: StartupCommandLifetime?) {
        val result = remove(paths.joinToString(" /"), runtime, lifetime)
        if (result?.exitCode == 0 && !result.timedOut) {
            log("Removed ${paths.size} abandoned temporary Codex workspaces")
            return
        }
        log(
            "WARNING: ${paths.size} temporary Codex workspaces were not fully removed " +
                "(exit=${result?.exitCode}, timedOut=${result?.timedOut}): ${result?.output?.takeLast(300)}",
        )
        if (result == null || result.timedOut || !refusedRemoval.containsMatchIn(result.output)) return
        val freed = paths.map { File(prorootManager.rootfsDir, it) }
            .filter { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
            .sumOf(::emptyRegularFiles)
        log("Emptied refused temporary Codex files ($freed bytes)")
    }

    private fun removeCopy(path: String, runtime: ExecutionRuntime, lifetime: StartupCommandLifetime?) {
        // The runtime owns emulated-hardlink metadata, so it always gets to unlink first.
        val result = remove(path, runtime, lifetime)
        val name = path.substringAfterLast('/')
        if (result?.exitCode == 0 && !result.timedOut) {
            log("Removed unused OpenClaw plugin copy $name")
            return
        }
        log(
            "WARNING: Unused OpenClaw plugin copy $name was not fully removed " +
                "(exit=${result?.exitCode}, timedOut=${result?.timedOut}): ${result?.output?.takeLast(300)}",
        )
        // OpenClaw renames whole copies, which leaves hardlink records on the previous path, and the
        // runtime then refuses the files for good. It reports ESTALE, or ENOENT that `rm -f` hides
        // until the directory turns out not to be empty. Emptying them returns the storage while
        // every inode those records identify stays in place.
        if (result == null || result.timedOut || !refusedRemoval.containsMatchIn(result.output)) return
        val freed = emptyRegularFiles(File(prorootManager.rootfsDir, path))
        log("Emptied refused files in $name ($freed bytes)")
    }

    private fun removeNpmCacheOncePerAppVersion(runtime: ExecutionRuntime, lifetime: StartupCommandLifetime?) {
        val root = prorootManager.rootfsDir
        if (!Files.isDirectory(File(root, NPM_CACHE).toPath(), NOFOLLOW_LINKS)) return
        val marker = File(root, NPM_CACHE_MARKER)
        if (marker.isFile && marker.readText().trim() == appVersion.toString()) return
        val result = remove(NPM_CACHE, runtime, lifetime)
        if (result == null || result.timedOut) {
            log("WARNING: npm download cache removal did not finish")
            return
        }
        marker.parentFile?.mkdirs()
        marker.writeText(appVersion.toString())
        log("npm download cache cleared (exit=${result.exitCode})")
    }

    private fun remove(path: String, runtime: ExecutionRuntime, lifetime: StartupCommandLifetime?) =
        prorootManager.executeWithResult(
            command = "rm -rf -- /$path",
            captureViaTempFile = true,
            runtime = runtime,
            returnFailureDiagnostics = true,
            startupLifetime = lifetime,
        ).also { lifetime?.ensureActive() }

    // A copy that was already emptied only holds refused inodes, so it is not worth another try.
    private fun holdsData(directory: File): Boolean {
        var found = false
        visitRegularFiles(directory) { _, attributes ->
            found = attributes.size() > 0
            !found
        }
        return found
    }

    private fun emptyRegularFiles(directory: File): Long {
        var freed = 0L
        visitRegularFiles(directory) { path, attributes ->
            // A second kernel link means another name still uses these bytes.
            if (attributes.size() > 0 && Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) == 1) {
                if (!Files.isWritable(path)) path.toFile().setWritable(true, true)
                FileChannel.open(path, WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS).close()
                freed += attributes.size()
            }
            true
        }
        return freed
    }

    private fun visitRegularFiles(directory: File, visit: (Path, BasicFileAttributes) -> Boolean) {
        Files.walkFileTree(directory.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
                if (!attrs.isRegularFile || visit(file, attrs)) FileVisitResult.CONTINUE
                else FileVisitResult.TERMINATE

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = throw exc
        })
    }

    private companion object {
        val refusedRemoval = Regex("cannot remove .*: (?:Stale file handle|Directory not empty)")
        val abandonedWorkspace = Regex("(?:\\.fs-safe-workspace-cleanup|codex-bounded-turn)-[A-Za-z0-9-]+")
        const val TEMP_WORKSPACES = "tmp/openclaw"
        const val WORKSPACES_PER_REMOVAL = 100
        const val NPM_PROJECTS = "root/.openclaw/npm/projects"
        const val NPM_CACHE = "root/.npm/_cacache"
        const val NPM_CACHE_MARKER = "root/.openclaw/.andclaw-npm-cache-cleared"
    }
}
