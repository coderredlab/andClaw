package com.coderred.andclaw.data

import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.Process
import android.os.storage.StorageManager
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import org.json.JSONObject

/** Folder sizes for bug reports. Only names in [BUCKETS] are reported, never user file names. */
internal object StorageUsageReport {
    // The longest matching prefix wins, so a parent's row counts only what no child row covers.
    private val BUCKETS = setOf(
        "cache",
        "files",
        "files/isolated-codex-install",
        "files/rootfs",
        "files/rootfs/.proroot-meta",
        "files/rootfs/opt",
        "files/rootfs/opt/andclaw-isolated-codex",
        "files/rootfs/root",
        "files/rootfs/root/.cache",
        "files/rootfs/root/.cache/ms-playwright",
        "files/rootfs/root/.cache/node-compile-cache",
        "files/rootfs/root/.npm",
        "files/rootfs/root/.npm/_cacache",
        "files/rootfs/root/.npm/_npx",
        "files/rootfs/root/.openclaw",
        "files/rootfs/root/.openclaw/agents",
        "files/rootfs/root/.openclaw/andclaw-bundled-plugins",
        "files/rootfs/root/.openclaw/logs",
        "files/rootfs/root/.openclaw/media",
        "files/rootfs/root/.openclaw/npm",
        "files/rootfs/root/.openclaw/npm/projects",
        "files/rootfs/root/.openclaw/npm/projects/.openclaw-install-backups",
        "files/rootfs/root/.openclaw/state",
        "files/rootfs/root/.openclaw/tmp",
        "files/rootfs/root/.openclaw/workspace",
        "files/rootfs/tmp",
        "files/rootfs/tmp/openclaw",
        "files/rootfs/usr",
        "files/rootfs/usr/local/lib/node_modules/openclaw",
        "files/rootfs/var",
    )

    fun collect(context: Context): BugReportTextAttachment {
        val report = measure(context.dataDir)
        report.put(
            "androidStorageStats",
            try {
                val stats = context.getSystemService(StorageStatsManager::class.java)
                    .queryStatsForPackage(StorageManager.UUID_DEFAULT, context.packageName, Process.myUserHandle())
                JSONObject().put("appBytes", stats.appBytes).put("dataBytes", stats.dataBytes)
                    .put("cacheBytes", stats.cacheBytes)
            } catch (error: Exception) {
                JSONObject().put("error", error.javaClass.simpleName)
            },
        )
        return BugReportTextAttachment("runtime/storage-usage.json", report.toString(2) + "\n")
    }

    fun measure(
        dataDir: File,
        budgetMs: Long = 20_000,
        nanoTime: () -> Long = System::nanoTime,
    ): JSONObject {
        class Usage(var bytes: Long = 0, var files: Long = 0)
        val deadline = nanoTime() + budgetMs * 1_000_000
        val usage = sortedMapOf<String, Usage>()
        var unreadable = 0
        var complete = true
        val root = dataDir.toPath()
        val open = ArrayDeque<String>()
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val name = root.relativize(dir).toString()
                open.addLast(if (name in BUCKETS) name else open.lastOrNull() ?: OTHER)
                return next()
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                usage.getOrPut(open.last()) { Usage() }.apply {
                    bytes += attrs.size()
                    files++
                }
                return next()
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                unreadable++
                return next()
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                open.removeLast()
                if (exc != null) unreadable++
                return FileVisitResult.CONTINUE
            }

            private fun next(): FileVisitResult {
                if (nanoTime() < deadline) return FileVisitResult.CONTINUE
                complete = false
                return FileVisitResult.TERMINATE
            }
        })
        return JSONObject().apply {
            put("complete", complete)
            put("unreadableEntries", unreadable)
            put("totalBytes", usage.values.sumOf { it.bytes })
            put("folders", JSONObject().apply {
                usage.forEach { (name, value) ->
                    put(name, JSONObject().put("bytes", value.bytes).put("files", value.files))
                }
            })
            put("copies", JSONObject().apply {
                put("npmProjects", childCount(dataDir, "files/rootfs/root/.openclaw/npm/projects"))
                put(
                    "npmInstallBackups",
                    childCount(dataDir, "files/rootfs/root/.openclaw/npm/projects/.openclaw-install-backups"),
                )
                put("temporaryWorkspaces", childCount(dataDir, "files/rootfs/tmp/openclaw"))
                put("isolatedCodex", childCount(dataDir, "files/rootfs/opt/andclaw-isolated-codex"))
            })
        }
    }

    private fun childCount(dataDir: File, path: String): Int {
        val directory = File(dataDir, path)
        if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return 0
        return directory.list().orEmpty().size
    }

    private const val OTHER = "other"
}
