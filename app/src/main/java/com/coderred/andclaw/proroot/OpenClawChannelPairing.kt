package com.coderred.andclaw.proroot

import android.database.sqlite.SQLiteDatabase
import com.coderred.andclaw.data.PairingRequest
import org.json.JSONObject
import java.io.File
import java.time.Instant

/** Read-only projection for the dashboard. OpenClaw owns migrations, expiry and all writes. */
internal object OpenClawChannelPairing {
    private const val PENDING_TTL_MS = 60 * 60 * 1000L

    fun database(rootfs: File) = File(rootfs, "root/.openclaw/state/openclaw.sqlite")

    private fun hasRequestsTable(db: SQLiteDatabase): Boolean =
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='channel_pairing_requests'", null)
            .use { it.moveToFirst() }

    fun usesDatabase(file: File): Boolean = file.isFile &&
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            .use(::hasRequestsTable)

    /** null means that the installed engine has not migrated its JSON store; an empty list is authoritative. */
    fun list(file: File, channels: List<String>, nowMs: Long = System.currentTimeMillis()): List<PairingRequest>? {
        if (channels.isEmpty()) return emptyList()
        if (!file.isFile) return null
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
            if (!hasRequestsTable(db)) return null
            val slots = channels.joinToString(",") { "?" }
            val args = Array(channels.size + 1) { i ->
                if (i < channels.size) channels[i] else Instant.ofEpochMilli(nowMs - PENDING_TTL_MS).toString()
            }
            db.rawQuery(
                "SELECT channel_key, code, meta_json FROM channel_pairing_requests " +
                    "WHERE channel_key IN ($slots) AND code <> '' AND request_id <> '' " +
                    "AND julianday(created_at) >= julianday(?) ORDER BY channel_key, created_at, account_id, request_id",
                args,
            ).use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        val meta = rows.getString(2)?.let { runCatching { JSONObject(it) }.getOrNull() }
                        val username = meta?.optString("name").orEmpty().ifBlank { meta?.optString("tag").orEmpty() }
                        add(PairingRequest(rows.getString(0), rows.getString(1), username))
                    }
                }
            }
        }
    }
}
