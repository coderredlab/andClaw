package com.coderred.andclaw.data

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.coderred.andclaw.proroot.OpenClawLockSnapshotReader
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import org.json.JSONArray
import org.json.JSONObject

internal data class HardlinkEvidenceTarget(val pid: Int, val role: String, val dev: String, val ino: String)

internal val HARDLINK_EVIDENCE_ROLES = setOf(
    "state-owner-lock", "state-projection-lock", "config-lock", "state-owner-lock-reclaim",
    "state-projection-lock-reclaim", "config-lock-reclaim", "sqlite-snapshot-file",
)

/** Observations for precision recovery, never authority to remove a file or retire a generation. */
internal object HardlinkOwnershipEvidence {
    private const val GROUP_MAGIC = 0x0032494e4f4f5250L
    private const val MAX_DESCRIPTOR_BYTES = 8191
    private const val MAX_METADATA_ENTRIES = 8192
    private const val MAX_GROUPS = 4
    private const val MAX_REPORTED_MEMBERS = 16
    private const val MAX_ENTRIES = 100_000
    private const val MAX_DEPTH = 32
    private const val MAX_MATCHES = 32
    private const val MAX_OUTPUT_CHARS = 64 * 1024
    private const val TIME_BUDGET_NS = 5_000_000_000L
    private val GROUP_NAME = Regex("g_[0-9a-f]{16}")
    private val UNSIGNED = Regex("0|[1-9][0-9]{0,19}")
    private val INCOMPLETE_FOLLOW = setOf("unavailable", "missing", "loop", "outside_scope", "hop_limit")

    fun collect(rootfsDir: File, targets: List<HardlinkEvidenceTarget>): BugReportTextAttachment {
        val selected = targets.asSequence().filter {
            it.pid > 0 && it.role in HARDLINK_EVIDENCE_ROLES && validUnsigned(it.dev) && validUnsigned(it.ino)
        }.distinct().take(4).toList()
        val result = Survey(rootfsDir, selected).run()
        return BugReportTextAttachment("runtime/openclaw/hardlink-ownership-evidence.json", result.toString() + "\n")
    }

    private fun validUnsigned(value: String) = UNSIGNED.matches(value) && value.toULongOrNull() != null
    private fun unsigned(value: Long): String = java.lang.Long.toUnsignedString(value)

    private class Survey(private val root: File, private val targets: List<HardlinkEvidenceTarget>) {
        private val started = System.nanoTime()
        private val metadataCodes = linkedSetOf<String>()
        private val walkCodes = linkedSetOf<String>()
        private val groups = JSONArray()
        private val regular = JSONArray()
        private val aliases = JSONArray()
        private var metadataEntries = 0
        private var entries = 0
        private var matchingGroups = 0
        private var unsupportedGroups = 0
        private var metadataFinished = false
        private var walkFinished = false
        private var rootIdentity: StructStat? = null
        private lateinit var canonicalRoot: Path

        fun run(): JSONObject {
            if (targets.isEmpty()) {
                metadataCodes += "no_correlated_target"
                walkCodes += "no_correlated_target"
                return finish()
            }
            try {
                val pinned = openDiagnosticDirectory(root, emptyList())
                if (pinned == null) {
                    metadataCodes += "missing"
                    walkCodes += "missing"
                    return finish()
                }
                pinned.use {
                    val parent = root.absoluteFile.parentFile ?: throw DiagnosticCollectionFailure("directory_refused")
                    canonicalRoot = File(parent.canonicalFile, root.name).toPath()
                    rootIdentity = Os.fstat(it.fileDescriptor)
                    scanMetadata()
                    if (withinBudget(walkCodes)) {
                        walkFinished = walk(it, emptyList())
                    }
                    val current = openDiagnosticDirectory(root, emptyList())
                    if (current == null) {
                        metadataCodes += "root_changed"
                        walkCodes += "root_changed"
                    } else current.use { named ->
                        if (!sameIdentity(rootIdentity!!, Os.fstat(named.fileDescriptor))) {
                            metadataCodes += "root_changed"
                            walkCodes += "root_changed"
                        }
                    }
                }
            } catch (error: Exception) {
                val code = safeCode(error)
                metadataCodes += code
                walkCodes += code
            }
            return finish()
        }

        private fun withinBudget(codes: MutableSet<String>): Boolean {
            if (System.nanoTime() - started < TIME_BUDGET_NS) return true
            codes += "time_limit"
            return false
        }

        private fun scanMetadata() {
            try {
                val directory = openDiagnosticDirectory(root, listOf(".proroot-meta"))
                if (directory == null) {
                    metadataCodes += "missing"
                    return
                }
                directory.use { pinned ->
                    val before = Os.fstat(pinned.fileDescriptor)
                    Files.newDirectoryStream(Paths.get("/proc/self/fd/${pinned.fd}")).use { stream ->
                        for (entry in stream) {
                            if (!withinBudget(metadataCodes)) return
                            if (++metadataEntries > MAX_METADATA_ENTRIES) {
                                metadataCodes += "entry_limit"
                                return
                            }
                            val name = entry.fileName.toString()
                            if (!GROUP_NAME.matches(name)) continue
                            val snapshot = try {
                                OpenClawLockSnapshotReader.readBytes(canonicalRoot, ".proroot-meta/$name", MAX_DESCRIPTOR_BYTES)
                            } catch (_: LinkageError) {
                                metadataCodes += "native_reader_unavailable"
                                return
                            } catch (error: Exception) {
                                metadataCodes += safeCode(error)
                                continue
                            }
                            if (snapshot == null) {
                                metadataCodes += "unreadable_or_changed"
                                continue
                            }
                            val bytes = snapshot.bytes
                            if (bytes.size < 24) {
                                unsupportedGroups++
                                continue
                            }
                            val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                            if (header.long != GROUP_MAGIC) {
                                unsupportedGroups++
                                continue
                            }
                            val dev = unsigned(header.long)
                            val ino = unsigned(header.long)
                            val target = targets.indexOfFirst { it.dev == dev && it.ino == ino }
                            if (target < 0) continue
                            matchingGroups++
                            if (groups.length() >= MAX_GROUPS) {
                                metadataCodes += "group_limit"
                                continue
                            }
                            val paths = parsePaths(bytes)
                            if (paths == null) {
                                metadataCodes += "invalid_descriptor"
                                continue
                            }
                            val anchor = paths.first()
                            val members = JSONArray()
                            for (member in paths.drop(1).take(MAX_REPORTED_MEMBERS)) {
                                members.put(observe(member, expectedPayload(anchor, member)))
                            }
                            if (paths.size - 1 > MAX_REPORTED_MEMBERS) metadataCodes += "member_limit"
                            groups.put(JSONObject().put("id", groups.length()).put("target", target)
                                .put("descriptor", JSONObject().put("dev", snapshot.dev).put("ino", snapshot.ino)
                                    .put("mtimeNs", snapshot.mtimeNs).put("ctimeNs", snapshot.ctimeNs))
                                .put("storedIdentity", JSONObject().put("dev", dev).put("ino", ino))
                                .put("memberCount", paths.size - 1).put("reportedMembers", members.length())
                                .put("anchor", observe(anchor)).put("members", members))
                        }
                    }
                    val current = openDiagnosticDirectory(root, listOf(".proroot-meta"))
                    if (current == null) metadataCodes += "directory_changed"
                    else current.use {
                        if (!sameIdentity(before, Os.fstat(it.fileDescriptor))) metadataCodes += "directory_changed"
                    }
                    metadataFinished = true
                }
            } catch (error: Exception) {
                metadataCodes += safeCode(error)
            }
        }

        private fun parsePaths(bytes: ByteArray): List<String>? {
            val text = try {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, 24, bytes.size - 24)).toString()
            } catch (_: Exception) { return null }
            if (!text.endsWith('\n') || '\u0000' in text) return null
            val paths = text.dropLast(1).split('\n')
            if (paths.isEmpty() || paths.size > 65 || paths.distinct().size != paths.size) return null
            return paths.takeIf { it.all(::validRelativePath) }
        }

        private fun validRelativePath(value: String): Boolean {
            if (!value.startsWith('/') || value.length < 2 || value.length >= 4096) return false
            val parts = value.drop(1).split('/')
            return parts.size <= 64 && parts.all { it.isNotEmpty() && it != "." && it != ".." }
        }

        private fun expectedPayload(anchor: String, member: String): String =
            "../".repeat(member.drop(1).count { it == '/' }) + anchor.drop(1)

        private fun walk(directory: ParcelFileDescriptor, components: List<String>): Boolean {
            var complete = true
            try {
                Files.newDirectoryStream(Paths.get("/proc/self/fd/${directory.fd}")).use { stream ->
                    for (entry in stream) {
                        if (!withinBudget(walkCodes)) return false
                        if (++entries > MAX_ENTRIES) {
                            walkCodes += "entry_limit"
                            return false
                        }
                        val name = entry.fileName.toString()
                        val stat = try { Os.lstat("/proc/self/fd/${directory.fd}/$name") }
                        catch (error: Exception) {
                            walkCodes += safeCode(error)
                            complete = false
                            continue
                        }
                        when {
                            OsConstants.S_ISDIR(stat.st_mode) -> {
                                if (components.size >= MAX_DEPTH) {
                                    walkCodes += "depth_limit"
                                    complete = false
                                } else try {
                                    openDiagnosticChildDirectory(directory, name).use {
                                        if (!sameIdentity(stat, Os.fstat(it.fileDescriptor))) {
                                            walkCodes += "entry_changed"
                                            complete = false
                                        } else if (!walk(it, components + name)) complete = false
                                    }
                                } catch (error: Exception) {
                                    walkCodes += safeCode(error)
                                    complete = false
                                }
                            }
                            OsConstants.S_ISREG(stat.st_mode) -> {
                                val target = matchingTarget(stat)
                                if (target >= 0) {
                                    if (regular.length() < MAX_MATCHES) {
                                        regular.put(observePinned(directory, name, components + name, stat).put("target", target))
                                    } else { walkCodes += "match_limit"; complete = false }
                                }
                            }
                            OsConstants.S_ISLNK(stat.st_mode) -> {
                                val child = components + name
                                val relative = "/" + child.joinToString("/")
                                val follow = follow(relative)
                                if (follow.optString("state") == "target") {
                                    if (aliases.length() < MAX_MATCHES) {
                                        aliases.put(observePinned(directory, name, child, stat)
                                            .put("target", follow.getInt("target")).put("follow", follow))
                                    } else { walkCodes += "match_limit"; complete = false }
                                } else if (follow.optString("state") in INCOMPLETE_FOLLOW) {
                                    walkCodes += "unresolved_symlink"
                                    complete = false
                                }
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                walkCodes += safeCode(error)
                complete = false
            }
            return complete
        }

        private fun observe(relative: String, expected: String? = null): JSONObject {
            val parts = relative.drop(1).split('/')
            val result = JSONObject().put("location", location(parts))
            try {
                val directory = openDiagnosticDirectory(root, parts.dropLast(1))
                if (directory == null) return result.put("entry", JSONObject().put("kind", "missing").put("code", "ENOENT"))
                directory.use { parent ->
                    val name = parts.last()
                    val stat = Os.lstat("/proc/self/fd/${parent.fd}/$name")
                    val observation = observePinned(parent, name, parts, stat)
                    if (OsConstants.S_ISLNK(stat.st_mode)) {
                        if (expected != null) {
                            observation.put("expectedPayloadMatches", Os.readlink("/proc/self/fd/${parent.fd}/$name") == expected)
                        }
                        observation.put("follow", follow(relative))
                    }
                    return observation
                }
            } catch (error: Exception) {
                return result.put("entry", JSONObject().put("kind", if (error is ErrnoException && error.errno == OsConstants.ENOENT) "missing" else "unknown")
                    .put("code", safeCode(error)))
            }
        }

        private fun observePinned(parent: ParcelFileDescriptor, name: String, parts: List<String>, stat: StructStat): JSONObject {
            val result = JSONObject().put("location", location(parts)).put("entry", facts(stat))
                .put("parent", facts(Os.fstat(parent.fileDescriptor)))
            try {
                if (!sameEntry(stat, Os.lstat("/proc/self/fd/${parent.fd}/$name"))) result.put("changed", true)
            } catch (_: Exception) { result.put("changed", true) }
            return result
        }

        private fun follow(relative: String): JSONObject {
            var current = Paths.get(relative.drop(1))
            val seen = HashSet<Path>()
            repeat(8) {
                if (!seen.add(current)) return JSONObject().put("state", "loop")
                val components = current.map { it.toString() }
                if (components.isEmpty() || components.any { it == ".." || it == "." || it.isEmpty() }) return JSONObject().put("state", "outside_scope")
                try {
                    val directory = openDiagnosticDirectory(root, components.dropLast(1))
                        ?: return JSONObject().put("state", "missing")
                    directory.use { parent ->
                        val path = "/proc/self/fd/${parent.fd}/${components.last()}"
                        val before = Os.lstat(path)
                        if (!OsConstants.S_ISLNK(before.st_mode)) {
                            val target = matchingTarget(before)
                            return if (target < 0) JSONObject().put("state", "not_target")
                            else JSONObject().put("state", "target").put("target", target)
                        }
                        val payload = Os.readlink(path)
                        if (!sameEntry(before, Os.lstat(path))) return JSONObject().put("state", "unavailable")
                        val link = Paths.get(payload)
                        if (link.isAbsolute) return JSONObject().put("state", "outside_scope")
                        val resolved = components.dropLast(1).toMutableList()
                        val payloadComponents = link.map { it.toString() }
                        for ((index, component) in payloadComponents.withIndex()) {
                            when (component) {
                                "", "." -> Unit
                                ".." -> {
                                    if (resolved.isEmpty()) return JSONObject().put("state", "outside_scope")
                                    resolved.removeAt(resolved.lastIndex)
                                }
                                else -> resolved.add(component)
                            }
                            // A real path must visit each directory before processing a later '..'.
                            // Cancelling an absent/file/symlink component lexically invents aliases.
                            if (index < payloadComponents.lastIndex || payload.endsWith('/')) {
                                val intermediate = openDiagnosticDirectory(root, resolved)
                                    ?: return JSONObject().put("state", "missing")
                                intermediate.close()
                            }
                        }
                        current = Paths.get(resolved.joinToString("/"))
                    }
                } catch (error: Exception) {
                    return JSONObject().put("state", if (error is ErrnoException && error.errno == OsConstants.ENOENT) "missing" else "unavailable")
                }
            }
            return JSONObject().put("state", "hop_limit")
        }

        private fun matchingTarget(stat: StructStat): Int = targets.indexOfFirst {
            it.dev == unsigned(stat.st_dev) && it.ino == unsigned(stat.st_ino)
        }

        private fun facts(stat: StructStat): JSONObject = JSONObject()
            .put("kind", when {
                OsConstants.S_ISREG(stat.st_mode) -> "regular"
                OsConstants.S_ISDIR(stat.st_mode) -> "directory"
                OsConstants.S_ISLNK(stat.st_mode) -> "symlink"
                else -> "other"
            }).put("dev", unsigned(stat.st_dev)).put("ino", unsigned(stat.st_ino))
            .put("nlink", unsigned(stat.st_nlink)).put("uid", stat.st_uid).put("gid", stat.st_gid)
            .put("mode", stat.st_mode).put("size", stat.st_size)

        private fun location(parts: List<String>): JSONObject {
            val area = when {
                parts.firstOrNull() == ".proroot-meta" -> "hardlink-metadata"
                parts.size >= 2 && parts[0] == "root" && parts[1] == ".openclaw" -> "openclaw-state"
                parts.size >= 2 && parts[0] == "root" && parts[1] == ".npm" -> "npm-cache"
                parts.size >= 2 && parts[0] == "root" && parts[1] == ".cache" -> "home-cache"
                parts.firstOrNull() == "tmp" -> "temporary"
                parts.firstOrNull() == "usr" -> "system"
                parts.firstOrNull() == "root" || parts.firstOrNull() == "home" -> "home"
                else -> "other"
            }
            return JSONObject().put("area", area).put("depth", parts.size)
        }

        private fun finish(): JSONObject {
            if (unsupportedGroups > 0) metadataCodes += "unsupported_groups"
            val metadata = JSONObject().put("entriesVisited", metadataEntries).put("matchingGroups", matchingGroups)
                .put("unsupportedGroups", unsupportedGroups).put("groups", groups)
            val survey = JSONObject().put("entriesVisited", entries).put("regularMatches", regular).put("symlinkMatches", aliases)
            val result = JSONObject().put("v", 1).put("evidence", "post-failure-current-filesystem")
                .put("scope", "rootfs-only").put("status", "partial").put("nonAtomic", true)
                .put("nativeCorrelation", "same-pid-and-current-identity-no-event-timestamp")
                .put("globalAliasAbsenceProven", false).put("recoveryAuthorized", false)
                .put("targets", JSONArray(targets.mapIndexed { id, target -> JSONObject().put("id", id)
                    .put("pid", target.pid).put("role", target.role).put("dev", target.dev).put("ino", target.ino) }))
                .put("metadata", metadata).put("rootfsSurvey", survey)
            fun coverage() {
                metadata.put("status", if (metadataFinished && metadataCodes.isEmpty()) "complete" else if (groups.length() > 0) "partial" else "unavailable")
                    .put("codes", JSONArray(metadataCodes.toList()))
                survey.put("status", if (walkFinished && walkCodes.isEmpty()) "complete" else if (entries > 0) "partial" else "unavailable")
                    .put("codes", JSONArray(walkCodes.toList()))
            }
            coverage()
            while (result.toString().length >= MAX_OUTPUT_CHARS) {
                when {
                    aliases.length() > 0 -> { aliases.remove(aliases.length() - 1); walkCodes += "output_limit" }
                    regular.length() > 0 -> { regular.remove(regular.length() - 1); walkCodes += "output_limit" }
                    groups.length() > 0 -> { groups.remove(groups.length() - 1); metadataCodes += "output_limit" }
                    else -> break
                }
                coverage()
            }
            return result
        }
    }

    private fun sameIdentity(a: StructStat, b: StructStat): Boolean = a.st_dev == b.st_dev && a.st_ino == b.st_ino
    private fun sameEntry(a: StructStat, b: StructStat): Boolean = sameIdentity(a, b) && a.st_mode == b.st_mode &&
        a.st_uid == b.st_uid && a.st_gid == b.st_gid && a.st_nlink == b.st_nlink && a.st_size == b.st_size &&
        a.st_mtime == b.st_mtime && a.st_ctime == b.st_ctime

    private fun safeCode(error: Exception): String = when ((error as? ErrnoException)?.errno) {
        OsConstants.ENOENT -> "ENOENT"
        OsConstants.EACCES -> "EACCES"
        OsConstants.EPERM -> "EPERM"
        OsConstants.ENOTDIR -> "ENOTDIR"
        OsConstants.ELOOP -> "ELOOP"
        OsConstants.EMFILE -> "EMFILE"
        OsConstants.ENFILE -> "ENFILE"
        else -> "unavailable"
    }
}
