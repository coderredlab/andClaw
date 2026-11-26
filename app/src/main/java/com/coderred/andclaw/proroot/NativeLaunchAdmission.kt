package com.coderred.andclaw.proroot

import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File

/** Synchronous only: never hold this monitor/OFD lock across coroutine suspension.
 * The owned whole-file fcntl OFD gate is separate from BSD receipt flock.
 * Controlled JNI workers inherit the SAME OFD, so Java death cannot release
 * admission while a worker is still retiring receipts or migrating metadata. */
internal object NativeLaunchAdmission {
    private val monitor = Any()
    private var heldRoot: String? = null
    private var heldParent: StructStat? = null
    private var heldPath: ByteArray? = null
    private var heldDescriptor = -1
    internal const val LOCK_FILE = "native-launch-admission.lock"

    fun start(builder: ProcessBuilder, files: File, validateRoute: (() -> Unit)? = null): Process =
        withAdmission(files) {
            validateRoute?.invoke()
            builder.start()
        }

    fun runWorker(
        files: File, launcher: String, action: Int, arguments: List<String>, diagnostic: ByteArray? = null,
    ): Int =
        withAdmission(files) {
            if (action == NativeStartupBridge.LEGACY_RECEIPT ||
                action == NativeStartupBridge.METADATA_MIGRATION ||
                action == NativeStartupBridge.GATEWAY_RECEIPT ||
                action == NativeStartupBridge.INODE_FORMAT_RECONCILE ||
                action == NativeStartupBridge.INODE_FORMAT_BATCH
            ) {
                // Probe NEW syscall support in an exec child first. SIGSYS on
                // old Android must refuse here, never kill the Java process.
                val capabilities = NativeStartupBridge.runWorker(
                    heldDescriptor, launcher, NativeStartupBridge.UID_CAPABILITIES, emptyList(),
                    diagnostic,
                )
                if (capabilities != 0) return@withAdmission 125
                diagnostic?.fill(0)
            }
            NativeStartupBridge.runWorker(heldDescriptor, launcher, action, arguments, diagnostic)
        }

    fun <T> withAdmission(files: File, action: () -> T): T = synchronized(monitor) {
        val root = files.canonicalFile
        if (heldRoot != null) {
            check(heldRoot == root.path) { "Nested native launch changed its owned root." }
            requireCurrent(root, checkNotNull(heldParent), heldDescriptor, checkNotNull(heldPath))
            return@synchronized action()
        }
        val parent = Os.lstat(root.path)
        val uid = Os.getuid()
        check(OsConstants.S_ISDIR(parent.st_mode) && parent.st_uid == uid) {
            "Native launch admission directory is not owned."
        }
        val path = File(root, LOCK_FILE).path.toByteArray(Charsets.UTF_8)
        val descriptor = NativeStartupBridge.acquire(path)
        try {
            requireCurrent(root, parent, descriptor, path)
            heldRoot = root.path
            heldParent = parent
            heldPath = path
            heldDescriptor = descriptor
            try {
                action()
            } finally {
                heldRoot = null
                heldParent = null
                heldPath = null
                heldDescriptor = -1
            }
        } finally {
            // Close only: an inherited worker OFD can outlive this Java process.
            NativeStartupBridge.close(descriptor)
        }
    }

    private fun requireCurrent(root: File, parent: StructStat, descriptor: Int, path: ByteArray) {
        val current = Os.lstat(root.path)
        check(OsConstants.S_ISDIR(current.st_mode) && current.st_uid == parent.st_uid &&
            current.st_dev == parent.st_dev && current.st_ino == parent.st_ino &&
            NativeStartupBridge.validate(descriptor, path)
        ) { "Native launch admission inode or parent identity changed." }
    }
}
