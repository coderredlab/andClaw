package com.coderred.andclaw.proroot

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.coderred.andclaw.data.PreferencesManager
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.PriorityQueue
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONException
import org.json.JSONObject

// The inode worker returns UID_PROOF_BUSY before it can change the batch.
// Retry the complete proof outside launch admission, never the Doctor command.
internal fun runNativeHardlinkBatch(
    operation: String,
    wait: (Long) -> Unit = { Thread.sleep(it) },
    attempt: (ByteArray) -> Int,
) {
    val uidProofBusy = 75
    val diagnostic = ByteArray(NativeInodeWorkerDiagnostic.BUFFER_BYTES)
    for (index in 0..2) {
        diagnostic.fill(0)
        val status = attempt(diagnostic)
        if (status == 0) return
        val detail = NativeInodeWorkerDiagnostic.describe(status, diagnostic)
        if (status != uidProofBusy || index == 2) {
            throw StartupCommandTerminationException("Native hardlink batch $operation was refused ($detail).")
        }
        Log.i("ProrootManager", "Retrying native hardlink batch $operation writer proof ($detail).")
        wait(100L * (index + 1))
    }
}

/**
 * proroot 바이너리, rootfs, Node.js 경로를 관리하고
 * proroot 명령어를 구성하는 핵심 매니저.
 *
 * proroot 바이너리는 APK의 jniLibs/arm64-v8a/libproroot.so 로 패키징되어
 * 설치 시 nativeLibraryDir에 자동 추출된다.
 */
class ProrootManager(
    private val context: Context,
    private val runtimeProvider: (() -> ExecutionRuntime)? = null,
) {
    @Volatile
    private var activeRuntime: ExecutionRuntime = ExecutionRuntime.PROROOT

    private val startupCommandBootId by lazy { StartupCommandRecovery.readBootId() }

    private fun startupCommandReceiptDirectory(): File = StartupCommandRecovery.ownedReceiptDirectory(
        context.filesDir, android.os.Process.myUid(),
    )

    internal fun awaitPreviousStartupCommands(): Set<Int> = StartupCommandRecovery(
        startupCommandReceiptDirectory(), android.os.Process.myUid(), startupCommandBootId,
        nativeLauncher = prorootBinaryPath,
        legacyProver = ::retireLegacyStartupReceipt,
    ).awaitQuiescent()

    internal fun launchGatewayProcess(builder: ProcessBuilder): GatewayProcessOwnership =
        NativeLaunchAdmission.withAdmission(context.filesDir) {
            requireNativeHardlinkRoute(builder.command())
            GatewayProcessOwnership.launch(builder, prorootBinaryPath, context.filesDir)
        }

    internal fun startNativeProcess(builder: ProcessBuilder): Process =
        NativeLaunchAdmission.start(builder, context.filesDir) {
            requireNativeHardlinkRoute(builder.command())
        }

    private fun requireExclusiveAppUid() {
        val packages = context.packageManager.getPackagesForUid(Os.getuid())
        if (packages == null || packages.size != 1 || packages[0] != context.packageName) {
            throw StartupCommandTerminationException("Native writer proof requires an exclusive application UID.")
        }
    }

    private fun retireLegacyStartupReceipt(
        receipt: File,
        identity: android.system.StructStat,
        directory: android.system.StructStat,
    ): Boolean {
        requireExclusiveAppUid()
        val status = NativeLaunchAdmission.runWorker(
            context.filesDir, prorootBinaryPath, NativeStartupBridge.LEGACY_RECEIPT,
            listOf(
                receipt.absolutePath,
                java.lang.Long.toUnsignedString(identity.st_dev), java.lang.Long.toUnsignedString(identity.st_ino),
                java.lang.Long.toUnsignedString(directory.st_dev), java.lang.Long.toUnsignedString(directory.st_ino),
            ),
        )
        return when (status) {
            0 -> true // Matching receipt retired under real kernel UID exclusion; no exit status invented.
            75 -> false
            else -> throw StartupCommandTerminationException("Legacy startup writer proof was refused (status=$status).")
        }
    }

    internal fun migrateLegacyNativeMetadata(): Unit = NativeLaunchAdmission.withAdmission(context.filesDir) {
        val root = rootfsDir.canonicalPath
        val presence = NativeLaunchAdmission.runWorker(
            context.filesDir, prorootBinaryPath, NativeStartupBridge.METADATA_PRESENCE, listOf(root),
        )
        if (presence == 0) return@withAdmission
        if (presence != 76) throw StartupCommandTerminationException("Legacy native metadata presence was refused (status=$presence).")
        requireExclusiveAppUid()
        // runWorker probes capability syscalls in a child before opening any
        // new PIDFD or arming a timer in this Java process.
        val status = NativeLaunchAdmission.runWorker(
            context.filesDir, prorootBinaryPath, NativeStartupBridge.METADATA_MIGRATION,
            listOf(
                root, shmDir.canonicalPath, context.dataDir.canonicalPath,
                context.createDeviceProtectedStorageContext().dataDir.canonicalPath,
            ),
        )
        if (status != 0) {
            throw StartupCommandTerminationException("Legacy native metadata migration could not obtain writer exclusion (status=$status).")
        }
    }

    internal fun reconcileNativeHardlinkMetadata(runtime: ExecutionRuntime): Unit =
        NativeLaunchAdmission.withAdmission(context.filesDir) {
            val root = nativeMetadataRootPath
            val diagnostic = ByteArray(NativeInodeWorkerDiagnostic.BUFFER_BYTES)
            val mode = NativeLaunchAdmission.runWorker(
                context.filesDir, prorootBinaryPath, NativeStartupBridge.INODE_FORMAT_MODE, listOf(root),
                diagnostic,
            )
            val wantV4 = runtime == ExecutionRuntime.PROROOT
            when (mode) {
                0 -> {
                    if (!wantV4) return@withAdmission
                    // Existing apps on kernels without the proof primitives
                    // keep the legacy store. Never retry in legacy mode after
                    // conversion has started or when a V4 store already exists.
                    val capability = NativeLaunchAdmission.runWorker(
                        context.filesDir, prorootBinaryPath, NativeStartupBridge.UID_CAPABILITIES, emptyList(),
                    )
                    if (capability != 0) {
                        android.util.Log.i("ProrootManager", "Native inode format not enabled: kernel writer proof unavailable.")
                        return@withAdmission
                    }
                }
                76 -> if (wantV4) return@withAdmission
                77 -> Unit // Pending work must go through the guarded reconciliation path.
                else -> throw StartupCommandTerminationException(
                    "Native hardlink metadata mode was refused (${NativeInodeWorkerDiagnostic.describe(mode, diagnostic)}).",
                )
            }
            requireExclusiveAppUid()
            val format = if (wantV4) "v4" else "v3"
            diagnostic.fill(0)
            val status = NativeLaunchAdmission.runWorker(
                context.filesDir, prorootBinaryPath, NativeStartupBridge.INODE_FORMAT_RECONCILE,
                listOf(
                    root, shmDir.canonicalPath, context.dataDir.canonicalPath,
                    context.createDeviceProtectedStorageContext().dataDir.canonicalPath, format,
                ),
                diagnostic,
            )
            if (status != 0) {
                throw StartupCommandTerminationException(
                    "Native hardlink metadata reconciliation to $format was refused " +
                        "(${NativeInodeWorkerDiagnostic.describe(status, diagnostic)}).",
                )
            }
        }

    /** A store left pending by a killed writer refuses every guest launch, so
     * recover it before the first command. Never converts a legacy store. */
    internal fun recoverPendingNativeHardlinkMetadata() {
        if (hasNativeInodeV4()) reconcileNativeHardlinkMetadata(ExecutionRuntime.PROROOT)
    }

    internal fun nativeHardlinkCompatibleRuntime(runtime: ExecutionRuntime): ExecutionRuntime =
        if (runtime == ExecutionRuntime.PROOT && hasNativeInodeV4()) ExecutionRuntime.PROROOT else runtime

    internal fun setNativeHardlinkBatch(runtime: ExecutionRuntime, begin: Boolean) {
        val operation = if (begin) "begin" else "end"
        runNativeHardlinkBatch(operation) { diagnostic ->
            NativeLaunchAdmission.withAdmission(context.filesDir) {
                if (nativeHardlinkOption(runtime) != INODE_V4_OPTION) return@withAdmission 0
                requireExclusiveAppUid()
                NativeLaunchAdmission.runWorker(
                    context.filesDir, prorootBinaryPath, NativeStartupBridge.INODE_FORMAT_BATCH,
                    listOf(nativeMetadataRootPath, operation), diagnostic,
                )
            }
        }
    }

    internal fun recoverGatewayProcess(pid: Int): GatewayProcessOwnership? =
        GatewayProcessOwnership.recover(pid, context.filesDir)

    internal fun recoverRequiredGatewayProcess(pid: Int, receiptName: String): GatewayProcessOwnership =
        GatewayProcessOwnership.recoverRequired(pid, receiptName, context.filesDir)

    internal fun retireGatewayProcessFromPreviousBoot(receiptName: String): Boolean =
        GatewayProcessOwnership.retirePreviousBoot(receiptName, context.filesDir)

    internal fun isRequiredGatewayProcessLive(pid: Int, receiptName: String): Boolean {
        val owned = recoverRequiredGatewayProcess(pid, receiptName)
        return try {
            owned.isLiveSupervisor()
        } finally {
            owned.closeInspection()
        }
    }

    internal fun validateRequiredGatewayProcess(pid: Int, receiptName: String): Boolean =
        NativeLaunchAdmission.withAdmission(context.filesDir) {
            if (retireGatewayProcessFromPreviousBoot(receiptName)) return@withAdmission true
            val owned = runCatching { recoverRequiredGatewayProcess(pid, receiptName) }.getOrNull()
            if (owned != null) {
                try {
                    if (owned.terminationConfirmed()) {
                        check(owned.release()) { "Gateway completion proof changed before release." }
                        return@withAdmission true
                    }
                    if (owned.isLiveSupervisor()) return@withAdmission false
                } finally {
                    owned.closeInspection()
                }
            }
            retireAbandonedGatewayProcess(pid, receiptName)
        }

    internal fun retireRequiredGatewayProcess(pid: Int, receiptName: String): Boolean =
        NativeLaunchAdmission.withAdmission(context.filesDir) {
            tryRetireOwnedGateway(pid, receiptName) ||
                proveAbandonedGatewayProcess(pid, receiptName) == GatewayReceiptProof.RETIRED
        }

    private fun tryRetireOwnedGateway(pid: Int, receiptName: String): Boolean {
        if (retireGatewayProcessFromPreviousBoot(receiptName)) return true
        val owned = runCatching { recoverRequiredGatewayProcess(pid, receiptName) }.getOrNull() ?: return false
        return try {
            if (!owned.terminate()) return false
            check(owned.release()) { "Gateway completion proof changed before release." }
            true
        } finally {
            owned.closeInspection()
        }
    }

    internal fun retireAbandonedGatewayProcess(pid: Int, receiptName: String): Boolean =
        proveAbandonedGatewayProcess(pid, receiptName) == GatewayReceiptProof.RETIRED

    private fun proveAbandonedGatewayProcess(pid: Int, receiptName: String): GatewayReceiptProof =
        NativeLaunchAdmission.withAdmission(context.filesDir) {
            check(pid > 1 && StartupCommandRecovery.gatewayReceiptBootId(receiptName) == startupCommandBootId) {
                "Required Gateway receipt reference is invalid."
            }
            requireExclusiveAppUid()
            val directory = File(context.filesDir.canonicalFile, "gateway-process-receipts")
            val identity = Os.lstat(directory.path)
            check(OsConstants.S_ISDIR(identity.st_mode) && identity.st_uid == Os.getuid() &&
                identity.st_mode and 0xfff == 0x1c0)
            val status = NativeLaunchAdmission.runWorker(
                context.filesDir, prorootBinaryPath, NativeStartupBridge.GATEWAY_RECEIPT,
                listOf(
                    File(directory, receiptName).absolutePath, pid.toString(),
                    java.lang.Long.toUnsignedString(identity.st_dev),
                    java.lang.Long.toUnsignedString(identity.st_ino),
                ),
            )
            when (status) {
                0 -> GatewayReceiptProof.RETIRED // Historical exit remains unknown.
                75 -> GatewayReceiptProof.UID_CAPACITY
                76 -> GatewayReceiptProof.PROOF_DEADLINE
                77 -> GatewayReceiptProof.PROOF_CHANGED
                else -> throw StartupCommandTerminationException("Gateway writer proof was refused (status=$status).")
            }
        }

    internal fun cleanupPreviousGatewayProcesses() = NativeLaunchAdmission.withAdmission(context.filesDir) {
        GatewayProcessOwnership.cleanupPrevious(context.filesDir, ::tryRetireOwnedGateway, ::proveAbandonedGatewayProcess)
    }

    data class CommandResult(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean = false,
        val completedByOutputLine: Boolean = false,
    )

    private class AppendedOutputLineObserver(
        private val input: InputStream,
        private val expectedLine: String,
        private val onLine: ((String) -> Unit)?,
    ) : Closeable {
        private val readBuffer = ByteArray(4_096)
        private val lineBuffer = ByteArrayOutputStream(256)
        private var discardingOversizedLine = false

        fun poll(): Boolean {
            while (input.available() > 0) {
                val count = input.read(readBuffer, 0, minOf(readBuffer.size, input.available()))
                if (count <= 0) break
                for (index in 0 until count) {
                    val byte = readBuffer[index]
                    if (byte == '\n'.code.toByte()) {
                        val matches = !discardingOversizedLine && matchesExpectedLine()
                        lineBuffer.reset()
                        discardingOversizedLine = false
                        if (matches) return true
                    } else if (!discardingOversizedLine) {
                        if (lineBuffer.size() < MAX_OBSERVED_OUTPUT_LINE_BYTES) {
                            lineBuffer.write(byte.toInt())
                        } else {
                            lineBuffer.reset()
                            discardingOversizedLine = true
                        }
                    }
                }
            }
            return false
        }

        private fun matchesExpectedLine(): Boolean {
            val plain = ANSI_ESCAPE_SEQUENCE.replace(
                lineBuffer.toString(Charsets.UTF_8.name()),
                "",
            ).trim()
            onLine?.invoke(plain)
            if (plain == expectedLine) return true
            if (!plain.startsWith('└')) return false
            return plain.drop(1).trimStart() == expectedLine
        }

        override fun close() = input.close()

        companion object {
            private const val MAX_OBSERVED_OUTPUT_LINE_BYTES = 1_024
            private val ANSI_ESCAPE_SEQUENCE = Regex("\\u001B\\[[0-?]*[ -/]*[@-~]")
        }
    }

    data class OsReleaseRepairResult(
        val changed: Boolean,
        val etcOsReleaseBytesBefore: Long?,
        val usrLibOsReleaseBytesBefore: Long?,
        val lsbReleaseBytesBefore: Long?,
        val alpineReleaseBytesBefore: Long?,
        val etcOsReleaseBytesAfter: Long,
        val usrLibOsReleaseBytesAfter: Long,
        val lsbReleaseBytesAfter: Long,
        val alpineReleaseExistsAfter: Boolean,
    ) {
        fun diagnosticSummary(): String {
            fun bytes(value: Long?): String = value?.let { "${it}B" } ?: "missing"
            return "osReleaseFix=${if (changed) "changed" else "ok"} " +
                "etcBefore=${bytes(etcOsReleaseBytesBefore)} " +
                "usrBefore=${bytes(usrLibOsReleaseBytesBefore)} " +
                "lsbBefore=${bytes(lsbReleaseBytesBefore)} " +
                "alpineBefore=${bytes(alpineReleaseBytesBefore)} " +
                "etcAfter=${etcOsReleaseBytesAfter}B " +
                "usrAfter=${usrLibOsReleaseBytesAfter}B " +
                "lsbAfter=${lsbReleaseBytesAfter}B " +
                "alpineAfter=${if (alpineReleaseExistsAfter) "present" else "missing"}"
        }
    }

    companion object {
        // Ubuntu 24.04 LTS arm64 base rootfs (bundled in assets)
        const val ROOTFS_ASSET = "rootfs.tar.gz.bin"

        // Node.js 26 LTS arm64 linux (bundled in assets)
        const val NODEJS_VERSION = "v26.15.1"
        const val NODEJS_ASSET = "node-arm64.tar.gz.bin"
        const val NODEJS_DIR_NAME = "node-$NODEJS_VERSION-linux-arm64"

        // 3분할 번들 에셋
        const val SYSTEM_TOOLS_ASSET = "system-tools-arm64.tar.gz.bin"
        const val OPENCLAW_ASSET = "openclaw-arm64.tar.gz.bin"
        const val PLAYWRIGHT_ASSET = "playwright-chromium-arm64.tar.gz.bin"
        private const val PLAYWRIGHT_CHROME_MARKER = ".playwright_chrome_path"
        const val OPENCLAW_NODE_BIN = "/usr/local/bin/node"
        const val OPENCLAW_ENTRYPOINT = "/usr/local/lib/node_modules/openclaw/openclaw.mjs"
        internal const val OPENCLAW_COMPILE_CACHE_BASE = "/root/.cache/node-compile-cache"
        private val CACHE_VERSION_SEGMENT = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

        // Raw Node preflights don't pass through openclaw.mjs. Start them and Doctor in
        // the build-qualified cache the packaged launcher chooses for its Gateway workers.
        @OptIn(ExperimentalStdlibApi::class)
        internal fun openClawMaintenanceCompileCache(rootfsDir: File): String {
            val metadata = File(rootfsDir, "usr/local/lib/node_modules/openclaw/dist/build-info.json")
            if (!metadata.isFile) return OPENCLAW_COMPILE_CACHE_BASE
            val build = try {
                JSONObject(metadata.readText())
            } catch (_: IOException) {
                return OPENCLAW_COMPILE_CACHE_BASE
            } catch (_: JSONException) {
                return OPENCLAW_COMPILE_CACHE_BASE
            }
            val version = build.opt("version") as? String ?: return OPENCLAW_COMPILE_CACHE_BASE
            val id = build.opt("buildId") as? String ?: return OPENCLAW_COMPILE_CACHE_BASE
            if (!CACHE_VERSION_SEGMENT.matches(version) || id.isBlank()) return OPENCLAW_COMPILE_CACHE_BASE
            val marker = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).toHexString(0, 8)
            return "$OPENCLAW_COMPILE_CACHE_BASE/openclaw/$version/$marker"
        }
        private const val CODEX_PLUGINS_BASE = "/root/.openclaw/andclaw-bundled-plugins/npm/node_modules"
        private const val CODEX_VENDOR_SUFFIX = "@openai/codex-linux-arm64/vendor/aarch64-unknown-linux-musl"
        const val OPENCLAW_CODEX_APP_SERVER_BIN_FALLBACK = "$CODEX_PLUGINS_BASE/$CODEX_VENDOR_SUFFIX/codex/codex"
        const val OPENCLAW_CODEX_APP_SERVER_PATH_DIR_FALLBACK = "$CODEX_PLUGINS_BASE/$CODEX_VENDOR_SUFFIX/path"
        const val OPENCLAW_CODEX_APP_SERVER_WRAPPER = "/root/.openclaw/andclaw-codex-app-server.sh"
        internal val codexAppServerSandbox: String
            get() = if (IsolatedCodexRuntimeAssets.enabled) "workspace-write" else "danger-full-access"
        const val OPENCLAW_OWNERSHIP_DIAGNOSTICS_GUEST_PATH =
            "/root/.andclaw-openclaw-ownership-diagnostics.cjs"
        private const val CODEX_APP_SERVER_LISTEN_ARGS = "app-server --listen stdio://"

        /**
         * OpenClaw가 Codex 실행 파일을 검증할 때 NODE_OPTIONS의 --require를 거절하므로 Codex에는 넘기지 않는다.
         * Codex가 실행하는 셸의 Node에는 여전히 호환 패치가 필요해서 셸 환경에만 다시 넣는다.
         */
        val codexAppServerArgs: List<String>
            get() = buildList {
                if (!IsolatedCodexRuntimeAssets.enabled) {
                    add("-c")
                    add("shell_environment_policy.set.NODE_OPTIONS=--require=/root/.openclaw-patch.js")
                }
                addAll(CODEX_APP_SERVER_LISTEN_ARGS.split(" "))
            }
        const val CODEX_RUST_LOG_PATH = "/root/.openclaw/agents/main/agent/codex-home/codex-rust.log"
        const val CODEX_RUST_LOG_FILTER =
            "info,codex_api::endpoint::responses=debug,codex_api::sse::responses=debug,codex_app_server=debug"
        internal const val DOCTOR_ACCOUNT_RECOVERY_ASSET = "openclaw-doctor-account-recovery.cjs"
        internal const val DOCTOR_ACCOUNT_RECOVERY_LOADED = "[andClaw] Doctor Codex account recovery loaded."

        internal fun requiresDoctorAccountRecovery(version: String?): Boolean =
            version == "2026.11.5" || version == "2026.11.6" || version == "2026.11.9"

        const val GUEST_HOOK_LIB_PATH = "/root/.proroot/libproroot-runtime.so"

        const val GUEST_VFORK_SHIM_PATH = "/root/.proroot/libvfork_shim.so"

        const val PROROOT_LAUNCHER_LIB = "libproroot.so"
        const val PROROOT_RUNTIME_LIB = "libproroot-runtime.so"
        const val PROROOT_BRIDGE_LIB = "libproroot-bridge.so"
        const val PROROOT_LINKER_LIB = "libproroot-linker.so"
        private const val ROOTFS_DIR_NAME = "rootfs"
        private const val LEGACY_LINK_OPTION = "--link2symlink"
        private const val INODE_V4_OPTION = "--inode-v4"

        internal val BUNDLED_ROOTFS_OS_RELEASE = """
            PRETTY_NAME="Ubuntu 24.04.3 LTS"
            NAME="Ubuntu"
            VERSION_ID="24.04"
            VERSION="24.04.3 LTS (Noble Numbat)"
            VERSION_CODENAME=noble
            ID=ubuntu
            ID_LIKE=debian
            HOME_URL="https://www.ubuntu.com/"
            SUPPORT_URL="https://help.ubuntu.com/"
            BUG_REPORT_URL="https://bugs.launchpad.net/ubuntu/"
            PRIVACY_POLICY_URL="https://www.ubuntu.com/legal/terms-and-policies/privacy-policy"
            UBUNTU_CODENAME=noble
            LOGO=ubuntu-logo
        """.trimIndent() + "\n"

        internal val BUNDLED_ROOTFS_LSB_RELEASE = """
            DISTRIB_ID=Ubuntu
            DISTRIB_RELEASE=24.04
            DISTRIB_CODENAME=noble
            DISTRIB_DESCRIPTION="Ubuntu 24.04.3 LTS"
        """.trimIndent() + "\n"
    }

    // ── 경로 ──

    /** nativeLibraryDir 의 proroot direct-exec binary (APK에서 추출됨) */
    private val nativeProrootPath: String
        get() = File(context.applicationInfo.nativeLibraryDir, PROROOT_LAUNCHER_LIB).absolutePath

    /** nativeLibraryDir 의 legacy proot binary */
    private val nativeProotPath: String
        get() = File(context.applicationInfo.nativeLibraryDir, "libproot.so").absolutePath

    /** nativeLibraryDir 의 legacy libtalloc */
    private val nativeTallocPath: String
        get() = File(context.applicationInfo.nativeLibraryDir, "libtalloc.so").absolutePath

    /** nativeLibraryDir 의 legacy proot loader */
    private val nativeProotLoaderPath: String
        get() = File(context.applicationInfo.nativeLibraryDir, "libproot-loader.so").absolutePath

    /** nativeLibraryDir 의 legacy 32-bit proot loader */
    private val nativeProotLoader32Path: String
        get() = File(context.applicationInfo.nativeLibraryDir, "libproot-loader32.so").absolutePath

    /** nativeLibraryDir 의 proroot hook library */
    private val nativeHookLibPath: String
        get() = File(context.applicationInfo.nativeLibraryDir, PROROOT_RUNTIME_LIB).absolutePath


    /**
     * rootfs linker가 접근 가능한 경로에 복사된 hook library.
     * nativeLibraryDir는 SELinux로 rootfs linker가 접근 불가하므로
     * filesDir로 복사해서 LD_PRELOAD에 사용한다.
     */
    val hookLibPath: File
        get() = File(context.filesDir, "libproroot-runtime.so")

    val guestHookLibHostPath: File
        get() = File(rootfsDir, "root/.proroot/libproroot-runtime.so")


    val guestVforkShimHostPath: File
        get() = File(rootfsDir, "root/.proroot/libvfork_shim.so")

    private data class CodexPaths(val bin: String, val pathDir: String)

    private fun resolveCodexPaths(): CodexPaths {
        val base = "root/.openclaw/andclaw-bundled-plugins/npm/node_modules"
        val vendor = "@openai/codex-linux-arm64/vendor/aarch64-unknown-linux-musl"
        val candidates = listOf(
            CodexPaths("$CODEX_PLUGINS_BASE/@openclaw/codex/node_modules/$vendor/bin/codex",
                       "$CODEX_PLUGINS_BASE/@openclaw/codex/node_modules/$vendor/codex-path"),
            CodexPaths("$CODEX_PLUGINS_BASE/$vendor/bin/codex",
                       "$CODEX_PLUGINS_BASE/$vendor/codex-path"),
            CodexPaths("$CODEX_PLUGINS_BASE/@openclaw/codex/node_modules/$vendor/codex/codex",
                       "$CODEX_PLUGINS_BASE/@openclaw/codex/node_modules/$vendor/path"),
            CodexPaths(OPENCLAW_CODEX_APP_SERVER_BIN_FALLBACK,
                       OPENCLAW_CODEX_APP_SERVER_PATH_DIR_FALLBACK),
        )
        for (c in candidates) {
            val hostBin = File(rootfsDir, c.bin.removePrefix("/"))
            if (hostBin.exists()) return c
        }
        return candidates.first()
    }

    val codexAppServerBin: String get() = resolveCodexPaths().bin

    /** OpenClaw는 셸 스크립트 실행기를 검증할 수 없어서 게시된 Codex 실행 파일을 직접 지정한다. */
    private val codexAppServerCommand: String
        get() = if (IsolatedCodexRuntimeAssets.enabled) OPENCLAW_CODEX_APP_SERVER_WRAPPER else codexAppServerBin
    val codexAppServerPathDir: String get() = resolveCodexPaths().pathDir

    internal fun prepareIsolatedCodexRuntime(): String? =
        if (IsolatedCodexRuntimeAssets.enabled) IsolatedCodexRuntimeAssets.install(context, rootfsDir) else null

    /** 실행용 바이너리 디렉토리 (legacy proot용) */
    private val binDir: File
        get() = File(context.filesDir, "bin")

    /** 실행용 라이브러리 디렉토리 (legacy proot용) */
    val libLinksDir: File
        get() = File(context.filesDir, "lib")

    /** 실제 실행할 proroot 바이너리 경로 (nativeLibraryDir 에서 직접 실행) */
    val prorootBinaryPath: String
        get() = nativeProrootPath

    val prootBinaryPath: String
        get() = nativeProotPath

    val selectedRuntime: ExecutionRuntime
        get() = runtimeProvider?.invoke() ?: runCatching {
            runBlocking { ExecutionRuntime.fromStorageValue(PreferencesManager(context).executionRuntime.first()) }
        }.getOrDefault(ExecutionRuntime.PROROOT)

    val currentRuntime: ExecutionRuntime
        get() = activeRuntime

    val activeRuntimeBinaryPath: String
        get() = when (selectedRuntime) {
            ExecutionRuntime.PROOT -> prootBinaryPath
            ExecutionRuntime.PROROOT -> prorootBinaryPath
        }

    val rootfsDir: File
        get() = File(context.filesDir, ROOTFS_DIR_NAME)

    // Canonicalize only the owned parent: the worker must reject a rootfs symlink.
    private val nativeMetadataRootPath: String
        get() = File(context.filesDir.canonicalFile, ROOTFS_DIR_NAME).path

    internal fun foreignPrivateLeaseOwnerProbe(): ((Int, String) -> Boolean)? =
        OpenClawAgentLeaseRecovery.foreignPrivateOwnerProbe(context, rootfsDir)

    internal fun foreignPrivateGatewayLockOwnerProbe(): ((Int, String) -> Boolean)? =
        OpenClawPrivateStoreOwner.foreignPrivateGatewayLockOwnerProbe(context, rootfsDir)

    val cacheDir: File
        get() = context.cacheDir

    private val playwrightCacheDir: File
        get() = File(rootfsDir, "root/.cache/ms-playwright")

    private val playwrightChromeMarkerFile: File
        get() = File(rootfsDir, PLAYWRIGHT_CHROME_MARKER)

    val homeDir: File
        get() = File(rootfsDir, "root")

    // ── 상태 확인 ──

    val isProrootAvailable: Boolean
        get() {
            val requiredFiles = listOf(
                File(nativeProrootPath),
                File(nativeHookLibPath),
                File(nativeLinkerPath),
                File(nativeTrampolinePath),
            )
            return requiredFiles.all { it.exists() && it.canExecute() }
        }

    val isProotAvailable: Boolean
        get() {
            val requiredFiles = listOf(
                File(nativeProotPath),
                File(nativeTallocPath),
                File(nativeProotLoaderPath),
                File(nativeProotLoader32Path),
            )
            return requiredFiles.all { it.exists() && it.canExecute() }
        }

    fun isRuntimeAvailable(runtime: ExecutionRuntime = selectedRuntime): Boolean = when (runtime) {
        ExecutionRuntime.PROOT -> isProotAvailable
        ExecutionRuntime.PROROOT -> isProrootAvailable
    }

    val isRootfsInstalled: Boolean
        get() = File(rootfsDir, "bin/sh").exists()

    val isNodeInstalled: Boolean
        get() = File(rootfsDir, "usr/local/bin/node").exists()

    val isSystemToolsInstalled: Boolean
        get() = File(rootfsDir, "usr/bin/git").exists()

    val isOpenClawInstalled: Boolean
        get() = File(rootfsDir, "usr/local/lib/node_modules/openclaw").exists() &&
            File(rootfsDir, "usr/local/bin/openclaw").exists()

    val isChromiumInstalled: Boolean
        get() {
            val markerPath = readChromiumMarkerPath()
            if (markerPath != null) {
                val markerBinary = File(markerPath)
                if (markerBinary.exists() && markerBinary.canExecute()) {
                    return true
                }
            }

            val detectedPath = detectChromiumExecutablePath()
            if (detectedPath != null) {
                writeChromiumMarkerPath(detectedPath)
                return true
            }

            clearChromiumMarkerPath()
            return false
        }

    val isFullySetup: Boolean
        get() = isRuntimeAvailable() && isRootfsInstalled && isNodeInstalled && isOpenClawInstalled

    fun refreshChromiumExecutableMarker(): Boolean {
        val detectedPath = detectChromiumExecutablePath() ?: run {
            clearChromiumMarkerPath()
            return false
        }

        writeChromiumMarkerPath(detectedPath)
        return true
    }

    fun detectChromiumExecutableProotPath(): String? {
        val detectedPath = detectChromiumExecutablePath() ?: return null
        return "/" + File(detectedPath).toRelativeString(rootfsDir).replace('\\', '/')
    }

    /**
     * Chromium wrapper 스크립트를 생성하고 proroot 내부 경로를 반환한다.
     * OpenClaw의 browser 스키마가 .strict()라서 extraArgs를 무시하므로,
     * --no-zygote --single-process --disable-dev-shm-usage 등은
     * wrapper 스크립트로 주입해야 한다.
     */
    fun ensureChromiumWrapper(extraArgs: List<String>): String? {
        val rawPath = detectChromiumExecutablePath() ?: return null
        val rawProotPath = "/" + File(rawPath).toRelativeString(rootfsDir).replace('\\', '/')
        val wrapperName = "chromium-proroot-wrapper.sh"
        val wrapperFile = File(rawPath).parentFile?.let { File(it, wrapperName) } ?: return null
        val argsStr = extraArgs.joinToString(" ") { "\"$it\"" }
        val chromeDir = "/" + File(rawPath).parentFile!!.toRelativeString(rootfsDir).replace('\\', '/')
        val script = "#!/bin/sh\nexport LD_LIBRARY_PATH=\"$chromeDir:\${LD_LIBRARY_PATH:-}\"\nexec $rawProotPath $argsStr \"\$@\"\n"
        val existing = if (wrapperFile.exists()) wrapperFile.readText() else ""
        if (existing != script) {
            wrapperFile.writeText(script)
            wrapperFile.setExecutable(true)
        }
        return "/" + wrapperFile.toRelativeString(rootfsDir).replace('\\', '/')
    }

    private fun detectChromiumExecutablePath(): String? {
        val browserRoot = playwrightCacheDir
        val browserDirs = browserRoot.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("chromium") }
            ?.sortedWith(
                compareByDescending<File> { it.name.startsWith("chromium_headless_shell") }
                    .thenByDescending { it.name },
            )
            ?: return null

        for (browserDir in browserDirs) {
            val headlessShell = File(browserDir, "chrome-linux/headless_shell")
            if (headlessShell.exists() && headlessShell.canExecute()) {
                return headlessShell.absolutePath
            }

            val chrome = File(browserDir, "chrome-linux/chrome")
            if (chrome.exists() && chrome.canExecute()) {
                return chrome.absolutePath
            }
        }

        return null
    }

    private fun readChromiumMarkerPath(): String? {
        return runCatching {
            if (!playwrightChromeMarkerFile.exists()) return null
            playwrightChromeMarkerFile.readText().trim().takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun writeChromiumMarkerPath(path: String) {
        runCatching {
            playwrightChromeMarkerFile.writeText(path)
        }
    }

    private fun clearChromiumMarkerPath() {
        if (playwrightChromeMarkerFile.exists()) {
            playwrightChromeMarkerFile.delete()
        }
    }

    // ── hook library 준비 ──

    /**
     * libproroot-runtime.so를 nativeLibraryDir에서 filesDir로 복사한다.
     * rootfs 안쪽의 guest loader가 접근하려면 SELinux 접근 가능한 경로가 필요.
     */
    fun setupHookLibrary() {
        val src = File(nativeHookLibPath)
        val dst = hookLibPath
        Log.d("ProrootManager", "setupHookLibrary src=${src.absolutePath} srcHash=${src.sha256OrNull()}")
        // 항상 복사 — 크기가 같아도 내용이 다를 수 있음 (빌드 업데이트 시)
        if (src.exists()) {
            dst.delete()
            src.inputStream().use { input ->
                dst.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            dst.setReadable(true, false)
            dst.setExecutable(true, false)
            Log.d("ProrootManager", "setupHookLibrary dst=${dst.absolutePath} dstHash=${dst.sha256OrNull()}")

            val guestDst = guestHookLibHostPath
            guestDst.parentFile?.mkdirs()
            runCatching {
                src.inputStream().use { input ->
                    guestDst.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                guestDst.setReadable(true, false)
                guestDst.setExecutable(true, false)
                Log.d("ProrootManager", "setupHookLibrary guestDst=${guestDst.absolutePath} guestHash=${guestDst.sha256OrNull()}")
            }


            val vforkShimSrc = File(context.filesDir, "libvfork_shim.so")
            if (vforkShimSrc.exists()) {
                val vforkShimGuestDst = guestVforkShimHostPath
                vforkShimGuestDst.parentFile?.mkdirs()
                runCatching {
                    vforkShimSrc.inputStream().use { input ->
                        vforkShimGuestDst.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    vforkShimGuestDst.setReadable(true, false)
                    vforkShimGuestDst.setExecutable(true, false)
                    Log.d("ProrootManager", "setupHookLibrary vforkShim=${vforkShimGuestDst.absolutePath} hash=${vforkShimGuestDst.sha256OrNull()}")
                }
            }
        }
    }

    fun setupNativeLibLinks() {
        binDir.mkdirs()
        libLinksDir.mkdirs()

        val nativeProot = File(nativeProotPath)
        val localProot = File(binDir, "proot")
        if (nativeProot.exists() && (!localProot.exists() || localProot.length() != nativeProot.length())) {
            nativeProot.inputStream().use { input ->
                localProot.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            localProot.setExecutable(true, false)
            localProot.setReadable(true, false)
        }

        val nativeTalloc = File(nativeTallocPath)
        val localTalloc = File(libLinksDir, "libtalloc.so.2")
        val isSymlink = localTalloc.exists() && java.nio.file.Files.isSymbolicLink(localTalloc.toPath())
        val needsCopy = !localTalloc.exists() || isSymlink || localTalloc.length() != nativeTalloc.length()

        if (nativeTalloc.exists() && needsCopy) {
            localTalloc.delete()
            nativeTalloc.inputStream().use { input ->
                localTalloc.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            localTalloc.setReadable(true, false)
            localTalloc.setExecutable(true, false)
        }
    }

    fun prepareRuntime(runtime: ExecutionRuntime) {
        activeRuntime = runtime
        when (runtime) {
            ExecutionRuntime.PROOT -> setupNativeLibLinks()
            ExecutionRuntime.PROROOT -> setupHookLibrary()
        }
    }

    fun prepareSelectedRuntime() {
        prepareRuntime(selectedRuntime)
    }

    internal fun setupOwnershipDiagnostics(forceUpdate: Boolean) {
        if (Files.isSymbolicLink(rootfsDir.toPath())) {
            throw IOException("Ownership diagnostic rootfs is a symlink")
        }
        val directory = File(rootfsDir, "root").toPath()
        Files.createDirectories(directory)
        if (Files.isSymbolicLink(directory)) {
            throw IOException("Ownership diagnostic source directory is a symlink")
        }
        val destination = directory.resolve(".andclaw-openclaw-ownership-diagnostics.cjs")
        if (forceUpdate || !Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) {
            val temporary = Files.createTempFile(directory, ".andclaw-ownership-", ".tmp")
            try {
                context.assets.open("openclaw-ownership-diagnostics.cjs").use { input ->
                    Files.newOutputStream(temporary).use { output -> input.copyTo(output) }
                }
                Files.move(
                    temporary, destination,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                )
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
        // Called only after the startup stopped-writer barrier; never prune a live attempt.
        val directoryDescriptor = openOwnershipLogDirectory() ?: return
        directoryDescriptor.use {
            val logs = File("/proc/self/fd/${it.fd}").toPath()
            class RetainedLog(var path: java.nio.file.Path, var modified: Long)
            val retained = PriorityQueue<RetainedLog>(16, compareBy { it.modified })
            val ownedName = Regex("""andclaw-ownership-\d+-\d+-[01]\.jsonl""")
            Files.newDirectoryStream(logs, "andclaw-ownership-*.jsonl").use { entries ->
                for (entry in entries) {
                    if (!ownedName.matches(entry.fileName.toString())) continue
                    val attributes = Files.readAttributes(
                        entry, java.nio.file.attribute.BasicFileAttributes::class.java,
                        LinkOption.NOFOLLOW_LINKS,
                    )
                    if (!attributes.isRegularFile ||
                        (Files.getAttribute(entry, "unix:nlink", LinkOption.NOFOLLOW_LINKS) as Number).toLong() != 1L) continue
                    val modified = attributes.lastModifiedTime().toMillis()
                    if (retained.size < 16) {
                        retained.add(RetainedLog(entry, modified))
                    } else if (modified > retained.element().modified) {
                        val oldest = retained.remove()
                        Files.delete(oldest.path)
                        oldest.path = entry
                        oldest.modified = modified
                        retained.add(oldest)
                    } else {
                        Files.delete(entry)
                    }
                }
            }
        }
    }

    private fun openOwnershipLogDirectory(): ParcelFileDescriptor? {
        // Canonicalize only the framework-owned parent (/data/user/0 may alias
        // /data/data). Guest descendants remain nofollow and descriptor-pinned.
        val parent = rootfsDir.parentFile?.canonicalFile ?: return null
        val rootComponents = File(parent, rootfsDir.name).absolutePath.split('/').filter { it.isNotEmpty() }
        val components = rootComponents + listOf("root", ".openclaw", "logs", "andclaw-ownership")
        if (components.size > 64 || components.any { it == "." || it == ".." }) return null
        // Linux O_PATH opens search-only directories; Android exposes no public constant.
        val flags = 0x200000 or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC
        fun openDirectory(path: String): ParcelFileDescriptor? {
            val descriptor = Os.open(path, flags, 0)
            try {
                if (!OsConstants.S_ISDIR(Os.fstat(descriptor).st_mode)) return null
                return ParcelFileDescriptor.dup(descriptor)
            } finally {
                Os.close(descriptor)
            }
        }
        var directory: ParcelFileDescriptor? = null
        try {
            val namedRoot = Os.lstat(rootfsDir.absolutePath)
            if (!OsConstants.S_ISDIR(namedRoot.st_mode)) return null
            directory = openDirectory("/") ?: return null
            for (index in components.indices) {
                val next = openDirectory("/proc/self/fd/${checkNotNull(directory).fd}/${components[index]}")
                    ?: return null
                directory.close()
                directory = next
                if (index == rootComponents.lastIndex) {
                    val openedRoot = Os.fstat(next.fileDescriptor)
                    if (openedRoot.st_dev != namedRoot.st_dev || openedRoot.st_ino != namedRoot.st_ino) return null
                }
            }
            return directory.also { directory = null }
        } catch (error: ErrnoException) {
            if (error.errno == OsConstants.ENOENT || error.errno == OsConstants.ENOTDIR ||
                error.errno == OsConstants.ELOOP) return null
            throw IOException("Ownership diagnostic log directory unavailable", error)
        } finally {
            directory?.close()
        }
    }


    fun prepareRootfsTemporaryDirectories() {
        prepareSharedTemporaryDirectory(File(rootfsDir, "tmp"))
        prepareSharedTemporaryDirectory(File(rootfsDir, "var/tmp"))
    }

    private fun prepareSharedTemporaryDirectory(directory: File) {
        val path = directory.toPath()
        Files.createDirectories(path)
        // 01777: shared write requires sticky protection for fs-safe admission.
        Files.setAttribute(path, "unix:mode", 0x3FF, LinkOption.NOFOLLOW_LINKS)
    }

    fun repairRootfsOsReleaseFiles(): OsReleaseRepairResult {
        val etcDir = File(rootfsDir, "etc").apply { mkdirs() }
        val usrLibDir = File(rootfsDir, "usr/lib").apply { mkdirs() }
        val etcOsRelease = File(etcDir, "os-release")
        val usrLibOsRelease = File(usrLibDir, "os-release")
        val lsbRelease = File(etcDir, "lsb-release")
        val alpineRelease = File(etcDir, "alpine-release")

        val etcBefore = etcOsRelease.readTextOrNull()
        val usrBefore = usrLibOsRelease.readTextOrNull()
        val lsbBefore = lsbRelease.readTextOrNull()
        val alpineBytesBefore = alpineRelease.sizeOrNull()
        val alpineExistedBefore = alpineRelease.exists() || Files.isSymbolicLink(alpineRelease.toPath())
        val changed = etcBefore != BUNDLED_ROOTFS_OS_RELEASE ||
            usrBefore != BUNDLED_ROOTFS_OS_RELEASE ||
            lsbBefore != BUNDLED_ROOTFS_LSB_RELEASE ||
            alpineExistedBefore

        usrLibOsRelease.writePlainTextFile(BUNDLED_ROOTFS_OS_RELEASE)
        etcOsRelease.writePlainTextFile(BUNDLED_ROOTFS_OS_RELEASE)
        lsbRelease.writePlainTextFile(BUNDLED_ROOTFS_LSB_RELEASE)

        if (alpineExistedBefore && !alpineRelease.delete() && (alpineRelease.exists() || Files.isSymbolicLink(alpineRelease.toPath()))) {
            throw IOException("Cannot remove stale Alpine release file: ${alpineRelease.absolutePath}")
        }

        return OsReleaseRepairResult(
            changed = changed,
            etcOsReleaseBytesBefore = etcBefore?.toByteArray()?.size?.toLong(),
            usrLibOsReleaseBytesBefore = usrBefore?.toByteArray()?.size?.toLong(),
            lsbReleaseBytesBefore = lsbBefore?.toByteArray()?.size?.toLong(),
            alpineReleaseBytesBefore = alpineBytesBefore,
            etcOsReleaseBytesAfter = etcOsRelease.length(),
            usrLibOsReleaseBytesAfter = usrLibOsRelease.length(),
            lsbReleaseBytesAfter = lsbRelease.length(),
            alpineReleaseExistsAfter = alpineRelease.exists() || Files.isSymbolicLink(alpineRelease.toPath()),
        )
    }

    fun ldLibraryPath(): String {
        return "${libLinksDir.absolutePath}:${context.applicationInfo.nativeLibraryDir}"
    }

    private fun File.readTextOrNull(): String? {
        return runCatching {
            if (!exists() && !Files.isSymbolicLink(toPath())) return null
            readText()
        }.getOrNull()
    }

    private fun File.sizeOrNull(): Long? {
        return runCatching {
            if (!exists() && !Files.isSymbolicLink(toPath())) return null
            length()
        }.getOrNull()
    }

    private fun File.writePlainTextFile(content: String) {
        parentFile?.mkdirs()
        if ((exists() || Files.isSymbolicLink(toPath())) && !delete()) {
            throw IOException("Cannot replace file: $absolutePath")
        }
        writeText(content)
    }

    private fun File.sha256OrNull(): String? {
        if (!exists()) return null
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    /** File evidence only: these hashes do not identify the helper's mapped native code. */
    internal fun gatewayLockRuntimeFingerprint(): String {
        fun fingerprint(file: () -> File): String =
            runCatching { file().sha256OrNull() }.getOrNull() ?: "unavailable"
        return """{"v":1,"revision":"file-sha256-v1","evidence":"files-not-loaded-code","sourceSha256":"${fingerprint { File(nativeHookLibPath) }}","hostMirrorSha256":"${fingerprint { hookLibPath }}","guestMirrorSha256":"${fingerprint { guestHookLibHostPath }}"}"""
    }

    // ── 명령어 구성 ──

    /** /dev/shm 에뮬레이션 디렉토리 (Chromium shared memory 용) */
    val shmDir: File
        get() = File(context.cacheDir, "shm").apply { mkdirs() }

    private fun hasNativeInodeV4(): Boolean {
        fun entry(path: Path): BasicFileAttributes? = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            null
        } catch (failure: IOException) {
            throw StartupCommandTerminationException("Cannot inspect native hardlink metadata at $path.").apply {
                initCause(failure)
            }
        }
        fun directoryPresent(path: Path): Boolean {
            val attrs = entry(path) ?: return false
            if (!attrs.isDirectory) {
                throw StartupCommandTerminationException("Native hardlink metadata path is not a directory: $path.")
            }
            return true
        }
        val root = rootfsDir.toPath()
        if (!directoryPresent(root)) return false
        val outer = root.resolve(".proroot-meta")
        if (!directoryPresent(outer)) return false
        val active = directoryPresent(outer.resolve(".inode-v4"))
        val fence = entry(outer.resolve(".groups.lock"))
        if (if (active) fence?.isDirectory != true else fence != null && !fence.isRegularFile) {
            throw StartupCommandTerminationException("Native hardlink metadata format fence disagrees with its active directory.")
        }
        // Select the layout only. Native verifies its identity and pending state
        // under the metadata OFD lock, including a pending mark from a live writer.
        return active
    }

    private fun nativeHardlinkOption(runtime: ExecutionRuntime): String {
        if (!hasNativeInodeV4()) return LEGACY_LINK_OPTION
        if (runtime == ExecutionRuntime.PROOT) {
            throw StartupCommandTerminationException("PRoot requires a guarded export of native hardlink metadata to v3.")
        }
        return INODE_V4_OPTION
    }

    private fun requireNativeHardlinkRoute(command: List<String>) {
        val runtime = when (command.firstOrNull()) {
            prootBinaryPath -> ExecutionRuntime.PROOT
            prorootBinaryPath -> ExecutionRuntime.PROROOT
            else -> throw StartupCommandTerminationException("Guest launch has no recognized runtime.")
        }
        if (command.getOrNull(1) != "-r" || command.getOrNull(2) != rootfsDir.absolutePath ||
            command.firstOrNull { it == LEGACY_LINK_OPTION || it == INODE_V4_OPTION } != nativeHardlinkOption(runtime)
        ) {
            throw StartupCommandTerminationException("Native hardlink metadata route changed before guest launch.")
        }
    }

    fun buildProrootCommand(command: String, runtime: ExecutionRuntime = currentRuntime): List<String> =
        buildGuestCommand(runtime, 3) {
            add("/bin/sh")
            add("-c")
            add(command)
        }

    fun buildProrootArgvCommand(
        argv: List<String>,
        runtime: ExecutionRuntime = currentRuntime,
    ): List<String> {
        require(argv.isNotEmpty()) { "argv must not be empty" }
        return buildGuestCommand(runtime, argv.size) { addAll(argv) }
    }

    private inline fun buildGuestCommand(
        runtime: ExecutionRuntime,
        argumentCount: Int,
        appendCommand: MutableList<String>.() -> Unit,
    ): List<String> {
        val hardlinkOption = nativeHardlinkOption(runtime)
        val useProot = runtime == ExecutionRuntime.PROOT
        return buildList((if (useProot) 17 else 16) + argumentCount) {
            add(if (useProot) prootBinaryPath else prorootBinaryPath)
            add("-r")
            add(rootfsDir.absolutePath)
            add("-b")
            add(if (useProot) "/dev" else "/dev:/dev")
            add("-b")
            add(if (useProot) "/proc" else "/proc:/proc")
            add("-b")
            add(if (useProot) "/sys" else "/sys:/sys")
            add("-b")
            add("/dev/urandom:/dev/random")
            add("-b")
            add("${shmDir.absolutePath}:/dev/shm")
            if (useProot) add("-0")
            add("-w")
            add("/root")
            add(hardlinkOption)
            appendCommand()
        }
    }

    fun buildOpenClawNodeCommand(
        vararg args: String,
        runtime: ExecutionRuntime = currentRuntime,
    ): List<String> {
        return buildProrootArgvCommand(
            listOf(OPENCLAW_NODE_BIN, OPENCLAW_ENTRYPOINT) + args.toList(),
            runtime = runtime,
        )
    }

    internal fun buildHostShellWrappedCommand(command: List<String>): List<String> {
        fun quote(arg: String): String = "'" + arg.replace("'", "'\\''") + "'"
        return listOf(
            "/system/bin/sh",
            "-c",
            command.joinToString(" ") { quote(it) },
        )
    }

    fun buildGatewayCommand(runtime: ExecutionRuntime = currentRuntime): List<String> {
        return buildProrootCommand(
                "export UV_USE_IO_URING=0 && " +
                "export RUST_LOG='$CODEX_RUST_LOG_FILTER' && " +
                "export RUST_BACKTRACE=1 && " +
                "export PATH=$codexAppServerPathDir:/usr/local/bin:/usr/bin:/bin && " +
                "export OPENCLAW_CODEX_APP_SERVER_BIN=$codexAppServerCommand && " +
                "export OPENCLAW_CODEX_APP_SERVER_ARGS='${codexAppServerArgs.joinToString(" ")}' && " +
                "if [ -z \"\${CODEX_CA_CERTIFICATE:-}\" ] && [ -z \"\${SSL_CERT_FILE:-}\" ]; then " +
                "export CODEX_CA_CERTIFICATE=/etc/ssl/certs/ca-certificates.crt; fi && " +
                "export OPENCLAW_CODEX_APP_SERVER_MODE=yolo && " +
                "export OPENCLAW_CODEX_APP_SERVER_APPROVAL_POLICY=never && " +
                "export OPENCLAW_CODEX_APP_SERVER_SANDBOX=$codexAppServerSandbox && " +
                (if (IsolatedCodexRuntimeAssets.enabled) {
                    "export NODE_OPTIONS=\"--require /root/.openclaw-patch.js --require \${ANDCLAW_CODEX_VM_RUNTIME:?}/bin/gateway-lifetime.cjs\" && "
                } else {
                    "export NODE_OPTIONS='--require /root/.openclaw-patch.js' && "
                }) +
                "export NODE_COMPILE_CACHE=$OPENCLAW_COMPILE_CACHE_BASE && " +
                "mkdir -p /root/.openclaw/workspace && " +
                "cd /root/.openclaw/workspace && " +
                "openclaw gateway run",
            runtime = runtime,
        )
    }

    val isOpenClawConfigured: Boolean
        get() = File(rootfsDir, "root/.openclaw/openclaw.json").exists()

    /** nativeLibraryDir의 clean-room linker — guest execve용 */
    private val nativeLinkerPath: String
        get() = File(context.applicationInfo.nativeLibraryDir, PROROOT_LINKER_LIB).absolutePath

    /** nativeLibraryDir의 static trampoline — seccomp-safe child exec용 */
    private val nativeTrampolinePath: String
        get() = File(context.applicationInfo.nativeLibraryDir, PROROOT_BRIDGE_LIB).absolutePath

    // Doctor publishes hardlinks across directories and then removes staging.
    // The backing files must outlive both the staging tree and Android's cache.
    private fun prootLinkDirectory(): String {
        val root = rootfsDir.toPath()
        if (Files.isSymbolicLink(root)) throw IOException("Invalid PRoot rootfs")
        val directory = root.resolve(".proot-l2s")
        Files.createDirectories(directory)
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Invalid PRoot link directory")
        }
        Files.setAttribute(directory, "unix:mode", 0x1C0, LinkOption.NOFOLLOW_LINKS)
        return directory.toString()
    }

    fun buildEnvironment(
        extra: Map<String, String> = emptyMap(),
        runtime: ExecutionRuntime = currentRuntime,
    ): Map<String, String> {
        if (runtime == ExecutionRuntime.PROOT) {
            val nativeDir = context.applicationInfo.nativeLibraryDir
            return buildMap {
                put("HOME", homeDir.absolutePath)
                put("LD_LIBRARY_PATH", ldLibraryPath())
                put("PROOT_TMP_DIR", File(context.cacheDir, "proot_tmp").apply { mkdirs() }.absolutePath)
                put("PROOT_LOADER", nativeProotLoaderPath.ifBlank { "$nativeDir/libproot-loader.so" })
                put("PROOT_LOADER_32", nativeProotLoader32Path.ifBlank { "$nativeDir/libproot-loader32.so" })
                put("PLAYWRIGHT_BROWSERS_PATH", File(rootfsDir, "root/.cache/ms-playwright").absolutePath)
                putAll(extra)
                put("PROOT_L2S_DIR", prootLinkDirectory())
                put("PROOT_L2S_RETAINED_ROOT", rootfsDir.canonicalPath + CODEX_PLUGINS_BASE)
                put("PROOT_ANDROID_PID_SCOPE_COMPAT", "proc-singleton-v1")
            }
        }
        return buildMap {
            put("HOME", homeDir.absolutePath)
            put("PROROOT_LIB_PATH", nativeHookLibPath)
            put("PROROOT_LINKER_PATH", nativeLinkerPath)
            put("PROROOT_TRAMPOLINE_PATH", nativeTrampolinePath)
            put("PROROOT_ROOTFS", rootfsDir.absolutePath)
            put("PROROOT_GUEST_EXE", OPENCLAW_NODE_BIN)
            put("PROROOT_TMP_DIR", context.filesDir.absolutePath)
            // Android app policy does not expose reflink or copy_file_range.
            put("PROROOT_DISABLE_FILE_COPY_ACCELERATION", "1")
            // The runtime proves a kernel-wide singleton PID scope before exposing its metadata.
            put("PROROOT_ANDROID_PID_SCOPE_COMPAT", "proc-singleton-v1")
            if (guestVforkShimHostPath.exists()) {
                put("PROROOT_GUEST_LD_PRELOAD", GUEST_VFORK_SHIM_PATH)
            }
            put("PLAYWRIGHT_BROWSERS_PATH", File(rootfsDir, "root/.cache/ms-playwright").absolutePath)
            // PROROOT_TRACE set only in ProcessManager for gateway debugging
            putAll(extra)
        }
    }

    internal fun applyEnvironment(
        target: MutableMap<String, String>,
        extra: Map<String, String> = emptyMap(),
        runtime: ExecutionRuntime = currentRuntime,
    ) {
        target.clear()
        target.putAll(
            buildEnvironment(
                mapOf(
                    "HOME" to "/root",
                    "PATH" to "/usr/local/bin:/usr/bin:/bin",
                    "LANG" to "C.UTF-8",
                    "UV_USE_IO_URING" to "0",
                ) + extra,
                runtime = runtime,
            ),
        )
    }

    /**
     * proroot 안에서 명령을 실행하고 stdout 결과를 반환한다.
     */
    fun executeAndCapture(
        command: String,
        runtime: ExecutionRuntime = currentRuntime,
    ): String? {
        return try {
            val cmd = buildProrootCommand(command, runtime)
            val pb = ProcessBuilder(cmd).redirectErrorStream(false)
            applyEnvironment(pb.environment(), runtime = runtime)
            val process = startNativeProcess(pb)
            val output = process.inputStream.bufferedReader().readText().trim()
            process.waitFor()
            output.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    internal fun prepareDoctorAccountRecovery(
        installedVersion: String? = OpenClawCodexModelScope.readInstalledOpenClawVersion(rootfsDir),
    ): String? {
        if (!requiresDoctorAccountRecovery(installedVersion)) return null
        val directory = rootfsDir.resolve("root").toPath()
        check(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            "OpenClaw Doctor recovery directory is not a private directory."
        }
        val destination = directory.resolve(".andclaw-doctor-account-recovery.cjs")
        val temporary = Files.createTempFile(directory, ".andclaw-doctor-", ".tmp")
        try {
            context.assets.open(DOCTOR_ACCOUNT_RECOVERY_ASSET).use { input ->
                Files.newOutputStream(temporary).use { output -> input.copyTo(output) }
            }
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
        return "/root/${destination.fileName}"
    }

    /**
     * proroot 안에서 명령을 실행하고 종료코드/출력을 반환한다.
     * timeoutMs가 null이면 실행 기한 없이 기다린다. 취소와 완료 후 정리 기한은 유지한다.
     */
    fun executeWithResult(
        command: String,
        timeoutMs: Long? = 300_000,
        extraEnv: Map<String, String> = emptyMap(),
        wrapInHostShell: Boolean = false,
        captureViaTempFile: Boolean = false,
        runtime: ExecutionRuntime = currentRuntime,
        returnFailureDiagnostics: Boolean = false,
        startupLifetime: StartupCommandLifetime? = null,
        successfulOutputLine: String? = null,
        successfulOutputGraceMs: Long = 0,
    ): CommandResult? {
        var rawCmd: List<String>? = null
        var cmd: List<String>? = null
        var tempOutputFile: File? = null
        var capturedOutput: InputStream? = null
        var receipt: File? = null
        var ownedCommand: SupervisedCommand? = null
        return try {
            val process = NativeLaunchAdmission.withAdmission(context.filesDir) {
                val initialCommand = buildProrootCommand(command, runtime)
                rawCmd = initialCommand
                val baseCommand = if (wrapInHostShell) buildHostShellWrappedCommand(initialCommand) else initialCommand
                val launchCommand = if (startupLifetime != null) {
                    startupLifetime.ensureActive()
                    val created = File.createTempFile(
                        "${StartupKernelLease.RECEIPT_PREFIX}$startupCommandBootId-", ".receipt",
                        startupCommandReceiptDirectory(),
                    )
                    receipt = created
                    android.system.Os.chmod(created.absolutePath, 0x180)
                    listOf(
                        prorootBinaryPath, "--supervise-command",
                        android.os.Process.myPid().toString(), created.absolutePath, "--",
                    ) + baseCommand
                } else baseCommand
                cmd = launchCommand
                val capture = if (captureViaTempFile || startupLifetime != null) {
                    File.createTempFile("proroot-capture-", ".log", context.cacheDir)
                } else null
                tempOutputFile = capture
                // Pin output before launch; cache eviction may unlink its path.
                capturedOutput = capture?.inputStream()
                val pb = ProcessBuilder(launchCommand)
                    .redirectErrorStream(true)
                    .redirectInput(devNull)
                applyEnvironment(pb.environment(), extraEnv, runtime)
                if (capture != null) {
                    pb.redirectOutput(ProcessBuilder.Redirect.appendTo(capture))
                }
                android.util.Log.d("ProrootManager", "exec: cmd_size=${launchCommand.size} cmd=${launchCommand.map { "[$it]" }}")
                android.util.Log.d("ProrootManager", "exec: PROROOT_LIB_PATH=${pb.environment()["PROROOT_LIB_PATH"]}")
                if (startupLifetime == null) NativeLaunchAdmission.start(pb, context.filesDir) else {
                    startupLifetime.launch(pb, checkNotNull(receipt), context.filesDir).also { ownedCommand = it }.process
                }
            }
            runCatching { process.outputStream.close() }

            val outputObserver = successfulOutputLine?.let { expectedLine ->
                require(startupLifetime != null) {
                    "Successful output completion requires supervised startup command ownership."
                }
                require(captureViaTempFile) {
                    "Successful output completion requires temporary-file capture."
                }
                require(successfulOutputGraceMs >= 0) {
                    "Successful output completion grace must not be negative."
                }
                AppendedOutputLineObserver(checkNotNull(tempOutputFile).inputStream(), expectedLine, startupLifetime.onOutputLine)
            }
            var completionObservedAtNanos: Long? = null
            val finished = try {
                if (startupLifetime == null) {
                    if (timeoutMs == null) {
                        process.waitFor()
                        true
                    } else {
                        process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                    }
                } else {
                    val deadline = timeoutMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) }
                    var exited = false
                    while (!exited) {
                        startupLifetime.ensureActive()
                        val now = System.nanoTime()
                        if (completionObservedAtNanos == null && outputObserver?.poll() == true) {
                            completionObservedAtNanos = now
                            android.util.Log.i(
                                "ProrootManager",
                                "Observed supervised command completion output; allowing cleanup grace.",
                            )
                        }
                        var waitNanos = TimeUnit.MILLISECONDS.toNanos(100)
                        if (deadline != null) waitNanos = minOf(waitNanos, deadline - now)
                        if (completionObservedAtNanos != null) {
                            val grace = TimeUnit.MILLISECONDS.toNanos(successfulOutputGraceMs)
                            waitNanos = minOf(waitNanos, grace - (now - completionObservedAtNanos))
                        }
                        if (waitNanos <= 0) break
                        exited = process.waitFor(waitNanos, TimeUnit.NANOSECONDS)
                    }
                    exited
                }
            } finally {
                outputObserver?.close()
            }
            if (!finished) {
                if (startupLifetime != null) {
                    if (!startupLifetime.terminateCommand()) startupLifetime.failTermination()
                    startupLifetime.ensureActive()
                } else {
                    process.destroyForcibly()
                    check(process.waitFor(2_000, TimeUnit.MILLISECONDS)) {
                        "Command termination could not be confirmed."
                    }
                }
                val output = readCommandOutput(capturedOutput, process)
                if (completionObservedAtNanos != null) {
                    return CommandResult(
                        exitCode = 0,
                        output = output,
                        completedByOutputLine = true,
                    )
                }
                return CommandResult(
                    exitCode = -1,
                    output = output,
                    timedOut = true,
                )
            }
            if (startupLifetime != null) {
                if (!startupLifetime.release(checkNotNull(ownedCommand))) {
                    startupLifetime.failTermination()
                }
                startupLifetime.ensureActive()
            }

            val output = readCommandOutput(capturedOutput, process)
            android.util.Log.d("ProrootManager", "result: exit=${process.exitValue()}")
            output.lineSequence().forEach { line ->
                android.util.Log.d("ProrootManager", "  out: $line")
            }
            CommandResult(
                exitCode = process.exitValue(),
                output = output,
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            startupLifetime?.cancelCommand()
            throw cancelled
        } catch (unconfirmed: StartupCommandTerminationException) {
            throw unconfirmed
        } catch (e: Exception) {
            Log.e("ProrootManager", "executeWithResult failed: ${e.message}", e)
            if (returnFailureDiagnostics) {
                CommandResult(
                    exitCode = -98,
                    output = buildProcessFailureDiagnostics(
                        error = e,
                        command = command,
                        rawCmd = rawCmd,
                        cmd = cmd,
                        extraEnv = extraEnv,
                        runtime = runtime,
                    ),
                )
            } else {
                null
            }
        } finally {
            val owned = ownedCommand
            val terminationUnconfirmed = owned != null && startupLifetime != null &&
                !startupLifetime.release(owned) && !startupLifetime.terminateCommand()
            if (owned == null) receipt?.delete()
            try {
                capturedOutput?.close()
            } finally {
                tempOutputFile?.delete()
                if (terminationUnconfirmed) checkNotNull(startupLifetime).failTermination()
            }
        }
    }

    fun executeArgvWithResult(
        argv: List<String>,
        timeoutMs: Long = 300_000,
        extraEnv: Map<String, String> = emptyMap(),
        wrapInHostShell: Boolean = false,
        runtime: ExecutionRuntime = currentRuntime,
    ): CommandResult? {
        return try {
            val process = NativeLaunchAdmission.withAdmission(context.filesDir) {
                val rawCmd = buildProrootArgvCommand(argv, runtime)
                val cmd = if (wrapInHostShell) buildHostShellWrappedCommand(rawCmd) else rawCmd
                val pb = ProcessBuilder(cmd).redirectErrorStream(true)
                    .redirectInput(devNull)
                applyEnvironment(pb.environment(), extraEnv, runtime)
                android.util.Log.d("ProrootManager", "exec(argv): cmd_size=${cmd.size} cmd=${cmd.map { "[$it]" }}")
                android.util.Log.d("ProrootManager", "exec(argv): PROROOT_LIB_PATH=${pb.environment()["PROROOT_LIB_PATH"]}")
                NativeLaunchAdmission.start(pb, context.filesDir)
            }
            runCatching { process.outputStream.close() }

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return CommandResult(
                    exitCode = -1,
                    output = process.inputStream.bufferedReader().readText().trim(),
                    timedOut = true,
                )
            }

            val output = process.inputStream.bufferedReader().readText().trim()
            android.util.Log.d("ProrootManager", "result(argv): exit=${process.exitValue()}")
            output.lineSequence().forEach { line ->
                android.util.Log.d("ProrootManager", "  out(argv): $line")
            }
            CommandResult(
                exitCode = process.exitValue(),
                output = output,
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun buildProcessFailureDiagnostics(
        error: Exception,
        command: String,
        rawCmd: List<String>?,
        cmd: List<String>?,
        extraEnv: Map<String, String>,
        runtime: ExecutionRuntime,
    ): String {
        fun List<String>?.totalBytes(): Int = this?.sumOf { it.toByteArray(Charsets.UTF_8).size } ?: 0
        fun List<String>?.maxArgBytes(): Int = this?.maxOfOrNull { it.toByteArray(Charsets.UTF_8).size } ?: 0
        return buildString {
            append("processStartFailure")
            append(" runtime=").append(runtime.name)
            append(" errorClass=").append(error.javaClass.name)
            append(" message=").append(error.message ?: "")
            append(" commandBytes=").append(command.toByteArray(Charsets.UTF_8).size)
            append(" rawArgCount=").append(rawCmd?.size ?: 0)
            append(" rawArgBytes=").append(rawCmd.totalBytes())
            append(" rawMaxArgBytes=").append(rawCmd.maxArgBytes())
            append(" argCount=").append(cmd?.size ?: 0)
            append(" argBytes=").append(cmd.totalBytes())
            append(" maxArgBytes=").append(cmd.maxArgBytes())
            append(" extraEnvKeys=").append(extraEnv.keys.sorted().joinToString("|"))
            append(" stack=").append(error.stackTraceToString())
        }
    }

    private fun readCommandOutput(
        capturedOutput: InputStream?,
        process: Process,
    ): String = (capturedOutput ?: process.inputStream).bufferedReader().use {
        it.readText().trim()
    }

    /**
     * proroot 안에서 명령을 실행하며 출력 라인을 실시간으로 전달한다.
     */
    fun executeWithStreamingOutput(
        command: String,
        onLine: (String) -> Unit,
        runtime: ExecutionRuntime = currentRuntime,
    ): CommandResult? {
        return try {
            val cmd = buildProrootCommand(command, runtime)
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectInput(devNull)
            applyEnvironment(pb.environment(), runtime = runtime)
            val process = startNativeProcess(pb)
            runCatching { process.outputStream.close() }

            val output = StringBuilder()
            process.inputStream.bufferedReader().use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val current = line ?: continue
                    output.append(current).append('\n')
                    onLine(current)
                }
            }

            val exitCode = process.waitFor()
            CommandResult(
                exitCode = exitCode,
                output = output.toString().trim(),
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * proroot 안에서 명령을 실행하며 텍스트 조각을 실시간으로 전달한다.
     * (줄바꿈 없는 프롬프트/진행 출력 캡처용)
     */
    fun executeWithStreamingText(
        command: String,
        onChunk: (String) -> Unit,
    ): CommandResult? {
        return try {
            val cmd = buildProrootCommand(command)
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectInput(devNull)
            applyEnvironment(pb.environment())
            val process = startNativeProcess(pb)
            runCatching { process.outputStream.close() }

            val output = StringBuilder()
            process.inputStream.bufferedReader().use { reader ->
                val buf = CharArray(1024)
                var n: Int
                while (reader.read(buf).also { n = it } != -1) {
                    val chunk = String(buf, 0, n)
                    output.append(chunk)
                    onChunk(chunk)
                }
            }

            val exitCode = process.waitFor()
            CommandResult(
                exitCode = exitCode,
                output = output.toString().trim(),
            )
        } catch (_: Exception) {
            null
        }
    }

    fun getAvailableStorageMb(): Long {
        val stat = android.os.StatFs(context.filesDir.absolutePath)
        return stat.availableBytes / (1024 * 1024)
    }

    fun hasEnoughStorage(): Boolean = getAvailableStorageMb() > 1500
}
    private val devNull: File = File("/dev/null")
