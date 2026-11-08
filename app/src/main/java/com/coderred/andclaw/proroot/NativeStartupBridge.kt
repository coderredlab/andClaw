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
    ): Int

    fun acquire(path: ByteArray): Int = nativeAcquire(path).also { descriptor ->
        if (descriptor < 0) throw StartupCommandTerminationException("Native OFD launch admission is unavailable (errno=${-descriptor}).")
    }

    fun validate(descriptor: Int, path: ByteArray): Boolean = nativeValidate(descriptor, path)

    fun close(descriptor: Int) {
        if (nativeClose(descriptor) != 0) throw StartupCommandTerminationException("Cannot close native launch admission descriptor.")
    }

    fun runWorker(descriptor: Int, launcher: String, action: Int, arguments: List<String>): Int = nativeRunWorker(
        descriptor, launcher.toByteArray(Charsets.UTF_8), action,
        Array(arguments.size) { arguments[it].toByteArray(Charsets.UTF_8) },
    )
}
