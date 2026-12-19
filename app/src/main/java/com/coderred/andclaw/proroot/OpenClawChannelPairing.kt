package com.coderred.andclaw.proroot

import com.coderred.andclaw.data.PairingRequest
import org.json.JSONObject
import java.io.File
import java.time.Instant

/** Read-only projection for the dashboard. OpenClaw owns migrations, expiry and all writes. */
internal object OpenClawChannelPairing {
    private const val PENDING_TTL_MS = 60 * 60 * 1000L

    fun database(rootfs: File) = File(rootfs, "root/.openclaw/state/openclaw.sqlite")

    fun usesDatabase(file: File): Boolean = file.isFile &&
        OpenClawSqlite.read(file) { it.hasTable("channel_pairing_requests") }

    /** null means that the installed engine has not migrated its JSON store; an empty list is authoritative. */
    fun list(
        file: File,
        channels: Map<String, Set<String>>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<PairingRequest>? {
        if (channels.isEmpty()) return emptyList()
        if (!file.isFile) return null
        return OpenClawSqlite.read(file) { db ->
            if (!db.hasTable("channel_pairing_requests")) return null
            val slots = channels.keys.joinToString(",") { "?" }
            db.prepare(
                "SELECT channel_key, code, meta_json, account_id FROM channel_pairing_requests " +
                    "WHERE channel_key IN ($slots) AND code <> '' AND request_id <> '' " +
                    "AND julianday(created_at) >= julianday(?) ORDER BY channel_key, created_at, account_id, request_id",
            ).use { rows ->
                channels.keys.forEachIndexed { index, channel -> rows.bindText(index + 1, channel) }
                rows.bindText(channels.size + 1, Instant.ofEpochMilli(nowMs - PENDING_TTL_MS).toString())
                buildList {
                    while (rows.step()) {
                        val channel = rows.getText(0)
                        val account = rows.getText(3).trim().lowercase().ifBlank { "default" }
                        if (account !in channels.getValue(channel)) continue
                        val meta = if (rows.isNull(2)) null else runCatching { JSONObject(rows.getText(2)) }.getOrNull()
                        val username = meta?.optString("name").orEmpty().ifBlank { meta?.optString("tag").orEmpty() }
                        add(PairingRequest(channel, rows.getText(1), username))
                    }
                }
            }
        }
    }
}
