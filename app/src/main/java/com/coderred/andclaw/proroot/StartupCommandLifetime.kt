package com.coderred.andclaw.proroot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import java.io.File
import java.util.concurrent.TimeUnit

internal class StartupCommandTerminationException(
    message: String = "Startup command tree termination could not be confirmed.",
) : IllegalStateException(message)

/** One startup generation, including its synchronous writes and supervised children. */
class StartupCommandLifetime internal constructor(
    internal val onOutputLine: ((String) -> Unit)? = null,
) {
    private val lock = Object()
    private var cancelled = false
    private var terminationUnconfirmed = false
    private var working = false
    private var job: Job? = null
    private var command: SupervisedCommand? = null

    internal fun beginWork() = synchronized(lock) {
        ensureActive()
        check(!working)
        working = true
    }

    internal fun bindJob(value: Job) = synchronized(lock) { job = value }

    internal fun finishWork() = synchronized(lock) {
        working = false
        lock.notifyAll()
    }

    internal fun ensureActive() = synchronized(lock) {
        if (terminationUnconfirmed) throw StartupCommandTerminationException()
        if (cancelled || job?.isCancelled == true) {
            throw CancellationException("Startup command generation was cancelled")
        }
    }

    internal fun launch(
        builder: ProcessBuilder,
        receipt: File,
        filesDirectory: File = checkNotNull(receipt.parentFile),
    ): SupervisedCommand = NativeLaunchAdmission.withAdmission(filesDirectory) {
        synchronized(lock) {
            ensureActive()
            check(command == null) { "Previous startup command termination is unconfirmed." }
            val kernelLease = if (StartupKernelLease.isReceipt(receipt)) {
                StartupKernelLease.open(builder.command().first(), filesDirectory, receipt)
            } else null
            try {
                SupervisedCommand(
                    NativeLaunchAdmission.start(builder, filesDirectory), receipt, filesDirectory, kernelLease,
                ).also { command = it }
            } catch (failure: Throwable) {
                kernelLease?.close()
                throw failure
            }
        }
    }

    internal fun release(finished: SupervisedCommand): Boolean {
        return try {
            finished.withAdmission {
                if (synchronized(lock) { command !== finished }) return@withAdmission true
                // Launch takes admission before the generation monitor: keep that order
                // and never hold the generation monitor while waiting for kernel proof.
                if (!finished.terminationConfirmed()) return@withAdmission false
                synchronized(lock) {
                    if (command === finished) {
                        command = null
                        lock.notifyAll()
                    }
                }
                if (!StartupKernelLease.isReceipt(finished.receipt)) finished.receipt.delete()
                true
            }
        } catch (failure: Throwable) {
            synchronized(lock) {
                if (command === finished) {
                    cancelled = true
                    terminationUnconfirmed = true
                }
            }
            throw failure
        }
    }

    internal fun invalidate() = synchronized(lock) { cancelled = true }

    internal fun failTermination(): Nothing {
        synchronized(lock) {
            cancelled = true
            terminationUnconfirmed = true
        }
        throw StartupCommandTerminationException()
    }

    internal fun cancelCommand(): Boolean {
        invalidate()
        return terminateCommand()
    }

    internal fun terminateCommand(): Boolean {
        val owned = synchronized(lock) { command } ?: return true
        return runCatching {
            if (owned.terminate()) release(owned)
            else synchronized(lock) { command !== owned }
        }.getOrDefault(false)
    }

    internal fun <T> commitIfActive(action: () -> T): T = synchronized(lock) {
        ensureActive()
        action()
    }

    internal fun awaitQuiescent(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        synchronized(lock) {
            // Never wait for an unproven command to disappear by assumption.
            // Only release(), backed by a matching native receipt, may clear it.
            if (command != null) return false
            while (working || command != null) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return false
                TimeUnit.NANOSECONDS.timedWait(lock, remaining)
            }
            return true
        }
    }

    internal fun isQuiescent(): Boolean = synchronized(lock) { !working && command == null }
}

internal class SupervisedCommand(
    val process: Process,
    val receipt: File,
    private val filesDirectory: File? = null,
    private val kernelLease: StartupKernelLease.Owned? = null,
) {
    private var kernelRetired = false
    private val receiptBuffer = ByteArray(96)

    fun <T> withAdmission(action: () -> T): T =
        NativeLaunchAdmission.withAdmission(filesDirectory ?: checkNotNull(receipt.parentFile), action)

    @Synchronized
    private fun receiptText(): String = runCatching {
        // The native protocol is two short lines, never arbitrary command output.
        receipt.inputStream().use { input ->
            val count = input.read(receiptBuffer)
            if (count <= 0) "" else String(receiptBuffer, 0, count, Charsets.US_ASCII)
        }
    }.getOrDefault("")

    fun terminationConfirmed(): Boolean = withAdmission {
        synchronized(this) {
            if (!process.waitFor(0, TimeUnit.MILLISECONDS)) return@synchronized false
            if (StartupKernelLease.isReceipt(receipt)) {
                if (kernelRetired) return@synchronized true
                val owned = kernelLease ?: return@synchronized false
                kernelRetired = owned.retire()
                return@synchronized kernelRetired
            }
            StartupCommandRecovery.parseCompletion(receiptText()) == process.exitValue()
        }
    }

    fun terminate(): Boolean = withAdmission {
        synchronized(this) {
            if (terminationConfirmed()) return@synchronized true
            val readyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (process.isAlive && !receiptText().let {
                    it.startsWith("ready-v1\n") || it.startsWith(StartupKernelLease.READY)
                }) {
                if (System.nanoTime() >= readyDeadline) return@synchronized false
                process.waitFor(25, TimeUnit.MILLISECONDS)
            }
            if (!process.isAlive) return@synchronized terminationConfirmed()
            // TERM requests native escalation/adoption. Supervisor death alone
            // is never tree proof; v2 additionally requires its kernel lease.
            process.destroy()
            process.waitFor(5_000, TimeUnit.MILLISECONDS)
            terminationConfirmed()
        }
    }
}
