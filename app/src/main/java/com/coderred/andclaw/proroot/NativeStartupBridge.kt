package com.coderred.andclaw.proroot

import androidx.annotation.Keep

/** Real JNI on Android and in host regressions; no test/runtime success fallback. */
@Keep
internal object NativeStartupBridge {
    const val LEGACY_RECEIPT = 0
    const val METADATA_MIGRATION = 1
    const val KERNEL_RECEIPT = 2
    const val METADATA_PRESENCE = 3
    const val UID_CAPABILITIES = 4
    const val GATEWAY_RECEIPT = 5
    const val INODE_FORMAT_RECONCILE = 6
    const val INODE_FORMAT_MODE = 7
    const val INODE_FORMAT_BATCH = 8

    init {
        val explicitLibrary = System.getProperty("andclaw.gatewayLockSnapshotLibrary")
        if (explicitLibrary == null) System.loadLibrary("gateway-lock-snapshot")
        else System.load(explicitLibrary)
    }

    private external fun nativeAcquire(path: ByteArray): Int
    private external fun nativeValidate(descriptor: Int, path: ByteArray): Boolean
    private external fun nativeClose(descriptor: Int): Int
    private external fun nativeRunWorker(
        descriptor: Int, launcher: ByteArray, action: Int, arguments: Array<ByteArray>,
        diagnostic: ByteArray?,
    ): Int

    fun acquire(path: ByteArray): Int = nativeAcquire(path).also { descriptor ->
        if (descriptor < 0) throw StartupCommandTerminationException("Native OFD launch admission is unavailable (errno=${-descriptor}).")
    }

    fun validate(descriptor: Int, path: ByteArray): Boolean = nativeValidate(descriptor, path)

    fun close(descriptor: Int) {
        if (nativeClose(descriptor) != 0) throw StartupCommandTerminationException("Cannot close native launch admission descriptor.")
    }

    fun runWorker(
        descriptor: Int, launcher: String, action: Int, arguments: List<String>, diagnostic: ByteArray? = null,
    ): Int = nativeRunWorker(
        descriptor, launcher.toByteArray(Charsets.UTF_8), action,
        Array(arguments.size) { arguments[it].toByteArray(Charsets.UTF_8) },
        diagnostic,
    )
}

/** Only fixed stage names and the numeric kernel result leave the diagnostic pipe. */
internal object NativeInodeWorkerDiagnostic {
    const val BUFFER_BYTES = 256

    private val stages = setOf(
        "bridge-fork", "bridge-wait", "bridge-signal", "bridge-tasks", "bridge-pidfd",
        "bridge-resume-timer", "bridge-clock", "bridge-exec", "bridge-inherited-fd",
        "accounting-domain", "process-limit-capability", "pidfd-capability",
        "pidfd-signal-capability", "resume-timer-capability", "resume-timer-operation",
        "writer-input", "writer-limit", "stop-known-owner", "writer-negative-control",
        "writer-control-setup", "writer-occupied-control", "writer-reap",
        "writer-task-changed", "writer-deadline", "writer-positive-control",
        "writer-limit-restore", "writer-resume", "admission-recheck",
        "inode-format-presence", "inode-format-recovery", "inode-reconcile-root",
        "inode-reconcile-layout", "inode-reconcile-lock", "inode-reconcile-staging",
        "inode-reconcile-copy", "inode-reconcile-owner", "inode-reconcile-anchor",
        "inode-reconcile-lifetime-unknown", "inode-reconcile-inode",
        "inode-reconcile-witness",
        "inode-reconcile-lifetime", "inode-reconcile-exchange", "inode-reconcile-durability",
        "inode-pending-layout", "inode-pending-store", "inode-pending-workspace", "inode-pending-commit",
    )
    private val record = Regex("""andclaw-worker ([a-z-]+) ([0-9]{1,3})""")

    fun describe(status: Int, bytes: ByteArray): String {
        val text = bytes.decodeToString(endIndex = bytes.indexOf(0).let { if (it < 0) bytes.size else it })
        val result = text.substringBeforeLast('\n', "").lineSequence()
            .mapNotNull(record::matchEntire)
            .lastOrNull { it.groupValues[1] in stages }
            ?: return "status=$status"
        val stage = result.groupValues[1]
        val number = result.groupValues[2].toInt()
        val field = if (stage == "bridge-signal") "signal" else "errno"
        return if (number == 0) "status=$status, stage=$stage"
        else "status=$status, stage=$stage, $field=$number"
    }
}
