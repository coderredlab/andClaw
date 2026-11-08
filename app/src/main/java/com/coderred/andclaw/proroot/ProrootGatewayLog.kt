package com.coderred.andclaw.proroot

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileDescriptor
import java.io.IOException

/** The sole app-owned native Gateway log; never walk or prune user state. */
internal object ProrootGatewayLog {
    const val RELATIVE_PATH = "tmp/proroot-gateway.log"
    // Must match native src/bounded_log.h. Native writers enforce this while running.
    const val MAX_BYTES = 8L * 1024 * 1024
    private const val PRIVATE_MODE = 0x180 // 0600
    private const val O_PATH = 0x200000
    private val directoryFlags = O_PATH or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC

    // Framework-owned aliases (/data/user/0 -> /data/data) may be resolved;
    // native writers must still reject symlinks in every guest descendant.
    fun hostFile(rootfsDir: File): File = File(
        File(checkNotNull(rootfsDir.parentFile).canonicalFile, rootfsDir.name),
        RELATIVE_PATH,
    )

    /**
     * Called after the stopped-writer barrier and before any SQLite preflight.
     * Reclaim in place: no 11GB read/copy, unlink, replacement inode, or stale
     * open descriptor retaining the old allocation. Historical native 0644 is
     * accepted only inside the framework-owned private app tree and tightened
     * to 0600 after descriptor/owner/link/identity checks. Native O_APPEND
     * descriptors remain at EOF after truncation rather than creating a hole.
     */
    fun reclaim(rootfsDir: File): Long {
        val uid = Os.getuid()
        val parent = rootfsDir.parentFile?.canonicalFile
            ?: throw IOException("Native Gateway log has no app-owned parent")
        var directory: ParcelFileDescriptor? = null
        var foundLog = false
        var log: FileDescriptor? = null
        try {
            requirePrivateAncestry(parent, uid)
            directory = openDirectory(parent.path, uid)
            directory = descend(directory, rootfsDir.name, uid)
            directory = descend(directory, "tmp", uid)
            val file = "/proc/self/fd/${directory.fd}/proroot-gateway.log"
            val named = try {
                Os.lstat(file)
            } catch (missing: ErrnoException) {
                if (missing.errno == OsConstants.ENOENT) return 0
                throw missing
            }
            foundLog = true
            requireOwnedLog(named, uid)
            log = Os.open(
                file,
                OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or
                    OsConstants.O_CLOEXEC,
                0,
            )
            val opened = Os.fstat(log)
            requireOwnedLog(opened, uid)
            requireSameInode(named, opened)
            requireSameInode(opened, Os.lstat(file))
            val reclaimed = if (opened.st_size > MAX_BYTES) {
                // Free data blocks before a metadata update can itself hit ENOSPC.
                Os.ftruncate(log, 0)
                requireSameInode(opened, Os.fstat(log))
                opened.st_size
            } else {
                0L
            }
            if (opened.st_mode and 0xfff != PRIVATE_MODE) Os.fchmod(log, PRIVATE_MODE)
            requireOwnedLog(Os.fstat(log), uid)
            requireSameInode(opened, Os.lstat(file))
            return reclaimed
        } catch (missing: ErrnoException) {
            // A fresh rootfs need not have tmp yet. No path is created by cleanup.
            if (missing.errno == OsConstants.ENOENT && !foundLog) return 0
            throw IOException("Native Gateway log reclaim refused (${missing.errno})", missing)
        } finally {
            log?.let { Os.close(it) }
            directory?.close()
        }
    }

    private fun requirePrivateAncestry(parent: File, uid: Int) {
        var current: File? = parent
        repeat(64) {
            val file = current ?: throw IOException("Native Gateway log is outside private app storage")
            val st = Os.lstat(file.path)
            if (!OsConstants.S_ISDIR(st.st_mode)) throw IOException("Invalid native Gateway log ancestry")
            if (st.st_uid == uid && st.st_mode and 0x3f == 0) return
            current = file.parentFile
        }
        throw IOException("Native Gateway log private ancestry is too deep")
    }

    private fun openDirectory(path: String, uid: Int): ParcelFileDescriptor {
        val descriptor = Os.open(path, directoryFlags, 0)
        try {
            val st = Os.fstat(descriptor)
            if (!OsConstants.S_ISDIR(st.st_mode) || st.st_uid != uid) {
                throw IOException("Native Gateway log directory is not app-owned")
            }
            return ParcelFileDescriptor.dup(descriptor)
        } finally {
            Os.close(descriptor)
        }
    }

    private fun descend(parent: ParcelFileDescriptor, name: String, uid: Int): ParcelFileDescriptor {
        if (name.isEmpty() || name == "." || name == ".." || '/' in name) {
            throw IOException("Invalid native Gateway log directory")
        }
        val next = openDirectory("/proc/self/fd/${parent.fd}/$name", uid)
        parent.close()
        return next
    }

    private fun requireOwnedLog(st: StructStat, uid: Int) {
        if (!OsConstants.S_ISREG(st.st_mode) || st.st_uid != uid || st.st_nlink != 1L) {
            throw IOException("Native Gateway log is not an owned single-link regular file")
        }
    }

    private fun requireSameInode(expected: StructStat, actual: StructStat) {
        if (expected.st_dev != actual.st_dev || expected.st_ino != actual.st_ino) {
            throw IOException("Native Gateway log inode changed during reclaim")
        }
    }
}
