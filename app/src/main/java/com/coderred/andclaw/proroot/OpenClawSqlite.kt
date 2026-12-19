package com.coderred.andclaw.proroot

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_CREATE
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import androidx.sqlite.execSQL
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Older Android SQLite treats OpenClaw's STRICT tables as corruption and can delete the DB on open. */
internal object OpenClawSqlite {
    private val driver = BundledSQLiteDriver()

    inline fun <T> read(file: File, block: (SQLiteConnection) -> T): T =
        connect(file, SQLITE_OPEN_READONLY, block)

    inline fun <T> write(file: File, block: (SQLiteConnection) -> T): T =
        connect(file, SQLITE_OPEN_READWRITE, block)

    private val recoverySuffixes = arrayOf("-wal", "-journal", "-shm")

    // A detached journal may still contain committed credentials or session history.
    fun isMissing(file: File): Boolean {
        if (!Files.notExists(file.toPath(), NOFOLLOW_LINKS)) return false
        check(recoverySuffixes.all { Files.notExists(File(file.path + it).toPath(), NOFOLLOW_LINKS) }) {
            "OpenClaw database is missing but recovery files remain."
        }
        return true
    }

    // Only the pre-migration agent auth store can be initialized by the app. Never retry a failed
    // open with CREATE, or let a missing shared store redirect a write to a new empty database.
    inline fun <T> initializeAgent(file: File, block: (SQLiteConnection) -> T): T {
        val flags = if (isMissing(file)) {
            file.parentFile?.mkdirs()
            SQLITE_OPEN_READWRITE or SQLITE_OPEN_CREATE
        } else SQLITE_OPEN_READWRITE
        return connect(file, flags, block)
    }

    private inline fun <T> connect(file: File, flags: Int, block: (SQLiteConnection) -> T): T =
        driver.open(file.absolutePath, flags).use { db ->
            db.execSQL("PRAGMA busy_timeout = 5000")
            block(db)
        }
}

internal fun SQLiteConnection.hasTable(name: String): Boolean =
    prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?").use {
        it.bindText(1, name)
        it.step()
    }

internal fun SQLiteConnection.scalarLong(sql: String): Long = prepare(sql).use {
    check(it.step()) { "Expected one SQLite result row." }
    it.getLong(0)
}

/** A non-local return (e.g. a changed lease owner) must roll back just like an exception. */
internal inline fun <T> SQLiteConnection.writeTransaction(block: () -> T): T {
    execSQL("BEGIN IMMEDIATE")
    try {
        val result = block()
        execSQL("COMMIT")
        return result
    } finally {
        if (inTransaction()) execSQL("ROLLBACK")
    }
}
