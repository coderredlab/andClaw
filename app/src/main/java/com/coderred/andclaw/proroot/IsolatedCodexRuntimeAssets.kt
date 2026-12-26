package com.coderred.andclaw.proroot

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.coderred.andclaw.BuildConfig
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.OpenOption
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.DigestInputStream
import java.security.MessageDigest

internal object IsolatedCodexRuntimeAssets {
    val enabled: Boolean get() = BuildConfig.ISOLATED_CODEX_RUNTIME

    private const val BASE = "andclaw-isolated-codex"
    private const val ARCHIVE = "isolated-codex-runtime.tar.gz.bin"
    private const val SIDECAR = "isolated-codex-runtime.sha256"
    private const val QEMU = "bin/qemu-system-aarch64"
    private const val MANIFEST = "manifest.json"
    private const val OWNER_R = 0x100
    private const val OWNER_RX = 0x140
    private const val OWNER_RWX = 0x1c0
    private const val MAX_MEMBERS = 128
    private const val MIB = 1024L * 1024
    private const val RECORD = TarConstants.DEFAULT_RCDSIZE
    private val required = setOf(
        QEMU, "bin/gateway-lifetime.cjs", "bin/codex-vm.mjs", "bin/tls-connect.cjs", "bin/client.sh",
        "Image", "initrd.img", "root.ext4", MANIFEST,
    )
    private val soname = Regex("""lib/lib[A-Za-z0-9][A-Za-z0-9_.+-]{0,63}\.so(?:\.[0-9]+(?:t[0-9]+)?)*""")
    private val sha256 = Regex("[0-9a-f]{64}\n")
    private val retiredGeneration = Regex("""\.{0,2}[0-9a-f]{64}(?:\.publishing)?(?:\.discarded)?""")
    private val loaderEntry = Regex("/opt/$BASE/[0-9a-f]{64}/lib\n")
    private val loaderInclude = Regex("""include\s+/etc/ld\.so\.conf\.d/\*\.conf""")
    private val privateDir = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
    private val sealedDir = PosixFilePermissions.fromString("r-x------")
    private val executable = PosixFilePermissions.asFileAttribute(sealedDir)
    private val readOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("r--------"))
    private val createNew = setOf<OpenOption>(WRITE, CREATE_NEW, NOFOLLOW_LINKS)

    /** Blocks on I/O. The returned absolute path is in the ordinary PRORoot guest, not Android. */
    fun install(context: Context, rootfsDir: File): String {
        check(enabled) { "The isolated Codex runtime is available only in devDebug." }
        val files = context.filesDir.canonicalFile
        require(rootfsDir.name == "rootfs" && rootfsDir.absoluteFile.parentFile?.canonicalFile == files) {
            "The isolated Codex runtime requires the app-owned rootfs."
        }
        val assets = context.assets
        val digest = assets.open(SIDECAR).use(::readDigest)
        return NativeLaunchAdmission.withAdmission(files) {
            // Canonicalize only the framework-owned prefix. Guest components may be symlinks.
            pinned(files.toPath().resolve("rootfs")) { root ->
                pinned(ensureDirectory(root.resolve("opt"))) { opt ->
                    pinned(ensureDirectory(opt.resolve(BASE)), OWNER_RWX) { base ->
                        pinned(ensureDirectory(files.toPath().resolve("isolated-codex-install")), OWNER_RWX) { state ->
                            publish(state, base, digest) { assets.open(ARCHIVE) }
                        }
                    }
                }
                registerLibraries(root, "/opt/$BASE/$digest/lib\n")
                discardRetired(root.resolve("opt").resolve(BASE), files.toPath().resolve("isolated-codex-install"), digest)
            }
            "/opt/$BASE/$digest"
        }
    }

    // PRORoot constructs each new process's search path from the distro configuration rather
    // than accepting LD_LIBRARY_PATH from children. Publish only our verified generation.
    private fun registerLibraries(root: Path, entry: String) = pinned(root.resolve("etc")) { etc ->
        val included = readConfig(etc.resolve("ld.so.conf"), 64 * 1024).lineSequence()
            .any { loaderInclude.matches(it.substringBefore('#').trim()) }
        ensure(included, "distro linker config does not include ld.so.conf.d")
        pinned(etc.resolve("ld.so.conf.d")) configDir@{ dir ->
            val config = dir.resolve("andclaw-isolated-codex.conf")
            if (Files.exists(config, NOFOLLOW_LINKS)) {
                checkFile(config, OWNER_R, entry.length.toLong())
                val old = readConfig(config, entry.length)
                ensure(loaderEntry.matches(old), "unrecognized distro linker entry")
                if (entry == old) return@configDir
            }
            val temp = dir.resolve(".andclaw-isolated-codex.pending")
            // Only this admitted installer writes the reserved name. Unlinking never follows it.
            Files.deleteIfExists(temp)
            try {
                FileChannel.open(temp, createNew, readOnly).use {
                    Channels.newOutputStream(it).write(entry.toByteArray(Charsets.US_ASCII))
                    it.force(true)
                }
                Files.move(temp, config, ATOMIC_MOVE, REPLACE_EXISTING)
                syncDirectory(dir)
            } finally {
                Files.deleteIfExists(temp)
            }
        }
    }

    private fun readConfig(path: Path, limit: Int): String {
        val fd = Os.open(path.toString(), OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or
            OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
        val held = try { ParcelFileDescriptor.dup(fd) } finally { Os.close(fd) }
        return ParcelFileDescriptor.AutoCloseInputStream(held).use { input ->
            val a = Os.fstat(held.fileDescriptor)
            ensure(OsConstants.S_ISREG(a.st_mode) && a.st_uid == Os.getuid() && a.st_size in 1..limit.toLong(),
                "unsafe distro linker config")
            val bytes = ByteArray(a.st_size.toInt())
            DataInputStream(input).readFully(bytes)
            ensure(input.read() == -1, "distro linker config changed")
            String(bytes, Charsets.US_ASCII)
        }
    }

    private fun ensureDirectory(path: Path): Path {
        try {
            Files.createDirectory(path, privateDir)
        } catch (_: FileAlreadyExistsException) {
            // pinned() checks the existing entry without following it.
        }
        return path
    }

    private inline fun <T> pinned(path: Path, mode: Int? = null, action: (Path) -> T): T {
        val fd = Os.open(path.toString(), OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or
            OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
        val held = try { ParcelFileDescriptor.dup(fd) } finally { Os.close(fd) }
        return held.use {
            val opened = Os.fstat(it.fileDescriptor)
            ensure(OsConstants.S_ISDIR(opened.st_mode) && opened.st_uid == Os.getuid() &&
                (mode == null || opened.st_mode and 0xfff == mode), "unsafe directory: ${path.fileName}")
            val result = action(Paths.get("/proc/self/fd/${it.fd}"))
            val named = Os.lstat(path.toString())
            ensure(named.st_dev == opened.st_dev && named.st_ino == opened.st_ino, "directory changed during install")
            result
        }
    }

    private fun publish(state: Path, base: Path, digest: String, openArchive: () -> InputStream) {
        val generation = base.resolve(digest)
        // Extraction and its receipt are outside the rootfs. Only a complete tree crosses into it.
        val incoming = base.resolve(".$digest.publishing")
        val receipt = state.resolve("$digest.verified")
        fun recordedIdentity(): String {
            checkFile(receipt, OWNER_R, 65)
            return Files.newInputStream(receipt, NOFOLLOW_LINKS).use(::readDigest)
        }
        if (!Files.notExists(generation, NOFOLLOW_LINKS)) {
            val expected = recordedIdentity()
            ensure(fingerprint(generation) == expected, "existing generation changed; refusing to replace it")
            return
        }
        fun finishPublish(identity: String) {
            // Linux needs write access to a directory to update ".." across parents. Seal the
            // root after that move, before the final same-parent atomic rename. A crash at either
            // name is recoverable only with the receipt that attested the original sealed files.
            pinned(incoming) { dir ->
                val mode = (Files.getAttribute(dir, "unix:mode") as Int) and 0xfff
                ensure(mode == OWNER_RWX || mode == OWNER_RX, "unexpected publishing permissions")
                ensure(fingerprintHeld(dir) == identity, "publishing generation changed")
                Files.setPosixFilePermissions(dir, sealedDir)
                syncDirectory(dir)
            }
            Files.move(incoming, generation, ATOMIC_MOVE)
            syncDirectory(base)
        }
        if (!Files.notExists(incoming, NOFOLLOW_LINKS)) {
            finishPublish(recordedIdentity())
            return
        }

        // Only this name can be abandoned by a dead installer. Admission serializes processes.
        val stage = state.resolve("pending")
        discardStage(stage)
        Files.createDirectory(stage, privateDir)
        try {
            Files.createDirectory(stage.resolve("bin"), privateDir)
            Files.createDirectory(stage.resolve("lib"), privateDir)
            openArchive().use { extract(it, stage, digest) }
            for (directory in listOf(stage.resolve("bin"), stage.resolve("lib"))) {
                Files.setPosixFilePermissions(directory, sealedDir)
                syncDirectory(directory)
            }
            syncDirectory(stage)
            val identity = pinned(stage, OWNER_RWX, ::fingerprintHeld)
            // A stale receipt with no generation means a previous process died before rename.
            Files.deleteIfExists(receipt)
            FileChannel.open(receipt, createNew, readOnly).use {
                Channels.newOutputStream(it).write("$identity\n".toByteArray(Charsets.US_ASCII))
                it.force(true)
            }
            syncDirectory(state)
            Files.move(stage, incoming, ATOMIC_MOVE)
            syncDirectory(base)
            finishPublish(identity)
        } catch (failure: Throwable) {
            try { discardStage(stage) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun extract(input: InputStream, stage: Path, digest: String) {
        val archiveHash = MessageDigest.getInstance("SHA-256")
        val memberHash = MessageDigest.getInstance("SHA-256")
        val hashes = HashMap<String, String>()
        val directories = HashSet<String>(2)
        val buffer = ByteArray(128 * 1024)
        val header = ByteArray(RECORD)
        val end = ByteArray(RECORD)
        var total = 0L
        // Buffer *above* the digest: the gzip reader rewinds its prefetched trailer via mark/reset.
        val compressed = BufferedInputStream(DigestInputStream(input, archiveHash), buffer.size)
        DataInputStream(GzipCompressorInputStream(compressed, true)).use { tar ->
            while (true) {
                tar.readFully(header)
                if (header.contentEquals(end)) break
                // Read individual tar headers: a general extractor silently consumes PAX/GNU
                // path/link overrides before returning an entry. This flat asset has no use for them.
                val entry = TarArchiveEntry(header)
                ensure(entry.isCheckSumOK && entry.linkName.isEmpty(), "bad or linked tar header")
                val name = entry.name
                if (entry.linkFlag == TarConstants.LF_DIR) {
                    val dir = name.removeSuffix("/")
                    ensure((dir == "bin" || dir == "lib") && entry.size == 0L && directories.add(dir),
                        "unexpected tar directory")
                    continue
                }
                ensure(entry.linkFlag == TarConstants.LF_NORMAL || entry.linkFlag == TarConstants.LF_OLDNORM,
                    "unexpected tar entry type")
                ensure(allowed(name) && name !in hashes && hashes.size < MAX_MEMBERS, "unexpected or duplicate tar member")
                val size = entry.size
                val limit = when (name) { MANIFEST -> 64L * 1024; "root.ext4" -> 4096 * MIB; else -> 256 * MIB }
                ensure(size in 1..limit && total <= 5120 * MIB - size, "invalid runtime member size")
                total += size
                FileChannel.open(stage.resolve(name), createNew, if (name == QEMU) executable else readOnly).use { file ->
                    val output = Channels.newOutputStream(file)
                    var left = size
                    while (left > 0) {
                        val count = minOf(left, buffer.size.toLong()).toInt()
                        tar.readFully(buffer, 0, count)
                        memberHash.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        left -= count
                    }
                    file.force(true)
                }
                hashes[name] = memberHash.hexDigest()
                tar.readFully(header, 0, ((RECORD - size % RECORD) % RECORD).toInt())
            }
            tar.readFully(header)
            ensure(header.contentEquals(end), "missing tar terminator")
            // Validate the gzip CRC and hash through the actual end, not just tar's first zero record.
            var remaining = 64 * 1024
            while (true) {
                val count = tar.read(buffer)
                if (count < 0) break
                remaining -= count
                ensure(remaining >= 0 && (0 until count).all { buffer[it] == 0.toByte() }, "data after tar terminator")
            }
        }
        ensure(archiveHash.hexDigest() == digest, "archive SHA-256 mismatch")
        ensure(hashes.keys.containsAll(required) && hashes.keys.any { it.startsWith("lib/") }, "missing runtime member")
        val files = JSONObject(String(Files.readAllBytes(stage.resolve(MANIFEST)), Charsets.UTF_8)).getJSONObject("files")
        hashes.remove(MANIFEST)
        ensure(files.length() == hashes.size && hashes.all { (name, actual) -> files.opt(name) == actual },
            "runtime manifest disagrees with extracted members")
    }

    private fun allowed(name: String): Boolean = name in required || name.length <= 100 && soname.matches(name)

    // The private receipt binds every verified member to its sealed inode, size, permissions and
    // kernel change time. Cache hits stat bounded names; never reopen a disk image or trust a
    // marker inside the guest. Directory ctime changes on atomic rename and is not a file identity.
    private fun fingerprint(generation: Path): String = pinned(generation, OWNER_RX, ::fingerprintHeld)

    private fun fingerprintHeld(root: Path): String {
        val facts = sortedMapOf<String, String>()
        fun member(name: String, path: Path) {
            ensure(allowed(name) && facts.size < MAX_MEMBERS, "unexpected installed member")
            val attributes = checkFile(path, if (name == QEMU) OWNER_RX else OWNER_R)
            facts[name] = "${attributes["dev"]}:${attributes["ino"]}:${attributes["size"]}:${attributes["ctime"]}"
        }
        Files.newDirectoryStream(root).use { entries ->
            for (entry in entries) {
                when (val name = entry.fileName.toString()) {
                    "bin", "lib" -> pinned(entry, OWNER_RX) { dir ->
                        Files.newDirectoryStream(dir).use { children ->
                            for (child in children) member("$name/${child.fileName}", child)
                        }
                    }
                    else -> member(name, entry)
                }
            }
        }
        ensure(facts.keys.containsAll(required) && facts.keys.any { it.startsWith("lib/") }, "incomplete installed generation")
        val hash = MessageDigest.getInstance("SHA-256")
        for ((name, fact) in facts) hash.update("$name $fact\n".toByteArray(Charsets.US_ASCII))
        return hash.hexDigest()
    }

    private fun checkFile(path: Path, permissions: Int, size: Long? = null): Map<String, Any> {
        val a = Files.readAttributes(path, "unix:mode,nlink,size,dev,ino,ctime", NOFOLLOW_LINKS)
        ensure(a["mode"] == (0x8000 or permissions) && (a["nlink"] as Number).toLong() == 1L &&
            (a["size"] as Long) > 0 && (size == null || a["size"] == size), "unsafe or incomplete file: ${path.fileName}")
        return a
    }

    private fun readDigest(input: InputStream): String {
        val bytes = ByteArray(65)
        DataInputStream(input).readFully(bytes)
        val line = String(bytes, Charsets.US_ASCII)
        ensure(input.read() == -1 && sha256.matches(line), "invalid SHA-256 record")
        return line.dropLast(1)
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun MessageDigest.hexDigest(): String = digest().toHexString()

    private fun syncDirectory(path: Path) = FileChannel.open(path).use { it.force(true) }

    /** Each generation is over 600 MB. Nothing refers to the others once the linker entry names [digest]. */
    private fun discardRetired(base: Path, state: Path, digest: String) {
        try {
            pinned(base, OWNER_RWX) { dir ->
                val retired = Files.newDirectoryStream(dir).use { entries ->
                    entries.map { it.fileName.toString() }
                        .filter { retiredGeneration.matches(it) && digest !in it }
                }
                for (name in retired) {
                    var path = dir.resolve(name)
                    if (!name.endsWith(".discarded")) {
                        // A partly deleted tree must never keep a name that publish() would verify.
                        path = dir.resolve(".$name.discarded")
                        Files.move(dir.resolve(name), path, ATOMIC_MOVE)
                    }
                    discardStage(path)
                    Files.deleteIfExists(state.resolve("${name.trim('.').substringBefore('.')}.verified"))
                }
                if (retired.isNotEmpty()) syncDirectory(dir)
            }
        } catch (error: IOException) {
            Log.w("IsolatedCodexRuntime", "Retired generations were not fully removed", error)
        }
    }

    private fun discardStage(path: Path) {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.setPosixFilePermissions(dir, privateDir.value())
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun ensure(condition: Boolean, reason: String) {
        if (!condition) throw IOException("Isolated Codex runtime: $reason")
    }
}
