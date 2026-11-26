package com.coderred.andclaw.proroot.installer

import android.content.Context
import android.content.res.AssetFileDescriptor
import com.coderred.andclaw.proroot.ArchiveUtils
import com.coderred.andclaw.proroot.NativeLaunchAdmission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import kotlin.coroutines.coroutineContext

class TarInstaller(
    private val context: Context,
    private val executableManifest: ExecutableManifest,
) : AssetInstaller<TarInstallSpec> {
    override suspend fun install(
        spec: TarInstallSpec,
        onProgress: (entries: Int) -> Unit,
    ) {
        installInternal(
            spec = spec,
            onProgress = onProgress,
            onReadProgress = { _, _ -> },
        )
    }

    suspend fun install(
        spec: TarInstallSpec,
        onProgress: (entries: Int) -> Unit,
        onReadProgress: (readBytes: Long, totalBytes: Long) -> Unit,
    ) {
        installInternal(
            spec = spec,
            onProgress = onProgress,
            onReadProgress = onReadProgress,
        )
    }

    private suspend fun installInternal(
        spec: TarInstallSpec,
        onProgress: (entries: Int) -> Unit,
        onReadProgress: (readBytes: Long, totalBytes: Long) -> Unit,
    ) = withContext<Unit>(Dispatchers.IO) {
        val operationContext = coroutineContext
        NativeLaunchAdmission.withAdmission(context.filesDir) {
            val totalBytes = readAssetLength(spec.assetName)
            onReadProgress(0, totalBytes)
            ProgressInputStream(context.assets.open(spec.assetName), totalBytes, onReadProgress).use { input ->
                ArchiveUtils.extractTarGz(
                    tarGzInput = input,
                    destDir = spec.destinationDir,
                    operationContext = operationContext,
                    stripComponents = spec.stripComponents,
                    onProgress = onProgress,
                )
                input.reportRemainingProgress()
            }
            executableManifest.apply(spec.assetName, spec.permissionRootDir)
            Unit
        }
    }

    private class ProgressInputStream(
        private val input: InputStream,
        private val totalBytes: Long,
        private val onProgress: (Long, Long) -> Unit,
    ) : InputStream() {
        private var readBytes = 0L
        private var reportedBytes = 0L

        override fun read(): Int = input.read().also { if (it >= 0) advance(1) }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            input.read(buffer, offset, length).also { if (it > 0) advance(it.toLong()) }

        override fun skip(count: Long): Long = input.skip(count).also { if (it > 0) advance(it) }

        override fun available(): Int = input.available()

        override fun close() = input.close()

        private fun advance(count: Long) {
            readBytes += count
            if (readBytes - reportedBytes >= 65536) reportRemainingProgress()
        }

        fun reportRemainingProgress() {
            if (readBytes == reportedBytes) return
            reportedBytes = readBytes
            onProgress(readBytes, totalBytes)
        }
    }

    private fun readAssetLength(assetName: String): Long {
        val descriptor: AssetFileDescriptor = runCatching { context.assets.openFd(assetName) }.getOrElse { return -1L }
        return descriptor.use {
            if (it.length >= 0) it.length else -1L
        }
    }
}
