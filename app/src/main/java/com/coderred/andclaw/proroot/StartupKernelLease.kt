package com.coderred.andclaw.proroot

import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileDescriptor

/** A successful probe means kernel lifetime-quiescent, never a child exit code.
 * The native helper pins/validates the claimed inode, takes BSD LOCK_EX|LOCK_NB,
 * and unlinks under that lock. Launch admission remains held throughout. */
internal object StartupKernelLease {
    const val RECEIPT_PREFIX = "proroot-command-v2-"
    const val READY = "ready-v2\n"

    fun isReceipt(file: File): Boolean = file.name.startsWith(RECEIPT_PREFIX) && file.name.endsWith(".receipt")

    fun retire(launcher: String, files: File, receipt: File, identity: StructStat, directory: StructStat): Boolean =
        NativeLaunchAdmission.withAdmission(files) {
            val status = NativeLaunchAdmission.runWorker(
                files, launcher, NativeStartupBridge.KERNEL_RECEIPT,
                listOf(
                    receipt.absolutePath,
                    java.lang.Long.toUnsignedString(identity.st_dev), java.lang.Long.toUnsignedString(identity.st_ino),
                    java.lang.Long.toUnsignedString(directory.st_dev), java.lang.Long.toUnsignedString(directory.st_ino),
                ),
            )
            when (status) {
                0 -> true
                75 -> false
                else -> throw StartupCommandTerminationException("Kernel lifetime receipt identity or protocol was refused.")
            }
        }

    class Owned internal constructor(
        private val launcher: String,
        private val files: File,
        private val receipt: File,
        private val descriptor: FileDescriptor,
        private val directoryDescriptor: FileDescriptor,
        private val identity: StructStat,
        private val directoryIdentity: StructStat,
    ) : AutoCloseable {
        private var closed = false

        internal fun requireMatches() {
            val current = Os.fstat(descriptor)
            val named = Os.lstat(receipt.path)
            val directory = Os.fstat(directoryDescriptor)
            val namedDirectory = Os.lstat(checkNotNull(receipt.parent))
            if (!(isPrivateReceipt(current, identity.st_uid) && isPrivateReceipt(named, identity.st_uid) &&
                sameIdentity(current, identity) && sameIdentity(named, identity) &&
                isPrivateDirectory(directory, identity.st_uid) && isPrivateDirectory(namedDirectory, identity.st_uid) &&
                sameIdentity(directory, directoryIdentity) && sameIdentity(namedDirectory, directoryIdentity))
            ) throw StartupCommandTerminationException("Kernel lifetime receipt or parent identity changed.")
        }

        fun retire(): Boolean = NativeLaunchAdmission.withAdmission(files) {
            check(!closed)
            requireMatches()
            Os.fchmod(descriptor, 0x100)
            requireMatches()
            val retired = StartupKernelLease.retire(launcher, files, receipt, identity, directoryIdentity)
            if (retired) close()
            retired
        }

        override fun close() {
            if (closed) return
            closed = true
            try { Os.close(descriptor) } finally { Os.close(directoryDescriptor) }
        }
    }

    /** Pin both original inodes BEFORE ProcessBuilder.start, not after a dead
     * supervisor: a replacement unlocked receipt must never prove its old tree. */
    fun open(launcher: String, files: File, receipt: File): Owned {
        val flags = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC or OsConstants.O_NONBLOCK
        val directory = Os.open(checkNotNull(receipt.parent), flags, 0)
        var descriptor: FileDescriptor? = null
        try {
            descriptor = Os.open(receipt.path, flags, 0)
            val identity = Os.fstat(descriptor)
            val directoryIdentity = Os.fstat(directory)
            if (!(isPrivateReceipt(identity, Os.getuid()) && identity.st_mode and 0xfff == 0x180 &&
                isPrivateDirectory(directoryIdentity, identity.st_uid))
            ) throw StartupCommandTerminationException("Kernel lifetime receipt is not private and owned.")
            return Owned(launcher, files, receipt, descriptor, directory, identity, directoryIdentity).also {
                it.requireMatches()
            }
        } catch (failure: Throwable) {
            try { descriptor?.let { Os.close(it) } } finally { Os.close(directory) }
            throw failure
        }
    }

    private fun sameIdentity(first: StructStat, second: StructStat): Boolean =
        first.st_dev == second.st_dev && first.st_ino == second.st_ino

    private fun isPrivateReceipt(stat: StructStat, uid: Int): Boolean =
        OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == uid && stat.st_nlink == 1L &&
            (stat.st_mode and 0xfff == 0x180 || stat.st_mode and 0xfff == 0x100)

    private fun isPrivateDirectory(stat: StructStat, uid: Int): Boolean =
        OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == uid && stat.st_mode and 0xfff == 0x1c0
}
