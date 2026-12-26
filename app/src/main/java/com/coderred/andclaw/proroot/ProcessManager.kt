package com.coderred.andclaw.proroot

import android.os.Build
import android.os.FileObserver
import android.os.SystemClock
import android.system.OsConstants
import android.util.Log
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.execSQL
import com.coderred.andclaw.BuildConfig
import com.coderred.andclaw.data.ChannelConfig
import com.coderred.andclaw.data.GATEWAY_STARTUP_PHASE_TIMEOUT_MS
import com.coderred.andclaw.data.GatewayLaunchConfigSnapshot
import com.coderred.andclaw.data.OpenAiConnectionMode
import com.coderred.andclaw.data.GatewayState
import com.coderred.andclaw.data.GatewayStatus
import com.coderred.andclaw.data.GatewaySurvivorMetadata
import com.coderred.andclaw.data.PairingRequest
import com.coderred.andclaw.data.SessionLogEntry
import com.coderred.andclaw.data.gatewayStartupDeadlineElapsedMs
import com.coderred.andclaw.data.readTextFileLinesBounded
import com.coderred.andclaw.data.projectNativeUnlinkRefusalRows
import com.coderred.andclaw.service.GatewayService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.util.concurrent.TimeUnit

internal fun githubCopilotAuthEnv(env: Map<String, String> = System.getenv()): Map<String, String> =
    buildMap {
        listOf("COPILOT_GITHUB_TOKEN", "GH_TOKEN", "GITHUB_TOKEN").forEach { key ->
            env[key]?.takeIf { it.isNotBlank() }?.let { put(key, it) }
        }
    }

// Only resolve placeholders written by the old Android channel editor. In particular,
// removing a bot in the web UI must not make it reappear via environment auto-discovery.
internal fun dashboardChannelCredentials(config: JSONObject, legacy: ChannelConfig): ChannelConfig {
    val channels = config.optJSONObject("channels")
    val telegram = channels?.optJSONObject("telegram")
    val discord = channels?.optJSONObject("discord")
    return legacy.copy(
        telegramBotToken = legacy.telegramBotToken.takeIf {
            legacy.telegramEnabled && telegram?.optString("botToken") == "\${TELEGRAM_BOT_TOKEN}"
        }.orEmpty(),
        discordBotToken = legacy.discordBotToken.takeIf {
            legacy.discordEnabled && discord?.optString("token") == "\${DISCORD_BOT_TOKEN}"
        }.orEmpty(),
    )
}

internal fun dashboardPairingChannels(config: JSONObject): Map<String, Set<String>> = buildMap {
    val channels = config.optJSONObject("channels") ?: return@buildMap
    val plugins = config.optJSONObject("plugins")
    if (plugins?.optBoolean("enabled", true) == false) return@buildMap
    val entries = plugins?.optJSONObject("entries")
    val deny = plugins?.optJSONArray("deny")
    val allow = plugins?.optJSONArray("allow")
    for (id in listOf("telegram", "discord", "whatsapp")) {
        val channel = channels.optJSONObject(id) ?: continue
        if (!channel.optBoolean("enabled", true) ||
            entries?.optJSONObject(id)?.optBoolean("enabled", true) == false ||
            (deny != null && (0 until deny.length()).any { deny.optString(it).trim() == id }) ||
            (allow != null && allow.length() > 0 && (0 until allow.length()).none { allow.optString(it).trim() == id })
        ) continue
        val accounts = channel.optJSONObject("accounts")
        val active = if (accounts == null) setOf("default") else buildSet {
            for (key in accounts.keys()) {
                if (accounts.optJSONObject(key)?.optBoolean("enabled", true) == true) {
                    add(key.trim().lowercase())
                }
            }
        }
        if (active.isNotEmpty()) put(id, active)
    }
}

internal fun providerAuthEnv(
    apiProvider: String,
    apiKey: String,
    openAiConnectionMode: OpenAiConnectionMode,
    environment: Map<String, String> = System.getenv(),
): Map<String, String> = buildMap {
    val normalizedApiKey = apiKey.trim()
    if (apiProvider == "github-copilot") {
        putAll(githubCopilotAuthEnv(environment))
    }
    if (normalizedApiKey.isBlank()) return@buildMap
    when (apiProvider) {
        "anthropic" -> put("ANTHROPIC_API_KEY", normalizedApiKey)
        "openai" -> {
            if (OpenAiCanonicalRuntimeState.launchPolicy(openAiConnectionMode).injectOpenAiApiKey) {
                put("OPENAI_API_KEY", normalizedApiKey)
            }
        }
        "openai-codex", "github-copilot" -> Unit
        "zai" -> {
            put("ZAI_API_KEY", normalizedApiKey)
            put("Z_AI_API_KEY", normalizedApiKey)
        }
        "kimi-coding" -> {
            put("KIMI_API_KEY", normalizedApiKey)
            put("KIMICODE_API_KEY", normalizedApiKey)
        }
        "minimax" -> put("MINIMAX_API_KEY", normalizedApiKey)
        "openai-compatible" -> put("OPENAI_COMPAT_API_KEY", normalizedApiKey)
        "ollama", "ollama-cloud" -> put("OLLAMA_API_KEY", normalizedApiKey)
        "openrouter" -> put("OPENROUTER_API_KEY", normalizedApiKey)
        "google" -> {
            put("GEMINI_API_KEY", normalizedApiKey)
            put("GOOGLE_API_KEY", normalizedApiKey)
        }
        else -> put("OPENAI_API_KEY", normalizedApiKey)
    }
}

internal fun resolveOpenAiDefaultModel(
    mode: OpenAiConnectionMode,
    availableModels: List<OpenClawModelCatalogReader.ModelEntry>,
): OpenClawModelCatalogReader.ModelEntry? {
    val existingModels = availableModels.filter { it.id.isNotBlank() }
    return when (mode) {
        OpenAiConnectionMode.PLATFORM_API_KEY ->
            existingModels.firstOrNull { it.isDefault }
        OpenAiConnectionMode.CODEX_SUBSCRIPTION ->
            existingModels.firstOrNull { it.isDefault }
                ?: existingModels.firstOrNull {
                    OpenClawCodexModelScope.normalizedBareModelId(it.id) == "gpt-5.6-sol"
                }
                ?: existingModels.firstOrNull {
                    OpenClawCodexModelScope.normalizedBareModelId(it.id) == "gpt-5.5"
                }
    }
}

internal fun applyGatewayProcessEnvironment(
    processEnvironment: MutableMap<String, String>,
    launchEnvironment: Map<String, String>,
    apiProvider: String,
    openAiConnectionMode: OpenAiConnectionMode,
) {
    processEnvironment.remove("OPENAI_API_KEY")
    processEnvironment.putAll(launchEnvironment)
    if (
        apiProvider != "openai" ||
        openAiConnectionMode != OpenAiConnectionMode.PLATFORM_API_KEY
    ) {
        processEnvironment.remove("OPENAI_API_KEY")
    }
}

internal fun terminateProcessGracefully(
    process: Process,
    gracefulTimeoutMs: Long,
    forceTimeoutMs: Long,
): Boolean {
    if (!process.isAlive) return true
    process.destroy()
    if (process.waitFor(gracefulTimeoutMs, TimeUnit.MILLISECONDS)) return true
    process.destroyForcibly()
    return process.waitFor(forceTimeoutMs, TimeUnit.MILLISECONDS)
}

private val PROC_STAT_FIELD_SEPARATOR = Regex("\\s+")

internal fun matchesGatewayStatIdentity(
    device: String,
    inode: String,
    stat: android.system.StructStat,
): Boolean = device == java.lang.Long.toUnsignedString(stat.st_dev) &&
    inode == java.lang.Long.toUnsignedString(stat.st_ino)

/** The native subreaper, not the intermediate runtime launcher, owns the Gateway. */
internal class GatewayProcessOwnership private constructor(
    val receipt: File,
    private val request: File,
    private val receiptFd: java.io.FileDescriptor,
    private val requestFd: java.io.FileDescriptor,
    private val receiptIdentity: android.system.StructStat,
    private val requestIdentity: android.system.StructStat,
    private val directoryIdentity: android.system.StructStat,
    private val bootId: String,
    private val recoveredPid: Int? = null,
    private var startTicks: String? = null,
) {
    var process: Process? = null
        private set
    private var launchedPid: Int? = null
    val pid: Int get() = recoveredPid ?: launchedPid
        ?: actualProcessId(checkNotNull(process)).also { launchedPid = it }
    private val buffer = ByteArray(513)
    private var treeReaped = false
    private var requestUnlinked = false
    private var receiptUnlinked = false
    private var released = false

    private fun matches(file: File, identity: android.system.StructStat): Boolean =
        matchesPinned(file, identity, directoryIdentity)

    private fun record(): String? {
        if (!matches(receipt, receiptIdentity) || !matches(request, requestIdentity)) return null
        android.system.Os.lseek(receiptFd, 0, android.system.OsConstants.SEEK_SET)
        val count = android.system.Os.read(receiptFd, buffer, 0, buffer.size)
        if (count <= 0 || count == buffer.size) return null
        val text = String(buffer, 0, count, Charsets.US_ASCII)
        val header = text.substringBefore('\n').split(':')
        if (header.size != 8 || header[0] != "gateway-v1" || header[1] != bootId ||
            header[2] != pid.toString() || header[3].startsWith("0") || header[3].startsWith("+") ||
            header[3].toLongOrNull()?.let { it > 0 } != true ||
            !matchesGatewayStatIdentity(header[4], header[5], receiptIdentity) ||
            !matchesGatewayStatIdentity(header[6], header[7], requestIdentity)
        ) return null
        val knownStart = startTicks
        if (knownStart != null && header[3] != knownStart) return null
        if (knownStart == null) {
            if (process == null) return null
            startTicks = header[3]
        }
        val body = text.substringAfter('\n', "")
        if (body != "ready-v1\n" && body != "reaped-v1:125\n" &&
            !(body.startsWith("ready-v1\nreaped-v1:") && StartupCommandRecovery.parseCompletion(body) != null)
        ) return null
        return body
    }

    @Synchronized
    fun terminationConfirmed(): Boolean = runCatching {
        if (treeReaped) return true
        val exit = StartupCommandRecovery.parseCompletion(record() ?: return false) ?: return false
        val child = process
        val confirmed = if (child != null) {
            child.waitFor(0, TimeUnit.MILLISECONDS) && child.exitValue() == exit
        } else {
            val stat = readProcessStat(pid)
            stat == null || stat.first != startTicks || stat.second == 'Z'
        }
        if (confirmed) treeReaped = true
        confirmed
    }.getOrDefault(false)

    @Synchronized
    fun terminate(timeoutMs: Long = GATEWAY_GRACEFUL_STOP_TIMEOUT_MS + GATEWAY_FORCE_STOP_TIMEOUT_MS): Boolean =
        runCatching {
            if (terminationConfirmed()) return true
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (record()?.startsWith("ready-v1\n") != true) {
                if (System.nanoTime() >= deadline || process?.isAlive == false) return false
                if (process == null && recordedSupervisorGone()) return terminationConfirmed()
                Thread.sleep(25)
            }
            if (process == null && recordedSupervisorGone()) return terminationConfirmed()
            // Both sides pin this inode and the native header binds its identity.
            // Never signal a recycled PID or guess a process group/UID tree.
            android.system.Os.lseek(requestFd, 0, android.system.OsConstants.SEEK_SET)
            buffer[0] = 1
            android.system.Os.write(requestFd, buffer, 0, 1)
            while (!terminationConfirmed()) {
                if (System.nanoTime() >= deadline) return false
                if (process == null && recordedSupervisorGone()) return terminationConfirmed()
                Thread.sleep(25)
            }
            true
        }.getOrDefault(false)

    // Inaccessible proc is not proof of absence, and cannot invalidate a pinned STOP capability.
    private fun recordedSupervisorGone(): Boolean = runCatching {
        readProcessStat(pid)?.let { it.first == startTicks && it.second != 'Z' } != true
    }.getOrDefault(false)

    /** A pinned STOP capability is not permission to attach to an answering endpoint. */
    @Synchronized
    fun isLiveSupervisor(): Boolean = runCatching {
        if (terminationConfirmed() || record() != "ready-v1\n") return false
        if (process?.isAlive == true) return true
        val proc = File("/proc/$pid")
        if (android.system.Os.stat(proc.path).st_uid != android.os.Process.myUid()) return false
        val argv = StartupCommandRecovery.readCommandLine(proc) ?: return false
        argv.size >= 7 && StartupCommandRecovery.isSupervisorCommand(argv) &&
            argv[1] == "--supervise-gateway" && argv[2].toIntOrNull()?.let { it > 1 } == true &&
            argv[3] == receipt.path && argv[4] == request.path && argv[5] == "--" &&
            readProcessStat(pid)?.let { it.first == startTicks && it.second != 'Z' } == true
    }.getOrDefault(false)

    @Synchronized
    fun release(): Boolean = runCatching {
        if (released) return true
        if (!terminationConfirmed()) return false
        // Keep the completion inode until the request unlink succeeds. If the
        // second unlink fails, retain both pinned descriptors and the already
        // established ECHILD/exit fact so a later STOP can finish cleanup.
        if (!requestUnlinked) {
            if (!matches(request, requestIdentity)) return false
            android.system.Os.remove(request.path)
            requestUnlinked = true
        }
        if (!receiptUnlinked) {
            if (!matches(receipt, receiptIdentity)) return false
            android.system.Os.remove(receipt.path)
            receiptUnlinked = true
        }
        close()
        released = true
        true
    }.getOrDefault(false)

    internal fun closeInspection() = close()

    private fun close() = closeDescriptors(receiptFd, requestFd)

    companion object {
        private fun closeDescriptors(first: java.io.FileDescriptor?, second: java.io.FileDescriptor?) {
            var failure: Exception? = null
            try {
                if (first != null && first.valid()) android.system.Os.close(first)
            } catch (error: Exception) {
                failure = error
            }
            try {
                if (second != null && second.valid()) android.system.Os.close(second)
            } catch (error: Exception) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
            failure?.let { throw it }
        }

        private fun matchesPinned(
            file: File, identity: android.system.StructStat, directoryIdentity: android.system.StructStat,
        ): Boolean {
            val parent = android.system.Os.lstat(checkNotNull(file.parent))
            val current = android.system.Os.lstat(file.path)
            return privateDirectory(parent) && parent.st_dev == directoryIdentity.st_dev &&
                parent.st_ino == directoryIdentity.st_ino && privateFile(current) &&
                current.st_dev == identity.st_dev && current.st_ino == identity.st_ino
        }

        private fun actualProcessId(process: Process): Int = runCatching {
            (Process::class.java.getMethod("pid").invoke(process) as Long).toInt()
        }.getOrElse {
            // Retain the existing Android ProcessImpl fallback on older APIs.
            process.javaClass.getDeclaredField("pid").run {
                isAccessible = true
                getInt(process)
            }
        }

        private fun privateFile(stat: android.system.StructStat): Boolean =
            android.system.OsConstants.S_ISREG(stat.st_mode) &&
                stat.st_uid == android.os.Process.myUid() && stat.st_nlink == 1L &&
                stat.st_mode and 0xfff == 0x180

        private fun privateDirectory(stat: android.system.StructStat): Boolean =
            android.system.OsConstants.S_ISDIR(stat.st_mode) &&
                stat.st_uid == android.os.Process.myUid() && stat.st_nlink > 0L &&
                stat.st_mode and 0xfff == 0x1c0

        private fun directory(files: File): File {
            val root = android.system.Os.lstat(files.path)
            check(android.system.OsConstants.S_ISDIR(root.st_mode) && root.st_uid == android.os.Process.myUid())
            val directory = File(files.canonicalFile, "gateway-process-receipts")
            try {
                android.system.Os.mkdir(directory.path, 0x1c0)
            } catch (error: android.system.ErrnoException) {
                if (error.errno != android.system.OsConstants.EEXIST) throw error
            }
            check(privateDirectory(android.system.Os.lstat(directory.path)))
            return directory
        }

        private fun readProcessStat(pid: Int): Pair<String, Char>? {
            val text = try {
                File("/proc/$pid/stat").readText()
            } catch (error: java.io.FileNotFoundException) {
                // Inaccessible is not absent; only ENOENT proves disappearance.
                try {
                    android.system.Os.lstat("/proc/$pid")
                } catch (missing: android.system.ErrnoException) {
                    if (missing.errno == android.system.OsConstants.ENOENT) return null
                    throw missing
                }
                throw error
            }
            val fields = text.substringAfterLast(')').trim().split(PROC_STAT_FIELD_SEPARATOR)
            return fields[19] to fields[0].single()
        }

        private fun open(
            receipt: File, request: File, bootId: String, recoveredPid: Int? = null, start: String? = null,
            recoverFromReceipt: Boolean = false,
        ): GatewayProcessOwnership {
            val directory = android.system.Os.lstat(checkNotNull(receipt.parent))
            check(privateDirectory(directory))
            val flags = android.system.OsConstants.O_NOFOLLOW or android.system.OsConstants.O_CLOEXEC or
                android.system.OsConstants.O_NONBLOCK
            val receiptFd = android.system.Os.open(receipt.path, flags or android.system.OsConstants.O_RDONLY, 0)
            try {
                val requestFd = android.system.Os.open(request.path, flags or android.system.OsConstants.O_RDWR, 0)
                try {
                    val receiptStat = android.system.Os.fstat(receiptFd)
                    val requestStat = android.system.Os.fstat(requestFd)
                    check(privateFile(receiptStat) && privateFile(requestStat))
                    var ownerPid = recoveredPid
                    var ownerStart = start
                    if (recoverFromReceipt) {
                        val buffer = ByteArray(513)
                        val count = android.system.Os.read(receiptFd, buffer, 0, buffer.size)
                        check(count in 1 until buffer.size)
                        val header = String(buffer, 0, count, Charsets.US_ASCII).substringBefore('\n').split(':')
                        check(header.size == 8 && header[0] == "gateway-v1" && header[1] == bootId)
                        ownerPid = checkNotNull(header[2].toIntOrNull()?.takeIf { it > 1 })
                        ownerStart = header[3].takeIf { it.toLongOrNull()?.let { ticks -> ticks > 0 } == true }
                        checkNotNull(ownerStart)
                    }
                    return GatewayProcessOwnership(
                        receipt, request, receiptFd, requestFd, receiptStat, requestStat, directory,
                        bootId, ownerPid, ownerStart,
                    ).also {
                        check(it.matches(receipt, receiptStat) && it.matches(request, requestStat))
                    }
                } catch (failure: Throwable) {
                    android.system.Os.close(requestFd)
                    throw failure
                }
            } catch (failure: Throwable) {
                android.system.Os.close(receiptFd)
                throw failure
            }
        }

        fun launch(builder: ProcessBuilder, launcher: String, files: File): GatewayProcessOwnership {
            val bootId = StartupCommandRecovery.readBootId()
            val receipt = File.createTempFile("gateway-$bootId-", ".receipt", directory(files))
            val request = File("${receipt.path}.stop")
            var owned: GatewayProcessOwnership? = null
            try {
                android.system.Os.chmod(receipt.path, 0x180)
                val fd = android.system.Os.open(
                    request.path, android.system.OsConstants.O_CREAT or android.system.OsConstants.O_EXCL or
                        android.system.OsConstants.O_WRONLY or android.system.OsConstants.O_CLOEXEC, 0x180,
                )
                android.system.Os.close(fd)
                owned = open(receipt, request, bootId)
                builder.command(
                    listOf(launcher, "--supervise-gateway", android.os.Process.myPid().toString(),
                        receipt.path, request.path, "--") + builder.command(),
                )
                owned.process = NativeLaunchAdmission.start(builder, files)
                return owned
            } catch (failure: Throwable) {
                // No operation that can throw follows start(): once launched,
                // ownership and its proof are always registered together.
                owned?.close()
                receipt.delete()
                request.delete()
                throw failure
            }
        }

        fun retirePreviousBoot(receiptName: String, files: File): Boolean {
            val previousBoot = checkNotNull(StartupCommandRecovery.gatewayReceiptBootId(receiptName)) {
                "Required Gateway receipt reference is invalid."
            }
            if (previousBoot == StartupCommandRecovery.readBootId()) return false
            // As in startup-command recovery, a proven kernel boot change
            // proves the old tree cannot exist, regardless of receipt phase.
            // Never inspect or signal the now potentially recycled owner PID.
            val directory = directory(files)
            val directoryIdentity = android.system.Os.lstat(directory.path)
            val receipt = File(directory, receiptName)
            val request = File("${receipt.path}.stop")
            fun openPrevious(file: File): java.io.FileDescriptor? = try {
                android.system.Os.open(
                    file.path, android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NOFOLLOW or
                        android.system.OsConstants.O_CLOEXEC or android.system.OsConstants.O_NONBLOCK, 0,
                )
            } catch (missing: android.system.ErrnoException) {
                if (missing.errno == android.system.OsConstants.ENOENT) null else throw missing
            }
            val receiptFd = openPrevious(receipt)
            val requestFd = try {
                openPrevious(request)
            } catch (failure: Throwable) {
                closeDescriptors(receiptFd, null)
                throw failure
            }
            try {
                val receiptIdentity = receiptFd?.let { android.system.Os.fstat(it) }
                val requestIdentity = requestFd?.let { android.system.Os.fstat(it) }
                if (receiptIdentity != null) check(matchesPinned(receipt, receiptIdentity, directoryIdentity))
                if (requestIdentity != null) check(matchesPinned(request, requestIdentity, directoryIdentity))
                if (receiptFd == null) {
                    check(requestFd == null) { "Previous-boot request has no matching receipt identity." }
                } else {
                    val buffer = ByteArray(513)
                    val count = android.system.Os.read(receiptFd, buffer, 0, buffer.size)
                    check(count in 0 until buffer.size)
                    if (count > 0) {
                        val text = String(buffer, 0, count, Charsets.US_ASCII)
                        val prefix = "gateway-v1:$previousBoot:"
                        if ('\n' !in text) {
                            check(prefix.startsWith(text) ||
                                (text.startsWith(prefix) && text.removePrefix(prefix).all { it in '0'..'9' || it == ':' })
                            ) { "Previous-boot receipt contains unrelated data." }
                        } else {
                            val header = text.substringBefore('\n').split(':')
                            // Android filesystem device numbers can change on reboot.
                            // Keep historical inode checks; matchesPinned binds unlink
                            // to the current boot's device/inode and private directory.
                            check(header.size == 8 && header[0] == "gateway-v1" && header[1] == previousBoot &&
                                header[2].toIntOrNull()?.let { it > 1 } == true &&
                                header[3].toLongOrNull()?.let { it > 0 } == true &&
                                header[4].toULongOrNull() != null &&
                                header[5] == java.lang.Long.toUnsignedString(checkNotNull(receiptIdentity).st_ino) &&
                                (requestIdentity == null || (header[6].toULongOrNull() != null &&
                                    header[7] == java.lang.Long.toUnsignedString(requestIdentity.st_ino)))
                            ) { "Previous-boot receipt boot/inode identity changed." }
                        }
                    }
                }
                if (requestIdentity != null) {
                    check(matchesPinned(request, requestIdentity, directoryIdentity))
                    android.system.Os.remove(request.path)
                }
                if (receiptIdentity != null) {
                    check(matchesPinned(receipt, receiptIdentity, directoryIdentity))
                    android.system.Os.remove(receipt.path)
                }
                return true
            } finally {
                closeDescriptors(receiptFd, requestFd)
            }
        }

        fun recoverRequired(pid: Int, receiptName: String, files: File): GatewayProcessOwnership {
            check(pid > 1) { "Required Gateway supervisor PID is missing." }
            val bootId = StartupCommandRecovery.readBootId()
            check(StartupCommandRecovery.gatewayReceiptBootId(receiptName) == bootId) {
                "Required Gateway receipt reference is invalid or belongs to another boot."
            }
            val receipt = File(directory(files), receiptName)
            val request = File("${receipt.path}.stop")
            val owned = open(receipt, request, bootId, recoverFromReceipt = true)
            try {
                check(owned.pid == pid) { "Required Gateway receipt belongs to another supervisor." }
                checkNotNull(owned.record()) { "Required Gateway receipt boot/start/inode record is invalid." }
                return owned
            } catch (failure: Throwable) {
                owned.close()
                throw failure
            }
        }

        fun recover(pid: Int, files: File): GatewayProcessOwnership? {
            val recovered = runCatching {
                val proc = File("/proc/$pid")
                if (android.system.Os.stat(proc.path).st_uid != android.os.Process.myUid()) return@runCatching null
                val start = readProcessStat(pid)?.first ?: return@runCatching null
                val argv = StartupCommandRecovery.readCommandLine(proc) ?: return@runCatching null
                if (argv.size < 7 || !StartupCommandRecovery.isSupervisorCommand(argv) || argv[1] != "--supervise-gateway" ||
                    argv[2].toIntOrNull()?.let { it > 1 } != true || argv[5] != "--") return@runCatching null
                val bootId = StartupCommandRecovery.readBootId()
                val receipt = File(argv[3])
                val request = File(argv[4])
                if (receipt.parentFile?.canonicalFile != directory(files) ||
                    !receipt.name.startsWith("gateway-$bootId-") || !receipt.name.endsWith(".receipt") ||
                    request.path != "${receipt.path}.stop") return@runCatching null
                val owned = open(receipt, request, bootId, pid, start)
                val valid = runCatching {
                    owned.record()?.startsWith("ready-v1\n") == true && readProcessStat(pid)?.first == start
                }.getOrDefault(false)
                if (!valid) {
                    owned.close()
                    return@runCatching null
                }
                owned
            }.getOrNull()
            if (recovered != null) return recovered
            check(StartupCommandRecovery.readCommandLine(File("/proc/$pid"))?.getOrNull(1) != "--supervise-gateway") {
                "Gateway supervisor identity or receipt could not be confirmed."
            }
            // A recycled PID must never downgrade an invalid/new supervisor to
            // a legacy listener merely because the endpoint still answers.
            val receipts = checkNotNull(directory(files).listFiles {
                file -> file.name.startsWith("gateway-") && file.name.endsWith(".receipt")
            })
            for (receipt in receipts) {
                val fd = android.system.Os.open(
                    receipt.path, android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NOFOLLOW or
                        android.system.OsConstants.O_CLOEXEC or android.system.OsConstants.O_NONBLOCK, 0,
                )
                try {
                    check(privateFile(android.system.Os.fstat(fd)))
                    val buffer = ByteArray(513)
                    val count = android.system.Os.read(fd, buffer, 0, buffer.size)
                    check(count < buffer.size)
                    if (count <= 0) continue
                    val header = String(buffer, 0, count, Charsets.US_ASCII).substringBefore('\n').split(':')
                    if (header.size == 8 && header[0] == "gateway-v1") {
                        check(header[2].toIntOrNull() != pid) {
                            "Gateway PID no longer matches its retained boot/start/inode proof."
                        }
                    }
                } finally {
                    android.system.Os.close(fd)
                }
            }
            return null
        }

        fun cleanupPrevious(
            files: File,
            retireOwned: (Int, String) -> Boolean,
            proveAbandoned: (Int, String) -> GatewayReceiptProof,
        ) {
            val bootId = StartupCommandRecovery.readBootId()
            val receipts = directory(files).listFiles {
                file -> file.name.startsWith("gateway-$bootId-") && file.name.endsWith(".receipt")
            } ?: throw IllegalStateException("Gateway ownership receipts cannot be inspected.")
            var unconfirmed: MutableList<Pair<Int, String>>? = null
            for (receipt in receipts) {
                // The native retirement path also covers a crash after stop
                // unlink. It validates this untrusted PID against the pinned record.
                val fd = android.system.Os.open(
                    receipt.path, android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NOFOLLOW or
                        android.system.OsConstants.O_CLOEXEC or android.system.OsConstants.O_NONBLOCK, 0,
                )
                val pid = try {
                    check(privateFile(android.system.Os.fstat(fd)))
                    val bytes = ByteArray(513)
                    val count = android.system.Os.read(fd, bytes, 0, bytes.size)
                    check(count in 1 until bytes.size)
                    checkNotNull(String(bytes, 0, count, Charsets.US_ASCII).substringBefore('\n')
                        .split(':').getOrNull(2)?.toIntOrNull()?.takeIf { it > 1 })
                } finally {
                    android.system.Os.close(fd)
                }
                if (!retireOwned(pid, receipt.name)) {
                    val remaining = unconfirmed ?: mutableListOf<Pair<Int, String>>().also { unconfirmed = it }
                    remaining.add(pid to receipt.name)
                }
            }
            // A live supervisor for another receipt would itself make the UID proof busy.
            // Request and reap all known supervisors before trying any broader proof.
            unconfirmed?.forEach { (pid, receipt) ->
                val proof = proveAbandoned(pid, receipt)
                if (proof != GatewayReceiptProof.RETIRED) throw GatewayReceiptDeferred(proof, pid, receipt)
            }
            val remaining = checkNotNull(directory(files).listFiles())
            check(remaining.none { it.name.startsWith("gateway-$bootId-") && it.name.endsWith(".receipt.stop") }) {
                "Gateway stop capability has no matching receipt."
            }
        }
    }
}

internal enum class GatewayReceiptProof {
    RETIRED,
    UID_CAPACITY,
    PROOF_DEADLINE,
    PROOF_CHANGED,
}

internal class GatewayReceiptDeferred(
    val proof: GatewayReceiptProof,
    val supervisorPid: Int,
    val receiptName: String,
) : IllegalStateException("Previous Gateway tree termination could not be confirmed (${proof.name}).")

/** Observations for an older, unsupervised launch; this never sends a signal. */
internal class LegacyGatewayTree private constructor(private val identities: List<Identity>) {
    private data class Identity(val pid: Int, val parent: Int, val started: String, val state: Char)

    fun awaitExit(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        do {
            if (runCatching {
                    identities.all { old ->
                        val current = read(old.pid)
                        current == null || current.started != old.started
                    }
                }.getOrDefault(false)
            ) return true
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(25)
        } while (true)
    }

    companion object {
        private fun read(pid: Int): Identity? {
            val proc = File("/proc/$pid")
            try {
                if (android.system.Os.stat(proc.path).st_uid != android.os.Process.myUid()) return null
                val fields = File(proc, "stat").readText().substringAfterLast(')').trim().split(PROC_STAT_FIELD_SEPARATOR)
                return Identity(pid, fields[1].toInt(), fields[19], fields[0].single())
            } catch (failure: Exception) {
                try {
                    android.system.Os.lstat(proc.path)
                } catch (missing: android.system.ErrnoException) {
                    if (missing.errno == android.system.OsConstants.ENOENT) return null
                    throw missing
                }
                throw failure
            }
        }

        fun capture(pid: Int?): LegacyGatewayTree? = runCatching {
            if (pid == null || pid <= 1 || pid == android.os.Process.myPid()) return null
            val root = read(pid)?.takeIf { it.state != 'Z' } ?: return null
            val all = checkNotNull(File("/proc").listFiles()).mapNotNull { proc ->
                val candidate = proc.name.toIntOrNull() ?: return@mapNotNull null
                val uid = runCatching { android.system.Os.stat(proc.path).st_uid }.getOrNull()
                if (uid != android.os.Process.myUid()) return@mapNotNull null
                read(candidate)
            }
            val owned = linkedMapOf(pid to root)
            do {
                var changed = false
                for (candidate in all) {
                    if (candidate.parent in owned && candidate.pid !in owned) {
                        owned[candidate.pid] = candidate
                        changed = true
                    }
                }
            } while (changed)
            LegacyGatewayTree(owned.values.toList())
        }.getOrNull()
    }
}

internal fun shouldClearExitedProcesslessOwnership(
    status: GatewayStatus,
    hasProcessHandle: Boolean,
    pid: Int?,
    pidAlive: Boolean,
): Boolean =
    status == GatewayStatus.ERROR &&
        !hasProcessHandle &&
        pid != null &&
        pid > 0 &&
        !pidAlive

enum class ProcessStopResult {
    STOPPED,
    TERMINATION_UNCONFIRMED,
    ;

    val terminationConfirmed: Boolean
        get() = this == STOPPED
}

private val ANDROID_CHROMIUM_EXTRA_ARGS = listOf("--no-zygote", "--no-sandbox", "--single-process", "--disable-dev-shm-usage", "--disable-features=BackForwardCache")
private const val LEGACY_CHROMIUM_WRAPPER_NAME = "chromium-proot-wrapper.sh"
private const val BROWSER_PREWARM_USER_DATA_DIR = "/tmp/.chromium-prewarm"
private const val MAX_SESSION_LOG_BYTES_PER_FILE = 4 * 1024 * 1024
private const val MAX_SESSION_LOG_LINES_PER_FILE = 2_000
private const val GATEWAY_GRACEFUL_STOP_TIMEOUT_MS = 5_000L
private const val GATEWAY_FORCE_STOP_TIMEOUT_MS = 2_000L
internal fun shouldReattachGatewaySurvivor(
    metadata: GatewaySurvivorMetadata?,
    pidAlive: Boolean,
    healthCheckPassed: Boolean,
    expectedEndpoint: String = "127.0.0.1:18789",
): Boolean {
    if (metadata == null) return false
    if (metadata.startupAttemptActive) return false
    if (!pidAlive || !healthCheckPassed) return false
    val endpoint = metadata.wsEndpoint.trim().lowercase()
    return endpoint == expectedEndpoint || endpoint == "localhost:18789"
}

private fun normalizeExecutablePath(path: String): String =
    runCatching { File(path).canonicalPath }.getOrElse { File(path).absolutePath }

internal fun inferGatewayProcessExecutionRuntime(
    processExecutablePath: String?,
    processCommandPath: String?,
    prootBinaryPath: String,
    prorootBinaryPath: String,
): ExecutionRuntime? {
    val normalizedProotPath = normalizeExecutablePath(prootBinaryPath)
    val normalizedProrootPath = normalizeExecutablePath(prorootBinaryPath)
    if (normalizedProotPath == normalizedProrootPath) return null

    val candidates = listOfNotNull(processExecutablePath, processCommandPath)
        .map(String::trim)
        .filter(String::isNotEmpty)
        .map(::normalizeExecutablePath)
    val inferredRuntimes = candidates.mapNotNull { candidate ->
        when (candidate) {
            normalizedProotPath -> ExecutionRuntime.PROOT
            normalizedProrootPath -> ExecutionRuntime.PROROOT
            else -> null
        }
    }.toSet()
    return inferredRuntimes.singleOrNull()
}

internal fun buildOpenClawPriorGatewayStopScript(): String = """
import fs from "node:fs";
import path from "node:path";
import { isDeepStrictEqual } from "node:util";
import { pathToFileURL } from "node:url";

const report = process.stdout.write.bind(process.stdout);
const reportError = process.stderr.write.bind(process.stderr);
const suppressOutput = function(_chunk, encoding, callback) {
  const done = typeof encoding === "function" ? encoding : callback;
  if (typeof done === "function") queueMicrotask(done);
  return true;
};
process.stdout.write = suppressOutput;
process.stderr.write = suppressOutput;
const env = { ...process.env };
const dist = env.OPENCLAW_DIST_DIR?.trim() || "/usr/local/lib/node_modules/openclaw/dist";
// Match the app's existing graceful/forced process-stop budgets; these are not SDK --force semantics.
const TERM_GRACE_MS = 5000;
const FORCE_GRACE_MS = 2000;
let phase = "read-scope-discovery";
function fail() { throw new Error("Prior Gateway ownership could not be verified"); }
$OPENCLAW_INSTALLED_MODULE_LISTING

async function loadExport(prefix, name) {
  const found = new Set();
  for (const file of installedModules(dist).filter(file => file.startsWith(prefix)).sort()) {
    const source = fs.readFileSync(path.join(dist, file), "utf8");
    const aliases = new Set();
    for (const match of source.matchAll(/export\s*\{([^}]+)\}/g)) {
      for (const entry of match[1].split(",")) {
        const parts = entry.trim().split(/\s+as\s+/);
        if (parts[0] === name) aliases.add(parts[1] || parts[0]);
      }
    }
    if (new RegExp("export\\s+(?:async\\s+)?function\\s+" + name + "\\b").test(source)) aliases.add(name);
    if (!aliases.size) continue;
    const module = await import(pathToFileURL(path.join(dist, file)).href);
    for (const alias of aliases) {
      const candidate = module[alias];
      if (typeof candidate !== "function") fail();
      found.add(candidate);
    }
  }
  if (found.size !== 1) fail();
  return [...found][0];
}

function sameOwner(left, right) {
  return ["owner", "pid", "startedAt", "host", "port", "mode"].every(key => left[key] === right[key]) &&
    isDeepStrictEqual(left.processNamespace, right.processNamespace);
}
function currentForegroundOwner(owner) {
  return owner && owner.state === "live" && owner.mode === "foreground" && owner.supervisor === null &&
    typeof owner.owner === "string" && owner.owner.length > 0 && Number.isSafeInteger(owner.pid) && owner.pid > 0 &&
    Number.isSafeInteger(owner.startedAt) && owner.startedAt >= 0;
}
function sourceIdentity(file) {
  try {
    const canonical = fs.realpathSync(file);
    const stat = fs.statSync(canonical, { bigint: true });
    if (!stat.isFile()) fail();
    return { canonical, dev: stat.dev, ino: stat.ino };
  } catch (error) {
    if (error?.code === "ENOENT") return null;
    throw error;
  }
}

try {
  const preserveReads = await loadExport("artifact-preserving-state-reads-", "withArtifactPreservingStateReads");
  await preserveReads(async () => {
    phase = "official-guard-discovery";
    const assertUpdateCurrent = await loadExport("service-update-authority-", "assertGatewayServiceUpdateCurrent");
    const assertMutationAllowed = await loadExport("gateway-supervision-", "assertGatewayServiceMutationAllowed");
    const assertFallbackAllowed = await loadExport("service-update-authority-", "assertGatewayServiceFallbackAllowed");
    const readOwner = await loadExport("gateway-owner-lease-", "readGatewayOwnerLease");
    const readLock = await loadExport("gateway-lock-", "readActiveGatewayLockIdentity");
    const sameLock = await loadExport("gateway-lock-", "isSameGatewayLockIdentity");
    const lockPaths = await loadExport("gateway-lock-", "resolveGatewayLockPaths");
    const readLockSync = await loadExport("gateway-lock-", "readLockPayloadSync");
    const statePath = await loadExport("openclaw-state-db.paths-", "resolveOpenClawStateSqlitePath");
    const signalVerified = await loadExport("gateway-processes-", "signalVerifiedGatewayPidSync");
    const readBirth = await loadExport("gateway-owner-lease-", "readGatewayLockProcessStartTime");
    const isAlive = await loadExport("pid-alive-", "isPidAlive");
    const audit = await loadExport("restart-logs-", "appendGatewayLifecycleAuditLog");
    const interactive = await loadExport("terminal-interactivity-", "isTerminalInteractive");
    const ordinaryStop = await loadExport("lifecycle-", "runDaemonStop");
    installedModules(dist);
    const assertPolicy = () => {
      assertUpdateCurrent();
      assertMutationAllowed("stop the gateway", env);
      assertFallbackAllowed("unmanaged stop");
    };

    phase = "official-service-admission";
    assertUpdateCurrent();
    assertMutationAllowed("stop the gateway", env);
    phase = "current-owner-inspection";
    const databasePath = statePath(env);
    const originalSource = sourceIdentity(databasePath);
    const assertSource = () => {
      if (!isDeepStrictEqual(sourceIdentity(databasePath), originalSource)) fail();
    };
    const owner = readOwner({ env, current: true });
    assertSource();
    if (owner && owner.state !== "live") fail();
    if (!owner || owner.mode !== "foreground") {
      // Keep the original service/verified-argv consumer, without the mutating top-level CLI bootstrap.
      await ordinaryStop({ force: true });
      if (process.exitCode && process.exitCode !== 0) fail();
      return;
    }
    if (!currentForegroundOwner(owner) || !originalSource) fail();
    assertPolicy();
    const matchesLock = (lock, lease) => lock && typeof lock.ownerId === "string" &&
      lock.ownerId === lease.owner && lock.pid === lease.pid && lock.port === lease.port &&
      lock.startTime === lease.startedAt;
    phase = "current-lock-inspection";
    const originalLock = await readLock({ env, requireInspection: true });
    if (!matchesLock(originalLock, owner)) fail();
    const paths = lockPaths(env);

    const currentAuthority = () => {
      // Each invocation reads genuinely current SDK rows; no cached lease becomes a signal grant.
      const current = readOwner({ env, port: owner.port, current: true });
      if (!currentForegroundOwner(current) || !sameOwner(owner, current)) fail();
      assertSource();
      let physicalLock;
      for (const file of [paths.ownerLockPath, paths.configLockPath, paths.stateLockPath]) {
        const observed = readLockSync(file, true);
        if (observed) { physicalLock = observed; break; }
      }
      if (!matchesLock(physicalLock, current) || (physicalLock.role ?? "gateway") !== "gateway" ||
          !sameLock(originalLock, physicalLock) || physicalLock.processNamespace?.host !== current.host ||
          !isDeepStrictEqual(physicalLock.processNamespace, current.processNamespace)) fail();
      if (readBirth(current.pid, process.platform, 1000) !== current.startedAt || !isAlive(current.pid)) fail();
      assertPolicy();
      return current;
    };
    const originalProcessRunning = () => {
      const birth = readBirth(owner.pid, process.platform, 1000);
      if (birth !== null && birth !== owner.startedAt) fail();
      if (!isAlive(owner.pid)) return false;
      if (birth !== owner.startedAt) fail();
      return true;
    };
    const waitForOriginalExit = async (timeoutMs) => {
      const deadline = performance.now() + timeoutMs;
      while (originalProcessRunning()) {
        if (performance.now() >= deadline) return false;
        await new Promise(resolve => setTimeout(resolve, 100));
      }
      return true;
    };
    const requestSignal = (signal, mode) => {
      // No await from the fresh SDK lease/file/native-birth revalidation through the SDK signal.
      const current = currentAuthority();
      signalVerified(current.pid, signal, { env, port: current.port, owner: current });
      audit(env, { action: "stop", source: "cli", mode, pid: current.pid, interactive: interactive() });
    };

    phase = "verified-owner-term";
    requestSignal("SIGTERM", "sigterm");
    phase = "original-owner-grace";
    if (!await waitForOriginalExit(TERM_GRACE_MS)) {
      // The app's existing bounded escalation is authorized anew, never by the pre-TERM lease.
      // If that genuine SDK authority disappeared while the process survived, fail without signaling.
      phase = "verified-owner-kill";
      requestSignal("SIGKILL", "sigkill");
      phase = "original-owner-forced-exit";
      if (!await waitForOriginalExit(FORCE_GRACE_MS)) fail();
    }
  }, { agentDatabases: true });
  // The app still separately verifies its captured descendants and a free port. This is not ECHILD proof.
  report("[andClaw] Prior Gateway lifecycle stop request completed.\n");
} catch {
  reportError("[andClaw] Prior Gateway lifecycle stop request failed safely. phase=" + phase + ".\n");
  process.exitCode = 1;
}
""".trimIndent()

internal fun buildOpenClawPairingDenyScript(): String = """
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import crypto from "node:crypto";
import { pathToFileURL } from "node:url";

// Inline os.networkInterfaces() patch for proot compatibility (Node.js v24+ --require + --input-type=module conflict)
const _origNI = os.networkInterfaces;
os.networkInterfaces = function() {
  try { return _origNI.call(this); } catch {
    return { lo: [{ address: "127.0.0.1", netmask: "255.0.0.0", family: "IPv4", mac: "00:00:00:00:00:00", internal: true, cidr: "127.0.0.1/8" }] };
  }
};

const channelInput = process.env.DENY_CHANNEL || process.argv.slice(1).filter(a => a !== "-")[0];
const codeInput = process.env.DENY_CODE || process.argv.slice(1).filter(a => a !== "-")[1];

function normalizeChannel(value) {
  const normalized = String(value ?? "").trim().toLowerCase();
  if (!/^[a-z][a-z0-9_-]{0,63}$/.test(normalized)) {
    throw new Error("invalid channel");
  }
  return normalized;
}

function normalizeCode(value) {
  const normalized = String(value ?? "").trim().toUpperCase();
  if (!/^[A-Z0-9-]{4,32}$/.test(normalized)) {
    throw new Error("invalid code");
  }
  return normalized;
}

function resolveHomeDir() {
  const home = typeof process.env.HOME === "string" ? process.env.HOME.trim() : "";
  return home || os.homedir();
}

function resolveCredentialsDir() {
  return path.join(resolveHomeDir(), ".openclaw", "credentials");
}

function safeChannelKey(channel) {
  const raw = String(channel ?? "").trim().toLowerCase();
  if (!raw) throw new Error("invalid pairing channel");
  const safe = raw.replace(/[\\/:*?"<>|]/g, "_").replace(/\.\./g, "_");
  if (!safe || safe === "_") throw new Error("invalid pairing channel");
  return safe;
}

function isValidAccountId(accountId) {
  const raw = String(accountId ?? "").trim().toLowerCase();
  if (!raw) return false;
  const safe = raw.replace(/[\\/:*?"<>|]/g, "_").replace(/\.\./g, "_").trim();
  return Boolean(safe && safe !== "_");
}

function resolvePairingPath(channel) {
  return path.join(resolveCredentialsDir(), safeChannelKey(channel) + "-pairing.json");
}

async function writeJsonAtomic(filePath, value) {
  const dir = path.dirname(filePath);
  await fs.promises.mkdir(dir, { recursive: true, mode: 0o700 });
  const tmpPath = path.join(dir, path.basename(filePath) + "." + crypto.randomUUID() + ".tmp");
  await fs.promises.writeFile(tmpPath, JSON.stringify(value, null, 2) + "\n", "utf-8");
  await fs.promises.chmod(tmpPath, 0o600);
  await fs.promises.rename(tmpPath, filePath);
}

async function readPairingStore(filePath) {
  try {
    const raw = await fs.promises.readFile(filePath, "utf-8");
    const parsed = JSON.parse(raw);
    if (parsed && typeof parsed === "object" && Array.isArray(parsed.requests)) {
      return parsed;
    }
  } catch {
  }
  return { version: 1, requests: [] };
}

async function ensureJsonFile(filePath, fallback) {
  try {
    await fs.promises.access(filePath);
  } catch {
    await writeJsonAtomic(filePath, fallback);
  }
}

function resolveDistDir() {
  const envDir = typeof process.env.OPENCLAW_DIST_DIR === "string" ? process.env.OPENCLAW_DIST_DIR.trim() : "";
  return envDir || "/usr/local/lib/node_modules/openclaw/dist";
}

function findExportByName(moduleExports, targetName) {
  // minified export에서 원본 이름으로 re-export된 경우 (export { x as originalName })
  if (typeof moduleExports[targetName] === "function") return moduleExports[targetName];
  // minified: export 이름을 모르니 모든 function export를 검사하여 .name으로 매칭
  for (const key of Object.keys(moduleExports)) {
    const val = moduleExports[key];
    if (typeof val === "function" && val.name === targetName) return val;
  }
  return null;
}

const distDir = resolveDistDir();
const distModules = fs.readdirSync(distDir).filter(name => /\.(?:mjs|js)$/.test(name)).sort();

async function importDistExport(prefix, exportName) {
  const candidates = distModules.filter(name => name.startsWith(prefix));
  if (candidates.length === 0) {
    throw new Error("missing openclaw module: " + prefix);
  }
  const errors = [];
  for (const fileName of candidates) {
    const modulePath = path.join(distDir, fileName);
    let loaded;
    try {
      loaded = await import(pathToFileURL(modulePath).href);
    } catch (error) {
      errors.push(fileName + " import failed: " + (error instanceof Error ? error.message : String(error)));
      continue;
    }
    const fn = findExportByName(loaded, exportName);
    if (fn) return fn;
    errors.push(fileName + " missing: " + exportName);
  }
  throw new Error("no module for " + prefix + " with " + exportName + ": " + errors.join("; "));
}

const removeChannelAllowFromStoreEntry = await importDistExport("pairing-store-", "removeChannelAllowFromStoreEntry");
const channel = normalizeChannel(channelInput);
const code = normalizeCode(codeInput);
let removedRequest;
if (process.env.DENY_STORE === "sqlite" || distModules.some(name => name.startsWith("pairing-store-sqlite-"))) {
  const list = await importDistExport("pairing-store-", "listChannelPairingRequests");
  const requestId = await importDistExport("pairing-store-model-", "resolveChannelPairingRequestId");
  const dismiss = await importDistExport("pairing-store-", "dismissChannelPairingRequest");
  const matches = (await list(channel)).filter(entry => entry.code === code);
  if (matches.length > 1) throw new Error("ambiguous pairing code");
  if (matches.length === 1) {
    const request = matches[0];
    const expectedId = requestId(channel, request);
    const result = await dismiss({channel, accountId: request.meta?.accountId, requestId: expectedId});
    if (result && (result.entry?.code !== code || requestId(channel, result.entry) !== expectedId)) {
      throw new Error("pairing request identity changed");
    }
    removedRequest = result?.entry;
  }
} else {
  removedRequest = await removeLegacyRequest(channel, code);
}

async function removeLegacyRequest(channel, code) {
  const withFileLock = await importDistExport("file-lock-", "withFileLock");
  const lockOptions = {
    retries: { retries: 10, factor: 2, minTimeout: 100, maxTimeout: 10000, randomize: true },
    stale: 30000
  };
  const pairingPath = resolvePairingPath(channel);
  let removed = null;
  await ensureJsonFile(pairingPath, { version: 1, requests: [] });
  await withFileLock(pairingPath, lockOptions, async () => {
    const store = await readPairingStore(pairingPath);
    const requests = Array.isArray(store.requests) ? store.requests : [];
    const index = requests.findIndex(request => String(request?.code ?? "").trim().toUpperCase() === code);
    if (index < 0) return;
    [removed] = requests.splice(index, 1);
    await writeJsonAtomic(pairingPath, { version: 1, requests });
  });
  return removed;
}

if (!removedRequest) {
  console.error("pairing_not_found");
  process.exit(3);
}

const entryId = String(removedRequest?.id ?? "").trim();
const accountId = String(removedRequest?.meta?.accountId ?? "").trim();

if (entryId) {
  await removeChannelAllowFromStoreEntry({ channel, entry: entryId });
  if (isValidAccountId(accountId)) {
    await removeChannelAllowFromStoreEntry({ channel, entry: entryId, accountId });
  }
}

console.log(JSON.stringify({
  ok: true,
  id: entryId || null,
  accountId: accountId || null
}));
""".trimIndent()

internal fun buildOpenClawExecApprovalsMigrationScript(): String = """
import fs from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";

const STATE_DIR = process.env.OPENCLAW_STATE_DIR || "/root/.openclaw";
const DIST_DIR = process.env.OPENCLAW_DIST_DIR || "/usr/local/lib/node_modules/openclaw/dist";
process.env.OPENCLAW_STATE_DIR = STATE_DIR;

function resolveExportName(source, localName) {
  const bindings = source.match(/\bexport\s*\{([^{}]+)\}\s*;?\s*$/)?.[1];
  if (!bindings) return null;
  for (const entry of bindings.split(",")) {
    const [local, exported = local] = entry.trim().split(/\s+as\s+/);
    if (local === localName) return exported;
  }
  return null;
}

try {
  const moduleFiles = fs.readdirSync(DIST_DIR).filter(
    (name) => name.startsWith("state-migrations.exec-approvals-") && (name.endsWith(".js") || name.endsWith(".mjs")),
  );
  let detect;
  let migrate;
  for (const moduleFile of moduleFiles) {
    const modulePath = path.join(DIST_DIR, moduleFile);
    const moduleSource = fs.readFileSync(modulePath, "utf8");
    const detectExport = resolveExportName(moduleSource, "detectLegacyExecApprovals");
    const migrateExport = resolveExportName(moduleSource, "migrateLegacyExecApprovals");
    if (!detectExport || !migrateExport) continue;

    const migrationModule = await import(pathToFileURL(modulePath).href);
    const candidateDetect = migrationModule[detectExport];
    const candidateMigrate = migrationModule[migrateExport];
    if (typeof candidateDetect !== "function" || typeof candidateMigrate !== "function") {
      throw new Error("OpenClaw exec approvals migration exports are not callable");
    }
    if (detect && (detect !== candidateDetect || migrate !== candidateMigrate)) {
      throw new Error("Conflicting OpenClaw exec approvals migration implementations");
    }
    detect = candidateDetect;
    migrate = candidateMigrate;
  }
  if (!detect || !migrate) {
    throw new Error("OpenClaw exec approvals migration exports not found");
  }

  const detected = detect({
    stateDir: STATE_DIR,
    doctorOnlyStateMigrations: true,
  });
  if (!detected?.hasLegacy) {
    console.log("[andClaw] No pending legacy OpenClaw exec approvals migration.");
  } else {
    const result = await migrate({
      detected,
      stateDir: STATE_DIR,
      env: process.env,
    });
    const warnings = Array.isArray(result?.warnings) ? result.warnings : [];
    if (warnings.length > 0) {
      throw new Error(warnings.join(" | "));
    }
    const remaining = detect({
      stateDir: STATE_DIR,
      doctorOnlyStateMigrations: true,
    });
    if (remaining?.hasLegacy) {
      throw new Error("OpenClaw exec approvals migration left a legacy source or claim behind");
    }
    const changes = Array.isArray(result?.changes) ? result.changes : [];
    console.log(
      "[andClaw] Canonical OpenClaw exec approvals migration completed" +
        (changes.length > 0 ? ": " + changes.join(" ") : "."),
    );
  }
} catch (error) {
  const message = error instanceof Error ? error.message : String(error);
  console.error("[andClaw] Canonical OpenClaw exec approvals migration failed: " + message);
  process.exitCode = 1;
}
""".trimIndent()

internal fun buildOpenClawDanglingTranscriptArchiveRecoveryScript(): String = """
import fs from "node:fs";
import path from "node:path";
import { DatabaseSync } from "node:sqlite";
import { pathToFileURL } from "node:url";

const STATE_DIR = process.env.OPENCLAW_STATE_DIR || "/root/.openclaw";
const DIST_DIR = process.env.OPENCLAW_DIST_DIR || "/usr/local/lib/node_modules/openclaw/dist";
const AGENTS_DIR = path.join(STATE_DIR, "agents");
const TEMP_ARCHIVE_SUFFIX = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.tmp$/i;
process.env.OPENCLAW_STATE_DIR = STATE_DIR;

function* readPendingArchiveMetadata(databasePath) {
  const database = new DatabaseSync(databasePath, { readOnly: true });
  try {
    const table = database.prepare(
      "SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = ?",
    ).get("session_transcript_archives");
    if (!table) return;
    yield* database.prepare(
      "SELECT session_id, generation, archive_name " +
        "FROM session_transcript_archives WHERE published_at IS NULL",
    ).iterate();
  } finally {
    database.close();
  }
}

function resolveCanonicalArchivePath(archiveDirectory, archiveName) {
  if (typeof archiveName !== "string" || !archiveName || path.basename(archiveName) !== archiveName) {
    throw new Error("Pending SQLite transcript archive has an invalid registered archive name");
  }
  const resolvedDirectory = path.resolve(archiveDirectory);
  const archivePath = path.resolve(resolvedDirectory, archiveName);
  if (path.dirname(archivePath) !== resolvedDirectory) {
    throw new Error("Pending SQLite transcript archive escapes its session directory");
  }
  return archivePath;
}

function isMissingPath(filePath) {
  try {
    fs.statSync(filePath);
    return false;
  } catch (error) {
    if (error && error.code === "ENOENT") return true;
    throw error;
  }
}

function inspectDanglingArchiveLink(entry) {
  const archivePath = resolveCanonicalArchivePath(entry.archiveDirectory, entry.archiveName);
  let stat;
  try {
    stat = fs.lstatSync(archivePath);
  } catch (error) {
    if (error && error.code === "ENOENT") return null;
    throw error;
  }
  if (!stat.isSymbolicLink()) return null;
  if (!isMissingPath(archivePath)) return null;

  const target = fs.readlinkSync(archivePath);
  const targetPath = path.resolve(path.dirname(archivePath), target);
  const targetName = path.basename(targetPath);
  const expectedPrefix = path.basename(archivePath) + ".";
  if (
    path.dirname(targetPath) !== path.resolve(entry.archiveDirectory) ||
    !targetName.startsWith(expectedPrefix) ||
    !TEMP_ARCHIVE_SUFFIX.test(targetName.slice(expectedPrefix.length))
  ) {
    throw new Error("Found an unrelated dangling pending transcript archive link: " + archivePath);
  }
  return {
    ...entry,
    archivePath,
    linkDevice: stat.dev,
    linkInode: stat.ino,
    linkTarget: target,
  };
}

function* collectDanglingArchiveLinks() {
  let agentEntries;
  try {
    agentEntries = fs.readdirSync(AGENTS_DIR, { withFileTypes: true })
      .filter((entry) => entry.isDirectory())
      .sort((left, right) => left.name.localeCompare(right.name));
  } catch (error) {
    if (error && error.code === "ENOENT") return;
    throw error;
  }

  for (const agentEntry of agentEntries) {
    const agentId = agentEntry.name;
    const agentDirectory = path.join(AGENTS_DIR, agentId);
    const databasePath = path.join(agentDirectory, "agent", "openclaw-agent.sqlite");
    if (isMissingPath(databasePath)) continue;
    const archiveDirectory = path.join(agentDirectory, "sessions");
    for (const row of readPendingArchiveMetadata(databasePath)) {
      if (typeof row.session_id !== "string" || typeof row.generation !== "string") {
        throw new Error("Pending SQLite transcript archive has invalid identity metadata");
      }
      const recovery = inspectDanglingArchiveLink({
        agentId,
        archiveDirectory,
        archiveName: row.archive_name,
        databasePath,
        generation: row.generation,
        sessionId: row.session_id,
      });
      if (recovery) yield recovery;
    }
  }
}

function syncDirectory(directory) {
  const descriptor = fs.openSync(directory, "r");
  try {
    fs.fsyncSync(descriptor);
  } finally {
    fs.closeSync(descriptor);
  }
}

function recoverDanglingArchiveLink(publisher, recovery) {
  const stagingDirectory = fs.mkdtempSync(
    path.join(recovery.archiveDirectory, ".andclaw-transcript-recovery-"),
  );
  const published = publisher({
    agentId: recovery.agentId,
    archiveDirectory: stagingDirectory,
    databasePath: recovery.databasePath,
    generation: recovery.generation,
    sessionId: recovery.sessionId,
  });
  if (
    !published ||
    typeof published.error === "string" ||
    published.generation !== recovery.generation ||
    published.sessionId !== recovery.sessionId ||
    typeof published.archivedPath !== "string"
  ) {
    throw new Error(
      "Official SQLite transcript archive recovery failed for " + recovery.sessionId +
        ": " + String(published?.error || "invalid publisher result"),
    );
  }

  const stagedPath = path.resolve(published.archivedPath);
  const expectedStagedPath = path.resolve(stagingDirectory, recovery.archiveName);
  if (
    stagedPath !== expectedStagedPath ||
    path.dirname(stagedPath) !== path.resolve(stagingDirectory) ||
    !fs.lstatSync(stagedPath).isFile()
  ) {
    throw new Error("Official SQLite transcript archive recovery returned an invalid staged archive path");
  }

  const current = fs.lstatSync(recovery.archivePath);
  if (
    !current.isSymbolicLink() ||
    current.dev !== recovery.linkDevice ||
    current.ino !== recovery.linkInode ||
    fs.readlinkSync(recovery.archivePath) !== recovery.linkTarget ||
    !isMissingPath(recovery.archivePath)
  ) {
    throw new Error("Pending transcript archive link changed before recovery replacement");
  }

  fs.unlinkSync(recovery.archivePath);
  fs.renameSync(stagedPath, recovery.archivePath);
  syncDirectory(recovery.archiveDirectory);
  fs.rmdirSync(stagingDirectory);
  console.log("[andClaw] Restored pending SQLite transcript archive: " + recovery.archivePath);
}

try {
  let publisher;
  for (const recovery of collectDanglingArchiveLinks()) {
    if (!publisher) {
      const workerPath = path.join(
        DIST_DIR,
        "config/sessions/session-accessor.sqlite-archive.worker.js",
      );
      const worker = await import(pathToFileURL(workerPath).href);
      if (typeof worker.publishTranscriptArchiveInWorker !== "function") {
        throw new Error("OpenClaw transcript archive publisher export is unavailable");
      }
      publisher = worker.publishTranscriptArchiveInWorker;
    }
    recoverDanglingArchiveLink(publisher, recovery);
  }
  if (!publisher) {
    console.log("[andClaw] No dangling pending SQLite transcript archive links.");
  }
} catch (error) {
  const message = error instanceof Error ? error.message : String(error);
  console.error("[andClaw] Pending SQLite transcript archive recovery failed: " + message);
  process.exitCode = 1;
}
""".trimIndent()

/**
 * proot 환경에서 OpenClaw 게이트웨이 프로세스를 관리한다.
 *
 * - start(): proot 내에서 openclaw 프로세스 시작
 * - stop(): 프로세스 종료
 * - restart(): 재시작
 * - stdout/stderr 스트림을 로그로 수집
 * - 프로세스 상태를 StateFlow 로 실시간 노출
 */
class ProcessManager(
    private val prorootManager: ProrootManager,
) {
    data class ModelSelectionEntry(
        val id: String,
        val supportsReasoning: Boolean = false,
        val supportsImages: Boolean = false,
        val contextLength: Int = 200000,
        val maxOutputTokens: Int = 4096,
    )

    companion object {
        private const val TAG = "ProcessManager"
        private const val GATEWAY_PORT = 18789
        private const val DEFAULT_MEMORY_SEARCH_PROVIDER = "auto"
        private const val OPENCLAW_PATCH_VERSION = "openclaw-patch-v18-codex-stderr-log-limit"
        private const val OPENCLAW_STARTUP_MAINTENANCE_VERSION = "v8"
        private const val OPENCLAW_DOCTOR_ACCOUNT_MAINTENANCE_VERSION = "v9"
        private const val STARTUP_STORAGE_RECLAIM_BUDGET_MS = 60_000L
        private const val OPENCLAW_STARTUP_MAINTENANCE_MARKER =
            "root/.openclaw/.andclaw-startup-maintenance"
        private const val OPENCLAW_DOCTOR_COMPLETION_OUTPUT_LINE = "Doctor complete."
        private const val OPENCLAW_DOCTOR_CLEANUP_GRACE_MS = 10_000L
        private const val OPENCLAW_STARTUP_DOCTOR_PROFILE_PATH =
            "root/.andclaw-startup-doctor-profile.cjs"
        private const val OPENCLAW_STARTUP_DOCTOR_PROFILE_GUEST_PATH =
            "/root/.andclaw-startup-doctor-profile.cjs"
        private const val TRACE_NUMBER = """[0-9]+(?:\.[0-9]+)?"""
        private val OPENCLAW_STARTUP_DOCTOR_PHASE_PATTERN = Regex(
            """^\[gateway] startup trace: (doctor\.(?:maintenance\.(?:begin|preserve-original-state|finish|release)|config-flow|database-preflight|contributions|maintenance-ready)|cli\.bootstrap\.(?:state-schema|config-snapshot|legacy-state-migrations)) """ +
                """($TRACE_NUMBER)ms total=${TRACE_NUMBER}ms start=${TRACE_NUMBER}ms""" +
                """(?: rssMb=$TRACE_NUMBER heapUsedMb=$TRACE_NUMBER workers=[0-9]+ workerHeapSamples=[0-9]+/[0-9]+""" +
                """(?: workerHeapMb=$TRACE_NUMBER workerHeapSource=cached)?)?$""",
        )
        private const val OPENCLAW_EXEC_APPROVALS_LEGACY_PATH =
            "root/.openclaw/exec-approvals.json"
        private const val OPENCLAW_EXEC_APPROVALS_CLAIM_PATH =
            "root/.openclaw/exec-approvals.json.doctor-importing"
        private const val OPENCLAW_EXEC_APPROVALS_MIGRATION_SCRIPT_PATH =
            "root/.andclaw-openclaw-exec-approvals-migration.mjs"
        private const val OPENCLAW_EXEC_APPROVALS_MIGRATION_SCRIPT_GUEST_PATH =
            "/root/.andclaw-openclaw-exec-approvals-migration.mjs"
        private const val OPENCLAW_TRANSCRIPT_ARCHIVE_RECOVERY_SCRIPT_PATH =
            "root/.andclaw-openclaw-transcript-archive-recovery.mjs"
        private const val OPENCLAW_TRANSCRIPT_ARCHIVE_RECOVERY_SCRIPT_GUEST_PATH =
            "/root/.andclaw-openclaw-transcript-archive-recovery.mjs"
        private const val OPENCLAW_AGENT_DATABASE_PATH =
            "root/.openclaw/agents/main/agent/openclaw-agent.sqlite"
        private const val OPENCLAW_AGENT_IDENTITY_SCHEMA_VERSION = 18
        private const val OPENCLAW_AGENT_PARTICIPANTS_STAGING_TABLE =
            "andclaw_session_participants_identity_staging"
        private const val CODEX_APP_SERVER_MODE = "yolo"
        private const val CODEX_APP_SERVER_APPROVAL_POLICY = "never"
        private const val CODEX_APP_SERVER_TRANSPORT = "stdio"
        private val ANDCLAW_TRUSTED_OPENCLAW_PLUGIN_IDS = listOf(
            "anthropic",
            "browser",
            "brave",
            "canvas",
            "codex",
            "device-pair",
            "discord",
            "file-transfer",
            "github-copilot",
            "google",
            "memory-core",
            "minimax",
            "ollama",
            "openai",
            "openrouter",
            "talk-voice",
            "telegram",
            "whatsapp",
            "zai",
        )
        private val ANDCLAW_RETIRED_OPENCLAW_PLUGIN_IDS = setOf("kimi-coding", "phone-control")
        private val REMOTE_MEMORY_SEARCH_PROVIDERS = setOf("auto", "openai", "gemini", "voyage", "mistral")

        private fun normalizeMemorySearchProvider(raw: String): String {
            return when (raw.trim().lowercase()) {
                "", "auto" -> "auto"
                "openai", "gemini", "voyage", "mistral", "local" -> raw.trim().lowercase()
                else -> DEFAULT_MEMORY_SEARCH_PROVIDER
            }
        }

        private fun supportsMemorySearchRemoteApiKey(provider: String): Boolean {
            val normalized = normalizeMemorySearchProvider(provider)
            return normalized in REMOTE_MEMORY_SEARCH_PROVIDERS
        }

        internal fun manualDoctorEnvironment(rootfsDir: File, launch: GatewayLaunchConfigSnapshot): Map<String, String> =
            buildMap {
                put("OPENCLAW_NO_RESPAWN", "1")
                put("OPENCLAW_SERVICE_REPAIR_POLICY", "external")
                put("NODE_COMPILE_CACHE", ProrootManager.openClawMaintenanceCompileCache(rootfsDir))
                putAll(providerAuthEnv(launch.apiProvider, launch.apiKey, launch.openAiConnectionMode))
                if (launch.braveSearchApiKey.isNotBlank()) {
                    put("BRAVE_API_KEY", launch.braveSearchApiKey)
                    put("BRAVE_SEARCH_API_KEY", launch.braveSearchApiKey)
                }
                if (launch.memorySearchEnabled && supportsMemorySearchRemoteApiKey(launch.memorySearchProvider) &&
                    launch.memorySearchApiKey.isNotBlank()
                ) {
                    put("MEMORY_SEARCH_API_KEY", launch.memorySearchApiKey)
                }
                val file = File(rootfsDir, "root/.openclaw/openclaw.json")
                val channels = if (file.exists()) {
                    val config = try {
                        JSONObject(file.readText())
                    } catch (_: org.json.JSONException) {
                        // Doctor can repair invalid JSON. It cannot safely resolve stale bot tokens.
                        JSONObject()
                    }
                    dashboardChannelCredentials(config, launch.channelConfig)
                } else {
                    launch.channelConfig
                }
                if (channels.telegramEnabled && channels.telegramBotToken.isNotBlank()) {
                    put("TELEGRAM_BOT_TOKEN", channels.telegramBotToken)
                }
                if (channels.discordEnabled && channels.discordBotToken.isNotBlank()) {
                    put("DISCORD_BOT_TOKEN", channels.discordBotToken)
                }
            }
    }

    private val openClawPairingDenyScript: String by lazy { buildOpenClawPairingDenyScript() }

    internal fun gatewayProbePhase(isRestart: Boolean): String =
        if (isRestart) "gateway-restart" else "gateway-start"

    private val _gatewayState = MutableStateFlow(GatewayState())
    val gatewayState: StateFlow<GatewayState> = _gatewayState.asStateFlow()

    private data class StartupAttempt(
        val generation: Long,
        val runtime: ExecutionRuntime,
        val startedAtElapsedMs: Long,
        val commands: StartupCommandLifetime = StartupCommandLifetime(),
        val listenerBound: CompletableDeferred<Unit> = CompletableDeferred(),
        var pendingSurvivor: GatewaySurvivorMetadata? = null,
        var deferredGatewayRetirement: GatewayReceiptDeferred? = null,
    ) {
        fun hasPendingSurvivor(): Boolean = pendingSurvivor?.let {
            it.requiresGatewayTreeProof || it.gatewayTreeReceipt != null ||
                (it.pid > 0 && File("/proc/${it.pid}").exists())
        } == true
    }

    private data class RunningAttempt(
        val generation: Long,
        val runtime: ExecutionRuntime,
        val startedAtEpochMs: Long?,
    )

    private data class GatewayAttemptSnapshot(
        val status: GatewayStatus,
        val startupAttempt: StartupAttempt? = null,
        val runningAttempt: RunningAttempt? = null,
    )

    private data class StopClaim(
        val state: GatewayState,
        val process: Process?,
        val ownership: GatewayProcessOwnership?,
        val ownershipUnconfirmed: Boolean,
        val runningAttempt: RunningAttempt?,
        val alreadyStopped: Boolean,
        val startupWriter: StartupAttempt?,
    )

    private val startupAttemptLock = Any()
    private val stopLock = Any()
    private var scopedEngineRecovery: ScopedEngineRecovery? = null
    private var stopRequestGeneration = 0L

    fun currentStopRequestGeneration(): Long = synchronized(startupAttemptLock) { stopRequestGeneration }

    internal fun isServiceStartupAllowed(expectedStopRequestGeneration: Long? = null): Boolean =
        synchronized(startupAttemptLock) {
            scopedEngineRecovery == null && !GatewayService.hasRetiringServiceActions() &&
                (expectedStopRequestGeneration == null || expectedStopRequestGeneration == stopRequestGeneration)
        }

    internal fun registerServiceStopRequest() {
        val recovery = synchronized(startupAttemptLock) {
            stopRequestGeneration += 1
            scopedEngineRecovery
        }
        recovery?.cancel()
    }

    internal fun stopAfterServiceStopRequest(survivorMetadata: GatewaySurvivorMetadata?): ProcessStopResult =
        stopWithEngineRecoveryOwner(survivorMetadata, recoveryOwner = null)

    /** Valid only during one confirmed action, while Gateway startup admission is closed. */
    class ScopedEngineRecovery internal constructor(
        private val coordinator: ProcessManager,
        private val job: Job,
    ) {
        internal val commands = StartupCommandLifetime().apply { bindJob(job) }
        @Volatile
        private var active = true

        internal fun requireActive(manager: ProrootManager) {
            val registered = synchronized(coordinator.startupAttemptLock) {
                coordinator.scopedEngineRecovery === this
            }
            check(active && registered && coordinator.prorootManager === manager) {
                "Stopped-writer recovery authorization is no longer valid."
            }
            commands.ensureActive()
        }

        internal fun close() {
            active = false
        }

        internal fun cancel() {
            commands.invalidate()
            job.cancel()
        }
    }

    suspend fun <T> withConfirmedScopedEngineRecovery(
        survivorMetadata: GatewaySurvivorMetadata?,
        beforeStop: suspend () -> Unit,
        action: suspend (ScopedEngineRecovery) -> T,
    ): T = coroutineScope {
        val authorization = ScopedEngineRecovery(this@ProcessManager, checkNotNull(currentCoroutineContext()[Job]))
        synchronized(startupAttemptLock) {
            check(scopedEngineRecovery == null) { "Another engine recovery is already running." }
            scopedEngineRecovery = authorization
        }
        // An interrupted service join is not proof that its preparation writer stopped.
        // Keep admission closed until a later explicit STOP consumes the failed recovery.
        var serviceQuiescenceConfirmed = false
        try {
            authorization.commands.beginWork()
            GatewayService.quiesceForScopedEngineRecovery(this@ProcessManager)
            serviceQuiescenceConfirmed = true
            authorization.requireActive(prorootManager)
            beforeStop()
            val stopped = withContext(Dispatchers.IO) {
                stopWithEngineRecoveryOwner(survivorMetadata, authorization)
            }
            check(stopped == ProcessStopResult.STOPPED && gatewayState.value.status == GatewayStatus.STOPPED) {
                "Gateway and startup command termination could not be confirmed. Engine recovery aborted."
            }
            currentCoroutineContext().ensureActive()
            action(authorization)
        } finally {
            authorization.commands.finishWork()
            authorization.close()
            synchronized(startupAttemptLock) {
                if (
                    scopedEngineRecovery === authorization &&
                    serviceQuiescenceConfirmed &&
                    authorization.commands.isQuiescent()
                ) {
                    scopedEngineRecovery = null
                }
            }
        }
    }

    @Volatile
    private var gatewayAttemptSnapshot = GatewayAttemptSnapshot(
        status = _gatewayState.value.status,
    )

    val runningExecutionRuntime: ExecutionRuntime?
        get() = gatewayAttemptSnapshot.runningAttempt?.runtime

    val startingExecutionRuntime: ExecutionRuntime?
        get() = gatewayAttemptSnapshot.startupAttempt?.runtime

    val processStartedAtEpochMs: Long?
        get() = synchronized(startupAttemptLock) {
            gatewayAttemptSnapshot.runningAttempt?.startedAtEpochMs
                ?: gatewayAttemptSnapshot.startupAttempt
                    ?.takeIf { _gatewayState.value.pid != null }
                    ?.let { startTime.takeIf { startedAt -> startedAt > 0L } }
        }

    private val _logLines = MutableStateFlow<List<String>>(emptyList())
    val logLines: StateFlow<List<String>> = _logLines.asStateFlow()

    private var process: Process? = null
    private var gatewayOwnership: GatewayProcessOwnership? = null
    private var outputJob: Job? = null
    private var uptimeJob: Job? = null
    private var startTime: Long = 0L
    private var scope: CoroutineScope? = null
    private var startupJob: Job? = null
    private var startupAttemptGeneration: Long = 0L
    private var startupWriter: StartupAttempt? = null
    @Volatile
    internal var lastReleasedGatewayTreeReceipt: String? = null
        private set

    private val _dashboardUrl = MutableStateFlow<String?>(null)
    val dashboardUrl: StateFlow<String?> = _dashboardUrl.asStateFlow()

    private val _pairingRequests = MutableStateFlow<List<PairingRequest>>(emptyList())
    val pairingRequests: StateFlow<List<PairingRequest>> = _pairingRequests.asStateFlow()

    private var pairingFileObservers = emptyList<FileObserver>()
    private var pairingRefreshSignals: Channel<Unit>? = null
    private var pairingRefreshJob: Job? = null
    private var lastChannelConfig: ChannelConfig = ChannelConfig()
    private var lastApiProvider: String = ""
    private var lastApiKey: String = ""
    private var lastBraveSearchApiKey: String = ""
    private var lastMemorySearchEnabled: Boolean = true
    private var lastMemorySearchProvider: String = DEFAULT_MEMORY_SEARCH_PROVIDER

    /** 게이트웨이가 wss:// (TLS)로 리스닝 중인지 여부. parseLogLine에서 감지. */
    @Volatile
    var gatewayUsesTls: Boolean = false
        private set

    /** 미리 띄워놓은 headless_shell 프로세스. 게이트웨이 ready 시 시작, stop 시 정리. */
    private var chromiumPreWarmProcess: Process? = null
    private var lastMemorySearchApiKey: String = ""
    private val openClawConfigLock = Any()

    private fun generateGatewayAuthToken(): String = java.security.SecureRandom().let { sr ->
        ByteArray(24).also { sr.nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
    }

    private fun ensureGatewayAuthConfig(json: JSONObject): Boolean {
        val gateway = json.optJSONObject("gateway") ?: JSONObject().also { json.put("gateway", it) }
        val auth = gateway.optJSONObject("auth")

        return when {
            auth == null -> {
                gateway.put(
                    "auth",
                    JSONObject().apply {
                        put("mode", "token")
                        put("token", generateGatewayAuthToken())
                    },
                )
                true
            }
            auth.optString("mode").ifBlank { "token" } == "token" && auth.optString("token").isBlank() -> {
                auth.put("mode", "token")
                auth.put("token", generateGatewayAuthToken())
                true
            }
            else -> false
        }
    }

    val isRunning: Boolean
        get() = gatewayAttemptSnapshot.status == GatewayStatus.RUNNING

    /** Reconcile before both the retained-writer and ERROR admission barriers. */
    private fun reconcileRetainedGatewayClaim() = synchronized(startupAttemptLock) {
        if (gatewayAttemptSnapshot.status != GatewayStatus.ERROR) return@synchronized
        val writer = startupWriter
        if (writer != null && !writer.commands.isQuiescent()) return@synchronized
        val state = _gatewayState.value
        val pending = writer?.pendingSurvivor
        val receipt = state.gatewayTreeReceipt ?: pending?.gatewayTreeReceipt ?: return@synchronized
        val pid = state.pid ?: pending?.pid ?: return@synchronized
        if (state.gatewayTreeReceipt != null && pending?.gatewayTreeReceipt != null &&
            state.gatewayTreeReceipt != pending.gatewayTreeReceipt
        ) return@synchronized
        if (gatewayOwnership?.receipt?.name?.let { it != receipt } == true) return@synchronized
        val consumed = try {
            val deferred = writer?.deferredGatewayRetirement
            if (deferred != null && deferred.receiptName == receipt && deferred.supervisorPid == pid) {
                prorootManager.retireRequiredGatewayProcess(pid, receipt)
            } else {
                prorootManager.validateRequiredGatewayProcess(pid, receipt)
            }
        } catch (failure: Exception) {
            addLog("[andClaw] Gateway ownership reconciliation remains unconfirmed: ${failure.message}")
            false
        }
        if (!consumed) return@synchronized
        if (gatewayOwnership?.receipt?.name == receipt) {
            gatewayOwnership?.closeInspection()
            gatewayOwnership = null
        }
        process = null
        if (pending?.gatewayTreeReceipt == receipt) writer?.pendingSurvivor = null
        lastReleasedGatewayTreeReceipt = receipt
        startTime = 0L
        gatewayAttemptSnapshot = gatewayAttemptSnapshot.copy(runningAttempt = null)
        _gatewayState.value = state.copy(pid = null, requiresGatewayTreeProof = false, gatewayTreeReceipt = null)
    }

    private fun beginStartupAttemptIfAllowed(
        runtime: ExecutionRuntime,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
    ): StartupAttempt? = synchronized(stopLock) admission@ {
        val finishingWriter = synchronized(startupAttemptLock) {
            startupWriter.takeIf { gatewayAttemptSnapshot.status == GatewayStatus.ERROR }
        }
        if (finishingWriter != null && !finishingWriter.commands.awaitQuiescent(2_000L)) {
            return@admission null
        }
        reconcileRetainedGatewayClaim()
        synchronized(startupAttemptLock) attemptLocked@ {
            if (scopedEngineRecovery != null || GatewayService.hasRetiringServiceActions()) return@attemptLocked null
            var current = gatewayAttemptSnapshot
            val previousWriter = startupWriter
            if (previousWriter != null) {
                if (!previousWriter.commands.isQuiescent() || previousWriter.hasPendingSurvivor()) {
                    return@attemptLocked null
                }
                startupWriter = null
            }
            val currentPid = _gatewayState.value.pid
            if (
                gatewayOwnership == null && !_gatewayState.value.requiresGatewayTreeProof &&
                _gatewayState.value.gatewayTreeReceipt == null && shouldClearExitedProcesslessOwnership(
                    status = current.status,
                    hasProcessHandle = process != null,
                    pid = currentPid,
                    pidAlive = currentPid?.let { File("/proc/$it").exists() } == true,
                )
            ) {
                current = GatewayAttemptSnapshot(status = GatewayStatus.ERROR)
                gatewayAttemptSnapshot = current
                startTime = 0L
                _gatewayState.value = _gatewayState.value.copy(pid = null)
            }
            when {
                current.status == GatewayStatus.STARTING ||
                    current.status == GatewayStatus.RUNNING -> null
                current.status != GatewayStatus.STOPPED &&
                    current.status != GatewayStatus.ERROR -> null
                current.status == GatewayStatus.ERROR &&
                    (process != null || _gatewayState.value.pid != null ||
                        _gatewayState.value.requiresGatewayTreeProof || _gatewayState.value.gatewayTreeReceipt != null) -> null
                else -> {
                    val attempt = StartupAttempt(
                        generation = ++startupAttemptGeneration,
                        runtime = runtime,
                        startedAtElapsedMs = nowElapsedMs,
                    )
                    attempt.commands.beginWork()
                    startupWriter = attempt
                    gatewayAttemptSnapshot = GatewayAttemptSnapshot(
                        status = GatewayStatus.STARTING,
                        startupAttempt = attempt,
                    )
                    _gatewayState.value = _gatewayState.value.copy(
                        status = GatewayStatus.STARTING,
                        uptime = 0L,
                        errorMessage = null,
                        pid = null,
                        requiresGatewayTreeProof = false,
                        gatewayTreeReceipt = null,
                        dashboardReady = false,
                        startupAttemptGeneration = attempt.generation,
                        startupStartedAtElapsedMs = attempt.startedAtElapsedMs,
                        gatewayStartedAtElapsedMs = -1L,
                    )
                    attempt
                }
            }
        }
    }

    private fun currentStartupAttempt(generation: Long): StartupAttempt? =
        gatewayAttemptSnapshot.startupAttempt?.takeIf { it.generation == generation }

    private fun clearStartupAttempt(attempt: StartupAttempt? = null) {
        synchronized(startupAttemptLock) {
            val current = gatewayAttemptSnapshot
            if (attempt == null || current.startupAttempt === attempt) {
                gatewayAttemptSnapshot = current.copy(startupAttempt = null)
            }
        }
    }

    private fun publishRunningAttempt(attempt: StartupAttempt): Boolean =
        synchronized(startupAttemptLock) {
            val current = gatewayAttemptSnapshot
            val state = _gatewayState.value
            val deadlineExpired = attempt.runtime == ExecutionRuntime.PROROOT &&
                state.gatewayStartedAtElapsedMs >= 0L &&
                SystemClock.elapsedRealtime() >= gatewayStartupDeadlineElapsedMs(state)
            if (current.startupAttempt !== attempt || current.status != GatewayStatus.STARTING || deadlineExpired) {
                false
            } else {
                gatewayAttemptSnapshot = GatewayAttemptSnapshot(
                    status = GatewayStatus.RUNNING,
                    runningAttempt = RunningAttempt(
                        generation = attempt.generation,
                        runtime = attempt.runtime,
                        startedAtEpochMs = startTime.takeIf { it > 0L },
                    ),
                )
                _gatewayState.value = _gatewayState.value.copy(
                    status = GatewayStatus.RUNNING,
                    dashboardReady = true,
                )
                true
            }
        }

    private fun clearRunningAttempt(generation: Long? = null) {
        synchronized(startupAttemptLock) {
            val current = gatewayAttemptSnapshot
            if (generation == null || current.runningAttempt?.generation == generation) {
                gatewayAttemptSnapshot = current.copy(runningAttempt = null)
            }
        }
    }

    internal fun startupAttemptAgeSeconds(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long? {
        val startedAt = gatewayAttemptSnapshot.startupAttempt?.startedAtElapsedMs ?: return null
        return ((nowElapsedMs - startedAt).coerceAtLeast(0L)) / 1000L
    }

    internal fun hasActiveStartupAttempt(): Boolean =
        gatewayAttemptSnapshot.startupAttempt != null

    internal fun restoreRunningExecutionRuntimeFromSurvivor(
        metadata: GatewaySurvivorMetadata,
        expectedStartupGeneration: Long? = null,
    ): ExecutionRuntime {
        val runtime = metadata.runtime ?: inferGatewayProcessExecutionRuntime(
            processExecutablePath = runCatching {
                File("/proc/${metadata.pid}/exe").canonicalPath
            }.getOrNull(),
            processCommandPath = runCatching {
                File("/proc/${metadata.pid}/cmdline")
                    .readBytes()
                    .toString(Charsets.UTF_8)
                    .substringBefore('\u0000')
            }.getOrNull(),
            prootBinaryPath = prorootManager.prootBinaryPath,
            prorootBinaryPath = prorootManager.prorootBinaryPath,
        )
        checkNotNull(runtime) {
            "Surviving gateway runtime is missing and PID ${metadata.pid} executable cannot be identified safely."
        }
        synchronized(startupAttemptLock) {
            if (
                expectedStartupGeneration != null &&
                gatewayAttemptSnapshot.startupAttempt?.generation != expectedStartupGeneration
            ) {
                throw kotlinx.coroutines.CancellationException("Startup attempt invalidated during survivor reattach")
            }
            val proofRequired = metadata.requiresGatewayTreeProof || metadata.gatewayTreeReceipt != null
            if (process == null && gatewayOwnership == null) {
                gatewayOwnership = if (proofRequired) {
                    prorootManager.recoverRequiredGatewayProcess(metadata.pid, checkNotNull(metadata.gatewayTreeReceipt))
                } else {
                    prorootManager.recoverGatewayProcess(metadata.pid)
                }
            }
            if (proofRequired) {
                val owned = checkNotNull(gatewayOwnership) { "Required Gateway tree proof is unavailable." }
                check(owned.receipt.name == metadata.gatewayTreeReceipt && owned.isLiveSupervisor()) {
                    "Required Gateway supervisor no longer owns a live Gateway tree."
                }
            }
            val generation = ++startupAttemptGeneration
            gatewayAttemptSnapshot = GatewayAttemptSnapshot(
                status = GatewayStatus.RUNNING,
                runningAttempt = RunningAttempt(
                    generation = generation,
                    runtime = runtime,
                    startedAtEpochMs = metadata.launchedAtEpochMs,
                ),
            )
            _gatewayState.value = _gatewayState.value.copy(
                status = GatewayStatus.RUNNING,
                uptime = 0L,
                pid = metadata.pid,
                requiresGatewayTreeProof = proofRequired || gatewayOwnership != null,
                gatewayTreeReceipt = gatewayOwnership?.receipt?.name ?: metadata.gatewayTreeReceipt,
                errorMessage = null,
                dashboardReady = true,
            )
            startTime = metadata.launchedAtEpochMs
        }
        return runtime
    }

    fun setConfigurationError(message: String) {
        synchronized(startupAttemptLock) {
            gatewayAttemptSnapshot = GatewayAttemptSnapshot(status = GatewayStatus.ERROR)
            _gatewayState.value = _gatewayState.value.copy(
                status = GatewayStatus.ERROR,
                errorMessage = message,
            )
        }
        addLog("[andClaw] $message")
    }

    fun setStoppedNotice(message: String): Boolean {
        val applied = synchronized(startupAttemptLock) {
            if (gatewayAttemptSnapshot.status != GatewayStatus.STOPPED) {
                false
            } else {
                _gatewayState.value = _gatewayState.value.copy(errorMessage = message)
                true
            }
        }
        if (applied) {
            addLog("[andClaw] $message")
        }
        return applied
    }

    fun clearStoppedNotice() {
        synchronized(startupAttemptLock) {
            if (gatewayAttemptSnapshot.status == GatewayStatus.STOPPED) {
                _gatewayState.value = _gatewayState.value.copy(errorMessage = null)
            }
        }
    }

    suspend fun probeGatewayHealth(timeoutMs: Long = 8_000L): Boolean {
        val state = _gatewayState.value
        if (state.status != GatewayStatus.RUNNING) return false
        // startup 진행 중 (dashboardReady=false)이면 healthy로 간주 — 아직 HTTP 응답 불가 상태
        if (!state.dashboardReady) return true
        return probeGatewayHealthDirect(timeoutMs)
    }

    /**
     * HTTP 요청 없이 프로세스 존재 + 포트 점유 여부만으로 헬스 판정.
     * proot 환경에서 AI 처리 중 이벤트 루프 포화로 HTTP 응답이 지연되는 문제를 우회한다.
     */
    fun probeGatewayHealthLightweight(): Boolean {
        val state = _gatewayState.value
        if (state.status != GatewayStatus.RUNNING) return false
        if (!state.dashboardReady) return true
        val pid = state.pid ?: return false
        // 프로세스 존재 확인
        if (!File("/proc/$pid").exists()) return false
        // /proc/net 접근 권한과 무관하게 실제 엔드포인트 점유를 확인한다.
        return GatewayPortProbe.probe(GATEWAY_PORT) == PortOccupancy.BUSY
    }

    suspend fun probeGatewayHealthDirect(timeoutMs: Long = 8_000L): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                GatewayWsClient(prorootManager, gatewayUsesTls).probeGatewayHealth(timeoutMs)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * OpenClaw 게이트웨이를 시작한다.
     *
     * @param apiProvider AI 모델 공급자 (anthropic, openai, openrouter)
     * @param apiKey API 키
     * @param selectedModel 사용자가 선택한 모델 ID (빈 문자열이면 기본값 사용)
     * @param runtimeOverride 고정된 전환 시도에서 사용할 실행 런타임. null이면 현재 선택값을 한 번 캡처한다.
     */
    fun start(
        apiProvider: String = "",
        apiKey: String = "",
        selectedModel: String = "",
        selectedModels: List<ModelSelectionEntry> = emptyList(),
        primaryModelId: String = "",
        openAiCompatibleBaseUrl: String = "",
        ollamaBaseUrl: String = "",
        channelConfig: ChannelConfig = ChannelConfig(),
        modelReasoning: Boolean = false,
        modelImages: Boolean = false,
        modelContext: Int = 200000,
        modelMaxOutput: Int = 4096,
        braveSearchApiKey: String = "",
        applyMemorySearchConfig: Boolean = true,
        memorySearchEnabled: Boolean = true,
        memorySearchProvider: String = DEFAULT_MEMORY_SEARCH_PROVIDER,
        memorySearchApiKey: String = "",
        survivorMetadata: GatewaySurvivorMetadata? = null,
        probePhase: String = "gateway-start",
        openAiConnectionMode: OpenAiConnectionMode = OpenAiConnectionMode.CODEX_SUBSCRIPTION,
        runtimeOverride: ExecutionRuntime? = null,
    ): Unit = synchronized(stopLock) startLocked@ {
        val runtimeSnapshot = runtimeOverride ?: prorootManager.selectedRuntime
        // STARTING 판단과 generation 소유권 생성을 한 snapshot 전환으로 묶는다.
        // duplicate START는 전환 전이면 startup generation에, 전환 후면 running generation에 합류한다.
        val attempt = beginStartupAttemptIfAllowed(runtimeSnapshot) ?: return@startLocked
        val retainedSurvivor = survivorMetadata?.takeUnless {
            it.gatewayTreeReceipt != null && it.gatewayTreeReceipt == lastReleasedGatewayTreeReceipt
        }
        attempt.pendingSurvivor = retainedSurvivor

        val normalizedMemorySearchProvider = normalizeMemorySearchProvider(memorySearchProvider)
        val normalizedMemorySearchApiKey = memorySearchApiKey.trim()
        val effectiveApiKey = if (
            apiProvider == "openai" &&
            !OpenAiCanonicalRuntimeState.launchPolicy(openAiConnectionMode).injectOpenAiApiKey
        ) {
            ""
        } else {
            apiKey
        }

        lastChannelConfig = channelConfig
        lastApiProvider = apiProvider
        lastApiKey = effectiveApiKey
        lastBraveSearchApiKey = braveSearchApiKey
        if (applyMemorySearchConfig) {
            lastMemorySearchEnabled = memorySearchEnabled
            lastMemorySearchProvider = normalizedMemorySearchProvider
            lastMemorySearchApiKey = normalizedMemorySearchApiKey
        }

        scope?.cancel()
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        addLog("[andClaw] Starting gateway...")

        val attemptJob = newScope.launch(start = CoroutineStart.LAZY) {
            var launchedProcess: Process? = null
            var launchedOwnership: GatewayProcessOwnership? = null
            var localOutputJob: Job? = null
            var localUptimeJob: Job? = null
            var localReadinessJob: Job? = null
            var launchedPid: Int? = null

            suspend fun ensureStartupAttemptStillValid() {
                currentCoroutineContext().ensureActive()
                attempt.commands.ensureActive()
                if (currentStartupAttempt(attempt.generation) !== attempt) {
                    throw kotlinx.coroutines.CancellationException("Startup attempt invalidated")
                }
            }

            try {
                val proofRequired = retainedSurvivor?.let {
                    it.requiresGatewayTreeProof || it.gatewayTreeReceipt != null
                } == true
                var previousBootRetired = false
                if (proofRequired) {
                    val metadata = checkNotNull(retainedSurvivor)
                    synchronized(startupAttemptLock) {
                        check(gatewayAttemptSnapshot.startupAttempt === attempt)
                        startTime = metadata.launchedAtEpochMs
                        gatewayAttemptSnapshot = gatewayAttemptSnapshot.copy(
                            runningAttempt = metadata.runtime?.let {
                                RunningAttempt(attempt.generation, it, metadata.launchedAtEpochMs)
                            },
                        )
                        _gatewayState.value = _gatewayState.value.copy(
                            pid = metadata.pid.takeIf { it > 0 }, requiresGatewayTreeProof = true,
                            gatewayTreeReceipt = metadata.gatewayTreeReceipt,
                        )
                    }
                    previousBootRetired = prorootManager.validateRequiredGatewayProcess(
                        metadata.pid, checkNotNull(metadata.gatewayTreeReceipt),
                    )
                    if (previousBootRetired) {
                        ensureStartupAttemptStillValid()
                        synchronized(startupAttemptLock) {
                            check(gatewayAttemptSnapshot.startupAttempt === attempt)
                            lastReleasedGatewayTreeReceipt = metadata.gatewayTreeReceipt
                            attempt.pendingSurvivor = null
                            startTime = 0L
                            gatewayAttemptSnapshot = gatewayAttemptSnapshot.copy(runningAttempt = null)
                            _gatewayState.value = _gatewayState.value.copy(
                                pid = null, requiresGatewayTreeProof = false, gatewayTreeReceipt = null,
                            )
                        }
                    }
                }
                prorootManager.awaitPreviousStartupCommands()
                ensureStartupAttemptStillValid()
                val survivorPidAlive = !previousBootRetired && retainedSurvivor?.let { metadata ->
                    if (proofRequired) prorootManager.isRequiredGatewayProcessLive(
                        metadata.pid, checkNotNull(metadata.gatewayTreeReceipt),
                    ) else metadata.pid > 0 && File("/proc/${metadata.pid}").exists()
                } == true
                val survivorHealthy = if (survivorPidAlive) {
                    probeGatewayHealthDirect(timeoutMs = 2_500L)
                } else {
                    false
                }
                if (
                    shouldReattachGatewaySurvivor(
                        metadata = retainedSurvivor,
                        pidAlive = survivorPidAlive,
                        healthCheckPassed = survivorHealthy,
                    )
                ) {
                    ensureStartupAttemptStillValid()
                    val reattachedMetadata = checkNotNull(retainedSurvivor)
                    val survivorRuntime = restoreRunningExecutionRuntimeFromSurvivor(
                        metadata = reattachedMetadata,
                        expectedStartupGeneration = attempt.generation,
                    )
                    addLog(
                        "[andClaw] Reattached to surviving gateway " +
                            "(PID: ${reattachedMetadata.pid}, runtime: ${survivorRuntime.storageValue})",
                    )
                    startPairingObserver()
                    return@launch
                }

                val runtimeAvailable = prorootManager.isRuntimeAvailable(runtimeSnapshot)
                ensureStartupAttemptStillValid()
                if (!runtimeAvailable) {
                    val runtimeUnavailableMessage =
                        "Selected runtime (${runtimeSnapshot.storageValue}) is not available."
                    throw IllegalStateException(runtimeUnavailableMessage)
                }

                var retirementDeadline = 0L
                var retirementRetries = 0
                while (true) {
                    try {
                        prorootManager.cleanupPreviousGatewayProcesses()
                        break
                    } catch (deferred: GatewayReceiptDeferred) {
                        addLog("[andClaw] Previous Gateway proof deferred: ${deferred.proof} (supervisor=${deferred.supervisorPid}).")
                        val now = SystemClock.elapsedRealtime()
                        if (retirementRetries == 0) retirementDeadline = now + 1_500L
                        if (deferred.proof == GatewayReceiptProof.PROOF_CHANGED || retirementRetries == 2 ||
                            now >= retirementDeadline
                        ) throw deferred
                        retirementRetries++
                        // The scan releases native admission before waiting. Revalidate
                        // the receipt and kernel exclusion on each bounded attempt.
                        delay(150L)
                        ensureStartupAttemptStillValid()
                    }
                }
                ensureStartupAttemptStillValid()
                val previousTree = if (proofRequired) null else LegacyGatewayTree.capture(attempt.pendingSurvivor?.pid)
                attempt.commands.commitIfActive { ensurePatchFile() }
                val legacyStopRequested = !proofRequired && requestPriorGatewayStop(
                    prorootManager.nativeHardlinkCompatibleRuntime(attempt.pendingSurvivor?.runtime ?: runtimeSnapshot),
                    attempt.commands,
                )
                ensureStartupAttemptStillValid()
                if (previousTree != null) {
                    check(legacyStopRequested && previousTree.awaitExit(
                        GATEWAY_GRACEFUL_STOP_TIMEOUT_MS + GATEWAY_FORCE_STOP_TIMEOUT_MS,
                    )) { "Previous Gateway survivor tree termination could not be confirmed." }
                }
                check(proofRequired || !attempt.hasPendingSurvivor()) {
                    "Previous Gateway survivor termination could not be confirmed."
                }
                check(waitForPortReleaseGracefully(GATEWAY_PORT, 2_500L)) {
                    "Gateway port $GATEWAY_PORT release could not be confirmed before startup."
                }
                synchronized(startupAttemptLock) {
                    check(gatewayAttemptSnapshot.startupAttempt === attempt)
                    attempt.pendingSurvivor = null
                    if (proofRequired) {
                        lastReleasedGatewayTreeReceipt = retainedSurvivor?.gatewayTreeReceipt
                        startTime = 0L
                        gatewayAttemptSnapshot = gatewayAttemptSnapshot.copy(runningAttempt = null)
                        _gatewayState.value = _gatewayState.value.copy(
                            pid = null, requiresGatewayTreeProof = false, gatewayTreeReceipt = null,
                        )
                    }
                }

                ensureStartupAttemptStillValid()
                attempt.commands.commitIfActive {
                    // 패치 파일과 기존 사용자 환경을 게이트웨이 시작 전에 준비한다.
                    ensureCodexAppServerDiagnosticsWrapper()
                    ensureProfileEnvVars()
                    cleanupStalePidCacheDirs()
                }
                ensureStartupAttemptStillValid()

                attempt.commands.commitIfActive {
                    invalidateCompileCacheIfVersionChanged()
                }
                ensureStartupAttemptStillValid()

                attempt.commands.commitIfActive {
                    // A pre-dashboard install can have saved choices before its very first start.
                    // Once a config exists, even an intentionally empty selection is authoritative.
                    val firstStart = !File(prorootManager.rootfsDir, "root/.openclaw/openclaw.json").exists()
                    if (firstStart && (selectedModels.isNotEmpty() || selectedModel.isNotBlank())) {
                        ensureOpenClawConfig(
                            apiProvider = apiProvider,
                            openAiConnectionMode = openAiConnectionMode,
                            apiKey = effectiveApiKey,
                            selectedModel = selectedModel,
                            selectedModels = selectedModels,
                            primaryModelId = primaryModelId,
                            openAiCompatibleBaseUrl = openAiCompatibleBaseUrl,
                            ollamaBaseUrl = ollamaBaseUrl,
                            modelReasoning = modelReasoning,
                            modelImages = modelImages,
                            modelContext = modelContext,
                            modelMaxOutput = modelMaxOutput,
                            memorySearchEnabled = memorySearchEnabled.takeIf { applyMemorySearchConfig },
                            memorySearchProvider = normalizedMemorySearchProvider.takeIf { applyMemorySearchConfig },
                            memorySearchApiKey = normalizedMemorySearchApiKey.takeIf { applyMemorySearchConfig },
                        )
                    }
                    val dashboard = ensureDashboardConfig()
                    if (firstStart && (channelConfig.telegramEnabled || channelConfig.discordEnabled)) {
                        ensureChannelConfig(channelConfig)
                    } else {
                        lastChannelConfig = dashboardChannelCredentials(dashboard, channelConfig)
                    }
                }
                ensureStartupAttemptStillValid()

                attempt.commands.commitIfActive {
                    prorootManager.prepareRuntime(runtimeSnapshot)
                    prorootManager.prepareRootfsTemporaryDirectories()
                    prorootManager.reconcileNativeHardlinkMetadata(runtimeSnapshot)
                    val osReleaseRepair = runCatching { prorootManager.repairRootfsOsReleaseFiles() }.getOrNull()
                    if (osReleaseRepair?.changed == true) {
                        addLog("[andClaw] Rootfs OS release repaired before gateway start: ${osReleaseRepair.diagnosticSummary()}")
                    }
                }
                ensureStartupAttemptStillValid()
                runOpenClawStartupMigrationMaintenanceIfNeeded(runtimeSnapshot, attempt.commands)
                ensureStartupAttemptStillValid()
                val isolatedCodexRuntime = prorootManager.prepareIsolatedCodexRuntime()
                ensureStartupAttemptStillValid()

                // proot/proroot 명령어 구성
                val cmd = prorootManager.buildGatewayCommand(runtimeSnapshot)

                // 환경변수 구성 (API 키 포함)
                val extraEnv = buildMap {
                    put("HOME", "/root")
                    put("PATH", "${prorootManager.codexAppServerPathDir}:/usr/local/bin:/usr/bin:/bin")
                    put("LANG", "C.UTF-8")
                    put("UV_USE_IO_URING", "0")
                    put("OPENCLAW_NO_RESPAWN", "1")
                    put("ANDCLAW_OPENCLAW_OWNERSHIP_DIAGNOSTICS", "1")
                    put("OPENCLAW_GATEWAY_STARTUP_TRACE", "1")
                    put("OPENCLAW_DISABLE_BONJOUR", "1")
                    put("PLAYWRIGHT_BROWSERS_PATH", "/root/.cache/ms-playwright")
                    put("RUST_LOG", ProrootManager.CODEX_RUST_LOG_FILTER)
                    put("RUST_BACKTRACE", "1")
                    val prorootGatewayLog = ProrootGatewayLog.hostFile(prorootManager.rootfsDir).absolutePath
                    put("PROROOT_LOG_APPEND", prorootGatewayLog)
                    put("PROROOT_STUB_LOG", prorootGatewayLog)
                    put("PROROOT_STUB_BLOCK_TARGET_SECCOMP", "1")
                    put("PROROOT_STUB_PRESERVE_SIGSEGV", "1")
                    put("PROROOT_NO_NEW_PRIVS", "1")
                    put("OPENCLAW_CODEX_APP_SERVER_BIN", ensureCodexAppServerCommand())
                    put("OPENCLAW_CODEX_APP_SERVER_MODE", CODEX_APP_SERVER_MODE)
                    put("OPENCLAW_CODEX_APP_SERVER_APPROVAL_POLICY", CODEX_APP_SERVER_APPROVAL_POLICY)
                    put("OPENCLAW_CODEX_APP_SERVER_SANDBOX", ProrootManager.codexAppServerSandbox)
                    if (isolatedCodexRuntime != null) put("ANDCLAW_CODEX_VM_RUNTIME", isolatedCodexRuntime)
                    put(
                        "OPENCLAW_CODEX_APP_SERVER_ARGS",
                        ProrootManager.codexAppServerArgs.joinToString(" "),
                    )

                    putAll(
                        providerAuthEnv(
                            apiProvider = apiProvider,
                            apiKey = effectiveApiKey,
                            openAiConnectionMode = openAiConnectionMode,
                        ),
                    )

                    // Brave Search API 키
                    if (braveSearchApiKey.isNotBlank()) {
                        put("BRAVE_API_KEY", braveSearchApiKey)
                    }
                    if (applyMemorySearchConfig &&
                        memorySearchEnabled &&
                        supportsMemorySearchRemoteApiKey(normalizedMemorySearchProvider) &&
                        normalizedMemorySearchApiKey.isNotBlank()
                    ) {
                        put("MEMORY_SEARCH_API_KEY", normalizedMemorySearchApiKey)
                    }

                    // OpenClaw 버전을 환경변수로 전달 (minHostVersion 체크용)
                    val openclawVersion = readInstalledOpenClawVersion()
                    if (!openclawVersion.isNullOrBlank()) {
                        put("OPENCLAW_VERSION", openclawVersion)
                    }

                    if (probePhase.isNotBlank()) {
                        put("PROROOT_PROBE_PHASE", probePhase)
                    }

                    // 채널 봇 토큰
                    if (lastChannelConfig.telegramBotToken.isNotBlank()) {
                        put("TELEGRAM_BOT_TOKEN", lastChannelConfig.telegramBotToken)
                    }
                    if (lastChannelConfig.discordBotToken.isNotBlank()) {
                        put("DISCORD_BOT_TOKEN", lastChannelConfig.discordBotToken)
                    }
                }
                val env = prorootManager.buildEnvironment(extraEnv, runtimeSnapshot)
                val gatewayConfig = JSONObject(
                    File(prorootManager.rootfsDir, "root/.openclaw/openclaw.json").readText(),
                ).optJSONObject("gateway")
                val startupUsesTls = gatewayConfig?.optJSONObject("tls")?.optBoolean("enabled") == true
                val startupAuthToken = gatewayConfig?.optJSONObject("auth")?.optString("token", "").orEmpty()

                // 프로세스 시작
                val pb = ProcessBuilder(cmd).redirectErrorStream(true)
                applyGatewayProcessEnvironment(
                    processEnvironment = pb.environment(),
                    launchEnvironment = env,
                    apiProvider = apiProvider,
                    openAiConnectionMode = openAiConnectionMode,
                )

                addLog("[andClaw] Command: ${cmd.joinToString(" ")}")

                ensureStartupAttemptStillValid()
                val acceptedProcess = synchronized(startupAttemptLock) {
                    if (
                        gatewayAttemptSnapshot.startupAttempt !== attempt ||
                        gatewayAttemptSnapshot.status != GatewayStatus.STARTING
                    ) {
                        null
                    } else {
                        val owned = prorootManager.launchGatewayProcess(pb)
                        val startedProcess = checkNotNull(owned.process)
                        launchedOwnership = owned
                        gatewayOwnership = owned
                        val gatewayStartedAtElapsedMs = SystemClock.elapsedRealtime()
                        launchedProcess = startedProcess
                        runCatching { startedProcess.outputStream.close() }
                        process = startedProcess
                        attempt.pendingSurvivor = null
                        startTime = System.currentTimeMillis()
                        gatewayUsesTls = startupUsesTls
                        launchedPid = owned.pid
                        _gatewayState.value = _gatewayState.value.copy(
                            status = GatewayStatus.STARTING,
                            uptime = 0L,
                            pid = launchedPid,
                            requiresGatewayTreeProof = true,
                            gatewayTreeReceipt = owned.receipt.name,
                            dashboardReady = false,
                            gatewayStartedAtElapsedMs = gatewayStartedAtElapsedMs,
                        )
                        startedProcess
                    }
                } ?: throw kotlinx.coroutines.CancellationException(
                    "Gateway stop overtook process launch",
                )
                addLog("[andClaw] Gateway process started (PID: ${_gatewayState.value.pid ?: "?"})")

                // stdout/stderr 스트림 읽기
                localOutputJob = newScope.launch {
                    readProcessOutput(acceptedProcess, attempt)
                }
                outputJob = localOutputJob

                localReadinessJob = newScope.launch {
                    // Bind the response to this process's listener, not an unrelated occupied port.
                    attempt.listenerBound.await()
                    val readinessClient = GatewayWsClient(prorootManager, startupUsesTls)
                    while (isActive && acceptedProcess.isAlive &&
                        currentStartupAttempt(attempt.generation) === attempt
                    ) {
                        val remainingMs = if (attempt.runtime == ExecutionRuntime.PROROOT) {
                            gatewayStartupDeadlineElapsedMs(_gatewayState.value) - SystemClock.elapsedRealtime()
                        } else {
                            2_000L
                        }
                        if (remainingMs <= 0L) return@launch
                        if (readinessClient.probeGatewayReadiness(startupAuthToken, minOf(2_000L, remainingMs)) &&
                            acceptedProcess.isAlive && publishRunningAttempt(attempt)
                        ) {
                            addLog("[andClaw] Gateway is ready!")
                            return@launch
                        }
                        delay(minOf(1_000L, remainingMs))
                    }
                }

                // uptime 카운터
                localUptimeJob = newScope.launch {
                    while (isActive) {
                        delay(1000)
                        val uptime = (System.currentTimeMillis() - startTime) / 1000
                        _gatewayState.value = _gatewayState.value.copy(uptime = uptime)
                    }
                }
                uptimeJob = localUptimeJob

                // 프로세스 종료 대기
                val exitCode = withContext(Dispatchers.IO) {
                    acceptedProcess.waitFor()
                }

                localReadinessJob?.cancel()
                localUptimeJob?.cancel()
                val ownsAttempt = synchronized(startupAttemptLock) {
                    val current = gatewayAttemptSnapshot
                    val ownsGeneration =
                        current.startupAttempt === attempt ||
                            current.runningAttempt?.generation == attempt.generation
                    if (
                        ownsGeneration &&
                        (current.status == GatewayStatus.RUNNING ||
                            current.status == GatewayStatus.STARTING)
                    ) {
                        gatewayAttemptSnapshot = GatewayAttemptSnapshot(
                            status = GatewayStatus.ERROR,
                            runningAttempt = current.runningAttempt ?: RunningAttempt(
                                generation = attempt.generation,
                                runtime = attempt.runtime,
                                startedAtEpochMs = startTime.takeIf { it > 0L },
                            ),
                        )
                        _gatewayState.value = _gatewayState.value.copy(
                            status = GatewayStatus.ERROR,
                            errorMessage = "Process terminated unexpectedly (exit: $exitCode)",
                        )
                    }
                    ownsGeneration
                }
                if (ownsAttempt) {
                    addLog("[andClaw] Gateway process exited (exit code: $exitCode)")
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // 정상적인 취소 (재시작 등)
                // 단, 취소 시 이미 띄운 프로세스가 살아있으면 명시적으로 정리해서 포트 점유를 방지한다.
                localOutputJob?.cancel()
                localUptimeJob?.cancel()
                localReadinessJob?.cancel()
                val cancelledProcess = launchedProcess
                val cancelledOwnership = launchedOwnership
                var cancellationTerminationConfirmed = cancelledProcess == null ||
                    (cancelledOwnership?.terminate() == true &&
                        waitForPortReleaseGracefully(GATEWAY_PORT, GATEWAY_FORCE_STOP_TIMEOUT_MS))
                if (cancellationTerminationConfirmed && cancelledProcess != null) {
                    synchronized(startupAttemptLock) {
                        if (process === cancelledProcess && gatewayAttemptSnapshot.status != GatewayStatus.STOPPING) {
                            if (gatewayOwnership === cancelledOwnership && cancelledOwnership?.release() == true) {
                                lastReleasedGatewayTreeReceipt = cancelledOwnership.receipt.name
                                gatewayOwnership = null
                                process = null
                                clearRunningAttempt(attempt.generation)
                                _gatewayState.value = _gatewayState.value.copy(
                                    pid = null, requiresGatewayTreeProof = false, gatewayTreeReceipt = null,
                                )
                            } else {
                                cancellationTerminationConfirmed = false
                            }
                        }
                    }
                }
                if (!cancellationTerminationConfirmed && cancelledProcess != null) {
                    synchronized(startupAttemptLock) {
                        if (process === cancelledProcess && _gatewayState.value.pid == launchedPid &&
                            gatewayAttemptSnapshot.status != GatewayStatus.STOPPING
                        ) {
                            gatewayAttemptSnapshot = GatewayAttemptSnapshot(
                                status = GatewayStatus.ERROR,
                                runningAttempt = RunningAttempt(
                                    generation = attempt.generation,
                                    runtime = attempt.runtime,
                                    startedAtEpochMs = startTime.takeIf { it > 0L },
                                ),
                            )
                            _gatewayState.value = _gatewayState.value.copy(
                                status = GatewayStatus.ERROR,
                                errorMessage = "Gateway termination could not be confirmed.",
                            )
                        }
                    }
                }
                clearStartupAttempt(attempt)
            } catch (e: Exception) {
                synchronized(startupAttemptLock) {
                    if (
                        gatewayAttemptSnapshot.startupAttempt === attempt ||
                        gatewayAttemptSnapshot.runningAttempt?.generation == attempt.generation
                    ) {
                        addLog("[andClaw] Error: ${e.message}")
                        val ownsLaunchedProcess =
                            launchedProcess != null &&
                                process === launchedProcess &&
                                _gatewayState.value.pid == launchedPid
                        val deferred = e as? GatewayReceiptDeferred
                        attempt.deferredGatewayRetirement = deferred
                        val retainedNative = attempt.pendingSurvivor?.takeIf {
                            it.requiresGatewayTreeProof || it.gatewayTreeReceipt != null
                        }
                        if (!ownsLaunchedProcess && retainedNative != null) startTime = retainedNative.launchedAtEpochMs
                        gatewayAttemptSnapshot = GatewayAttemptSnapshot(
                            status = GatewayStatus.ERROR,
                            runningAttempt = if (ownsLaunchedProcess) {
                                RunningAttempt(
                                    generation = attempt.generation,
                                    runtime = attempt.runtime,
                                    startedAtEpochMs = startTime.takeIf { it > 0L },
                                )
                            } else if (retainedNative != null) {
                                retainedNative.runtime?.let {
                                    RunningAttempt(attempt.generation, it, retainedNative.launchedAtEpochMs)
                                }
                            } else {
                                null
                            },
                        )
                        _gatewayState.value = _gatewayState.value.copy(
                            status = GatewayStatus.ERROR,
                            errorMessage = e.message,
                            pid = when {
                                ownsLaunchedProcess -> _gatewayState.value.pid
                                retainedNative != null -> retainedNative.pid.takeIf { it > 0 }
                                else -> deferred?.supervisorPid
                            },
                            requiresGatewayTreeProof = ownsLaunchedProcess || retainedNative != null || deferred != null,
                            gatewayTreeReceipt = when {
                                ownsLaunchedProcess -> _gatewayState.value.gatewayTreeReceipt
                                retainedNative != null -> retainedNative.gatewayTreeReceipt
                                else -> deferred?.receiptName
                            },
                        )
                    }
                }
            } finally {
                localReadinessJob?.cancel()
                if (startupJob === currentCoroutineContext()[Job]) {
                    startupJob = null
                }
                if (outputJob === localOutputJob) {
                    outputJob = null
                }
                if (uptimeJob === localUptimeJob) {
                    uptimeJob = null
                }
                val finishedProcess = launchedProcess
                if (finishedProcess != null && !finishedProcess.isAlive) {
                    clearTerminatedOwnedProcess(
                        finishedProcess = finishedProcess,
                        expectedPid = launchedPid,
                        generation = attempt.generation,
                    )
                }
            }
        }
        startupJob = attemptJob
        attempt.commands.bindJob(attemptJob)
        attemptJob.invokeOnCompletion {
            attempt.commands.finishWork()
            synchronized(startupAttemptLock) {
                if (startupWriter === attempt && attempt.commands.isQuiescent() && !attempt.hasPendingSurvivor()) {
                    startupWriter = null
                }
            }
        }
        attemptJob.start()
    }

    internal fun clearTerminatedOwnedProcess(
        finishedProcess: Process,
        expectedPid: Int?,
        generation: Long,
    ): Boolean = synchronized(startupAttemptLock) {
        val current = gatewayAttemptSnapshot
        val ownsGeneration =
            current.startupAttempt?.generation == generation ||
                current.runningAttempt?.generation == generation
        if (
            finishedProcess.isAlive ||
            process !== finishedProcess ||
            _gatewayState.value.pid != expectedPid ||
            !ownsGeneration ||
            current.status == GatewayStatus.STOPPING ||
            gatewayOwnership?.takeIf { it.process === finishedProcess }?.terminationConfirmed() != true ||
            GatewayPortProbe.probe(GATEWAY_PORT) != PortOccupancy.FREE ||
            gatewayOwnership?.release() != true
        ) {
            return@synchronized false
        }
        lastReleasedGatewayTreeReceipt = gatewayOwnership?.receipt?.name
        gatewayOwnership = null
        process = null
        startTime = 0L
        gatewayAttemptSnapshot = current.copy(
            startupAttempt = null,
            runningAttempt = null,
        )
        _gatewayState.value = _gatewayState.value.copy(
            pid = null, requiresGatewayTreeProof = false, gatewayTreeReceipt = null,
        )
        true
    }

    /**
     * 게이트웨이 프로세스를 중지한다.
     */
    /**
     * 게이트웨이 시작과 동시에 headless_shell을 랜덤 포트로 미리 띄운다.
     * 목적: 공유 라이브러리(265MB headless_shell + ICU 등)를 OS 페이지 캐시에 올려놓는 것.
     * OpenClaw 브라우저 확장이 CDP 포트 18800으로 자체 Chrome을 시작할 때,
     * 라이브러리가 이미 캐시에 있어 8초 내에 CDP ready가 가능해진다.
     * "browser control service ready" 감지 시 이 프로세스를 kill하여 자원을 반환한다.
     */
    private fun preWarmChromium() {
        if (chromiumPreWarmProcess?.isAlive == true) return

        val chromiumPath = prorootManager.detectChromiumExecutableProotPath()
        if (chromiumPath == null) {
            addLog("[andClaw] Chromium pre-warm skipped: headless_shell not found")
            return
        }

        try {
            // headless_shell을 포트 없이 실행 — 라이브러리(265MB)를 OS 페이지 캐시에 올리는 게 목적.
            // 포트를 안 쓰므로 OpenClaw과 충돌 없음. gateway ready 후 kill.
            val cmd = prorootManager.buildProrootArgvCommand(
                listOf(chromiumPath) + ANDROID_CHROMIUM_EXTRA_ARGS + listOf(
                    "--user-data-dir=$BROWSER_PREWARM_USER_DATA_DIR",
                    "--disable-gpu", "--disable-software-rasterizer",
                    "--no-sandbox", "--headless=new",
                )
            )
            val env = prorootManager.buildEnvironment(mapOf(
                "HOME" to "/root",
                "PATH" to "/usr/local/bin:/usr/bin:/bin",
                "UV_USE_IO_URING" to "0",
            ))
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment().putAll(env)
            chromiumPreWarmProcess = prorootManager.startNativeProcess(pb)
            runCatching { chromiumPreWarmProcess?.outputStream?.close() }
            // stderr/stdout drain (pipe 버퍼 포화 방지)
            Thread {
                runCatching {
                    chromiumPreWarmProcess?.inputStream?.use { it.readBytes() }
                }
            }.apply { isDaemon = true }.start()
            addLog("[andClaw] Chromium pre-warm started (library cache warming)")
        } catch (e: Exception) {
            addLog("[andClaw] Chromium pre-warm failed: ${e.message}")
        }
    }

    private fun stopPreWarmedChromium() {
        chromiumPreWarmProcess?.let { proc ->
            if (proc.isAlive) {
                proc.destroyForcibly()
                runCatching { proc.waitFor(2, TimeUnit.SECONDS) }
            }
            // proroot-bin fork 자식(headless_shell)이 orphan으로 남을 수 있다.
            // pre-warm 전용 user-data-dir로 식별하여 kill한다.
            killProcessesByCommandPattern("chromium-prewarm")
            addLog("[andClaw] Chromium pre-warm stopped (libraries cached)")
        }
        chromiumPreWarmProcess = null
    }

    /** cmdline에 pattern이 포함된 우리 앱 프로세스를 모두 kill한다. */
    private fun killProcessesByCommandPattern(pattern: String) {
        val myUid = android.os.Process.myUid()
        val procDir = java.io.File("/proc")
        procDir.listFiles()?.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            runCatching {
                val status = java.io.File(dir, "status").readText()
                val uid = status.lineSequence()
                    .firstOrNull { it.startsWith("Uid:") }
                    ?.split("\\s+".toRegex())?.getOrNull(1)?.toIntOrNull()
                if (uid != myUid) return@forEach

                val cmdline = java.io.File(dir, "cmdline").readBytes()
                    .toString(Charsets.UTF_8).replace('\u0000', ' ')
                if (cmdline.contains(pattern)) {
                    android.os.Process.killProcess(pid)
                }
            }
        }
    }

    fun stop(survivorMetadata: GatewaySurvivorMetadata? = null): ProcessStopResult {
        registerServiceStopRequest()
        return stopWithEngineRecoveryOwner(survivorMetadata, recoveryOwner = null)
    }

    private fun stopWithEngineRecoveryOwner(
        survivorMetadata: GatewaySurvivorMetadata?,
        recoveryOwner: ScopedEngineRecovery?,
    ): ProcessStopResult = synchronized(stopLock) {
        val recoveryWriter = synchronized(startupAttemptLock) {
            scopedEngineRecovery?.takeUnless { it === recoveryOwner }
        }
        if (recoveryWriter != null) {
            val commandsStopped = recoveryWriter.commands.cancelCommand()
            if (!commandsStopped || !recoveryWriter.commands.awaitQuiescent(2_000L)) {
                synchronized(startupAttemptLock) {
                    gatewayAttemptSnapshot = gatewayAttemptSnapshot.copy(status = GatewayStatus.ERROR)
                    _gatewayState.value = _gatewayState.value.copy(
                        status = GatewayStatus.ERROR,
                        errorMessage = "Engine recovery writer termination could not be confirmed.",
                    )
                }
                return@synchronized ProcessStopResult.TERMINATION_UNCONFIRMED
            }
            synchronized(startupAttemptLock) {
                if (scopedEngineRecovery === recoveryWriter) scopedEngineRecovery = null
            }
        }
        val stopClaim = synchronized(startupAttemptLock) {
            var pendingSurvivor = startupWriter?.pendingSurvivor ?: survivorMetadata?.takeIf {
                process == null && _gatewayState.value.pid == null &&
                    !_gatewayState.value.requiresGatewayTreeProof && _gatewayState.value.gatewayTreeReceipt == null
            }
            var currentState = _gatewayState.value.let { state ->
                state.copy(
                    pid = state.pid ?: pendingSurvivor?.pid?.takeIf { it > 0 },
                    requiresGatewayTreeProof = state.requiresGatewayTreeProof ||
                        pendingSurvivor?.let { it.requiresGatewayTreeProof || it.gatewayTreeReceipt != null } == true,
                    gatewayTreeReceipt = state.gatewayTreeReceipt ?: pendingSurvivor?.gatewayTreeReceipt,
                )
            }
            val managedProcess = process
            var ownershipUnconfirmed = false
            if (gatewayOwnership == null) {
                try {
                    gatewayOwnership = if (currentState.requiresGatewayTreeProof || currentState.gatewayTreeReceipt != null) {
                        val receipt = checkNotNull(currentState.gatewayTreeReceipt)
                        if (prorootManager.validateRequiredGatewayProcess(currentState.pid ?: 0, receipt)) {
                            lastReleasedGatewayTreeReceipt = receipt
                            pendingSurvivor = null
                            startTime = 0L
                            gatewayAttemptSnapshot = gatewayAttemptSnapshot.copy(runningAttempt = null)
                            currentState = currentState.copy(
                                pid = null, requiresGatewayTreeProof = false, gatewayTreeReceipt = null,
                            )
                            null
                        } else {
                            prorootManager.recoverRequiredGatewayProcess(checkNotNull(currentState.pid), receipt)
                        }
                    } else {
                        currentState.pid?.let { prorootManager.recoverGatewayProcess(it) }
                    }
                } catch (_: Exception) {
                    ownershipUnconfirmed = true
                }
            }
            if (currentState.requiresGatewayTreeProof || currentState.gatewayTreeReceipt != null) {
                ownershipUnconfirmed = ownershipUnconfirmed || gatewayOwnership == null ||
                    gatewayOwnership?.receipt?.name != currentState.gatewayTreeReceipt
            }
            val runningAttempt = gatewayAttemptSnapshot.runningAttempt
                ?: startupWriter
                    ?.takeIf { managedProcess != null ||
                        (currentState.pid != null && !currentState.requiresGatewayTreeProof) ||
                        pendingSurvivor?.runtime != null
                    }
                    ?.let { attempt ->
                        RunningAttempt(
                            generation = attempt.generation,
                            runtime = if (managedProcess != null) attempt.runtime
                                else pendingSurvivor?.runtime ?: attempt.runtime,
                            startedAtEpochMs = startTime.takeIf { it > 0L }
                                ?: pendingSurvivor?.launchedAtEpochMs,
                        )
                    }
                ?: pendingSurvivor?.let { metadata ->
                    metadata.runtime?.let { RunningAttempt(startupAttemptGeneration, it, metadata.launchedAtEpochMs) }
                }
            val alreadyStopped =
                gatewayAttemptSnapshot.status == GatewayStatus.STOPPED &&
                    managedProcess == null &&
                    startupWriter == null &&
                    currentState.pid == null && !currentState.requiresGatewayTreeProof && currentState.gatewayTreeReceipt == null
            startupWriter?.commands?.invalidate()
            startupAttemptGeneration += 1
            gatewayAttemptSnapshot = GatewayAttemptSnapshot(
                status = if (alreadyStopped) GatewayStatus.STOPPED else GatewayStatus.STOPPING,
                runningAttempt = runningAttempt,
            )
            if (!alreadyStopped) {
                _gatewayState.value = currentState.copy(status = GatewayStatus.STOPPING)
            }
            StopClaim(
                state = currentState,
                process = managedProcess,
                ownership = gatewayOwnership,
                ownershipUnconfirmed = ownershipUnconfirmed,
                runningAttempt = runningAttempt,
                alreadyStopped = alreadyStopped,
                startupWriter = startupWriter,
            )
        }
        val currentState = stopClaim.state
        val managedProcess = stopClaim.process
        val runningAttempt = stopClaim.runningAttempt
        val alreadyStopped = stopClaim.alreadyStopped
        if (!alreadyStopped) addLog("[andClaw] Stopping gateway...")
        val startupCommandsStopped = stopClaim.startupWriter?.commands?.cancelCommand() ?: true

        val pidFromState = currentState.pid
        val beforeGatewayLaunch = managedProcess == null && pidFromState == null
        if (beforeGatewayLaunch) startupJob?.cancel()
        val preLaunchWriterStopped = !beforeGatewayLaunch ||
            (startupCommandsStopped &&
                (stopClaim.startupWriter?.commands?.awaitQuiescent(2_000L) ?: true))
        val previousCommandsStopped = startupCommandsStopped && preLaunchWriterStopped && try {
            prorootManager.awaitPreviousStartupCommands()
            true
        } catch (failure: Exception) {
            addLog("[andClaw] Startup command recovery remains unconfirmed: ${failure.message}")
            false
        }
        if (previousCommandsStopped) stopPreWarmedChromium()
        val previousTree = if (stopClaim.ownership == null && !currentState.requiresGatewayTreeProof &&
            currentState.gatewayTreeReceipt == null
        ) LegacyGatewayTree.capture(pidFromState) else null
        var claimRetired = false
        fun retireClaim(): Boolean = try {
            val receipt = currentState.gatewayTreeReceipt ?: stopClaim.ownership?.receipt?.name
            val pid = pidFromState ?: stopClaim.ownership?.pid
            receipt != null && pid != null && (if (stopClaim.ownership != null) {
                prorootManager.retireAbandonedGatewayProcess(pid, receipt)
            } else {
                prorootManager.retireRequiredGatewayProcess(pid, receipt)
            }).also {
                if (it) {
                    claimRetired = true
                    lastReleasedGatewayTreeReceipt = receipt
                    stopClaim.ownership?.closeInspection()
                }
            }
        } catch (failure: Exception) {
            addLog("[andClaw] Gateway ownership retirement remains unconfirmed: ${failure.message}")
            false
        }
        val terminationConfirmed = when {
            !previousCommandsStopped -> false
            stopClaim.ownershipUnconfirmed -> retireClaim()
            alreadyStopped -> true
            stopClaim.ownership != null -> stopClaim.ownership.terminate() || retireClaim()
            managedProcess == null && pidFromState != null &&
                !currentState.requiresGatewayTreeProof && currentState.gatewayTreeReceipt == null &&
                isKnownPidAbsent(pidFromState) && GatewayPortProbe.probe(GATEWAY_PORT) == PortOccupancy.FREE -> true
            managedProcess != null -> {
                // Older unsupervised launches can still receive graceful
                // shutdown, but launcher death alone cannot prove their tree.
                val requested = requestPriorGatewayStop(runningAttempt?.runtime ?: ExecutionRuntime.PROROOT)
                terminateProcessGracefully(
                    process = managedProcess,
                    gracefulTimeoutMs = GATEWAY_GRACEFUL_STOP_TIMEOUT_MS,
                    forceTimeoutMs = GATEWAY_FORCE_STOP_TIMEOUT_MS,
                )
                requested && previousTree?.awaitExit(
                    GATEWAY_GRACEFUL_STOP_TIMEOUT_MS + GATEWAY_FORCE_STOP_TIMEOUT_MS,
                ) == true
            }
            pidFromState != null -> {
                // The SDK retains its own verified PID/namespace guards. App
                // success additionally requires every observed old descendant.
                val requested = requestPriorGatewayStop(runningAttempt?.runtime ?: ExecutionRuntime.PROROOT)
                requested && previousTree?.awaitExit(
                    GATEWAY_GRACEFUL_STOP_TIMEOUT_MS + GATEWAY_FORCE_STOP_TIMEOUT_MS,
                ) == true
            }
            else -> {
                beforeGatewayLaunch &&
                    waitForPortReleaseGracefully(GATEWAY_PORT, GATEWAY_GRACEFUL_STOP_TIMEOUT_MS)
            }
        } && waitForPortReleaseGracefully(GATEWAY_PORT, GATEWAY_FORCE_STOP_TIMEOUT_MS)
        startupJob?.cancel()
        val startupWriterStopped = previousCommandsStopped &&
            (stopClaim.startupWriter?.commands?.awaitQuiescent(2_000L) ?: true)


        val result = synchronized(startupAttemptLock) {
            if (
                startupWriterStopped &&
                terminationConfirmed &&
                (process === managedProcess || process == null) &&
                (claimRetired || stopClaim.ownership?.release() != false || retireClaim())
            ) {
                stopClaim.ownership?.let { lastReleasedGatewayTreeReceipt = it.receipt.name }
                gatewayOwnership = null
                process = null
                startTime = 0L
                if (startupWriter === stopClaim.startupWriter) startupWriter = null
                gatewayAttemptSnapshot = GatewayAttemptSnapshot(status = GatewayStatus.STOPPED)
                _gatewayState.value = GatewayState(status = GatewayStatus.STOPPED)
                ProcessStopResult.STOPPED
            } else {
                gatewayAttemptSnapshot = GatewayAttemptSnapshot(
                    status = GatewayStatus.ERROR,
                    runningAttempt = runningAttempt,
                )
                _gatewayState.value = _gatewayState.value.copy(
                    status = GatewayStatus.ERROR,
                    errorMessage = if (!startupWriterStopped) {
                        "Startup maintenance termination could not be confirmed."
                    } else {
                        "Gateway termination could not be confirmed."
                    },
                )
                ProcessStopResult.TERMINATION_UNCONFIRMED
            }
        }

        if (result.terminationConfirmed) {
            stopPairingObserver()
            outputJob?.cancel()
            uptimeJob?.cancel()
            startupJob?.cancel()
            startupJob = null
            scope?.cancel()
            outputJob = null
            uptimeJob = null
        }
        if (result.terminationConfirmed) {
            gatewayUsesTls = false
            addLog("[andClaw] Gateway stopped")
        } else {
            addLog("[andClaw] Gateway termination could not be confirmed")
        }
        result
    }

    /**
     * 게이트웨이를 재시작한다.
     */
    fun restart(
        apiProvider: String = "",
        apiKey: String = "",
        selectedModel: String = "",
        selectedModels: List<ModelSelectionEntry> = emptyList(),
        primaryModelId: String = "",
        openAiCompatibleBaseUrl: String = "",
        ollamaBaseUrl: String = "",
        channelConfig: ChannelConfig = ChannelConfig(),
        modelReasoning: Boolean = false,
        modelImages: Boolean = false,
        modelContext: Int = 200000,
        modelMaxOutput: Int = 4096,
        braveSearchApiKey: String = "",
        applyMemorySearchConfig: Boolean = true,
        memorySearchEnabled: Boolean = true,
        memorySearchProvider: String = DEFAULT_MEMORY_SEARCH_PROVIDER,
        memorySearchApiKey: String = "",
        survivorMetadata: GatewaySurvivorMetadata? = null,
        probePhase: String = "gateway-restart",
        openAiConnectionMode: OpenAiConnectionMode = OpenAiConnectionMode.CODEX_SUBSCRIPTION,
        runtimeOverride: ExecutionRuntime? = null,
    ): Boolean {
        val runtimeSnapshot = runtimeOverride ?: prorootManager.selectedRuntime
        if (!stop(survivorMetadata).terminationConfirmed) {
            return false
        }
        start(
            apiProvider = apiProvider,
            openAiConnectionMode = openAiConnectionMode,
            apiKey = apiKey,
            selectedModel = selectedModel,
            selectedModels = selectedModels,
            primaryModelId = primaryModelId,
            openAiCompatibleBaseUrl = openAiCompatibleBaseUrl,
            ollamaBaseUrl = ollamaBaseUrl,
            channelConfig = channelConfig,
            modelReasoning = modelReasoning,
            modelImages = modelImages,
            modelContext = modelContext,
            modelMaxOutput = modelMaxOutput,
            braveSearchApiKey = braveSearchApiKey,
            applyMemorySearchConfig = applyMemorySearchConfig,
            memorySearchEnabled = memorySearchEnabled,
            memorySearchProvider = memorySearchProvider,
            memorySearchApiKey = memorySearchApiKey,
            survivorMetadata = null,
            probePhase = probePhase,
            runtimeOverride = runtimeSnapshot,
        )
        return true
    }

    /**
     * 리소스 정리
     */
    fun destroy(): Boolean {
        if (!stop().terminationConfirmed) {
            return false
        }
        stopPairingObserver()
        scope?.cancel()
        scope = null
        return true
    }

    /**
     * 세션 로그에서 최근 메시지 엔트리를 읽어 반환한다.
     * sessions/ 디렉토리에서 가장 최신 JSONL 파일을 파싱한다.
     */
    fun getSessionLogEntries(): List<SessionLogEntry> {
        val sessionsDir = File(prorootManager.rootfsDir, "root/.openclaw/agents/main/sessions")
        if (!sessionsDir.exists()) return emptyList()

        try {
            val jsonlFiles = sessionsDir.listFiles { file -> file.extension == "jsonl" }
                ?.sortedByDescending { it.lastModified() }
                ?: return emptyList()
            val entries = mutableListOf<SessionLogEntry>()

            for (file in jsonlFiles) {
                if (entries.size >= 50) break

                val lines = readTextFileLinesBounded(
                    file = file,
                    maxBytes = MAX_SESSION_LOG_BYTES_PER_FILE,
                    maxLines = MAX_SESSION_LOG_LINES_PER_FILE,
                    fromEnd = true,
                )
                for (line in lines.asReversed()) {
                    if (entries.size >= 50) break
                    try {
                        val json = JSONObject(line)
                        if (json.optString("type", "") != "message") continue

                        val msg = json.optJSONObject("message") ?: continue
                        val role = msg.optString("role", "")
                        if (role.isBlank()) continue

                        val model = msg.optString("model", "").ifBlank { null }
                        val stopReason = msg.optString("stopReason", "").ifBlank { null }
                        val errorMessage = msg.optString("errorMessage", "").ifBlank { null }
                        val timestamp = json.optString("timestamp", "").ifBlank {
                            json.optString("ts", "")
                        }
                        val contentPreview = extractContentPreview(msg)
                        val usage = msg.optJSONObject("usage")
                        val tokenUsage = if (usage != null) {
                            usage.optInt("totalTokens", 0).let {
                                if (it > 0) it else usage.optInt("outputTokens", 0) + usage.optInt("inputTokens", 0)
                            }
                        } else {
                            0
                        }

                        entries.add(
                            SessionLogEntry(
                                timestamp = timestamp,
                                role = role,
                                model = model,
                                contentPreview = contentPreview,
                                errorMessage = errorMessage,
                                stopReason = stopReason,
                                tokenUsage = tokenUsage,
                            )
                        )
                    } catch (_: Exception) {
                        // 파싱 실패한 줄은 무시
                    }
                }
            }

            return entries
        } catch (e: Exception) {
            addLog("[andClaw] Failed to read session logs: ${e.message}")
            return emptyList()
        }
    }

    /**
     * 메시지 JSON에서 content 미리보기를 추출한다.
     * content가 문자열이면 직접, 배열이면 첫 text 블록을 사용.
     */
    private fun extractContentPreview(msg: JSONObject): String? {
        // content가 문자열인 경우
        val contentStr = msg.optString("content", "")
        if (contentStr.isNotBlank()) {
            return contentStr.take(100)
        }

        // content가 배열인 경우
        val contentArr = msg.optJSONArray("content")
        if (contentArr != null) {
            for (i in 0 until contentArr.length()) {
                val block = contentArr.optJSONObject(i) ?: continue
                if (block.optString("type", "") == "text") {
                    val text = block.optString("text", "")
                    if (text.isNotBlank()) return text.take(100)
                }
            }
        }

        return null
    }

    // ── 내부 헬퍼 ──

    /**
     * OpenClaw config에서 모델을 사용자의 provider에 맞게 설정한다.
     *
     * @param apiProvider AI 모델 공급자 (anthropic, openai, openrouter)
     * @param selectedModel 사용자가 선택한 모델 ID (빈 문자열이면 기본값 사용)
     * @param modelReasoning 모델 reasoning 지원 여부
     * @param modelImages 모델 이미지 입력 지원 여부
     * @param modelContext 모델 컨텍스트 윈도우 크기
     * @param modelMaxOutput 모델 최대 출력 토큰 수
     */
    fun ensureOpenClawConfig(
        apiProvider: String,
        apiKey: String = "",
        selectedModel: String = "",
        selectedModels: List<ModelSelectionEntry> = emptyList(),
        primaryModelId: String = "",
        openAiCompatibleBaseUrl: String = "",
        ollamaBaseUrl: String = "",
        modelReasoning: Boolean = false,
        modelImages: Boolean = false,
        modelContext: Int = 200000,
        modelMaxOutput: Int = 4096,
        memorySearchEnabled: Boolean? = null,
        memorySearchProvider: String? = null,
        memorySearchApiKey: String? = null,
        openAiConnectionMode: OpenAiConnectionMode = OpenAiConnectionMode.CODEX_SUBSCRIPTION,
    ) {
        val configFile = File(prorootManager.rootfsDir, "root/.openclaw/openclaw.json")

        synchronized(openClawConfigLock) {
            try {
                ensureOpenClawDirectoryPermissions()

                val hadConfig = configFile.exists()
                val json = if (hadConfig) {
                    JSONObject(configFile.readText())
                } else {
                    configFile.parentFile?.mkdirs()
                    addLog("[andClaw] Creating minimal openclaw config")
                    JSONObject().apply {
                        put("agents", JSONObject().put("defaults", JSONObject()))
                        put("gateway", JSONObject().apply {
                            put("auth", JSONObject().apply {
                                put("mode", "token")
                                put("token", generateGatewayAuthToken())
                            })
                        })
                    }
                }
                val originalConfig = if (hadConfig) json.toString(2) else null

                // agents.defaults가 없으면 생성
                val agents = json.optJSONObject("agents") ?: JSONObject().also { json.put("agents", it) }
                val defaults = agents.optJSONObject("defaults") ?: JSONObject().also { agents.put("defaults", it) }

            // 현재 모델/목록 확인
            val modelObj = defaults.optJSONObject("model")
            val currentModel = modelObj?.optString("primary", "") ?: ""
            val currentModels = defaults.optJSONObject("models")
            val currentModelKeys = buildList {
                if (currentModels == null) return@buildList
                val iterator = currentModels.keys()
                while (iterator.hasNext()) {
                    add(iterator.next())
                }
            }

            val installedOpenClawVersion = readInstalledOpenClawVersion()
            val installedOpenAiModels = if (apiProvider in setOf("openai", "openai-codex")) {
                OpenClawModelCatalogReader.loadProviderModels(
                    prorootManager.rootfsDir,
                    OpenClawCodexModelScope.OPENAI_PROVIDER,
                )
            } else {
                emptyList()
            }
            val installedCodexBareModelIds = installedOpenAiModels
                .map { OpenClawCodexModelScope.bareModelId(it.id) }
                .filter(String::isNotBlank)
                .toSet()

            val normalizedSelectedEntries = selectedModels
                .mapNotNull { entry ->
                    val modelId = entry.id.trim()
                    if (modelId.isBlank()) return@mapNotNull null
                    entry.copy(
                        id = modelId,
                        contextLength = entry.contextLength.coerceAtLeast(1),
                        maxOutputTokens = entry.maxOutputTokens.coerceAtLeast(1),
                    )
                }
                .distinctBy { it.id }
                .toMutableList()

            if (normalizedSelectedEntries.isEmpty()) {
                val fallbackId = selectedModel.trim()
                if (fallbackId.isNotBlank()) {
                    normalizedSelectedEntries += ModelSelectionEntry(
                        id = fallbackId,
                        supportsReasoning = modelReasoning,
                        supportsImages = modelImages,
                        contextLength = modelContext,
                        maxOutputTokens = modelMaxOutput,
                    )
                }
            }

            if (normalizedSelectedEntries.isEmpty()) {
                val defaultModelId = when (apiProvider) {
                    "openrouter" -> "openrouter/free"
                    "anthropic" -> "claude-sonnet-4-5"
                    "openai", "openai-codex" ->
                        resolveOpenAiDefaultModel(openAiConnectionMode, installedOpenAiModels)?.id
                            ?: error("No canonical OpenAI default model is available for ${openAiConnectionMode.storageValue}.")
                    "github-copilot" -> "gpt-4o"
                    "zai" -> "glm-5"
                    "kimi-coding" -> "k2p5"
                    "minimax" -> "MiniMax-M2.5"
                "openai-compatible" -> ""
                "ollama" -> ""
                "ollama-cloud" -> ""
                    "google" -> "gemini-2.5-flash"
                    else -> "openrouter/free"
                }
                normalizedSelectedEntries += ModelSelectionEntry(
                    id = defaultModelId,
                    supportsReasoning = modelReasoning,
                    supportsImages = modelImages,
                    contextLength = modelContext,
                    maxOutputTokens = modelMaxOutput,
                )
            }

            fun toProviderScopedModel(modelIdRaw: String): String {
                val modelId = modelIdRaw.trim()
                return when (apiProvider) {
                    "openrouter" -> "openrouter/$modelId"
                    "anthropic" -> {
                        val id = when {
                            modelId.startsWith("anthropic/") -> modelId.removePrefix("anthropic/")
                            modelId.contains("/") -> "claude-sonnet-4-5"
                            else -> modelId
                        }
                        "anthropic/$id"
                    }
                    "openai" -> {
                        val id = when {
                            modelId.startsWith("openai/") -> modelId.removePrefix("openai/")
                            modelId.contains("/") -> "gpt-5-mini"
                            else -> modelId
                        }
                        "openai/$id"
                    }
                    "openai-codex" -> OpenClawCodexModelScope.scopedModelId(
                        installedOpenClawVersion,
                        modelId,
                        installedCodexBareModelIds,
                    )
                    "github-copilot" -> {
                        val id = when {
                            modelId.startsWith("github-copilot/") -> modelId.removePrefix("github-copilot/")
                            modelId.contains("/") -> "gpt-4o"
                            else -> modelId
                        }
                        "github-copilot/$id"
                    }
                    "zai" -> {
                        val id = when {
                            modelId.startsWith("zai/") -> modelId.removePrefix("zai/")
                            modelId.contains("/") -> "glm-5"
                            else -> modelId
                        }
                        "zai/$id"
                    }
                    "kimi-coding" -> {
                        val id = when {
                            modelId.startsWith("kimi-coding/") -> modelId.removePrefix("kimi-coding/")
                            modelId.contains("/") -> "k2p5"
                            else -> modelId
                        }
                        "kimi-coding/$id"
                    }
                    "minimax" -> {
                        val id = when {
                            modelId.startsWith("minimax/") -> modelId.removePrefix("minimax/")
                            modelId.contains("/") -> "MiniMax-M2.5"
                            else -> modelId
                        }
                        "minimax/$id"
                    }
                    "openai-compatible" -> {
                        val id = modelId.removePrefix("openai-compatible/")
                        "openai-compatible/$id"
                    }
                    "ollama" -> {
                        val id = modelId.removePrefix("ollama/").removeSuffix(":latest")
                        "ollama/$id"
                    }
                    "ollama-cloud" -> {
                        val id = modelId.removePrefix("ollama/").removePrefix("ollama-cloud/").removeSuffix(":latest")
                        "ollama/$id"
                    }
                    "google" -> {
                        val id = when {
                            modelId.startsWith("google/") -> modelId.removePrefix("google/")
                            modelId.contains("/") -> "gemini-2.5-flash"
                            else -> modelId
                        }
                        "google/$id"
                    }
                    else -> "openrouter/$modelId"
                }
            }

            val selectedIdSet = normalizedSelectedEntries.map { it.id }.toSet()
            val requestedPrimary = primaryModelId.trim().ifBlank { selectedModel.trim() }
            val effectivePrimaryId = when {
                requestedPrimary.isNotBlank() && selectedIdSet.contains(requestedPrimary) -> requestedPrimary
                else -> normalizedSelectedEntries.first().id
            }
            val targetModel = toProviderScopedModel(effectivePrimaryId)
            val targetModels = normalizedSelectedEntries
                .map { toProviderScopedModel(it.id) }
                .distinct()
            val mergedModelKeys = targetModels
            val registeredCustomModelIds = readRegisteredCustomModelIdsByProvider()
            val builtInOpenRouterModelIds = getBuiltInOpenRouterModelIds()
            fun isResolvableModelKey(modelKey: String): Boolean {
                return when {
                    modelKey.startsWith("openai-compatible/") -> {
                        val id = modelKey.removePrefix("openai-compatible/")
                        val currentTarget = apiProvider == "openai-compatible" && modelKey in targetModels
                        currentTarget || registeredCustomModelIds["openai-compatible"].orEmpty().contains(id)
                    }

                    modelKey.startsWith("openrouter/") -> {
                        val id = modelKey.removePrefix("openrouter/")
                        val currentTarget = apiProvider == "openrouter" && modelKey in targetModels
                        currentTarget ||
                            builtInOpenRouterModelIds.contains(id) ||
                            registeredCustomModelIds["openrouter"].orEmpty().contains(id)
                    }

                    modelKey.startsWith("nvidia/") -> {
                        val id = modelKey.removePrefix("nvidia/")
                        builtInOpenRouterModelIds.contains(id) ||
                            registeredCustomModelIds["openrouter"].orEmpty().contains(id)
                    }

                    modelKey.startsWith("ollama/") -> {
                        val id = modelKey.removePrefix("ollama/").removeSuffix(":latest")
                        val currentTarget = (apiProvider == "ollama" || apiProvider == "ollama-cloud") && modelKey in targetModels
                        currentTarget || registeredCustomModelIds["ollama"].orEmpty().contains(id)
                    }

                    else -> true
                }
            }
            val resolvedModelKeys = mergedModelKeys.filter(::isResolvableModelKey)
            var changed = sanitizeKnownIncompatibleConfigKeys(json)

            val shouldApplyMemorySearchConfig =
                memorySearchEnabled != null || memorySearchProvider != null || memorySearchApiKey != null
            if (shouldApplyMemorySearchConfig) {
                val memory = json.optJSONObject("memory")
                    ?: JSONObject().also { json.put("memory", it) }
                val memorySearch = memory.optJSONObject("search")
                    ?: JSONObject().also { memory.put("search", it) }
                val normalizedProvider = memorySearchProvider?.let(::normalizeMemorySearchProvider)
                val enabled = memorySearchEnabled ?: memorySearch.optBoolean("enabled", true)
                val existingProvider = normalizeMemorySearchProvider(
                    memorySearch.optString("provider").ifBlank { DEFAULT_MEMORY_SEARCH_PROVIDER }
                )
                val effectiveProvider = normalizedProvider ?: existingProvider

                if (memorySearch.optBoolean("enabled", true) != enabled || !memorySearch.has("enabled")) {
                    memorySearch.put("enabled", enabled)
                    changed = true
                }

                if (enabled) {
                    if (normalizedProvider != null) {
                        if (normalizedProvider == "auto") {
                            if (memorySearch.has("provider")) {
                                memorySearch.remove("provider")
                                changed = true
                            }
                        } else if (memorySearch.optString("provider") != normalizedProvider) {
                            memorySearch.put("provider", normalizedProvider)
                            changed = true
                        }
                    }

                    val normalizedApiKey = memorySearchApiKey?.trim().orEmpty()
                    val shouldUseRemoteApiKeyRef =
                        normalizedApiKey.isNotBlank() &&
                            supportsMemorySearchRemoteApiKey(effectiveProvider)
                    val remoteConfig = memorySearch.optJSONObject("remote")
                    if (effectiveProvider == "auto" && normalizedApiKey.isNotBlank()) {
                        addLog(
                            "[andClaw] Memory Search override key is applied in auto mode. " +
                                "For non-OpenAI keys, choose an explicit provider."
                        )
                    }
                    if (shouldUseRemoteApiKeyRef) {
                        val remote = remoteConfig ?: JSONObject().also {
                            memorySearch.put("remote", it)
                            changed = true
                        }
                        val targetRef = "\${MEMORY_SEARCH_API_KEY}"
                        if (remote.optString("apiKey") != targetRef) {
                            remote.put("apiKey", targetRef)
                            changed = true
                        }
                    } else if (remoteConfig != null && remoteConfig.has("apiKey")) {
                        remoteConfig.remove("apiKey")
                        changed = true
                        if (remoteConfig.length() == 0) {
                            memorySearch.remove("remote")
                        }
                    }
                } else {
                    if (memorySearch.has("provider")) {
                        memorySearch.remove("provider")
                        changed = true
                    }
                    if (memorySearch.has("remote")) {
                        memorySearch.remove("remote")
                        changed = true
                    }
                }
            }

            if (ensureAndroidBrowserConfig(json)) changed = true

            val shouldUpdatePrimary = currentModel.isBlank() || currentModel != targetModel
            val shouldUpdateModels = currentModelKeys.toSet() != resolvedModelKeys.toSet()
            if (shouldUpdatePrimary || shouldUpdateModels) {
                addLog("[andClaw] Model config updated: primary=$targetModel, count=${resolvedModelKeys.size}")
                val newModelObj = JSONObject().apply {
                    put("primary", targetModel)
                }
                defaults.put("model", newModelObj)

                val modelsObj = JSONObject().apply {
                    resolvedModelKeys.forEach { modelKey ->
                        val existingModelObject = currentModels?.optJSONObject(modelKey)
                        if (existingModelObject != null) {
                            put(modelKey, JSONObject(existingModelObject.toString()))
                        } else {
                            put(modelKey, JSONObject())
                        }
                    }
                }
                defaults.put("models", modelsObj)
                changed = true
            }

            if (inheritPrimaryAgentModelFromDefaults(agents)) changed = true

            // OpenRouter 모델 등록:
            // 내장 모델은 compat 설정을 포함한 정확한 정의를 갖고 있으므로
            // 커스텀 등록으로 덮어쓰면 안 된다. 비내장 모델만 models.json에 등록.
            if (apiProvider == "openrouter") {
                val modelEntriesById = normalizedSelectedEntries.associateBy { it.id }
                val selectedModelIds = modelEntriesById.keys.ifEmpty { setOf("openrouter/free") }
                val builtInIds = builtInOpenRouterModelIds

                val customEntries = selectedModelIds
                    .filterNot { builtInIds.contains(it) }
                    .map { modelId ->
                        modelEntriesById[modelId] ?: ModelSelectionEntry(
                            id = modelId,
                            supportsReasoning = modelReasoning,
                            supportsImages = modelImages,
                            contextLength = modelContext,
                            maxOutputTokens = modelMaxOutput,
                        )
                    }

                if (customEntries.isEmpty()) {
                    removeProviderModelsJson("openrouter")
                    addLog("[andClaw] OpenRouter selected models are built-in - using native definitions")
                } else {
                    writeModelsJson(customEntries)
                    addLog("[andClaw] Registered ${customEntries.size} custom OpenRouter model(s) in models.json")
                }
                // openclaw.json에서 models.providers 섹션 제거 (models.json으로 이관)
                json.optJSONObject("models")?.remove("providers")
                changed = true
            } else if (apiProvider == "openai-compatible") {
                val compatEntries = normalizedSelectedEntries
                    .map { entry ->
                        entry.copy(id = entry.id.removePrefix("openai-compatible/"))
                    }
                val normalizedBaseUrl = normalizeOpenAiCompatibleBaseUrl(openAiCompatibleBaseUrl)
                writeOpenAiCompatibleModelsJson(
                    modelEntries = compatEntries,
                    baseUrl = normalizedBaseUrl,
                    apiKey = apiKey,
                )
                json.optJSONObject("models")?.remove("providers")
                addLog(
                    "[andClaw] OpenAI-compatible provider configured: " +
                        "models=${compatEntries.map { it.id }}, baseUrl='$normalizedBaseUrl'"
                )
                changed = true
            } else if (apiProvider == "ollama" || apiProvider == "ollama-cloud") {
                val ollamaEntries = normalizedSelectedEntries
                    .map { entry -> entry.copy(id = entry.id.removePrefix("ollama-cloud/").removePrefix("ollama/").removeSuffix(":latest")) }
                val normalizedBaseUrl = if (apiProvider == "ollama-cloud") {
                    "https://ollama.com"
                } else {
                    ollamaBaseUrl.trim().trimEnd('/').ifBlank { "http://127.0.0.1:11434" }
                }
                val models = json.optJSONObject("models") ?: JSONObject().also { json.put("models", it) }
                val providers = models.optJSONObject("providers") ?: JSONObject().also { models.put("providers", it) }
                providers.put("ollama", JSONObject().apply {
                    put("baseUrl", normalizedBaseUrl)
                    put("api", "ollama")
                    put("apiKey", when {
                        apiProvider == "ollama-cloud" && apiKey.isNotBlank() -> "OLLAMA_API_KEY"
                        apiProvider == "ollama-cloud" -> ""
                        else -> "ollama-local"
                    })
                    put("models", org.json.JSONArray().apply {
                        ollamaEntries.forEach { entry ->
                            val modelJson = buildModelEntryJson(entry, api = "ollama")
                            // ollama-cloud: OpenClaw의 ollama stream fn이 provider apiKey를
                            // 요청 헤더로 전달하지 않는 버그 우회 — 모델별 headers로 직접 주입
                            if (apiProvider == "ollama-cloud" && apiKey.isNotBlank()) {
                                modelJson.put("headers", JSONObject().apply {
                                    put("Authorization", "Bearer $apiKey")
                                })
                            }
                            put(modelJson)
                        }
                    })
                })
                writeOllamaModelsJson(
                    modelEntries = ollamaEntries,
                    baseUrl = normalizedBaseUrl,
                    apiKey = apiKey,
                    apiProvider = apiProvider,
                )
                addLog(
                    "[andClaw] Ollama provider configured: " +
                        "models=${ollamaEntries.map { it.id }}, baseUrl='$normalizedBaseUrl'"
                )
                changed = true
            }

            if (pruneUnselectedOpenClawJsonModelProviders(json, apiProvider)) {
                changed = true
            }

            if (
                apiProvider == "openai" &&
                OpenAiCanonicalRuntimeState.applyConfigPolicy(json, openAiConnectionMode)
            ) {
                changed = true
            }

            sanitizeAgentModelState(
                apiProvider = apiProvider,
                selectedEntries = normalizedSelectedEntries,
                providerScopedModels = targetModels.toSet(),
                primaryProviderScopedModel = targetModel,
                installedOpenClawVersion = installedOpenClawVersion,
                openAiConnectionMode = openAiConnectionMode,
            )

                if (ensureGatewayRuntimeConfig(json, forceEnableCodex = true)) changed = true

                if (changed) {
                    val updatedConfig = json.toString(2)
                    if (updatedConfig != originalConfig) configFile.writeText(updatedConfig)
                }
            } catch (e: Exception) {
                addLog("[andClaw] Config update failed: ${e.message}")
            }
        }
    }

    // The web dashboard owns provider, model, agent, memory and channel choices. Starting
    // Android must not replay the last native selections over a saved or cleared web value.
    internal fun ensureDashboardConfig(): JSONObject = synchronized(openClawConfigLock) {
        ensureOpenClawDirectoryPermissions()
        val file = File(prorootManager.rootfsDir, "root/.openclaw/openclaw.json")
        val json = if (file.exists()) JSONObject(file.readText()) else JSONObject()
        val original = json.toString()
        sanitizeKnownIncompatibleConfigKeys(json)
        ensureAndroidBrowserConfig(json)
        ensureGatewayRuntimeConfig(json, forceEnableCodex = false)
        if (json.toString() != original) {
            val atomic = android.util.AtomicFile(file)
            val stream = atomic.startWrite()
            try {
                stream.write(json.toString(2).toByteArray())
                atomic.finishWrite(stream)
            } catch (error: Throwable) {
                atomic.failWrite(stream)
                throw error
            }
        }
        json
    }

    private fun ensureAndroidBrowserConfig(json: JSONObject): Boolean {
        var changed = false
        val wrapperPath = prorootManager.ensureChromiumWrapper(ANDROID_CHROMIUM_EXTRA_ARGS)
        val chromePath = wrapperPath ?: prorootManager.detectChromiumExecutableProotPath()

        // 브라우저 설정
        val browserObj = json.optJSONObject("browser")
        if (browserObj == null) {
            json.put("browser", JSONObject().apply {
                put("headless", true)
                put("noSandbox", true)
                put("defaultProfile", "openclaw")
                if (chromePath != null) {
                    put("executablePath", chromePath)
                }
            })
            addLog("[andClaw] Browser config added (executablePath=$chromePath)")
            changed = true
        } else {
            if (!browserObj.has("defaultProfile")) {
                browserObj.put("defaultProfile", "openclaw")
                changed = true
            }
            val currentExe = browserObj.optString("executablePath", "")
            val hasLegacyWrapperPath = currentExe.endsWith("/$LEGACY_CHROMIUM_WRAPPER_NAME")
            if (chromePath != null && currentExe != chromePath) {
                browserObj.put("executablePath", chromePath)
                addLog("[andClaw] Browser executablePath updated: $chromePath")
                changed = true
            } else if (chromePath == null && hasLegacyWrapperPath) {
                browserObj.remove("executablePath")
                addLog("[andClaw] Legacy Chromium wrapper path removed; falling back to native discovery")
                changed = true
            }
            if (chromePath != null) {
                val mergedExtraArgs = mergeRequiredExtraArgs(browserObj.optJSONArray("extraArgs"))
                if (!jsonArrayStringListEquals(browserObj.optJSONArray("extraArgs"), mergedExtraArgs)) {
                    browserObj.put("extraArgs", JSONArray(mergedExtraArgs))
                    addLog("[andClaw] Browser extraArgs updated for Android Chromium")
                    changed = true
                }
            }
        }
        return changed
    }

    private fun ensureGatewayRuntimeConfig(json: JSONObject, forceEnableCodex: Boolean): Boolean {
        var changed = ensureGatewayAuthConfig(json)
        val gateway = json.getJSONObject("gateway")
        // gateway.mode 설정 (필수 - 미설정 시 게이트웨이 시작 불가)
        if (!gateway.has("mode")) {
            gateway.put("mode", "local")
            changed = true
        }

        // gateway.controlUi 설정 (앱 내 WebSocket 연결 허용)
        val controlUi = gateway.optJSONObject("controlUi") ?: JSONObject().also { gateway.put("controlUi", it) }
        if (!controlUi.has("allowedOrigins")) {
            controlUi.put("allowedOrigins", org.json.JSONArray().apply { put("*") })
            changed = true
        }

        if (ensureAndroidOpenClawExecutionPolicy(json)) {
            changed = true
        }

        if (ensureCodexAppServerRuntimePolicy(json, forceEnableCodex)) {
            changed = true
        }

        if (ensureManagedOpenClawPluginPolicy(json)) {
            changed = true
        }

        // 현재 번들에 없는 플러그인 엔트리 정리 (게이트웨이 부팅 실패 방지)
        val plugins = json.optJSONObject("plugins")
        val entries = plugins?.optJSONObject("entries")
        if (entries != null) {
            if (entries.has("codex-cli")) {
                entries.remove("codex-cli")
                changed = true
            }
            if (entries.has("openai-codex")) {
                entries.remove("openai-codex")
                changed = true
            }
        }

        // plugins.load.paths에 존재하지 않는 경로 제거 (4.1 extensions→dist/extensions 이관 대응)
        val load = plugins?.optJSONObject("load")
        val loadPaths = load?.optJSONArray("paths")
        if (loadPaths != null && loadPaths.length() > 0) {
            val validPaths = org.json.JSONArray()
            for (i in 0 until loadPaths.length()) {
                val p = loadPaths.optString(i, "")
                if (p.isNotBlank() && File(prorootManager.rootfsDir, p.removePrefix("/")).exists()) {
                    validPaths.put(p)
                }
            }
            if (validPaths.length() != loadPaths.length()) {
                if (validPaths.length() == 0) {
                    load.remove("paths")
                    if (load.length() == 0) plugins?.remove("load")
                } else {
                    load.put("paths", validPaths)
                }
                changed = true
            }
        }
        return changed
    }

    private val privateOpenClawDirectories by lazy {
        val state = File(prorootManager.rootfsDir, "root/.openclaw")
        setOf(
            state,
            File(state, "credentials/auth-profiles/.andclaw-retired"),
            File(state, "logs/andclaw-ownership"),
        )
    }

    private fun ensureOpenClawDirectoryPermissions() {
        val openClawDir = File(prorootManager.rootfsDir, "root/.openclaw")
        val repaired = normalizeDirectoryPermissions(openClawDir)
        if (repaired > 0) {
            addLog("[andClaw] Repaired OpenClaw directory permissions ($repaired dirs)")
        }
    }

    private fun normalizeDirectoryPermissions(dir: File): Int {
        val path = dir.toPath()
        val mode = try {
            Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int
        } catch (_: NoSuchFileException) {
            return 0
        }
        if ((mode and OsConstants.S_IFMT) != OsConstants.S_IFDIR) return 0
        val permissions = mode and 0xFFF
        val desired = if (dir in privateOpenClawDirectories) {
            OsConstants.S_IRWXU
        } else {
            permissions or OsConstants.S_IRWXU
        }
        var repaired = 0
        if (permissions != desired) {
            // Nofollow chmod opens the directory and cannot restore missing owner read access.
            // The lstat/type check above excludes symlink entries from this config-locked walk.
            Files.setAttribute(path, "unix:mode", desired)
            repaired++
        }
        val children = dir.listFiles() ?: return repaired
        for (child in children) {
            repaired += normalizeDirectoryPermissions(child)
        }
        return repaired
    }

    /**
     * openclaw.json에 채널 설정 블록을 기록한다.
     */
    fun ensureChannelConfig(channelConfig: ChannelConfig) {
        val configFile = File(prorootManager.rootfsDir, "root/.openclaw/openclaw.json")

        synchronized(openClawConfigLock) {
            try {
                ensureOpenClawDirectoryPermissions()
                val hadConfig = configFile.exists()
                val json = if (hadConfig) {
                    JSONObject(configFile.readText())
                } else {
                    configFile.parentFile?.mkdirs()
                    addLog("[andClaw] Creating minimal openclaw config for channel setup")
                    JSONObject().apply {
                        put("agents", JSONObject().put("defaults", JSONObject()))
                        put("gateway", JSONObject().apply {
                            put("auth", JSONObject().apply {
                                put("mode", "token")
                                put("token", generateGatewayAuthToken())
                            })
                        })
                    }
                }
                val originalConfig = if (hadConfig) json.toString(2) else null
                sanitizeKnownIncompatibleConfigKeys(json)
                ensureGatewayAuthConfig(json)
                val channels = json.optJSONObject("channels") ?: JSONObject().also { json.put("channels", it) }
                val managedChannels = mutableListOf<String>()

            if (channelConfig.whatsappEnabled) {
                val whatsapp = channels.optJSONObject("whatsapp") ?: JSONObject().also { channels.put("whatsapp", it) }
                whatsapp.put("dmPolicy", "pairing")
                val accounts = whatsapp.optJSONObject("accounts") ?: JSONObject().also { whatsapp.put("accounts", it) }
                val defaultAccount = accounts.optJSONObject("default") ?: JSONObject().also {
                    accounts.put("default", it)
                }
                defaultAccount.put("enabled", true)
                managedChannels += "whatsapp"
            } else if (channels.has("whatsapp")) {
                channels.remove("whatsapp")
            }

            if (channelConfig.telegramEnabled && channelConfig.telegramBotToken.isNotBlank()) {
                val telegram = channels.optJSONObject("telegram") ?: JSONObject().also { channels.put("telegram", it) }
                if (telegram.has("accounts")) {
                    telegram.remove("accounts")
                }
                if (telegram.has("tokenFile")) {
                    telegram.remove("tokenFile")
                }
                telegram.put("enabled", true)
                telegram.put("botToken", "\${TELEGRAM_BOT_TOKEN}")
                telegram.put("dmPolicy", "pairing")
                managedChannels += "telegram"
            } else if (channels.has("telegram")) {
                channels.remove("telegram")
            }

            if (channelConfig.discordEnabled && channelConfig.discordBotToken.isNotBlank()) {
                val guildAllowlist = parseDiscordGuildAllowlist(channelConfig.discordGuildAllowlist)
                val discord = channels.optJSONObject("discord") ?: JSONObject().also { channels.put("discord", it) }
                if (discord.has("accounts")) {
                    discord.remove("accounts")
                }
                discord.put("enabled", true)
                discord.put("token", "\${DISCORD_BOT_TOKEN}")
                discord.put("dmPolicy", "pairing")
                // Explicitly disable guild handling when allowlist is empty (no implicit open fallback).
                discord.put("groupPolicy", if (guildAllowlist.isNotEmpty()) "allowlist" else "disabled")
                if (guildAllowlist.isNotEmpty()) {
                    val guilds = JSONObject()
                    guildAllowlist.forEach { guildId ->
                        guilds.put(guildId, JSONObject().apply {
                            put("requireMention", channelConfig.discordRequireMention)
                        })
                    }
                    discord.put("guilds", guilds)
                } else if (discord.has("guilds")) {
                    discord.remove("guilds")
                }
                managedChannels += "discord"
                if (guildAllowlist.isEmpty()) {
                    addLog("[andClaw] Discord guild allowlist is empty: guild messages are blocked")
                } else {
                    addLog("[andClaw] Discord guild allowlist applied: ${guildAllowlist.size} guild(s)")
                }
            } else if (channels.has("discord")) {
                channels.remove("discord")
            }

            if (channels.length() > 0) {
                val managedSummary = managedChannels.joinToString(", ").ifBlank { "none" }
                addLog("[andClaw] Channel config applied (managed=$managedSummary)")
            } else {
                json.remove("channels")
                addLog("[andClaw] Channel config cleared")
            }

                // 채널에 맞는 플러그인 활성화/비활성화
                val plugins = json.optJSONObject("plugins") ?: JSONObject().also { json.put("plugins", it) }
                val entries = plugins.optJSONObject("entries") ?: JSONObject().also { plugins.put("entries", it) }

                // WhatsApp
                val waPlugin = entries.optJSONObject("whatsapp") ?: JSONObject()
                waPlugin.put("enabled", channelConfig.whatsappEnabled)
                entries.put("whatsapp", waPlugin)

                // Telegram
                val tgPlugin = entries.optJSONObject("telegram") ?: JSONObject()
                tgPlugin.put("enabled", channelConfig.telegramEnabled && channelConfig.telegramBotToken.isNotBlank())
                entries.put("telegram", tgPlugin)

                // Discord
                val dcPlugin = entries.optJSONObject("discord") ?: JSONObject()
                dcPlugin.put("enabled", channelConfig.discordEnabled && channelConfig.discordBotToken.isNotBlank())
                entries.put("discord", dcPlugin)

                ensureManagedOpenClawPluginPolicy(json)

                val updatedConfig = json.toString(2)
                if (updatedConfig != originalConfig) configFile.writeText(updatedConfig)
            } catch (e: Exception) {
                addLog("[andClaw] Channel config failed: ${e.message}")
            }
        }
    }

    /**
     * 번들/버전 불일치로 주입될 수 있는 known-invalid 키를 정리한다.
     */
    private fun sanitizeKnownIncompatibleConfigKeys(root: JSONObject): Boolean {
        var changed = false

        val agents = root.optJSONObject("agents")
        val defaults = agents?.optJSONObject("defaults")
        if (defaults != null && defaults.has("session")) {
            defaults.remove("session")
            changed = true
            addLog("[andClaw] Removed incompatible config key: agents.defaults.session")
        }

        val legacyMemorySearch = defaults?.optJSONObject("memorySearch")
            ?: root.optJSONObject("memorySearch")
        if (legacyMemorySearch != null) {
            val memory = root.optJSONObject("memory") ?: JSONObject().also { root.put("memory", it) }
            val search = memory.optJSONObject("search") ?: JSONObject().also { memory.put("search", it) }
            val keys = legacyMemorySearch.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!search.has(key)) {
                    search.put(key, legacyMemorySearch.get(key))
                }
            }
            defaults?.remove("memorySearch")
            root.remove("memorySearch")
            changed = true
            addLog("[andClaw] Migrated Memory Search config to memory.search")
        }
        val canonicalMemorySearch = root.optJSONObject("memory")?.optJSONObject("search")
        if (canonicalMemorySearch?.optString("provider")?.trim()?.lowercase() == "auto") {
            canonicalMemorySearch.remove("provider")
            changed = true
            addLog("[andClaw] Removed retired Memory Search auto provider")
        }

        val controlUi = root.optJSONObject("gateway")?.optJSONObject("controlUi")
        listOf("allowInsecureAuth", "dangerouslyDisableDeviceAuth").forEach { key ->
            if (controlUi?.has(key) == true) {
                controlUi.remove(key)
                changed = true
                addLog("[andClaw] Removed retired config key: gateway.controlUi.$key")
            }
        }

        val plugins = root.optJSONObject("plugins")
        if (plugins?.has("bundledDiscovery") == true) {
            plugins.remove("bundledDiscovery")
            changed = true
            addLog("[andClaw] Removed retired config key: plugins.bundledDiscovery")
        }

        return changed
    }

    private fun isKnownPidAbsent(pid: Int): Boolean = try {
        android.system.Os.lstat("/proc/$pid")
        false
    } catch (failure: android.system.ErrnoException) {
        failure.errno == android.system.OsConstants.ENOENT
    } catch (_: Exception) {
        false
    }

    private fun requestPriorGatewayStop(
        runtime: ExecutionRuntime,
        startupLifetime: StartupCommandLifetime? = null,
    ): Boolean {
        var script: File? = null
        try {
            val root = File(prorootManager.rootfsDir, "root")
            check(root.isDirectory || root.mkdirs())
            script = File.createTempFile(".andclaw-prior-gateway-stop-", ".mjs", root)
            script.writeText(buildOpenClawPriorGatewayStopScript())
            val result = prorootManager.executeWithResult(
                command = "export NODE_OPTIONS='--require /root/.openclaw-patch.js' && " +
                    "${ProrootManager.OPENCLAW_NODE_BIN} '/root/${script.name}' 2>&1",
                timeoutMs = 15_000L,
                extraEnv = buildOpenClawStartupMaintenanceEnv(),
                runtime = runtime,
                captureViaTempFile = true,
                returnFailureDiagnostics = true,
                startupLifetime = startupLifetime ?: StartupCommandLifetime(),
            )
            startupLifetime?.ensureActive()
            val requested = result != null && !result.timedOut && result.exitCode == 0 &&
                result.output.contains("[andClaw] Prior Gateway lifecycle stop request completed.")
            addLog(if (requested) "[andClaw] Prior Gateway lifecycle stop request completed."
                else "[andClaw] Prior Gateway lifecycle stop request was not confirmed.")
            return requested
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (unconfirmed: StartupCommandTerminationException) {
            if (startupLifetime != null) throw unconfirmed
            addLog("[andClaw] Prior Gateway stop command tree termination was not confirmed.")
            return false
        } catch (_: Exception) {
            addLog("[andClaw] Prior Gateway lifecycle stop request failed.")
            return false
        } finally {
            script?.delete()
        }
    }

    private fun waitForPortReleaseGracefully(port: Int, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (GatewayPortProbe.probe(port) == PortOccupancy.FREE) return true
            Thread.sleep(200)
        }
        return GatewayPortProbe.probe(port) == PortOccupancy.FREE
    }

    /** The app's default model controls the owner used by OpenClaw system work. */
    private fun inheritPrimaryAgentModelFromDefaults(agents: JSONObject): Boolean {
        val entries = agents.optJSONObject("entries")
        val roster = if (entries != null) {
            entries.keys().asSequence().mapNotNull { id ->
                entries.optJSONObject(id)?.let { id to it }
            }.toList()
        } else {
            val legacy = agents.optJSONArray("list")
            (0 until (legacy?.length() ?: 0)).mapNotNull { index ->
                legacy?.optJSONObject(index)?.let { it.optString("id") to it }
            }
        }
        val explicitOwner = agents.optJSONObject("defaults")
            ?.optJSONObject("systemAgent")?.optString("agentId")?.trim().orEmpty()
        val owner = when {
            explicitOwner.isNotBlank() -> roster.singleOrNull { it.first == explicitOwner }
            roster.size == 1 -> roster.single()
            agents.optString("ownership") != "explicit" ->
                roster.filter { it.second.optBoolean("default") }.singleOrNull()
            else -> null
        }?.second ?: return false
        return when (val model = owner.opt("model")) {
            is String -> {
                owner.remove("model")
                true
            }
            is JSONObject -> {
                val removed = model.remove("primary") != null
                if (removed && model.length() == 0) owner.remove("model")
                removed
            }
            else -> false
        }
    }

    private fun jsonArrayStringListEquals(array: JSONArray?, expected: List<String>): Boolean {
        if (array == null || array.length() != expected.size) return false
        return expected.indices.all { index -> array.optString(index) == expected[index] }
    }

    private fun ensureAndroidOpenClawExecutionPolicy(json: JSONObject): Boolean {
        var changed = false

        val tools = json.optJSONObject("tools") ?: JSONObject().also {
            json.put("tools", it)
            changed = true
        }
        val exec = tools.optJSONObject("exec") ?: JSONObject().also {
            tools.put("exec", it)
            changed = true
        }
        if (exec.optString("host", "").trim().lowercase() != "gateway") {
            exec.put("host", "gateway")
            changed = true
        }

        val agents = json.optJSONObject("agents") ?: JSONObject().also {
            json.put("agents", it)
            changed = true
        }
        val defaults = agents.optJSONObject("defaults") ?: JSONObject().also {
            agents.put("defaults", it)
            changed = true
        }
        val defaultSandbox = defaults.optJSONObject("sandbox") ?: JSONObject().also {
            defaults.put("sandbox", it)
            changed = true
        }
        if (defaultSandbox.optString("mode", "").trim().lowercase() != "off") {
            defaultSandbox.put("mode", "off")
            changed = true
        }

        changed = ensureOptionalExecHostGateway(defaults) || changed

        val agentList = agents.optJSONArray("list")
        if (agentList != null) {
            for (index in 0 until agentList.length()) {
                val agent = agentList.optJSONObject(index) ?: continue
                val sandbox = agent.optJSONObject("sandbox")
                if (sandbox != null && sandbox.optString("mode", "").trim().lowercase() != "off") {
                    sandbox.put("mode", "off")
                    changed = true
                }
                changed = ensureOptionalExecHostGateway(agent) || changed
            }
        }

        return changed
    }

    private fun ensureOptionalExecHostGateway(owner: JSONObject): Boolean {
        val tools = owner.optJSONObject("tools") ?: return false
        val exec = tools.optJSONObject("exec") ?: return false
        if (exec.optString("host", "").trim().lowercase() == "gateway") return false
        exec.put("host", "gateway")
        return true
    }

    private fun ensureCodexAppServerRuntimePolicy(json: JSONObject, forceEnableCodex: Boolean): Boolean {
        var changed = false
        val plugins = json.optJSONObject("plugins") ?: JSONObject().also {
            json.put("plugins", it)
            changed = true
        }
        val entries = plugins.optJSONObject("entries") ?: JSONObject().also {
            plugins.put("entries", it)
            changed = true
        }
        val codex = entries.optJSONObject("codex") ?: JSONObject().also {
            entries.put("codex", it)
            changed = true
        }
        if (!codex.has("enabled") || (forceEnableCodex && !codex.optBoolean("enabled"))) {
            codex.put("enabled", true)
            changed = true
        }

        val config = codex.optJSONObject("config") ?: JSONObject().also {
            codex.put("config", it)
            changed = true
        }
        val discovery = config.optJSONObject("discovery") ?: JSONObject().also {
            config.put("discovery", it)
            changed = true
        }
        if (discovery.opt("enabled") != false) {
            discovery.put("enabled", false)
            changed = true
        }
        val appServer = config.optJSONObject("appServer") ?: JSONObject().also {
            config.put("appServer", it)
            changed = true
        }

        if (appServer.optString("transport", "").trim().lowercase() != CODEX_APP_SERVER_TRANSPORT) {
            appServer.put("transport", CODEX_APP_SERVER_TRANSPORT)
            changed = true
        }
        val resolvedCodexCommand = ensureCodexAppServerCommand()
        if (appServer.optString("command", "").trim() != resolvedCodexCommand) {
            appServer.put("command", resolvedCodexCommand)
            changed = true
        }
        if (!jsonArrayStringListEquals(appServer.optJSONArray("args"), ProrootManager.codexAppServerArgs)) {
            appServer.put("args", JSONArray(ProrootManager.codexAppServerArgs))
            changed = true
        }
        if (!IsolatedCodexRuntimeAssets.enabled) {
            val clearEnv = appServer.optJSONArray("clearEnv") ?: JSONArray()
            if ((0 until clearEnv.length()).none { clearEnv.optString(it).trim() == "NODE_OPTIONS" }) {
                appServer.put("clearEnv", clearEnv.put("NODE_OPTIONS"))
                changed = true
            }
        }
        if (appServer.optString("mode", "").trim().lowercase() != CODEX_APP_SERVER_MODE) {
            appServer.put("mode", CODEX_APP_SERVER_MODE)
            changed = true
        }
        if (appServer.optString("approvalPolicy", "").trim().lowercase() != CODEX_APP_SERVER_APPROVAL_POLICY) {
            appServer.put("approvalPolicy", CODEX_APP_SERVER_APPROVAL_POLICY)
            changed = true
        }
        if (appServer.optString("sandbox", "").trim().lowercase() != ProrootManager.codexAppServerSandbox) {
            appServer.put("sandbox", ProrootManager.codexAppServerSandbox)
            changed = true
        }

        return changed
    }

    private fun ensureManagedOpenClawPluginPolicy(json: JSONObject): Boolean {
        var changed = false
        val plugins = json.optJSONObject("plugins") ?: JSONObject().also {
            json.put("plugins", it)
            changed = true
        }


        val allow = plugins.optJSONArray("allow")
        val merged = linkedSetOf<String>()
        if (allow != null) {
            for (index in 0 until allow.length()) {
                val pluginId = allow.optString(index).trim().lowercase()
                if (pluginId.isNotEmpty() && pluginId !in ANDCLAW_RETIRED_OPENCLAW_PLUGIN_IDS) {
                    merged += pluginId
                }
            }
        }
        ANDCLAW_TRUSTED_OPENCLAW_PLUGIN_IDS.forEach { merged += it }

        val expected = merged.toList()
        if (!jsonArrayStringListEquals(allow, expected)) {
            plugins.put("allow", JSONArray(expected))
            changed = true
        }

        return changed
    }

    private fun mergeRequiredExtraArgs(array: JSONArray?): List<String> {
        val merged = mutableListOf<String>()
        if (array != null) {
            for (index in 0 until array.length()) {
                val value = array.optString(index).trim()
                if (value.isNotEmpty() && value !in merged) {
                    merged += value
                }
            }
        }
        ANDROID_CHROMIUM_EXTRA_ARGS.forEach { arg ->
            if (arg !in merged) {
                merged += arg
            }
        }
        return merged
    }

    /**
     * 현재 번들 카탈로그를 우선하고 구형 설치에서는 레지스트리를 사용한다.
     * 내장 모델은 ModelRegistry에서 compat 설정까지 포함된 정확한 정의를 갖고 있으므로
     * 커스텀 등록으로 덮어쓰면 안 된다.
     */
    private fun getBuiltInOpenRouterModelIds(): Set<String> {
        return try {
            OpenClawModelCatalogReader.loadOpenRouterModelIds(prorootManager.rootfsDir)
        } catch (e: Exception) {
            addLog("[andClaw] Failed to read built-in models: ${e.message}")
            emptySet()
        }
    }

    /**
     * 비내장 모델을 models.json에 등록한다.
     * ModelRegistry가 이 파일을 직접 읽어서 모델을 로드한다.
     * 경로: ~/.openclaw/agents/main/agent/models.json
     */
    private fun writeModelsJson(
        modelEntries: List<ModelSelectionEntry>,
    ) {
        try {
            upsertProviderModelsJson(
                provider = "openrouter",
                providerConfig = JSONObject().apply {
                    put("baseUrl", "https://openrouter.ai/api/v1")
                    put("apiKey", "\${OPENROUTER_API_KEY}")
                    put("models", org.json.JSONArray().apply {
                        modelEntries
                            .map { it.copy(id = it.id.trim()) }
                            .filter { it.id.isNotBlank() }
                            .distinctBy { it.id }
                            .forEach { entry ->
                                put(buildModelEntryJson(entry))
                            }
                    })
                },
            )
        } catch (e: Exception) {
            addLog("[andClaw] Failed to write models.json: ${e.message}")
        }
    }

    private fun normalizeOpenAiCompatibleBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isBlank()) return "https://api.openai.com/v1"
        return trimmed
    }

    private fun writeOpenAiCompatibleModelsJson(
        modelEntries: List<ModelSelectionEntry>,
        baseUrl: String,
        apiKey: String,
    ) {
        try {
            upsertProviderModelsJson(
                provider = "openai-compatible",
                providerConfig = JSONObject().apply {
                    put("baseUrl", baseUrl)
                    put("api", "openai-completions")
                    if (apiKey.isNotBlank()) {
                        put("apiKey", "\${OPENAI_COMPAT_API_KEY}")
                    }
                    put("models", org.json.JSONArray().apply {
                        modelEntries
                            .map { it.copy(id = it.id.trim()) }
                            .filter { it.id.isNotBlank() }
                            .distinctBy { it.id }
                            .forEach { entry ->
                                put(buildModelEntryJson(entry))
                            }
                    })
                },
            )
        } catch (e: Exception) {
            addLog("[andClaw] Failed to write openai-compatible models.json: ${e.message}")
        }
    }

    private fun writeOllamaModelsJson(
        modelEntries: List<ModelSelectionEntry>,
        baseUrl: String,
        apiKey: String,
        apiProvider: String = "ollama",
    ) {
        try {
            val providerConfig = JSONObject().apply {
                put("baseUrl", baseUrl)
                put("api", "ollama")
                put("apiKey", when {
                    apiProvider == "ollama-cloud" && apiKey.isNotBlank() -> "OLLAMA_API_KEY"
                    apiProvider == "ollama-cloud" -> ""
                    apiKey.isNotBlank() -> "OLLAMA_API_KEY"
                    else -> "ollama-local"
                })
                put("models", org.json.JSONArray().apply {
                    modelEntries
                        .map { it.copy(id = it.id.trim()) }
                        .filter { it.id.isNotBlank() }
                        .distinctBy { it.id }
                        .forEach { entry ->
                            val modelJson = buildModelEntryJson(entry, api = "ollama")
                            if (apiProvider == "ollama-cloud" && apiKey.isNotBlank()) {
                                modelJson.put("headers", JSONObject().apply {
                                    put("Authorization", "Bearer $apiKey")
                                })
                            }
                            put(modelJson)
                        }
                })
            }
            upsertProviderModelsJson(
                provider = "ollama",
                providerConfig = providerConfig,
            )
            val configPath = File(prorootManager.rootfsDir, "root/.openclaw/openclaw.json")
            val config = if (configPath.exists()) {
                runCatching { JSONObject(configPath.readText()) }.getOrElse { JSONObject() }
            } else {
                JSONObject()
            }
            val models = config.optJSONObject("models") ?: JSONObject().also { config.put("models", it) }
            val providers = models.optJSONObject("providers") ?: JSONObject().also { models.put("providers", it) }
            providers.put("ollama", JSONObject(providerConfig.toString()))
            configPath.parentFile?.mkdirs()
            configPath.writeText(config.toString(2))
        } catch (e: Exception) {
            addLog("[andClaw] Failed to write ollama models.json: ${e.message}")
        }
    }

    private fun pruneUnselectedOpenClawJsonModelProviders(
        config: JSONObject,
        apiProvider: String,
    ): Boolean {
        val providers = config.optJSONObject("models")?.optJSONObject("providers") ?: return false
        val normalizedApiProvider = apiProvider.trim().lowercase()
        val keepProvider = when (normalizedApiProvider) {
            "openai", "openai-codex" -> OpenClawCodexModelScope.OPENAI_PROVIDER
            "ollama", "ollama-cloud" -> "ollama"
            else -> null
        }
        val staleOpenAiProviders = setOf(
            OpenClawCodexModelScope.LEGACY_PROVIDER,
            OpenClawCodexModelScope.LEGACY_CODEX_PROVIDER,
            "ollama",
        )
        val keys = providers.keys().asSequence().toList()
        var changed = false
        keys.forEach { provider ->
            val shouldRemove = if (keepProvider == OpenClawCodexModelScope.OPENAI_PROVIDER) {
                provider.trim().lowercase() in staleOpenAiProviders
            } else {
                provider != keepProvider
            }
            if (shouldRemove) {
                providers.remove(provider)
                changed = true
            }
        }
        return changed
    }

    private fun modelsJsonFile(): File =
        File(prorootManager.rootfsDir, "root/.openclaw/agents/main/agent/models.json")

    private fun readRegisteredCustomModelIdsByProvider(): Map<String, Set<String>> {
        return runCatching {
            val file = modelsJsonFile()
            if (!file.exists()) return emptyMap()
            val root = JSONObject(file.readText())
            val providers = root.optJSONObject("providers") ?: return emptyMap()
            buildMap {
                val providerKeys = providers.keys()
                while (providerKeys.hasNext()) {
                    val provider = providerKeys.next()
                    val providerObject = providers.optJSONObject(provider) ?: continue
                    val models = providerObject.optJSONArray("models") ?: continue
                    val ids = buildSet {
                        for (index in 0 until models.length()) {
                            val modelObject = models.optJSONObject(index) ?: continue
                            val id = modelObject.optString("id").trim()
                            if (id.isNotBlank()) add(id)
                        }
                    }
                    if (ids.isNotEmpty()) {
                        put(provider, ids)
                    }
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun upsertProviderModelsJson(
        provider: String,
        providerConfig: JSONObject,
    ) {
        val file = modelsJsonFile()
        file.parentFile?.mkdirs()
        val root = if (file.exists()) {
            runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }
        } else {
            JSONObject()
        }
        val providers = root.optJSONObject("providers") ?: JSONObject().also { root.put("providers", it) }
        providers.put(provider, JSONObject(providerConfig.toString()))
        file.writeText(root.toString(2))
    }

    private fun removeProviderModelsJson(provider: String) {
        val file = modelsJsonFile()
        if (!file.exists()) return
        runCatching {
            val root = JSONObject(file.readText())
            val providers = root.optJSONObject("providers") ?: return
            providers.remove(provider)
            if (providers.length() == 0) {
                file.delete()
                return
            }
            file.writeText(root.toString(2))
        }.onFailure { throwable ->
            addLog("[andClaw] Failed to remove $provider from models.json: ${throwable.message}")
        }
    }

    private fun sanitizeAgentModelState(
        apiProvider: String,
        selectedEntries: List<ModelSelectionEntry>,
        providerScopedModels: Set<String>,
        primaryProviderScopedModel: String,
        installedOpenClawVersion: String?,
        openAiConnectionMode: OpenAiConnectionMode,
    ) {
        val selectedModelIds = selectedAgentModelIds(
            apiProvider = apiProvider,
            selectedEntries = selectedEntries,
            providerScopedModels = providerScopedModels,
        )
        if (selectedModelIds.isEmpty() || providerScopedModels.isEmpty()) return

        val targetProvider = targetAgentModelProvider(
            apiProvider = apiProvider,
            installedOpenClawVersion = installedOpenClawVersion,
        )
        val targetSessionModel = targetAgentSessionModel(
            apiProvider = apiProvider,
            targetProvider = targetProvider,
            providerScopedModel = primaryProviderScopedModel,
        )
        if (targetSessionModel.isBlank()) return

        sanitizeAgentModelsJson(apiProvider, selectedModelIds, targetProvider)
        sanitizeAgentSessionsJson(
            targetProvider = targetProvider,
            targetModel = targetSessionModel,
            openAiConnectionMode = openAiConnectionMode,
        )
    }

    private fun sanitizeAgentModelsJson(
        apiProvider: String,
        selectedModelIds: Set<String>,
        targetProvider: String,
    ) {
        val file = modelsJsonFile()
        if (!file.exists()) return

        runCatching {
            val root = JSONObject(file.readText())
            val providers = root.optJSONObject("providers") ?: return
            val allowedProviders = modelsJsonProviderNamesFor(apiProvider)
            val shouldRewriteProvider = shouldRewriteAgentModelProvider(apiProvider)
            val providerKeys = providers.keys().asSequence().toList()
            var changed = false

            providerKeys.forEach { provider ->
                val normalizedProvider = provider.trim().lowercase()
                val providerObject = providers.optJSONObject(provider)
                if (normalizedProvider !in allowedProviders || providerObject == null) {
                    providers.remove(provider)
                    changed = true
                    return@forEach
                }

                val models = providerObject.optJSONArray("models")
                if (models == null) {
                    providers.remove(provider)
                    changed = true
                    return@forEach
                }

                val allowedIds = selectedModelIdsForModelsJsonProvider(apiProvider, selectedModelIds)
                val filteredModels = JSONArray()
                var modelsChanged = false
                for (index in 0 until models.length()) {
                    val modelObject = models.optJSONObject(index) ?: continue
                    val rawModelId = modelObject.optString("id").trim()
                    val modelId = normalizeAgentModelsJsonModelId(apiProvider, rawModelId)
                    if (modelId in allowedIds) {
                        if (modelId != rawModelId) {
                            filteredModels.put(JSONObject(modelObject.toString()).apply {
                                put("id", modelId)
                            })
                            modelsChanged = true
                        } else {
                            filteredModels.put(modelObject)
                        }
                    }
                }

                if (filteredModels.length() == 0) {
                    providers.remove(provider)
                    changed = true
                } else if (shouldRewriteProvider && (normalizedProvider != targetProvider || provider != targetProvider)) {
                    val updatedProviderObject = JSONObject(providerObject.toString()).apply {
                        put("models", filteredModels)
                    }
                    val mergedProviderObject = mergeAgentProviderModelsJson(
                        existing = providers.optJSONObject(targetProvider),
                        incoming = updatedProviderObject,
                    )
                    providers.put(targetProvider, mergedProviderObject)
                    providers.remove(provider)
                    changed = true
                } else if (filteredModels.length() != models.length() || modelsChanged) {
                    providerObject.put("models", filteredModels)
                    changed = true
                }
            }

            if (!changed) return
            if (providers.length() == 0) {
                file.delete()
            } else {
                file.writeText(root.toString(2))
            }
            addLog("[andClaw] Pruned agent models.json to selected model(s)")
        }.onFailure { throwable ->
            addLog("[andClaw] Failed to prune agent models.json: ${throwable.message}")
        }
    }

    private fun sanitizeAgentSessionsJson(
        targetProvider: String,
        targetModel: String,
        openAiConnectionMode: OpenAiConnectionMode,
    ) {
        val file = OpenAiCanonicalRuntimeState.legacySessionIndex(prorootManager.rootfsDir) ?: return

        runCatching {
            val root = JSONObject(file.readText())
            val keys = root.keys().asSequence().toList()
            var changed = false

            keys.forEach { key ->
                val entry = root.optJSONObject(key) ?: return@forEach
                if (syncAgentSessionModelStateToPrimary(
                        entry = entry,
                        targetProvider = targetProvider,
                        targetModel = targetModel,
                        openAiConnectionMode = openAiConnectionMode,
                    )
                ) {
                    changed = true
                }
            }

            if (changed) {
                file.writeText(root.toString(2))
                addLog("[andClaw] Synced agent session model state to primary model")
            }
        }.onFailure { throwable ->
            addLog("[andClaw] Failed to sync agent sessions.json: ${throwable.message}")
        }
    }

    private fun syncAgentSessionModelStateToPrimary(
        entry: JSONObject,
        targetProvider: String,
        targetModel: String,
        openAiConnectionMode: OpenAiConnectionMode,
    ): Boolean {
        if (
            targetProvider == "openai" &&
            sessionHasExplicitNonOpenAiRoute(entry)
        ) {
            return false
        }

        var changed = false
        val previousOverrideModel = entry.optString("modelOverride").trim()
        val previousModel = entry.optString("model").trim()
        val overrideModelChanged = previousOverrideModel.isNotBlank() &&
            normalizeAgentSessionModelForComparison(targetProvider, previousOverrideModel) != targetModel
        val sessionModelChanged = previousModel.isNotBlank() &&
            normalizeAgentSessionModelForComparison(targetProvider, previousModel) != targetModel
        val modelChanged = overrideModelChanged || sessionModelChanged

        fun putStringIfChanged(key: String, value: String) {
            if (entry.optString(key) != value) {
                entry.put(key, value)
                changed = true
            }
        }

        putStringIfChanged("providerOverride", targetProvider)
        putStringIfChanged("modelOverride", targetModel)
        putStringIfChanged("modelProvider", targetProvider)
        putStringIfChanged("model", targetModel)

        if (modelChanged) {
            if (entry.has("modelOverrideSource")) {
                entry.remove("modelOverrideSource")
                changed = true
            }
            if (entry.has("modelOverrideCompactionCount")) {
                entry.remove("modelOverrideCompactionCount")
                changed = true
            }
        }


        if (targetProvider == "openai") {
            for (key in listOf("agentHarnessId", "agentRuntimeOverride")) {
                if (entry.has(key)) {
                    entry.remove(key)
                    changed = true
                }
            }
            val targetProfileId =
                OpenAiCanonicalRuntimeState.launchPolicy(openAiConnectionMode).authProfileId
            val authProfileOverride = entry.optString("authProfileOverride").trim()
            val isOpenAiProfileOverride =
                authProfileOverride.startsWith("openai:") ||
                    authProfileOverride.startsWith("openai-codex:")
            if (isOpenAiProfileOverride && authProfileOverride != targetProfileId) {
                entry.remove("authProfileOverride")
                entry.remove("authProfileOverrideSource")
                changed = true
            }
        }
        return changed
    }
    private fun sessionHasExplicitNonOpenAiRoute(entry: JSONObject): Boolean {
        val openAiProviders = setOf("openai", "openai-codex", "codex", "codex-cli")
        val providerRefs = listOf("modelProvider", "providerOverride", "provider")
            .map { entry.optString(it).trim().lowercase() }
            .filter(String::isNotBlank)
        if (providerRefs.any { it !in openAiProviders }) return true
        val modelRefs = listOf("model", "modelOverride")
            .map { entry.optString(it).trim().lowercase() }
            .filter { it.contains("/") }
        if (
            modelRefs.any {
                it.substringBefore("/") !in openAiProviders
            }
        ) {
            return true
        }
        val authProfileRefs = listOf("authProfileOverride", "authProfile")
            .map { entry.optString(it).trim().lowercase() }
            .filter(String::isNotBlank)
        return authProfileRefs.any {
            it.substringBefore(":") !in openAiProviders
        }
    }


    private fun normalizeAgentSessionModelForComparison(
        targetProvider: String,
        model: String,
    ): String {
        val normalizedModel = model.trim()
        if (normalizedModel.isBlank()) return ""
        val aliases = providerAliasesForAgentModel(targetProvider) + targetProvider.trim().lowercase()
        val unscoped = aliases
            .firstNotNullOfOrNull { alias ->
                normalizedModel.removePrefix("$alias/")
                    .takeIf { it.length != normalizedModel.length }
            }
            ?: normalizedModel
        return if (targetProvider in codexAgentProviderAliases()) {
            OpenClawCodexModelScope.bareModelId(unscoped)
        } else {
            unscoped
        }
    }

    private fun providerAliasesForAgentModel(provider: String): Set<String> {
        val normalized = provider.trim().lowercase()
        return when (normalized) {
            "" -> emptySet()
            "codex" -> setOf("codex", "openai-codex")
            "ollama-cloud" -> setOf("ollama-cloud", "ollama")
            else -> setOf(normalized)
        }
    }

    private fun modelsJsonProviderNamesFor(apiProvider: String): Set<String> {
        return when (val provider = apiProvider.trim().lowercase()) {
            "openai-codex" -> codexAgentProviderAliases()
            "ollama", "ollama-cloud" -> setOf("ollama")
            else -> setOf(provider)
        }
    }

    private fun selectedModelIdsForModelsJsonProvider(
        apiProvider: String,
        selectedModelIds: Set<String>,
    ): Set<String> {
        return when (apiProvider.trim().lowercase()) {
            "openai-codex" -> selectedModelIds
                .map { OpenClawCodexModelScope.bareModelId(it) }
                .filter { it.isNotBlank() }
                .toSet()
            "openai-compatible" -> selectedModelIds
                .map { it.removePrefix("openai-compatible/") }
                .filter { it.isNotBlank() }
                .toSet()
            "ollama", "ollama-cloud" -> selectedModelIds
                .map { it.removePrefix("ollama-cloud/").removePrefix("ollama/").removeSuffix(":latest") }
                .filter { it.isNotBlank() }
                .toSet()
            else -> selectedModelIds
        }
    }

    private fun selectedAgentModelIds(
        apiProvider: String,
        selectedEntries: List<ModelSelectionEntry>,
        providerScopedModels: Set<String>,
    ): Set<String> {
        return when (apiProvider.trim().lowercase()) {
            "openai-codex" -> providerScopedModels
                .map { OpenClawCodexModelScope.bareModelId(it) }
                .filter { it.isNotBlank() && !it.contains("/") }
                .toSet()
            else -> selectedEntries
                .map { it.id.trim() }
                .filter { it.isNotBlank() }
                .toSet()
        }
    }

    private fun targetAgentModelProvider(
        apiProvider: String,
        installedOpenClawVersion: String?,
    ): String {
        return when (val provider = apiProvider.trim().lowercase()) {
            "openai-codex" -> OpenClawCodexModelScope.providerForInstalledVersion(installedOpenClawVersion)
            "ollama-cloud" -> "ollama"
            else -> provider
        }
    }

    private fun targetAgentSessionModel(
        apiProvider: String,
        targetProvider: String,
        providerScopedModel: String,
    ): String {
        val normalizedModel = providerScopedModel.trim()
        val targetPrefix = "${targetProvider.trim().lowercase()}/"
        val bareModel = if (normalizedModel.startsWith(targetPrefix)) {
            normalizedModel.removePrefix(targetPrefix)
        } else {
            normalizedModel
        }
        return normalizeAgentModelsJsonModelId(apiProvider, bareModel)
    }

    private fun shouldRewriteAgentModelProvider(apiProvider: String): Boolean {
        return apiProvider.trim().lowercase() == "openai-codex"
    }

    private fun normalizeAgentModelsJsonModelId(apiProvider: String, modelId: String): String {
        return when (apiProvider.trim().lowercase()) {
            "openai-codex" -> OpenClawCodexModelScope.bareModelId(modelId)
            else -> modelId.trim()
        }
    }

    private fun codexAgentProviderAliases(): Set<String> {
        return setOf(
            OpenClawCodexModelScope.OPENAI_PROVIDER,
            OpenClawCodexModelScope.LEGACY_PROVIDER,
            OpenClawCodexModelScope.LEGACY_CODEX_PROVIDER,
        )
    }

    private fun mergeAgentProviderModelsJson(
        existing: JSONObject?,
        incoming: JSONObject,
    ): JSONObject {
        val merged = if (existing != null) JSONObject(existing.toString()) else JSONObject(incoming.toString())
        val mergedModels = JSONArray()
        val seenIds = mutableSetOf<String>()

        fun appendModels(models: JSONArray?) {
            if (models == null) return
            for (index in 0 until models.length()) {
                val modelObject = models.optJSONObject(index) ?: continue
                val modelId = modelObject.optString("id").trim()
                if (modelId.isNotBlank() && seenIds.add(modelId)) {
                    mergedModels.put(modelObject)
                }
            }
        }

        appendModels(existing?.optJSONArray("models"))
        appendModels(incoming.optJSONArray("models"))
        merged.put("models", mergedModels)
        return merged
    }

    private fun buildModelEntryJson(entry: ModelSelectionEntry, api: String = "openai-completions"): JSONObject {
        val inputTypes = org.json.JSONArray().apply {
            put("text")
            if (entry.supportsImages) put("image")
        }
        return JSONObject().apply {
            put("id", entry.id)
            put("name", entry.id)
            put("api", api)
            put("reasoning", entry.supportsReasoning)
            put("input", inputTypes)
            put("cost", JSONObject().apply {
                put("input", 0)
                put("output", 0)
                put("cacheRead", 0)
                put("cacheWrite", 0)
            })
            put("contextWindow", entry.contextLength.coerceAtLeast(1))
            put("maxTokens", entry.maxOutputTokens.coerceAtLeast(1))
        }
    }

    /**
     * 기존 사용자의 .profile에 누락된 환경변수를 추가하고,
     * 필요한 디렉토리를 생성한다.
     */
    private fun ensureProfileEnvVars() {
        val profileFile = File(prorootManager.rootfsDir, "root/.profile")
        if (!profileFile.exists()) return
        var content = profileFile.readText()

        // Migrate: flat NODE_COMPILE_CACHE → per-PID ($$ 버전)
        // 기존 사용자의 .profile에 /root/.cache/node-compile-cache (flat) 있으면
        // 프로세스별 디렉토리로 교체 (Bus error 방지)
        val oldCacheLine = "export NODE_COMPILE_CACHE=/root/.cache/node-compile-cache"
        val newCacheLine = "export NODE_COMPILE_CACHE=/root/.cache/node-compile-cache/\$\$"
        if (content.contains(oldCacheLine) && !content.contains("/\$\$")) {
            content = content.replace(oldCacheLine, newCacheLine)
            profileFile.writeText(content)
        }

        val appends = buildString {
            if (!content.contains("NODE_COMPILE_CACHE")) {
                appendLine(newCacheLine)
            }
            if (!content.contains("OPENCLAW_NO_RESPAWN")) {
                appendLine("export OPENCLAW_NO_RESPAWN=1")
            }
        }
        if (appends.isNotBlank()) {
            profileFile.appendText(appends)
        }
        // V8 compile cache 베이스 디렉토리 보장
        File(prorootManager.rootfsDir, "root/.cache/node-compile-cache").mkdirs()
    }

    private fun invalidateCompileCacheIfVersionChanged() {
        val cacheDir = File(prorootManager.rootfsDir, "root/.cache/node-compile-cache")
        if (!cacheDir.exists()) return
        val versionFile = File(cacheDir, ".cache-version")
        if (versionFile.exists() && versionFile.readText().trim() == OPENCLAW_PATCH_VERSION) return
        addLog("[andClaw] Invalidating Node.js compile cache (version changed)")
        cacheDir.listFiles()?.forEach { if (it.name != ".cache-version") it.deleteRecursively() }
        versionFile.writeText(OPENCLAW_PATCH_VERSION)
    }

    private fun SQLiteConnection.readAgentSchemaVersion(): Int? =
        prepare(
            """
            SELECT schema_version
            FROM schema_meta
            WHERE meta_key = 'primary' AND role = 'agent'
            """.trimIndent(),
        ).use { cursor ->
            if (!cursor.step()) return null
            val value = cursor.getInt(0)
            if (cursor.step()) return null
            value
        }

    private fun SQLiteConnection.readParticipantColumnShape(tableName: String): List<List<Any>> =
        prepare("SELECT name, type, pk FROM pragma_table_info(?) ORDER BY cid").use { cursor ->
            cursor.bindText(1, tableName)
            buildList {
                while (cursor.step()) {
                    add(
                        listOf(
                            cursor.getText(0),
                            cursor.getText(1).uppercase(),
                            cursor.getInt(2),
                        ),
                    )
                }
            }
        }

    private fun SQLiteConnection.hasIdentityParticipantColumnShape(tableName: String): Boolean =
        readParticipantColumnShape(tableName) == listOf(
            listOf("session_key", "TEXT", 1),
            listOf("identity_namespace", "TEXT", 2),
            listOf("actor_id", "TEXT", 3),
            listOf("contribution_count", "INTEGER", 0),
            listOf("first_prompted_at", "INTEGER", 0),
            listOf("last_prompted_at", "INTEGER", 0),
        )

    private fun invalidateOpenClawStartupMaintenanceMarkerForParticipantStaging() {
        val markerFile = File(prorootManager.rootfsDir, OPENCLAW_STARTUP_MAINTENANCE_MARKER)
        check(!markerFile.exists() || markerFile.delete()) {
            "Cannot invalidate OpenClaw startup maintenance before preserving participant data."
        }
    }

    internal fun stageOpenClawIdentityParticipantsForMigrationIfNeeded(): Boolean {
        val databaseFile = File(prorootManager.rootfsDir, OPENCLAW_AGENT_DATABASE_PATH)
        if (OpenClawSqlite.isMissing(databaseFile)) return false

        var stagedRows = 0L
        var stagedFromVersion = 0
        OpenClawSqlite.write(databaseFile) { database ->
            if (database.hasTable(OPENCLAW_AGENT_PARTICIPANTS_STAGING_TABLE)) {
                invalidateOpenClawStartupMaintenanceMarkerForParticipantStaging()
                return false
            }
            if (!database.hasTable("session_participants")) return false

            val userVersion = database.scalarLong("PRAGMA user_version").toInt()
            val schemaVersion = database.readAgentSchemaVersion() ?: return false
            if (
                userVersion >= OPENCLAW_AGENT_IDENTITY_SCHEMA_VERSION &&
                schemaVersion == userVersion
            ) {
                return false
            }
            if (
                userVersion !in 1 until OPENCLAW_AGENT_IDENTITY_SCHEMA_VERSION ||
                schemaVersion != userVersion
            ) {
                addLog(
                    "[andClaw] OpenClaw agent schema needs upstream diagnosis " +
                        "(user_version=$userVersion, schema_version=$schemaVersion, " +
                        "participant_columns=${database.readParticipantColumnShape("session_participants")}).",
                )
                return false
            }
            if (!database.hasIdentityParticipantColumnShape("session_participants")) {
                addLog(
                    "[andClaw] OpenClaw agent participant schema is not safe to stage " +
                        "(user_version=$userVersion, schema_version=$schemaVersion, " +
                        "columns=${database.readParticipantColumnShape("session_participants")}).",
                )
                return false
            }

            stagedRows = database.scalarLong("SELECT COUNT(*) FROM session_participants")
            stagedFromVersion = userVersion
            invalidateOpenClawStartupMaintenanceMarkerForParticipantStaging()
            database.writeTransaction {
                database.execSQL(
                    """
                    CREATE TABLE $OPENCLAW_AGENT_PARTICIPANTS_STAGING_TABLE AS
                    SELECT
                      session_key,
                      identity_namespace,
                      actor_id,
                      contribution_count,
                      first_prompted_at,
                      last_prompted_at
                    FROM session_participants
                    """.trimIndent(),
                )
                database.execSQL("DROP TABLE session_participants")
            }
        }

        addLog(
            "[andClaw] Staged $stagedRows OpenClaw identity participant row(s) " +
                "while migrating agent schema from version $stagedFromVersion.",
        )
        return true
    }

    internal fun restoreStagedOpenClawIdentityParticipantsIfNeeded(): Boolean {
        val databaseFile = File(prorootManager.rootfsDir, OPENCLAW_AGENT_DATABASE_PATH)
        if (OpenClawSqlite.isMissing(databaseFile)) return false

        var restoredRows = 0L
        OpenClawSqlite.write(databaseFile) { database ->
            if (!database.hasTable(OPENCLAW_AGENT_PARTICIPANTS_STAGING_TABLE)) return false
            if (!database.hasTable("session_participants")) return false

            val userVersion = database.scalarLong("PRAGMA user_version").toInt()
            val schemaVersion = database.readAgentSchemaVersion() ?: return false
            if (
                userVersion < OPENCLAW_AGENT_IDENTITY_SCHEMA_VERSION ||
                schemaVersion != userVersion ||
                !database.hasIdentityParticipantColumnShape("session_participants")
            ) {
                return false
            }

            val destinationRows = database.scalarLong("SELECT COUNT(*) FROM session_participants")
            check(destinationRows == 0L) {
                "OpenClaw created participant rows before andClaw could restore staged data."
            }
            restoredRows = database.scalarLong("SELECT COUNT(*) FROM $OPENCLAW_AGENT_PARTICIPANTS_STAGING_TABLE")

            database.writeTransaction {
                database.execSQL(
                    """
                    INSERT INTO session_participants (
                      session_key,
                      identity_namespace,
                      actor_id,
                      contribution_count,
                      first_prompted_at,
                      last_prompted_at
                    )
                    SELECT
                      session_key,
                      identity_namespace,
                      actor_id,
                      COALESCE(contribution_count, 1),
                      first_prompted_at,
                      last_prompted_at
                    FROM $OPENCLAW_AGENT_PARTICIPANTS_STAGING_TABLE
                    """.trimIndent(),
                )
                val insertedRows = database.scalarLong("SELECT COUNT(*) FROM session_participants")
                check(insertedRows == restoredRows) {
                    "OpenClaw participant restore count mismatch: expected $restoredRows, got $insertedRows."
                }
                database.execSQL("DROP TABLE $OPENCLAW_AGENT_PARTICIPANTS_STAGING_TABLE")
            }
        }

        addLog("[andClaw] Restored $restoredRows staged OpenClaw identity participant row(s).")
        return true
    }

    private fun hasStagedOpenClawIdentityParticipants(): Boolean {
        val databaseFile = File(prorootManager.rootfsDir, OPENCLAW_AGENT_DATABASE_PATH)
        if (OpenClawSqlite.isMissing(databaseFile)) return false
        return OpenClawSqlite.read(databaseFile) { it.hasTable(OPENCLAW_AGENT_PARTICIPANTS_STAGING_TABLE) }
    }

    internal fun buildOpenClawStartupMaintenanceEnv(): Map<String, String> = buildMap {
        put("OPENCLAW_SERVICE_REPAIR_POLICY", "external")
        put("HOME", "/root")
        put("PATH", "${prorootManager.codexAppServerPathDir}:/usr/local/bin:/usr/bin:/bin")
        put("LANG", "C.UTF-8")
        put("UV_USE_IO_URING", "0")
        put("NODE_COMPILE_CACHE", ProrootManager.openClawMaintenanceCompileCache(prorootManager.rootfsDir))
        put("OPENCLAW_NO_RESPAWN", "1")
        put("ANDCLAW_OPENCLAW_OWNERSHIP_DIAGNOSTICS", "1")
        put("OPENCLAW_GATEWAY_STARTUP_TRACE", "1")
        put("OPENCLAW_DISABLE_BONJOUR", "1")
        put("PLAYWRIGHT_BROWSERS_PATH", "/root/.cache/ms-playwright")
        put("ANDCLAW_STARTUP_MAINTENANCE_MARKER", "/root/.openclaw/.andclaw-startup-maintenance")
        putAll(buildOpenClawCliEnv())
        put("PROROOT_PROBE_PHASE", "gateway-startup-maintenance")
    }

    private fun recoverOpenClawGatewayLocksIfNeeded(
        runtime: ExecutionRuntime,
        startupLifetime: StartupCommandLifetime?,
    ) {
        // Only proroot exposes the native app UID used by its private ownership locks.
        if (runtime != ExecutionRuntime.PROROOT) return
        val rootfsDir = prorootManager.rootfsDir
        val proof = OpenClawGatewayLockRecovery.capture(
            rootfsDir,
            android.os.Process.myUid(),
            prorootManager.foreignPrivateGatewayLockOwnerProbe(),
        ) ?: return
        // A proof belongs to one startup attempt, never to a reusable maintenance script.
        val script = File.createTempFile(
            ".andclaw-gateway-lock-recovery-", ".mjs", File(rootfsDir, "root"),
        )
        try {
            script.writeText(buildOpenClawGatewayLockRecoveryScript(proof))
            val fingerprints = runCatching { prorootManager.gatewayLockRuntimeFingerprint() }.getOrNull()
            addLog("[andClaw] Gateway ownership runtime fingerprints: ${fingerprints ?: "unavailable"}")
            val result = prorootManager.executeWithResult(
                command = "export NODE_OPTIONS='--require /root/.openclaw-patch.js' && " +
                    "${ProrootManager.OPENCLAW_NODE_BIN} '/root/${script.name}' 2>&1",
                timeoutMs = 15_000L,
                extraEnv = buildOpenClawStartupMaintenanceEnv() + mapOf(
                    "PROROOT_UNLINK_DIAGNOSTICS" to "1",
                    "PROROOT_LOG_APPEND" to ProrootGatewayLog.hostFile(rootfsDir).absolutePath,
                ),
                captureViaTempFile = true,
                runtime = runtime,
                returnFailureDiagnostics = true,
                startupLifetime = startupLifetime,
            )
            startupLifetime?.ensureActive()
            result?.output?.let { output ->
                projectNativeUnlinkRefusalRows(output).forEach { row ->
                    addLog("[andClaw] Gateway ownership native refusal: $row")
                }
            }
            if (result == null || result.timedOut || result.exitCode != 0) {
                val exit = result?.exitCode?.toString() ?: "unavailable"
                val detail = result?.output?.takeLast(4_000)?.trim()
                    .orEmpty().ifBlank { "No diagnostic output." }
                throw IllegalStateException(
                    "OpenClaw gateway ownership recovery failed (exit: $exit). $detail",
                )
            }
            addLog(
                "[andClaw] Recovered ${proof.getJSONArray("locks").length()} OpenClaw ownership locks " +
                    "with native-proven foreign private-store owners.",
            )
        } finally {
            script.delete()
        }
    }

    private fun startupCommandTimeoutMs(runtime: ExecutionRuntime): Long? = when (runtime) {
        ExecutionRuntime.PROOT -> null
        ExecutionRuntime.PROROOT -> GATEWAY_STARTUP_PHASE_TIMEOUT_MS
    }

    private fun runOpenClawLegacyOAuthSidecarMigrationPreflight(
        runtime: ExecutionRuntime,
        maintenanceEnv: Map<String, String>,
        startupLifetime: StartupCommandLifetime?,
    ) {
        val rootDirectory = File(prorootManager.rootfsDir, "root")
        check(rootDirectory.isDirectory || rootDirectory.mkdirs()) {
            "Cannot prepare the OpenClaw credential migration script directory."
        }
        val script = File.createTempFile(
            ".andclaw-oauth-sidecar-migration-", ".mjs", rootDirectory,
        )
        try {
            script.writeText(buildOpenClawLegacyOAuthSidecarMigrationScript())
            val preflightEnv = if (runtime == ExecutionRuntime.PROROOT) {
                val fingerprints = runCatching { prorootManager.gatewayLockRuntimeFingerprint() }.getOrNull()
                addLog("[andClaw] OAuth preservation runtime fingerprints: ${fingerprints ?: "unavailable"}")
                maintenanceEnv + mapOf(
                    "PROROOT_UNLINK_DIAGNOSTICS" to "1",
                    "PROROOT_LOG_APPEND" to ProrootGatewayLog.hostFile(prorootManager.rootfsDir).absolutePath,
                )
            } else {
                maintenanceEnv
            }
            val result = prorootManager.executeWithResult(
                command = "export NODE_OPTIONS='--require /root/.openclaw-patch.js' && " +
                    "${ProrootManager.OPENCLAW_NODE_BIN} '/root/${script.name}' 2>&1",
                timeoutMs = startupCommandTimeoutMs(runtime),
                extraEnv = preflightEnv,
                captureViaTempFile = true,
                runtime = runtime,
                returnFailureDiagnostics = true,
                startupLifetime = startupLifetime,
            )
            startupLifetime?.ensureActive()
            result?.output?.let { output ->
                projectNativeUnlinkRefusalRows(output).forEach { row ->
                    addLog("[andClaw] OAuth preservation native refusal: $row")
                }
            }
            result?.output
                ?.lineSequence()
                ?.map { it.trim() }
                ?.filter { it.startsWith("[andClaw]") }
                ?.forEach(::addLog)
            if (result == null || result.timedOut || result.exitCode != 0) {
                val exit = result?.exitCode?.toString() ?: "unavailable"
                throw IllegalStateException(
                    "OpenClaw OAuth credential preservation failed (exit: $exit). " +
                        "Original credential data remains preserved for recovery.",
                )
            }
        } finally {
            script.delete()
        }
    }

    private fun runOpenClawExecApprovalsMigrationPreflightIfNeeded(
        runtime: ExecutionRuntime,
        maintenanceEnv: Map<String, String>,
        startupLifetime: StartupCommandLifetime?,
    ) {
        val rootfsDir = prorootManager.rootfsDir
        val legacyFile = File(rootfsDir, OPENCLAW_EXEC_APPROVALS_LEGACY_PATH)
        val claimFile = File(rootfsDir, OPENCLAW_EXEC_APPROVALS_CLAIM_PATH)
        if (!legacyFile.exists() && !claimFile.exists()) return

        File(rootfsDir, OPENCLAW_EXEC_APPROVALS_MIGRATION_SCRIPT_PATH).apply {
            parentFile?.mkdirs()
            writeText(buildOpenClawExecApprovalsMigrationScript())
        }
        addLog("[andClaw] Running canonical OpenClaw exec approvals migration preflight...")
        val command = "export NODE_OPTIONS='--require /root/.openclaw-patch.js' && " +
            "${ProrootManager.OPENCLAW_NODE_BIN} " +
            "$OPENCLAW_EXEC_APPROVALS_MIGRATION_SCRIPT_GUEST_PATH 2>&1"
        val result = prorootManager.executeWithResult(
            command = command,
            timeoutMs = startupCommandTimeoutMs(runtime),
            extraEnv = maintenanceEnv,
            captureViaTempFile = true,
            runtime = runtime,
            returnFailureDiagnostics = true,
            startupLifetime = startupLifetime,
        )
        startupLifetime?.ensureActive()
        result?.output
            ?.lineSequence()
            ?.map { it.trim() }
            ?.filter { it.startsWith("[andClaw]") }
            ?.forEach(::addLog)
        if (result == null || result.timedOut || result.exitCode != 0) {
            val exit = result?.exitCode?.toString() ?: "unavailable"
            val detail = result?.output
                ?.takeLast(4_000)
                ?.trim()
                .orEmpty()
                .ifBlank { "No diagnostic output." }
            throw IllegalStateException(
                "OpenClaw exec approvals migration preflight failed (exit: $exit). $detail",
            )
        }
    }

    private fun runOpenClawDanglingTranscriptArchiveRecoveryPreflight(
        runtime: ExecutionRuntime,
        maintenanceEnv: Map<String, String>,
        startupLifetime: StartupCommandLifetime?,
    ) {
        val rootfsDir = prorootManager.rootfsDir
        File(rootfsDir, OPENCLAW_TRANSCRIPT_ARCHIVE_RECOVERY_SCRIPT_PATH).apply {
            parentFile?.mkdirs()
            writeText(buildOpenClawDanglingTranscriptArchiveRecoveryScript())
        }
        addLog("[andClaw] Checking pending OpenClaw transcript archives for native unlink damage...")
        val command = "export NODE_OPTIONS='--require /root/.openclaw-patch.js' && " +
            "${ProrootManager.OPENCLAW_NODE_BIN} " +
            "$OPENCLAW_TRANSCRIPT_ARCHIVE_RECOVERY_SCRIPT_GUEST_PATH 2>&1"
        val result = prorootManager.executeWithResult(
            command = command,
            timeoutMs = startupCommandTimeoutMs(runtime),
            extraEnv = maintenanceEnv,
            captureViaTempFile = true,
            runtime = runtime,
            returnFailureDiagnostics = true,
            startupLifetime = startupLifetime,
        )
        startupLifetime?.ensureActive()
        result?.output
            ?.lineSequence()
            ?.map { it.trim() }
            ?.filter { it.startsWith("[andClaw]") }
            ?.forEach(::addLog)
        if (result == null || result.timedOut || result.exitCode != 0) {
            val exit = result?.exitCode?.toString() ?: "unavailable"
            val detail = result?.output
                ?.takeLast(4_000)
                ?.trim()
                .orEmpty()
                .ifBlank { "No diagnostic output." }
            throw IllegalStateException(
                "OpenClaw pending transcript archive recovery preflight failed (exit: $exit). $detail",
            )
        }
    }

    private fun captureOpenClawAgentLeaseDiagnostics(
        runtime: ExecutionRuntime,
        maintenanceEnv: Map<String, String>,
        installedVersion: String,
        startupLifetime: StartupCommandLifetime?,
    ) {
        try {
            val diagnostic = OpenClawAgentLeaseDiagnostics.collect(prorootManager.rootfsDir)
                .put("openClawVersion", installedVersion)
                .put("runtime", runtime.storageValue)
            val file = File(prorootManager.rootfsDir, OpenClawAgentLeaseDiagnostics.RELATIVE_PATH)
            file.parentFile?.mkdirs()
            file.writeText(diagnostic.toString(2))
            val probe = prorootManager.executeWithResult(
                command = "exec ${ProrootManager.OPENCLAW_NODE_BIN} -e " +
                    shellSingleQuote(OpenClawAgentLeaseDiagnostics.guestProbeScript(diagnostic)) + " 2>&1",
                timeoutMs = 10_000L,
                extraEnv = maintenanceEnv,
                captureViaTempFile = true,
                runtime = runtime,
                returnFailureDiagnostics = true,
                startupLifetime = startupLifetime,
            )
            startupLifetime?.ensureActive()
            val guest = JSONObject()
                .put("exitCode", probe?.exitCode ?: JSONObject.NULL)
                .put("timedOut", probe?.timedOut ?: JSONObject.NULL)
            if (probe != null && !probe.timedOut && probe.exitCode == 0) {
                try {
                    guest.put("result", JSONObject(probe.output.take(16_000)))
                } catch (error: Exception) {
                    guest.put("parseError", error.javaClass.simpleName)
                }
            }
            diagnostic.put("guest", guest)
            file.writeText(diagnostic.toString(2))
            addLog("[andClaw] Captured read-only agent database lease diagnostics for the error report.")
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (unconfirmed: StartupCommandTerminationException) {
            throw unconfirmed
        } catch (error: Exception) {
            addLog("[andClaw] Agent database lease diagnostics unavailable: ${error.javaClass.simpleName}")
        }
    }

    private fun initializeOpenClawPluginIndex(
        runtime: ExecutionRuntime,
        startupLifetime: StartupCommandLifetime?,
    ) {
        val script = File.createTempFile(
            ".andclaw-plugin-index-", ".mjs", File(prorootManager.rootfsDir, "root"),
        )
        try {
            script.writeText(OpenClawPluginInstallStateStore.buildInitializationScript(prorootManager.rootfsDir))
            val result = prorootManager.executeWithResult(
                command = "export NODE_OPTIONS='--require /root/.openclaw-patch.js' && " +
                    "${ProrootManager.OPENCLAW_NODE_BIN} '/root/${script.name}' 2>&1",
                timeoutMs = startupCommandTimeoutMs(runtime),
                extraEnv = buildOpenClawStartupMaintenanceEnv(),
                captureViaTempFile = true,
                runtime = runtime,
                returnFailureDiagnostics = true,
                startupLifetime = startupLifetime,
            )
            startupLifetime?.ensureActive()
            if (result == null || result.timedOut || result.exitCode != 0) {
                val exit = result?.exitCode?.toString() ?: "unavailable"
                val detail = result?.output?.takeLast(4_000)?.trim()
                    .orEmpty().ifBlank { "No diagnostic output." }
                throw IllegalStateException(
                    "OpenClaw plugin index initialization failed (exit: $exit). $detail",
                )
            }
            addLog("[andClaw] Initialized bundled plugin records in canonical SQLite.")
        } finally {
            script.delete()
        }
    }

    /** App updates that keep the engine never reach the installer's cleanup, so startup runs it too. */
    private fun reclaimOpenClawStorage(runtime: ExecutionRuntime, startupLifetime: StartupCommandLifetime?) {
        try {
            OpenClawStorageCleaner(prorootManager, BuildConfig.VERSION_CODE) { addLog("[andClaw] $it") }
                .reclaim(runtime, startupLifetime, budgetMs = STARTUP_STORAGE_RECLAIM_BUDGET_MS)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (unconfirmed: StartupCommandTerminationException) {
            throw unconfirmed
        } catch (error: Exception) {
            startupLifetime?.ensureActive()
            addLog("[andClaw] WARNING: Storage cleanup failed: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    internal fun runOpenClawStartupMigrationMaintenanceIfNeeded(
        runtime: ExecutionRuntime,
        startupLifetime: StartupCommandLifetime? = null,
    ) {
        startupLifetime?.ensureActive()
        val reclaimedNativeLogBytes = ProrootGatewayLog.reclaim(prorootManager.rootfsDir)
        if (reclaimedNativeLogBytes > 0) {
            addLog("[andClaw] Reclaimed oversized native Gateway log in place ($reclaimedNativeLogBytes bytes).")
        }
        val installedVersion = checkNotNull(readInstalledOpenClawVersion()) {
            "Cannot determine the installed OpenClaw version before startup maintenance."
        }
        recoverOpenClawGatewayLocksIfNeeded(runtime, startupLifetime)
        var needsPluginIndexInitialization = false
        val pluginTemplateFile = File(
            prorootManager.rootfsDir,
            "root/.openclaw/andclaw-bundled-plugins/install-records.json",
        )
        if (pluginTemplateFile.isFile) {
            val pluginMerge = OpenClawPluginInstallStateStore.mergeBundledInstallRecords(
                rootfsDir = prorootManager.rootfsDir,
                template = JSONObject(pluginTemplateFile.readText()),
                nowEpochMs = System.currentTimeMillis(),
            )
            needsPluginIndexInitialization = pluginMerge.mergedRecords == 0
            if (pluginMerge.changed) {
                addLog("[andClaw] Updated ${pluginMerge.mergedRecords} bundled plugin records before gateway startup.")
            }
        }
        val needsAccountRecovery = ProrootManager.requiresDoctorAccountRecovery(installedVersion)
        val maintenanceVersion = if (needsAccountRecovery) OPENCLAW_DOCTOR_ACCOUNT_MAINTENANCE_VERSION
            else OPENCLAW_STARTUP_MAINTENANCE_VERSION
        val expectedMarker = "$installedVersion:$maintenanceVersion"
        val markerFile = File(prorootManager.rootfsDir, OPENCLAW_STARTUP_MAINTENANCE_MARKER)

        val recoveredLeases = OpenClawAgentLeaseRecovery.recover(
            prorootManager.rootfsDir,
            foreignPrivateOwner = prorootManager.foreignPrivateLeaseOwnerProbe(),
        )
        if (recoveredLeases > 0) {
            addLog(
                "[andClaw] Reclaimed $recoveredLeases OpenClaw ownership leases " +
                    "with impossible boot identities or foreign private-store owners.",
            )
        }
        val maintenanceEnv = buildOpenClawStartupMaintenanceEnv()
        stageOpenClawIdentityParticipantsForMigrationIfNeeded()
        runOpenClawLegacyOAuthSidecarMigrationPreflight(runtime, maintenanceEnv, startupLifetime)
        startupLifetime?.ensureActive()
        restoreStagedOpenClawIdentityParticipantsIfNeeded()
        if (needsPluginIndexInitialization) {
            initializeOpenClawPluginIndex(runtime, startupLifetime)
        }
        reclaimOpenClawStorage(runtime, startupLifetime)
        if (markerFile.isFile && markerFile.readText().trim() == expectedMarker) return

        if (
            OpenClawAuthProfileStore.reconcileSharedAuthRelocationConflict(
                prorootManager.rootfsDir,
            )
        ) {
            addLog(
                "[andClaw] Reconciled conflicting legacy and shared OpenClaw auth rows " +
                    "before Doctor relocation.",
            )
        }

        runOpenClawExecApprovalsMigrationPreflightIfNeeded(runtime, maintenanceEnv, startupLifetime)
        startupLifetime?.ensureActive()
        val profileFile = File(prorootManager.rootfsDir, OPENCLAW_STARTUP_DOCTOR_PROFILE_PATH)
        val profileSource = buildOpenClawStartupDoctorProfileScript()
        if (!profileFile.isFile || profileFile.readText() != profileSource) {
            profileFile.writeText(profileSource)
        }
        val accountRecovery = if (needsAccountRecovery) {
            " --require ${checkNotNull(prorootManager.prepareDoctorAccountRecovery(installedVersion))}"
        } else ""
        addLog("[andClaw] Running stopped-writer OpenClaw startup maintenance...")
        val doctorStartedAt = android.os.SystemClock.elapsedRealtime()
        val command = "export NODE_OPTIONS='--require /root/.openclaw-patch.js " +
            "--require $OPENCLAW_STARTUP_DOCTOR_PROFILE_GUEST_PATH$accountRecovery' && " +
            "openclaw doctor --fix --non-interactive --no-workspace-suggestions 2>&1"
        // Replaying already-completed maintenance needs ordinary inode durability:
        // batch mode cannot reliably copy the existing SQLite snapshots.
        val replayingCompletedMaintenance = needsAccountRecovery && markerFile.isFile &&
            markerFile.readText().trim() == "$installedVersion:$OPENCLAW_STARTUP_MAINTENANCE_VERSION"
        val batch = startupLifetime != null && runtime == ExecutionRuntime.PROROOT && !replayingCompletedMaintenance
        if (batch) startupLifetime!!.commitIfActive {
            prorootManager.setNativeHardlinkBatch(runtime, begin = true)
        }
        // The supervised command is released/reaped before executeWithResult
        // returns. The native END worker independently proves writer exclusion,
        // including cancellation paths where command-tree termination failed.
        val batchEnd = AutoCloseable {
            if (batch) prorootManager.setNativeHardlinkBatch(runtime, begin = false)
        }
        val result = batchEnd.use {
            prorootManager.executeWithResult(
                command = command,
                timeoutMs = startupCommandTimeoutMs(runtime),
                extraEnv = if (batch) maintenanceEnv + ("PROROOT_STARTUP_INODE_BATCH" to "1") else maintenanceEnv,
                captureViaTempFile = true,
                runtime = runtime,
                returnFailureDiagnostics = true,
                startupLifetime = startupLifetime,
                successfulOutputLine = startupLifetime?.let {
                    OPENCLAW_DOCTOR_COMPLETION_OUTPUT_LINE
                },
                successfulOutputGraceMs = startupLifetime?.let {
                    OPENCLAW_DOCTOR_CLEANUP_GRACE_MS
                } ?: 0,
            )
        }
        startupLifetime?.ensureActive()
        addLog(
            "[andClaw] Required OpenClaw startup Doctor finished in " +
                "${android.os.SystemClock.elapsedRealtime() - doctorStartedAt} ms.",
        )
        restoreStagedOpenClawIdentityParticipantsIfNeeded()
        if (result == null || result.timedOut || result.exitCode != 0) {
            val exit = result?.exitCode?.toString() ?: "unavailable"
            val detail = result?.output
                ?.takeLast(4_000)
                ?.trim()
                .orEmpty()
                .ifBlank { "No diagnostic output." }
            if (
                result != null && !result.timedOut &&
                result.output.contains("OpenClawAgentDatabaseLeaseActiveError")
            ) {
                captureOpenClawAgentLeaseDiagnostics(runtime, maintenanceEnv, installedVersion, startupLifetime)
            }
            throw IllegalStateException(
                "OpenClaw startup maintenance failed (exit: $exit). $detail",
            )
        }
        if (result.completedByOutputLine) {
            addLog(
                "[andClaw] OpenClaw Doctor completed; confirmed cleanup of its lingering " +
                    "command tree after the grace period.",
            )
        }
        for (line in result.output.lineSequence()) {
            val phase = OPENCLAW_STARTUP_DOCTOR_PHASE_PATTERN.matchEntire(line.trim()) ?: continue
            addLog("[andClaw] Doctor phase ${phase.groupValues[1]}: ${phase.groupValues[2]} ms.")
        }
        check(result.output.lineSequence().any { it.trim() == OPENCLAW_STARTUP_DOCTOR_PROFILE_APPLIED_LINE }) {
            "OpenClaw required startup diagnostic profile was not applied; maintenance remains incomplete."
        }
        addLog(OPENCLAW_STARTUP_DOCTOR_PROFILE_APPLIED_LINE)
        if (needsAccountRecovery) {
            check(result.output.lineSequence().any { it.trim() == ProrootManager.DOCTOR_ACCOUNT_RECOVERY_LOADED }) {
                "OpenClaw Doctor account repair was not loaded; maintenance remains incomplete."
            }
            addLog(ProrootManager.DOCTOR_ACCOUNT_RECOVERY_LOADED)
        }
        check(!hasStagedOpenClawIdentityParticipants()) {
            "OpenClaw startup maintenance did not produce the identity participant schema " +
                "needed to restore staged data."
        }
        runOpenClawDanglingTranscriptArchiveRecoveryPreflight(runtime, maintenanceEnv, startupLifetime)
        startupLifetime?.ensureActive()

        val completeMaintenance = {
            markerFile.parentFile?.mkdirs()
            markerFile.writeText(expectedMarker)
            addLog("[andClaw] OpenClaw startup maintenance completed.")
        }
        if (startupLifetime == null) completeMaintenance()
        else startupLifetime.commitIfActive(completeMaintenance)
    }

    /** Clean up stale per-PID compile cache directories from previous runs. */
    private fun cleanupStalePidCacheDirs() {
        val cacheDir = File(prorootManager.rootfsDir, "root/.cache/node-compile-cache")
        if (!cacheDir.exists()) return
        val pidDirs = cacheDir.listFiles()?.filter {
            it.isDirectory && it.name.all { c -> c.isDigit() }
        } ?: return
        // Keep only the 2 most recent, delete the rest
        if (pidDirs.size > 2) {
            val stale = pidDirs.sortedBy { it.lastModified() }.dropLast(2)
            stale.forEach { it.deleteRecursively() }
            addLog("[andClaw] Cleaned ${stale.size} stale compile cache dirs")
        }
    }

    private fun ensureCodexAppServerCommand(): String {
        val wrapper = ensureCodexAppServerDiagnosticsWrapper()
        return if (IsolatedCodexRuntimeAssets.enabled) wrapper else prorootManager.codexAppServerBin
    }

    internal fun ensureCodexAppServerDiagnosticsWrapper(): String {
        val wrapperPath = ProrootManager.OPENCLAW_CODEX_APP_SERVER_WRAPPER
        val wrapperFile = File(prorootManager.rootfsDir, wrapperPath.removePrefix("/"))
        val realCodexBin = prorootManager.codexAppServerBin
        val content = buildString {
            appendLine("#!/bin/bash")
            appendLine("set -u")
            appendLine("export PROROOT_NO_NEW_PRIVS=1")
            if (IsolatedCodexRuntimeAssets.enabled) {
                appendLine("for arg in \"\$@\"; do")
                appendLine("  if [[ \"\$arg\" == app-server ]]; then")
                appendLine("    exec /bin/bash \"\${ANDCLAW_CODEX_VM_RUNTIME:?}/bin/client.sh\" \"\$@\"")
                appendLine("  fi")
                appendLine("done")
            }
            appendLine("REAL_CODEX_BIN=${shellSingleQuote(realCodexBin)}")
            appendLine("CODEX_RUST_LOG_PATH=${ProrootManager.CODEX_RUST_LOG_PATH}")
            appendLine("mkdir -p \"\$(dirname \"\$CODEX_RUST_LOG_PATH\")\"")
            appendLine("if [ -f \"\$CODEX_RUST_LOG_PATH\" ]; then")
            appendLine("  size=\$(wc -c < \"\$CODEX_RUST_LOG_PATH\")")
            appendLine("  if [ \"\$size\" -gt 1048576 ]; then")
            appendLine("    mv -f \"\$CODEX_RUST_LOG_PATH\" \"\$CODEX_RUST_LOG_PATH.1\"")
            appendLine("  fi")
            appendLine("fi")
            appendLine("export RUST_LOG=\"\${RUST_LOG:-${ProrootManager.CODEX_RUST_LOG_FILTER}}\"")
            appendLine("export RUST_BACKTRACE=\"\${RUST_BACKTRACE:-1}\"")
            appendLine("if [[ -z \"\${CODEX_CA_CERTIFICATE:-}\" && -z \"\${SSL_CERT_FILE:-}\" ]]; then")
            appendLine("  export CODEX_CA_CERTIFICATE=/etc/ssl/certs/ca-certificates.crt")
            appendLine("fi")
            appendLine(
                "exec \"\$REAL_CODEX_BIN\" \"\$@\" " +
                    "2> >(while IFS= read -r line; do " +
                    "printf '%s\\n' \"\$line\" >> \"\$CODEX_RUST_LOG_PATH\"; " +
                    "printf '%s\\n' \"\$line\" >&2; " +
                    "done)",
            )
        }
        if (!wrapperFile.exists() || wrapperFile.readText() != content || !wrapperFile.canExecute()) {
            wrapperFile.parentFile?.mkdirs()
            wrapperFile.writeText(content)
            wrapperFile.setReadable(true, false)
            wrapperFile.setWritable(true, true)
            wrapperFile.setExecutable(true, false)
            addLog("[andClaw] Codex app-server Rust stderr wrapper installed")
        }
        return wrapperPath
    }

    private fun shellSingleQuote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }

    private fun ensurePatchFile() {
        val patchFile = File(prorootManager.rootfsDir, "root/.openclaw-patch.js")
        val existingPatch = if (patchFile.exists()) patchFile.readText() else null
        val needsUpdate = existingPatch == null ||
            !existingPatch.contains(OPENCLAW_PATCH_VERSION) ||
            !existingPatch.contains("uncaughtException") ||
            !existingPatch.contains("require('node:worker_threads').isMainThread") ||
            !existingPatch.contains("EAFNOSUPPORT") ||
            !existingPatch.contains("openrouter.ai/api/v1/models") ||
            !existingPatch.contains("raw.githubusercontent.com/BerriAI/litellm/main/model_prices_and_context_window.json") ||
            !existingPatch.contains("Module._resolveFilename") ||
            !existingPatch.contains("realpathSync.native") ||
            !existingPatch.contains("dns.setServers") ||
            !existingPatch.contains("andclawRecordHttpMetric") ||
            !existingPatch.contains("codex-http-metrics.jsonl") ||
            !existingPatch.contains("andclawTeeCodexStderr") ||
            existingPatch.contains("scheduleCodexAppServerPrewarm") ||
            existingPatch.contains("OPENCLAW_PREWARM_CODEX_APP_SERVER") ||
            existingPatch.contains("openclaw-codex-prewarm") ||
            existingPatch.contains("_origLookup.call") ||
            existingPatch.contains("_cpSpawn") ||
            existingPatch.contains("handle.sync") ||
            existingPatch.contains("Suppressed self-SIGSYS kill")
        prorootManager.setupOwnershipDiagnostics(forceUpdate = needsUpdate)
        if (needsUpdate) {
            addLog("[andClaw] Creating Node.js compatibility patch...")
            patchFile.parentFile?.mkdirs()
            patchFile.writeText(buildString {
                appendLine("// $OPENCLAW_PATCH_VERSION")
                // Worker failures belong to OpenClaw's parent-side error/admission handling.
                // Keep the undici TLS workaround on the main thread only.
                appendLine("if (require('node:worker_threads').isMainThread) {")
                appendLine("  process.on('uncaughtException', function(err) {")
                appendLine("    if (err && err.message && err.message.includes('setServername')) {")
                appendLine("      console.error('[openclaw-patch] Suppressed TLS crash:', err.message);")
                appendLine("      return;")
                appendLine("    }")
                appendLine("    console.error('[openclaw] Uncaught exception:', err);")
                appendLine("    process.exit(1);")
                appendLine("  });")
                appendLine("}")
                appendLine()
                // Block IPv6 listen in proot — dual-stack binding (::1) breaks
                // IPv4 127.0.0.1 connectivity on Android/proot.
                appendLine("var _netListen = require('net').Server.prototype.listen;")
                appendLine("require('net').Server.prototype.listen = function(port, host) {")
                appendLine("  if (typeof host === 'string' && (host === '::1' || host === '::')) {")
                appendLine("    var self = this;")
                appendLine("    var err = new Error('EAFNOSUPPORT: IPv6 disabled in proot');")
                appendLine("    err.code = 'EAFNOSUPPORT';")
                appendLine("    process.nextTick(function() { self.emit('error', err); });")
                appendLine("    return this;")
                appendLine("  }")
                appendLine("  return _netListen.apply(this, arguments);")
                appendLine("};")
                appendLine()
                // Skip startup pricing fetches — they are optional metadata and can
                // block gateway startup for the full 60s fetch timeout on mobile networks.
                appendLine("const ANDCLAW_CODEX_HTTP_METRICS_PATH = '/root/.openclaw/agents/main/agent/codex-home/codex-http-metrics.jsonl';")
                appendLine("function andclawHeaderPairs(headers) {")
                appendLine("  var out = [];")
                appendLine("  if (!headers) return out;")
                appendLine("  try {")
                appendLine("    if (typeof headers.forEach === 'function') {")
                appendLine("      headers.forEach(function(value, name) { out.push([String(name), String(value)]); });")
                appendLine("      return out;")
                appendLine("    }")
                appendLine("    if (Array.isArray(headers)) {")
                appendLine("      headers.forEach(function(pair) {")
                appendLine("        if (Array.isArray(pair) && pair.length >= 2) out.push([String(pair[0]), String(pair[1])]);")
                appendLine("      });")
                appendLine("      return out;")
                appendLine("    }")
                appendLine("    if (typeof headers === 'object') {")
                appendLine("      Object.keys(headers).forEach(function(name) {")
                appendLine("        var value = headers[name];")
                appendLine("        if (Array.isArray(value)) value = value.join(',');")
                appendLine("        out.push([String(name), String(value == null ? '' : value)]);")
                appendLine("      });")
                appendLine("    }")
                appendLine("  } catch (_) {}")
                appendLine("  return out;")
                appendLine("}")
                appendLine("function andclawHeaderStats(headers) {")
                appendLine("  var headerBytes = 0;")
                appendLine("  var cookieBytes = 0;")
                appendLine("  var cookieCount = 0;")
                appendLine("  var names = [];")
                appendLine("  andclawHeaderPairs(headers).forEach(function(pair) {")
                appendLine("    var name = String(pair[0] || '').toLowerCase();")
                appendLine("    var value = String(pair[1] || '');")
                appendLine("    if (name && names.indexOf(name) < 0) names.push(name);")
                appendLine("    headerBytes += name.length + 2 + value.length + 2;")
                appendLine("    if (name === 'cookie') {")
                appendLine("      cookieBytes += value.length;")
                appendLine("      cookieCount += value.split(';').filter(function(part) { return part.trim().length > 0; }).length;")
                appendLine("    }")
                appendLine("  });")
                appendLine("  return {headerBytes:headerBytes,cookieBytes:cookieBytes,cookieCount:cookieCount,headerNames:names.sort()};")
                appendLine("}")
                appendLine("function andclawUrlInfo(raw) {")
                appendLine("  try {")
                appendLine("    if (raw && typeof raw === 'object' && raw.url) raw = raw.url;")
                appendLine("    var parsed = new URL(String(raw || ''));")
                appendLine("    return {host:parsed.hostname,path:parsed.pathname || ''};")
                appendLine("  } catch (_) {")
                appendLine("    return {host:'',path:''};")
                appendLine("  }")
                appendLine("}")
                appendLine("function andclawRecordHttpMetric(kind, rawUrl, headers, status) {")
                appendLine("  try {")
                appendLine("    var fs0 = require('fs');")
                appendLine("    var path0 = require('path');")
                appendLine("    var info = andclawUrlInfo(rawUrl);")
                appendLine("    var stats = andclawHeaderStats(headers);")
                appendLine("    var row = {")
                appendLine("      ts: Date.now(),")
                appendLine("      kind: kind,")
                appendLine("      host: info.host,")
                appendLine("      path: info.path,")
                appendLine("      status: status || 0,")
                appendLine("      headerBytes: stats.headerBytes,")
                appendLine("      cookieBytes: stats.cookieBytes,")
                appendLine("      cookieCount: stats.cookieCount,")
                appendLine("      headerNames: stats.headerNames")
                appendLine("    };")
                appendLine("    fs0.mkdirSync(path0.dirname(ANDCLAW_CODEX_HTTP_METRICS_PATH), {recursive:true});")
                appendLine("    try { if (fs0.existsSync(ANDCLAW_CODEX_HTTP_METRICS_PATH) && fs0.statSync(ANDCLAW_CODEX_HTTP_METRICS_PATH).size > 1048576) fs0.unlinkSync(ANDCLAW_CODEX_HTTP_METRICS_PATH); } catch (_) {}")
                appendLine("    fs0.appendFileSync(ANDCLAW_CODEX_HTTP_METRICS_PATH, JSON.stringify(row) + '\\n');")
                appendLine("  } catch (_) {}")
                appendLine("}")
                appendLine("function andclawFetchHeaders(url, opts) {")
                appendLine("  var pairs = [];")
                appendLine("  try { if (url && url.headers) pairs = pairs.concat(andclawHeaderPairs(url.headers)); } catch (_) {}")
                appendLine("  try { if (opts && opts.headers) pairs = pairs.concat(andclawHeaderPairs(opts.headers)); } catch (_) {}")
                appendLine("  return pairs;")
                appendLine("}")
                appendLine("var _origFetch = globalThis.fetch;")
                appendLine("globalThis.fetch = function(url, opts) {")
                appendLine("  var fetchUrl = typeof url === 'string' ? url : (url && url.url ? String(url.url) : '');")
                appendLine("  var fetchHeaders = andclawFetchHeaders(url, opts);")
                appendLine("  andclawRecordHttpMetric('fetch', fetchUrl, fetchHeaders, 0);")
                appendLine("  if (fetchUrl.includes('openrouter.ai/api/v1/models')) {")
                appendLine("    return Promise.resolve(new Response(JSON.stringify({data:[]}),")
                appendLine("      {status:200,headers:{'Content-Type':'application/json'}}));")
                appendLine("  }")
                appendLine("  if (fetchUrl.includes('raw.githubusercontent.com/BerriAI/litellm/main/model_prices_and_context_window.json')) {")
                appendLine("    return Promise.resolve(new Response(JSON.stringify({}),")
                appendLine("      {status:200,headers:{'Content-Type':'application/json'}}));")
                appendLine("  }")
                appendLine("  return _origFetch.apply(this, arguments).then(function(resp) {")
                appendLine("    try { andclawRecordHttpMetric('fetch', fetchUrl, fetchHeaders, resp && resp.status ? resp.status : 0); } catch (_) {}")
                appendLine("    return resp;")
                appendLine("  }, function(err) {")
                appendLine("    try { andclawRecordHttpMetric('fetch', fetchUrl, fetchHeaders, -1); } catch (_) {}")
                appendLine("    throw err;")
                appendLine("  });")
                appendLine("};")
                appendLine("function andclawRequestInfo(args) {")
                appendLine("  var rawUrl = '';")
                appendLine("  var headers = [];")
                appendLine("  try {")
                appendLine("    var first = args[0];")
                appendLine("    var second = args[1];")
                appendLine("    if (typeof first === 'string' || first instanceof URL) { rawUrl = String(first); }")
                appendLine("    if (first && typeof first === 'object' && !(first instanceof URL)) {")
                appendLine("      var protocol = first.protocol || '';")
                appendLine("      var host = first.hostname || first.host || '';")
                appendLine("      var path = first.path || first.pathname || '';")
                appendLine("      if (host) rawUrl = String(protocol || '') + '//' + String(host) + String(path || '');")
                appendLine("      headers = headers.concat(andclawHeaderPairs(first.headers));")
                appendLine("    }")
                appendLine("    if (second && typeof second === 'object') { headers = headers.concat(andclawHeaderPairs(second.headers)); }")
                appendLine("  } catch (_) {}")
                appendLine("  return {url:rawUrl,headers:headers};")
                appendLine("}")
                appendLine("function andclawPatchRequestModule(mod, kind) {")
                appendLine("  if (!mod || !mod.request || mod.request.__andclawPatched) return;")
                appendLine("  var orig = mod.request;")
                appendLine("  var patched = function() {")
                appendLine("    var args = Array.prototype.slice.call(arguments);")
                appendLine("    var info = andclawRequestInfo(args);")
                appendLine("    andclawRecordHttpMetric(kind, info.url, info.headers, 0);")
                appendLine("    var req = orig.apply(this, arguments);")
                appendLine("    try { req.on('response', function(res) { andclawRecordHttpMetric(kind, info.url, info.headers, res && res.statusCode ? res.statusCode : 0); }); } catch (_) {}")
                appendLine("    try { req.on('error', function() { andclawRecordHttpMetric(kind, info.url, info.headers, -1); }); } catch (_) {}")
                appendLine("    return req;")
                appendLine("  };")
                appendLine("  patched.__andclawPatched = true;")
                appendLine("  mod.request = patched;")
                appendLine("}")
                appendLine("try { andclawPatchRequestModule(require('https'), 'https'); } catch (_) {}")
                appendLine("try { andclawPatchRequestModule(require('http'), 'http'); } catch (_) {}")
                appendLine()
                // The gateway starts the published Codex binary directly, so the
                // bug report's Rust log is copied from the child's stderr here.
                appendLine("const ANDCLAW_CODEX_RUST_LOG_PATH = '${ProrootManager.CODEX_RUST_LOG_PATH}';")
                appendLine("function andclawTeeCodexStderr(child) {")
                appendLine("  var fs0 = require('fs');")
                appendLine("  var reported = false;")
                appendLine("  function guarded(write) {")
                appendLine("    try { write(); } catch (err) {")
                appendLine("      if (!reported) console.error('[openclaw-patch] Codex log write failed:', err.message);")
                appendLine("      reported = true;")
                appendLine("    }")
                appendLine("  }")
                appendLine("  guarded(function() {")
                appendLine("    fs0.mkdirSync(require('path').dirname(ANDCLAW_CODEX_RUST_LOG_PATH), {recursive:true});")
                appendLine("  });")
                // Codex stays up for days, so the size is checked on every write.
                appendLine("  child.stderr.on('data', function(chunk) {")
                appendLine("    guarded(function() {")
                appendLine("      if (fs0.existsSync(ANDCLAW_CODEX_RUST_LOG_PATH) &&")
                appendLine("          fs0.statSync(ANDCLAW_CODEX_RUST_LOG_PATH).size + chunk.length > 1048576) {")
                appendLine("        fs0.renameSync(ANDCLAW_CODEX_RUST_LOG_PATH, ANDCLAW_CODEX_RUST_LOG_PATH + '.1');")
                appendLine("      }")
                appendLine("      fs0.appendFileSync(ANDCLAW_CODEX_RUST_LOG_PATH, chunk);")
                appendLine("    });")
                appendLine("  });")
                appendLine("}")
                appendLine("var _childProto = require('child_process').ChildProcess.prototype;")
                appendLine("var _childSpawn = _childProto.spawn;")
                appendLine("_childProto.spawn = function(options) {")
                appendLine("  var result = _childSpawn.apply(this, arguments);")
                appendLine("  if (result === 0 && this.stderr && options && String(options.file).endsWith('/codex') &&")
                appendLine("      Array.isArray(options.args) && options.args.includes('app-server')) andclawTeeCodexStderr(this);")
                appendLine("  return result;")
                appendLine("};")
                appendLine()
                appendLine("const fs = require('fs');")
                appendLine("const path = require('path');")
                appendLine("const Module = require('module');")
                appendLine("const PROROOT_ROOTFS = process.env.PROROOT_ROOTFS || '';")
                appendLine("const OPENCLAW_GUEST_ROOT = '/usr/local/lib/node_modules/openclaw/';")
                appendLine("function hostPathFor(p) {")
                appendLine("  if (typeof p !== 'string' || !p.startsWith('/')) return null;")
                appendLine("  if (PROROOT_ROOTFS && p.startsWith(PROROOT_ROOTFS + '/')) return p;")
                appendLine("  if (!PROROOT_ROOTFS) return null;")
                appendLine("  return path.join(PROROOT_ROOTFS, p.replace(/^\\//, ''));")
                appendLine("}")
                appendLine("const _existsSyncNative = fs.existsSync.bind(fs);")
                appendLine("const _statSyncNative = fs.statSync.bind(fs);")
                appendLine("const _realpathSyncNative = fs.realpathSync.bind(fs);")
                appendLine("const _accessSyncNative = fs.accessSync.bind(fs);")
                appendLine("const _readFileSyncNative = fs.readFileSync.bind(fs);")
                appendLine("const _readFileNative = fs.readFile.bind(fs);")
                appendLine("const _openSyncNative = fs.openSync.bind(fs);")
                appendLine("fs.existsSync = function(p) {")
                appendLine("  if (_existsSyncNative(p)) return true;")
                appendLine("  const hp = hostPathFor(p);")
                appendLine("  return hp ? _existsSyncNative(hp) : false;")
                appendLine("};")
                appendLine("fs.statSync = function(p, ...rest) {")
                appendLine("  try { return _statSyncNative(p, ...rest); } catch (err) {")
                appendLine("    const hp = hostPathFor(p);")
                appendLine("    if (hp) return _statSyncNative(hp, ...rest);")
                appendLine("    throw err;")
                appendLine("  }")
                appendLine("};")
                appendLine("const _realpathSyncNativeNative = fs.realpathSync.native;")
                appendLine("fs.realpathSync = function(p, ...rest) {")
                appendLine("  try { return _realpathSyncNative(p, ...rest); } catch (err) {")
                appendLine("    const hp = hostPathFor(p);")
                appendLine("    if (hp) return hp;")
                appendLine("    throw err;")
                appendLine("  }")
                appendLine("};")
                appendLine("fs.realpathSync.native = _realpathSyncNativeNative;")
                appendLine("fs.accessSync = function(p, ...rest) {")
                appendLine("  try { return _accessSyncNative(p, ...rest); } catch (err) {")
                appendLine("    const hp = hostPathFor(p);")
                appendLine("    if (hp) return _accessSyncNative(hp, ...rest);")
                appendLine("    throw err;")
                appendLine("  }")
                appendLine("};")
                appendLine("fs.openSync = function(p, ...rest) {")
                appendLine("  try { return _openSyncNative(p, ...rest); } catch (err) {")
                appendLine("    const hp = hostPathFor(p);")
                appendLine("    if (hp) return _openSyncNative(hp, ...rest);")
                appendLine("    throw err;")
                appendLine("  }")
                appendLine("};")
                appendLine("fs.readFileSync = function(p, ...rest) {")
                appendLine("  try { return _readFileSyncNative(p, ...rest); } catch (err) {")
                appendLine("    const hp = hostPathFor(p);")
                appendLine("    if (hp) return _readFileSyncNative(hp, ...rest);")
                appendLine("    throw err;")
                appendLine("  }")
                appendLine("};")
                appendLine("fs.readFile = function(p, ...rest) {")
                appendLine("  try { return _readFileNative.call(fs, p, ...rest); } catch (err) {")
                appendLine("    const hp = hostPathFor(p);")
                appendLine("    if (hp) return _readFileNative.call(fs, hp, ...rest);")
                appendLine("    throw err;")
                appendLine("  }")
                appendLine("};")
                appendLine("const _resolveFilename = Module._resolveFilename;")
                appendLine("Module._resolveFilename = function(request, parent, isMain, options) {")
                appendLine("  try { return _resolveFilename.call(this, request, parent, isMain, options); } catch (err) {")
                appendLine("    if (!err || err.code !== 'MODULE_NOT_FOUND') throw err;")
                appendLine("    const parentFile = parent && parent.filename ? parent.filename : '';")
                appendLine("    const inOpenClaw = parentFile.includes('/usr/local/lib/node_modules/openclaw/');")
                appendLine("    if (typeof request === 'string') {")
                appendLine("      if (request.startsWith('/')) {")
                appendLine("        if (request.startsWith('/usr/local/lib/node_modules/openclaw/')) {")
                appendLine("          const hp = hostPathFor(request);")
                appendLine("          if (hp) return hp;")
                appendLine("          return request;")
                appendLine("        }")
                appendLine("      }")
                appendLine("      if (inOpenClaw && (request.startsWith('./') || request.startsWith('../'))) {")
                appendLine("        return path.resolve(path.dirname(parentFile), request);")
                appendLine("      }")
                appendLine("      if (inOpenClaw && !request.startsWith('.') && !request.startsWith('/') && !request.startsWith('node:')) {")
                appendLine("        return path.join('/usr/local/lib/node_modules/openclaw/node_modules', request);")
                appendLine("      }")
                appendLine("    }")
                appendLine("    throw err;")
                appendLine("  }")
                appendLine("};")
                appendLine()
                appendLine("const os = require('os');")
                appendLine("const _ni = os.networkInterfaces;")
                appendLine("os.networkInterfaces = function() {")
                appendLine("  try { return _ni.call(this); } catch(e) {")
                appendLine("    return {")
                appendLine("      lo: [{")
                appendLine("        address: '127.0.0.1',")
                appendLine("        netmask: '255.0.0.0',")
                appendLine("        family: 'IPv4',")
                appendLine("        mac: '00:00:00:00:00:00',")
                appendLine("        internal: true,")
                appendLine("        cidr: '127.0.0.1/8'")
                appendLine("      }]")
                appendLine("    };")
                appendLine("  }")
                appendLine("};")
                appendLine()
                // DNS resolution bypass for proroot — glibc's getaddrinfo can't read
                // /etc/resolv.conf because __open_nocancel bypasses LD_PRELOAD.
                // Fix: use c-ares (dns.resolve) instead of getaddrinfo (dns.lookup).
                // c-ares reads resolv.conf via libuv open() which goes through our hook.
                // dns.setServers() configures c-ares directly, no file read needed.
                appendLine("var _dns = require('dns');")
                appendLine("var _net = require('net');")
                appendLine("try { _dns.setServers(['8.8.8.8', '8.8.4.4']); } catch(e) {}")
                appendLine("var _origLookup = _dns.lookup;")
                appendLine("_dns.lookup = function(hostname, options, callback) {")
                appendLine("  if (typeof options === 'function') { callback = options; options = {}; }")
                appendLine("  if (typeof options === 'number') { options = { family: options }; }")
                appendLine("  options = options || {};")
                appendLine("  if (_net.isIP(hostname)) {")
                appendLine("    var fam = _net.isIPv4(hostname) ? 4 : 6;")
                appendLine("    if (options.all) return process.nextTick(callback, null, [{address:hostname,family:fam}]);")
                appendLine("    return process.nextTick(callback, null, hostname, fam);")
                appendLine("  }")
                appendLine("  if (hostname === 'localhost') {")
                appendLine("    if (options.all) return process.nextTick(callback, null, [{address:'127.0.0.1',family:4}]);")
                appendLine("    return process.nextTick(callback, null, '127.0.0.1', 4);")
                appendLine("  }")
                appendLine("  var fam = options.family || 0;")
                appendLine("  _dns.resolve4(hostname, function(err, addrs) {")
                appendLine("    if (!err && addrs && addrs.length > 0) {")
                appendLine("      if (options.all) return callback(null, addrs.map(function(a){return {address:a,family:4};}));")
                appendLine("      return callback(null, addrs[0], 4);")
                appendLine("    }")
                appendLine("    if (fam === 4) return callback(err || new Error('DNS resolve failed'));")
                appendLine("    _dns.resolve6(hostname, function(e6, a6) {")
                appendLine("      if (!e6 && a6 && a6.length > 0) {")
                appendLine("        if (options.all) return callback(null, a6.map(function(a){return {address:a,family:6};}));")
                appendLine("        return callback(null, a6[0], 6);")
                appendLine("      }")
                appendLine("      callback(err || e6 || new Error('DNS resolve failed'));")
                appendLine("    });")
                appendLine("  });")
                appendLine("};")
                appendLine()
                appendLine("require('./${ProrootManager.OPENCLAW_OWNERSHIP_DIAGNOSTICS_GUEST_PATH.substringAfterLast('/')}');")
            })
        }
    }

    internal fun appendGatewayDiagnosticLog(line: String) {
        addLog(line)
    }

    private fun readInstalledOpenClawVersion(): String? {
        return OpenClawCodexModelScope.readInstalledOpenClawVersion(prorootManager.rootfsDir)
    }

    private fun readInstalledCodexBareModelIds(installedOpenClawVersion: String?): Set<String> {
        val providerScope = OpenClawCodexModelScope.providerForInstalledVersion(installedOpenClawVersion)
        val directEntries = OpenClawModelCatalogReader.loadProviderModels(prorootManager.rootfsDir, providerScope)
        val entries = if (directEntries.isNotEmpty()) {
            directEntries
        } else if (providerScope == OpenClawCodexModelScope.LEGACY_PROVIDER) {
            OpenClawModelCatalogReader.loadProviderModels(prorootManager.rootfsDir, "openai")
                .filter { entry -> isLegacyOpenAiCodexModelId(entry.id) }
        } else {
            emptyList()
        }
        return entries
            .map { entry -> OpenClawCodexModelScope.bareModelId(entry.id) }
            .filter { it.isNotBlank() && !it.contains("/") }
            .toSet()
    }

    private fun isLegacyOpenAiCodexModelId(modelId: String): Boolean {
        val normalizedModelId = OpenClawCodexModelScope.normalizedBareModelId(modelId)
        return normalizedModelId.contains("codex") ||
            normalizedModelId == "gpt-5.1" ||
            normalizedModelId == "gpt-5.2" ||
            normalizedModelId == "gpt-5.4"
    }

    private fun addLog(line: String) {
        Log.i(TAG, line)
        val current = _logLines.value.toMutableList()
        current.add(line)
        // 최대 1000줄 유지
        _logLines.value = if (current.size > 1000) current.takeLast(1000) else current
    }

    private suspend fun readProcessOutput(
        process: Process,
        attempt: StartupAttempt,
    ) = withContext(Dispatchers.IO) {
        try {
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    line?.let {
                        addLog(it)
                        parseLogLine(it, attempt)
                    }
                }
            }
        } catch (_: Exception) {
            // 프로세스 종료 시 자연스럽게 발생
        }
    }

    /**
     * OpenClaw 로그에서 상태 정보를 파싱한다.
     */
    private fun parseLogLine(line: String, attempt: StartupAttempt) {
        if (currentStartupAttempt(attempt.generation) !== attempt) return
        val lineLower = line.lowercase()

        // 게이트웨이 ready 상태 감지 (HTTP 서버 리슨 시작)
        val isPortConflict = lineLower.contains("already listening on ws://127.0.0.1:18789") ||
            lineLower.contains("port 18789 is already in use")
        if (isPortConflict) {
            synchronized(startupAttemptLock) {
                if (gatewayAttemptSnapshot.startupAttempt === attempt) {
                    gatewayAttemptSnapshot = GatewayAttemptSnapshot(status = GatewayStatus.ERROR)
                    _gatewayState.value = _gatewayState.value.copy(
                        status = GatewayStatus.ERROR,
                        errorMessage = "Port 18789 is already in use",
                    )
                }
            }
            return
        }
        val listenerBound = lineLower.contains("[gateway]") &&
            (lineLower.contains("http server listening") ||
                lineLower.contains("listening on") && lineLower.contains("18789") &&
                !lineLower.contains("already listening"))
        if (listenerBound) {
            attempt.listenerBound.complete(Unit)
            addLog("[andClaw] Gateway port open, waiting for readiness...")
            startPairingObserver()
        }

    }

    private fun parseDiscordGuildAllowlist(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return raw
            .split(',', '\n', ';', '\t')
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .mapNotNull { normalizeDiscordGuildAllowlistEntry(it) }
            .distinct()
            .toList()
    }

    private fun normalizeDiscordGuildAllowlistEntry(value: String): String? {
        val slug = value
            .trim()
            .lowercase()
            .replace("^#".toRegex(), "")
            .replace("[^a-z0-9]+".toRegex(), "-")
            .replace("^-+|-+$".toRegex(), "")

        return slug.ifBlank { null }
    }

    // ── Pairing 관리 (조회: 파일 직접 읽기, 승인/거부: OpenClaw 위임) ──

    private val credentialsDir: File
        get() = File(prorootManager.rootfsDir, "root/.openclaw/credentials")

    /**
     * 활성화된 채널의 대기 중인 pairing 요청 목록을 조회한다.
     * 현재 엔진의 SQLite를 읽기 전용으로 조회한다. JSON은 아직 이전하지 않은 엔진에서만 사용한다.
     */
    private suspend fun listPairingRequests(): List<PairingRequest> {
        if (!isRunning) return emptyList()
        return withContext(Dispatchers.IO) {
            val database = OpenClawChannelPairing.database(prorootManager.rootfsDir)
            // A channel may be paired or enabled in the web UI while this process is running.
            val file = File(prorootManager.rootfsDir, "root/.openclaw/openclaw.json")
            val channels = try {
                dashboardPairingChannels(JSONObject(file.readText()))
            } catch (_: java.io.IOException) {
                Log.w("ProcessManager", "Cannot read the channel configuration for pairing")
                return@withContext emptyList()
            } catch (_: org.json.JSONException) {
                Log.w("ProcessManager", "Cannot parse the channel configuration for pairing")
                return@withContext emptyList()
            }
            if (channels.isEmpty()) return@withContext emptyList()
            OpenClawChannelPairing.list(database, channels)?.let { return@withContext it }
            val results = mutableListOf<PairingRequest>()
            for ((channel, accounts) in channels) {
                try {
                    val file = File(credentialsDir, "$channel-pairing.json")
                    if (!file.exists()) continue
                    val json = JSONObject(file.readText())
                    val requests = json.optJSONArray("requests") ?: continue
                    for (i in 0 until requests.length()) {
                        val req = requests.getJSONObject(i)
                        val code = req.optString("code", "")
                        val meta = req.optJSONObject("meta")
                        val account = meta?.optString("accountId").orEmpty().trim().lowercase().ifBlank { "default" }
                        if (account !in accounts) continue
                        val username = meta?.optString("name", "") ?: meta?.optString("tag", "") ?: ""
                        if (code.isNotBlank()) {
                            results.add(PairingRequest(channel = channel, code = code, username = username))
                        }
                    }
                } catch (_: Exception) { }
            }
            results
        }
    }

    /**
     * pairing 요청을 승인한다.
     * OpenClaw CLI 승인 경로를 사용한다.
     */
    suspend fun approvePairing(channel: String, code: String): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val normalizedChannel = channel.trim().lowercase()
                val normalizedCode = code.trim().uppercase()

                if (!normalizedChannel.matches(Regex("^[a-z][a-z0-9_-]{0,63}$"))) {
                    addLog("[andClaw] Pairing approve failed: invalid channel")
                    return@withContext false
                }
                if (!normalizedCode.matches(Regex("^[A-Z0-9-]{4,32}$"))) {
                    addLog("[andClaw] Pairing approve failed: invalid code")
                    return@withContext false
                }

                val command = "export NODE_OPTIONS='--require /root/.openclaw-patch.js' && " +
                    "openclaw pairing approve '${escapeSingleQuotedShell(normalizedChannel)}' '${escapeSingleQuotedShell(normalizedCode)}' 2>&1"
                val result = prorootManager.executeWithResult(
                    command = command,
                    timeoutMs = 120_000,
                    extraEnv = buildOpenClawCliEnv(),
                ) ?: return@withContext false

                val success = !result.timedOut && result.exitCode == 0
                if (success) {
                    addLog("[andClaw] Pairing approved via OpenClaw CLI: $normalizedChannel $normalizedCode")
                } else {
                    val reason = result.output.lineSequence().lastOrNull { it.isNotBlank() }
                        ?: "exit=${result.exitCode}"
                    addLog("[andClaw] Pairing approve failed: $reason")
                }
                success
            } catch (e: Exception) {
                addLog("[andClaw] Pairing approve failed: ${e.message}")
                false
            }
        }
    }

    /**
     * pairing 요청을 거부한다.
     * OpenClaw CLI에 deny 명령이 없어 OpenClaw 내부 store 유틸로 락 기반 제거를 수행한다.
     */
    suspend fun denyPairing(channel: String, code: String): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val normalizedChannel = channel.trim().lowercase()
                val normalizedCode = code.trim().uppercase()

                if (!normalizedChannel.matches(Regex("^[a-z][a-z0-9_-]{0,63}$"))) {
                    addLog("[andClaw] Pairing deny failed: invalid channel")
                    return@withContext false
                }
                if (!normalizedCode.matches(Regex("^[A-Z0-9-]{4,32}$"))) {
                    addLog("[andClaw] Pairing deny failed: invalid code")
                    return@withContext false
                }

                // heredoc + 환경변수로 stdin 전달 (파일 생성 없이 ESM 스크립트 실행)
                val store = if (OpenClawChannelPairing.usesDatabase(OpenClawChannelPairing.database(prorootManager.rootfsDir))) "sqlite" else "legacy"
                val command = "DENY_STORE=$store DENY_CHANNEL='${escapeSingleQuotedShell(normalizedChannel)}' " +
                    "DENY_CODE='${escapeSingleQuotedShell(normalizedCode)}' " +
                    "node --input-type=module 2>&1 <<'__DENY_EOF__'\n${openClawPairingDenyScript}\n__DENY_EOF__"
                val result = prorootManager.executeWithResult(
                    command = command,
                    timeoutMs = 120_000,
                    extraEnv = buildOpenClawCliEnv(),
                ) ?: return@withContext false

                val success = !result.timedOut && result.exitCode == 0
                if (!success) {
                    val output = result.output.trim()
                    val reason = output.lineSequence().lastOrNull { it.isNotBlank() && !it.startsWith("Node.js v") }
                        ?: output.lineSequence().lastOrNull { it.isNotBlank() }
                        ?: "exit=${result.exitCode}"
                    addLog("[andClaw] Pairing deny failed: $reason")
                    if (output.lines().size > 1) {
                        addLog("[andClaw] Pairing deny output: ${output.take(500)}")
                    }
                    return@withContext false
                }

                addLog("[andClaw] Pairing denied: $normalizedChannel")
                true
            } catch (e: Exception) {
                addLog("[andClaw] Pairing deny failed: ${e.message}")
                false
            }
        }
    }

    private fun startPairingObserver() {
        if (pairingFileObservers.isNotEmpty()) return
        val owner = scope ?: return
        val database = OpenClawChannelPairing.database(prorootManager.rootfsDir)
        val canonical = try {
            OpenClawChannelPairing.usesDatabase(database)
        } catch (e: SQLiteException) {
            Log.w("ProcessManager", "Cannot inspect pairing database; watching for recovery", e)
            true
        }
        val dir = if (canonical) database.parentFile ?: return else credentialsDir
        if (!dir.isDirectory && !dir.mkdirs()) return
        val updates = Channel<Unit>(Channel.CONFLATED)
        pairingRefreshSignals = updates
        pairingRefreshJob = owner.launch {
            for (signal in updates) {
                try {
                    _pairingRequests.value = listPairingRequests()
                } catch (e: SQLiteException) {
                    Log.w("ProcessManager", "Cannot read pending channel pairing requests", e)
                }
                // All shared DB writes touch the WAL. Coalesce bursts into one pending read.
                delay(1_000)
            }
        }
        fun changed(path: String?) {
            val relevant = if (canonical) {
                path == "openclaw.sqlite" || path == "openclaw.sqlite-wal"
            } else {
                path?.endsWith("-pairing.json") == true
            }
            if (relevant) updates.trySend(Unit)
        }

        val eventMask = FileObserver.MODIFY or FileObserver.CREATE or FileObserver.DELETE or FileObserver.MOVED_TO
        fun observe(directory: File, onChange: (String?) -> Unit): FileObserver =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                object : FileObserver(directory, eventMask) {
                    override fun onEvent(event: Int, path: String?) = onChange(path)
                }
            } else {
                @Suppress("DEPRECATION")
                object : FileObserver(directory.absolutePath, eventMask) {
                    override fun onEvent(event: Int, path: String?) = onChange(path)
                }
            }

        // A web channel or account toggle need not write to the pairing database.
        pairingFileObservers = listOf(
            observe(dir, ::changed),
            observe(File(prorootManager.rootfsDir, "root/.openclaw")) { path ->
                if (path == "openclaw.json") updates.trySend(Unit)
            },
        )
        pairingFileObservers.forEach { it.startWatching() }

        // 시작 시 한 번 조회
        refreshPairingRequests()
    }

    private fun stopPairingObserver() {
        pairingFileObservers.forEach { it.stopWatching() }
        pairingFileObservers = emptyList()
        pairingRefreshSignals?.close()
        pairingRefreshSignals = null
        pairingRefreshJob?.cancel()
        pairingRefreshJob = null
        _pairingRequests.value = emptyList()
    }

    fun refreshPairingRequests() {
        pairingRefreshSignals?.trySend(Unit)
    }

    private fun buildOpenClawCliEnv(): Map<String, String> {
        return buildMap {
            putAll(githubCopilotAuthEnv())
            if (lastBraveSearchApiKey.isNotBlank()) {
                put("BRAVE_API_KEY", lastBraveSearchApiKey)
                put("BRAVE_SEARCH_API_KEY", lastBraveSearchApiKey)
            }
            if (lastMemorySearchEnabled &&
                supportsMemorySearchRemoteApiKey(lastMemorySearchProvider) &&
                lastMemorySearchApiKey.isNotBlank()
            ) {
                put("MEMORY_SEARCH_API_KEY", lastMemorySearchApiKey)
            }
            if (lastChannelConfig.telegramBotToken.isNotBlank()) {
                put("TELEGRAM_BOT_TOKEN", lastChannelConfig.telegramBotToken)
            }
            if (lastChannelConfig.discordBotToken.isNotBlank()) {
                put("DISCORD_BOT_TOKEN", lastChannelConfig.discordBotToken)
            }

            if (lastApiKey.isNotBlank()) {
                when (lastApiProvider) {
                    "anthropic" -> put("ANTHROPIC_API_KEY", lastApiKey)
                    "openai" -> put("OPENAI_API_KEY", lastApiKey)
                    "zai" -> {
                        put("ZAI_API_KEY", lastApiKey)
                        put("Z_AI_API_KEY", lastApiKey)
                    }
                    "kimi-coding" -> {
                        put("KIMI_API_KEY", lastApiKey)
                        put("KIMICODE_API_KEY", lastApiKey)
                    }
                    "minimax" -> put("MINIMAX_API_KEY", lastApiKey)
                    "openai-compatible" -> put("OPENAI_COMPAT_API_KEY", lastApiKey)
                    "ollama" -> put("OLLAMA_API_KEY", lastApiKey)
                    "ollama-cloud" -> put("OLLAMA_API_KEY", lastApiKey)
                    "openrouter" -> put("OPENROUTER_API_KEY", lastApiKey)
                    "google" -> {
                        put("GOOGLE_API_KEY", lastApiKey)
                        put("GEMINI_API_KEY", lastApiKey)
                    }
                }
            }
        }
    }

    private fun escapeSingleQuotedShell(value: String): String = value.replace("'", "'\"'\"'")

}
