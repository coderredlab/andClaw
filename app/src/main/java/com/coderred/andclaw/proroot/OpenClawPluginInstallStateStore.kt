package com.coderred.andclaw.proroot

import androidx.sqlite.SQLiteConnection
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal object OpenClawPluginInstallStateStore {
    data class MergeResult(
        val changed: Boolean,
        val mergedRecords: Int,
        val conflictingManagedPluginIds: List<String>,
        val staleManagedPluginIds: List<String>,
    )

    data class Diagnostic(
        val json: JSONObject,
        val summaryLine: String,
    )

    private const val OPENCLAW_STATE_SQLITE_PATH = "root/.openclaw/state/openclaw.sqlite"
    private const val LEGACY_INSTALLS_PATH = "root/.openclaw/plugins/installs.json"
    private const val BUNDLED_INSTALLS_TEMPLATE_PATH =
        "root/.openclaw/andclaw-bundled-plugins/install-records.json"
    private const val CONFIG_MACHINE_STATE_TABLE = "config_machine_state"
    private const val CANONICAL_INSTALLED_PLUGIN_INDEX_KEY = "plugins.installedIndex"
    private const val LEGACY_INSTALLED_PLUGIN_INDEX_TABLE = "installed_plugin_index"
    private const val LEGACY_INSTALLED_PLUGIN_INDEX_KEY = "installed-plugin-index"
    private const val NPM_PROJECTS_PATH = "root/.openclaw/npm/projects"
    private val managedPluginIds = listOf("whatsapp", "discord", "codex", "brave", "zai")

    // OpenClaw names a project `<package>-<sha256(package) prefix>[__openclaw-generation__g-<key>]`.
    private val managedNpmProjectName = Regex(
        "(?:openclaw-whatsapp-290d7f7427|openclaw-discord-c0892df945|openclaw-codex-8902d781d4|" +
            "openclaw-brave-plugin-11fe9e3aa3|openclaw-zai-provider-aefca72c67)" +
            "(?:__openclaw-generation__g-[a-f0-9]{16})?",
    )

    // A finished install renames its mkdtemp stage away, so any left while stopped is debris.
    private val npmInstallStageName = Regex("\\.openclaw-install-stage-[A-Za-z0-9]{6}")

    // An interrupted reinstall leaves the copy it moved aside as `<project>-<uuid>`.
    private const val NPM_INSTALL_BACKUPS_DIR = ".openclaw-install-backups"
    private val managedNpmBackupName =
        Regex(managedNpmProjectName.pattern + "-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")

    fun mergeBundledInstallRecords(
        rootfsDir: File,
        template: JSONObject,
        nowEpochMs: Long,
    ): MergeResult {
        val databaseFile = File(rootfsDir, OPENCLAW_STATE_SQLITE_PATH)
        if (OpenClawSqlite.isMissing(databaseFile)) return unchangedMergeResult()

        OpenClawSqlite.write(databaseFile) { db ->
            val canonicalRow = readCanonicalInstalledPluginIndexRow(db)
            if (canonicalRow != null) {
                return mergeCanonicalInstalledPluginIndex(
                    db = db,
                    row = canonicalRow,
                    template = withLocalRecordsForDisabledPlugins(rootfsDir, template),
                    nowEpochMs = nowEpochMs,
                )
            }
            if (hasCanonicalInstalledPluginIndexRow(db)) {
                throw SetupException(
                    "OpenClaw canonical plugin install index is invalid; run stopped-writer Doctor repair before starting the gateway",
                )
            }

            // Before the stopped-writer Doctor migration, this old table is its only plugin-index
            // input. Do not manufacture a canonical row: the migration preserves its metadata and
            // atomically drops the retired table after importing it.
            return mergeLegacyInstalledPluginIndex(
                db = db,
                template = template,
                nowEpochMs = nowEpochMs,
            )
        }
    }

    /**
     * `openclaw update plugins` runs after every gateway start and pins only enabled plugins to the
     * engine's version. A disabled npm record is compared with npm's latest release instead, which
     * needs a newer engine, so OpenClaw reinstalls the compatible version on every start. A `path`
     * record keeps the plugin installed and ready to enable but outside npm updates.
     */
    private fun withLocalRecordsForDisabledPlugins(rootfsDir: File, template: JSONObject): JSONObject {
        val disabled = disabledManagedPluginIds(rootfsDir)
        if (disabled.isEmpty()) return template
        return JSONObject(template.toString()).apply {
            val records = optJSONObject("installRecords") ?: return@apply
            for (id in disabled) {
                val record = records.optJSONObject(id) ?: continue
                records.put(
                    id,
                    JSONObject().put("source", "path")
                        .put("sourcePath", record.getString("installPath"))
                        .put("installPath", record.getString("installPath"))
                        .put("version", record.opt("version"))
                        .put("installedAt", record.opt("installedAt")),
                )
            }
        }
    }

    /** Mirrors the explicit-off rules of OpenClaw's `resolveEffectiveEnableState`. */
    private fun disabledManagedPluginIds(rootfsDir: File): List<String> {
        val config = try {
            readJsonObject(File(rootfsDir, "root/.openclaw/openclaw.json"))
        } catch (_: JSONException) {
            null // An engine reinstall must still work with a config that only OpenClaw can repair.
        } ?: return emptyList()
        val plugins = config.optJSONObject("plugins")
        val channels = config.optJSONObject("channels")
        val deny = plugins?.optJSONArray("deny")
        val denied = (0 until (deny?.length() ?: 0)).map { deny!!.optString(it).trim().lowercase() }
        return managedPluginIds.filter { id ->
            plugins?.opt("enabled") == false || id in denied ||
                plugins?.optJSONObject("entries")?.optJSONObject(id)?.opt("enabled") == false ||
                channels?.optJSONObject(id)?.opt("enabled") == false
        }
    }

    fun buildInitializationScript(rootfsDir: File): String = """
        import fs from "node:fs";
        import path from "node:path";
        import { pathToFileURL } from "node:url";
        const stateDir = process.env.OPENCLAW_STATE_DIR || "/root/.openclaw";
        const dist = process.env.OPENCLAW_DIST_DIR || "/usr/local/lib/node_modules/openclaw/dist";
        const legacy = path.join(stateDir, "plugins/installs.json");
        try {
          fs.lstatSync(legacy);
          throw new Error("Legacy OpenClaw plugin install JSON must be migrated with " +
            "OpenClaw 2026.9.5 Doctor and a pre-update backup before upgrading; source preserved.");
        } catch (error) {
          if (error.code !== "ENOENT") throw error;
        }
        async function load(prefix, exportName) {
          for (const name of fs.readdirSync(dist)) {
            if (!name.startsWith(prefix) || !/\.(mjs|js)$/.test(name)) continue;
            const mod = await import(pathToFileURL(path.join(dist, name)).href);
            const fn = Object.values(mod).find(value =>
              typeof value === "function" && value.name === exportName);
            if (fn) return fn;
          }
          throw new Error("Missing official export: " + exportName);
        }
        const readRecords = await load("installed-plugin-index-record-reader-",
          "readPersistedInstalledPluginIndexInstallRecordsAsync");
        const refresh = await load("installed-plugin-index-store-write-",
          "refreshPersistedInstalledPluginIndex");
        const template = JSON.parse(fs.readFileSync(path.join(stateDir,
          "andclaw-bundled-plugins/install-records.json"), "utf8"));
        const installRecords = {...await readRecords({stateDir})};
        const ids = ["whatsapp", "discord", "codex", "brave", "zai"];
        const disabled = ${JSONArray(disabledManagedPluginIds(rootfsDir))};
        for (const id of ids) {
          const record = template.installRecords?.[id];
          if (!record) throw new Error("Bundled plugin install record missing: " + id);
          const {installPath, version, installedAt} = record;
          installRecords[id] = disabled.includes(id)
            ? {source: "path", sourcePath: installPath, installPath, version, installedAt} : record;
        }
        await refresh({reason: "source-changed", installRecords, stateDir});
        const consumed = await readRecords({stateDir});
        for (const id of ids) {
          if (consumed[id]?.installPath !== installRecords[id].installPath ||
              consumed[id]?.version !== installRecords[id].version) {
            throw new Error("Canonical plugin install record verification failed: " + id);
          }
        }
        console.log("[andClaw] Initialized bundled plugin records in canonical SQLite.");
    """.trimIndent()

    fun mergeManagedInstallRecords(
        installRecords: JSONObject,
        templateRecords: JSONObject,
    ): Int {
        var merged = 0
        managedPluginIds.forEach { pluginId ->
            val record = templateRecords.optJSONObject(pluginId) ?: return@forEach
            installRecords.put(pluginId, JSONObject(record.toString()))
            merged += 1
        }
        return merged
    }

    fun mergeManagedPluginEntries(
        existingPlugins: JSONArray,
        template: JSONObject,
    ): JSONArray {
        val templatePluginsById = mutableMapOf<String, JSONObject>()
        val templatePlugins = template.optJSONArray("plugins") ?: JSONArray()
        for (index in 0 until templatePlugins.length()) {
            val plugin = templatePlugins.optJSONObject(index) ?: continue
            val pluginId = plugin.optString("pluginId").trim()
            if (pluginId in managedPluginIds) {
                templatePluginsById[pluginId] = plugin
            }
        }

        val mergedPlugins = JSONArray()
        for (index in 0 until existingPlugins.length()) {
            val plugin = existingPlugins.optJSONObject(index)
            val pluginId = plugin?.optString("pluginId")?.trim()
            if (pluginId == null || pluginId !in templatePluginsById) {
                mergedPlugins.put(existingPlugins.get(index))
            }
        }
        managedPluginIds.forEach { pluginId ->
            templatePluginsById[pluginId]?.let { mergedPlugins.put(JSONObject(it.toString())) }
        }
        return mergedPlugins
    }

    // OpenClaw drops the version pin from `spec` after confirming the same artifact.
    // The resolved spec, version and integrity still have to match.
    private fun sameInstalledArtifact(installed: JSONObject?, bundled: JSONObject): Boolean {
        if (installed == null) return false
        fun artifact(record: JSONObject) = JSONObject(record.toString()).apply {
            if (optString("spec") == optString("resolvedName")) put("spec", optString("resolvedSpec"))
        }
        return jsonValuesEqual(artifact(installed), artifact(bundled))
    }

    private fun mergeCanonicalInstalledPluginIndex(
        db: SQLiteConnection,
        row: CanonicalInstalledPluginIndexRow,
        template: JSONObject,
        nowEpochMs: Long,
    ): MergeResult {
        val templateRecords = template.optJSONObject("installRecords")
            ?: throw SetupException("Bundled OpenClaw plugin install records are missing installRecords")
        val index = row.envelope.optJSONObject("index") ?: return unchangedMergeResult()
        val installRecords = index.optJSONObject("installRecords") ?: return unchangedMergeResult()
        val existingPlugins = index.optJSONArray("plugins") ?: return unchangedMergeResult()
        val beforeState = ManagedPluginState(
            installPaths = managedInstallPaths(installRecords),
            rootDirs = managedPluginRootDirs(existingPlugins),
        )
        val templateState = ManagedPluginState(
            installPaths = managedInstallPaths(templateRecords),
            rootDirs = managedPluginRootDirs(template.optJSONArray("plugins") ?: JSONArray()),
        )
        val staleBefore = staleManagedPluginIds(beforeState, templateState)
        // The template's derived signatures describe the build machine, not this
        // device. Keep the official runtime index when its install bindings match;
        // OpenClaw still validates changed files, config and source admissions.
        var unchangedManagedRecords = 0
        var bindingsUnchanged = true
        for (pluginId in managedPluginIds) {
            val record = templateRecords.optJSONObject(pluginId) ?: continue
            if (!sameInstalledArtifact(installRecords.optJSONObject(pluginId), record) ||
                templateState.rootDirs[pluginId] == null ||
                beforeState.rootDirs[pluginId] != templateState.rootDirs[pluginId]) {
                bindingsUnchanged = false
                break
            }
            var entries = 0
            for (position in 0 until existingPlugins.length()) {
                if (existingPlugins.optJSONObject(position)?.optString("pluginId")?.trim() == pluginId) entries++
            }
            if (entries != 1) {
                bindingsUnchanged = false
                break
            }
            unchangedManagedRecords++
        }
        if (bindingsUnchanged && unchangedManagedRecords > 0) {
            return MergeResult(
                changed = false,
                mergedRecords = unchangedManagedRecords,
                conflictingManagedPluginIds = emptyList(),
                staleManagedPluginIds = staleBefore,
            )
        }

        val beforeInstallRecords = installRecords.toString()
        val beforePlugins = existingPlugins.toString()
        val mergedRecords = mergeManagedInstallRecords(installRecords, templateRecords)
        val mergedPlugins = mergeManagedPluginEntries(existingPlugins, template)
        val changed = beforeInstallRecords != installRecords.toString() ||
            beforePlugins != mergedPlugins.toString()
        if (!changed) {
            return MergeResult(
                changed = false,
                mergedRecords = mergedRecords,
                conflictingManagedPluginIds = emptyList(),
                staleManagedPluginIds = staleBefore,
            )
        }

        index.put("plugins", mergedPlugins)
        val revision = maxOf(nowEpochMs, row.revision + 1)
        row.envelope.put("revision", revision)
        db.prepare("UPDATE $CONFIG_MACHINE_STATE_TABLE SET value_json = ?, updated_at_ms = ? WHERE state_key = ?").use {
            it.bindText(1, row.envelope.toString())
            it.bindLong(2, revision)
            it.bindText(3, CANONICAL_INSTALLED_PLUGIN_INDEX_KEY)
            it.step()
        }
        return MergeResult(
            changed = true,
            mergedRecords = mergedRecords,
            conflictingManagedPluginIds = emptyList(),
            staleManagedPluginIds = staleBefore,
        )
    }

    private fun mergeLegacyInstalledPluginIndex(
        db: SQLiteConnection,
        template: JSONObject,
        nowEpochMs: Long,
    ): MergeResult {
        if (!db.hasTable(LEGACY_INSTALLED_PLUGIN_INDEX_TABLE)) return unchangedMergeResult()
        val installRecords: JSONObject
        val existingPlugins: JSONArray
        db.prepare(
            """
            SELECT install_records_json, plugins_json
              FROM installed_plugin_index
             WHERE index_key = ?
            """.trimIndent(),
        ).use { cursor ->
            cursor.bindText(1, LEGACY_INSTALLED_PLUGIN_INDEX_KEY)
            if (!cursor.step()) return unchangedMergeResult()
            installRecords = if (cursor.isNull(0)) JSONObject() else JSONObject(cursor.getText(0))
            existingPlugins = if (cursor.isNull(1)) JSONArray() else JSONArray(cursor.getText(1))
        }

        val templateRecords = template.optJSONObject("installRecords")
            ?: throw SetupException("Bundled OpenClaw plugin install records are missing installRecords")
        val beforeState = ManagedPluginState(
            installPaths = managedInstallPaths(installRecords),
            rootDirs = managedPluginRootDirs(existingPlugins),
        )
        val templateState = ManagedPluginState(
            installPaths = managedInstallPaths(templateRecords),
            rootDirs = managedPluginRootDirs(template.optJSONArray("plugins") ?: JSONArray()),
        )
        val staleBefore = staleManagedPluginIds(beforeState, templateState)

        val beforeInstallRecords = installRecords.toString()
        val beforePlugins = existingPlugins.toString()
        val mergedRecords = mergeManagedInstallRecords(installRecords, templateRecords)
        val mergedPlugins = mergeManagedPluginEntries(existingPlugins, template)
        val changed = beforeInstallRecords != installRecords.toString() ||
            beforePlugins != mergedPlugins.toString()
        if (changed) {
            db.prepare(
                "UPDATE $LEGACY_INSTALLED_PLUGIN_INDEX_TABLE " +
                    "SET install_records_json = ?, plugins_json = ?, updated_at_ms = ? WHERE index_key = ?",
            ).use {
                it.bindText(1, installRecords.toString())
                it.bindText(2, mergedPlugins.toString())
                it.bindLong(3, nowEpochMs)
                it.bindText(4, LEGACY_INSTALLED_PLUGIN_INDEX_KEY)
                it.step()
            }
        }
        return MergeResult(
            changed = changed,
            mergedRecords = mergedRecords,
            conflictingManagedPluginIds = emptyList(),
            staleManagedPluginIds = staleBefore,
        )
    }


    /**
     * npm copies of andClaw-managed plugins that neither the canonical index nor the config uses,
     * and the staging directories of installs that died before finishing.
     * OpenClaw only collects generations it superseded itself, so copies orphaned by
     * [mergeBundledInstallRecords] would otherwise stay on the device forever.
     */
    fun reclaimableNpmProjects(rootfsDir: File): List<String> {
        val index = readSharedStateIndex(File(rootfsDir, OPENCLAW_STATE_SQLITE_PATH)) ?: return emptyList()
        val config = File(rootfsDir, "root/.openclaw/openclaw.json")
        val references = index.installRecords.toString() + index.plugins.toString() +
            if (config.isFile) config.readText() else ""
        fun unreferenced(directory: File, ownedName: Regex): List<String> {
            if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
            return directory.listFiles().orEmpty()
                .filter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
                .map { it.name }
                .filter { name ->
                    ownedName.matches(name) &&
                        !Regex(Regex.escape(name) + "(?!__openclaw-generation__)").containsMatchIn(references)
                }
                .sorted()
        }
        val projects = File(rootfsDir, NPM_PROJECTS_PATH)
        return unreferenced(projects, managedNpmProjectName) +
            unreferenced(projects, npmInstallStageName) +
            unreferenced(File(projects, NPM_INSTALL_BACKUPS_DIR), managedNpmBackupName)
                .map { "$NPM_INSTALL_BACKUPS_DIR/$it" }
    }

    fun readDiagnostic(rootfsDir: File): Diagnostic? {
        val templateFile = File(rootfsDir, BUNDLED_INSTALLS_TEMPLATE_PATH)
        val legacyFile = File(rootfsDir, LEGACY_INSTALLS_PATH)
        val stateDbFile = File(rootfsDir, OPENCLAW_STATE_SQLITE_PATH)
        if (!templateFile.isFile && !legacyFile.isFile && !stateDbFile.isFile) return null

        val template = readJsonObject(templateFile)
        val legacy = readJsonObject(legacyFile)
        val sharedState = readSharedStateIndex(stateDbFile)
        val templateState = readManagedState(template)
        val legacyState = readManagedState(legacy)
        val sharedStateManaged = sharedState?.let {
            ManagedPluginState(
                installPaths = managedInstallPaths(it.installRecords),
                rootDirs = managedPluginRootDirs(it.plugins),
            )
        } ?: ManagedPluginState()

        val conflicts = conflictingManagedPluginIds(legacyState, sharedStateManaged)
        val stale = (staleManagedPluginIds(legacyState, templateState) +
            staleManagedPluginIds(sharedStateManaged, templateState))
            .distinct()

        val json = JSONObject().apply {
            put("managedPluginIds", jsonArray(managedPluginIds))
            put("template", describeIndexFile(templateFile, template, templateState))
            put("legacy", describeIndexFile(legacyFile, legacy, legacyState))
            put(
                "sharedState",
                JSONObject().apply {
                    put("exists", stateDbFile.isFile)
                    put("path", "/$OPENCLAW_STATE_SQLITE_PATH")
                    put("installedPluginIndexRow", sharedState != null)
                    put("managedInstallPaths", jsonObject(sharedStateManaged.installPaths))
                    put("managedPluginRootDirs", jsonObject(sharedStateManaged.rootDirs))
                    sharedState?.let {
                        put("revision", it.revision)
                        put("hostContractVersion", it.hostContractVersion)
                        put("compatRegistryVersion", it.compatRegistryVersion)
                        put("generatedAtMs", it.generatedAtMs)
                        put("refreshReason", it.refreshReason)
                    }
                },
            )
            put("conflictingManagedPluginIds", jsonArray(conflicts))
            put("staleManagedPluginIds", jsonArray(stale))
        }
        return Diagnostic(
            json = json,
            summaryLine = "[andClaw][OpenClawPluginState] " +
                "legacy=${legacyFile.isFile} sqlite=${stateDbFile.isFile} " +
                "conflicts=${conflicts.ifEmpty { listOf("none") }.joinToString(",")} " +
                "stale=${stale.ifEmpty { listOf("none") }.joinToString(",")}",
        )
    }

    private data class CanonicalInstalledPluginIndexRow(
        val envelope: JSONObject,
        val revision: Long,
    )

    private data class SharedStateIndex(
        val revision: Long,
        val installRecords: JSONObject,
        val plugins: JSONArray,
        val hostContractVersion: String?,
        val compatRegistryVersion: String?,
        val generatedAtMs: Long?,
        val refreshReason: String?,
    )

    private data class ManagedPluginState(
        val installPaths: Map<String, String> = emptyMap(),
        val rootDirs: Map<String, String> = emptyMap(),
    )

    private fun jsonValuesEqual(left: Any?, right: Any?): Boolean {
        if (left === right) return true
        if (left == null || right == null) return false
        if (left is JSONObject && right is JSONObject) {
            if (left.length() != right.length()) return false
            val keys = left.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!right.has(key) || !jsonValuesEqual(left.opt(key), right.opt(key))) return false
            }
            return true
        }
        if (left is JSONArray && right is JSONArray) {
            if (left.length() != right.length()) return false
            for (index in 0 until left.length()) {
                if (!jsonValuesEqual(left.opt(index), right.opt(index))) return false
            }
            return true
        }
        return left == right
    }

    private fun unchangedMergeResult() = MergeResult(
        changed = false,
        mergedRecords = 0,
        conflictingManagedPluginIds = emptyList(),
        staleManagedPluginIds = emptyList(),
    )

    private fun readJsonObject(file: File): JSONObject? {
        if (!file.isFile) return null
        return JSONObject(file.readText())
    }

    private fun readCanonicalInstalledPluginIndexRow(db: SQLiteConnection): CanonicalInstalledPluginIndexRow? {
        if (!db.hasTable(CONFIG_MACHINE_STATE_TABLE)) return null
        db.prepare(
            """
            SELECT value_json
              FROM config_machine_state
             WHERE state_key = ?
            """.trimIndent(),
        ).use { cursor ->
            cursor.bindText(1, CANONICAL_INSTALLED_PLUGIN_INDEX_KEY)
            if (!cursor.step() || cursor.isNull(0)) return null
            val envelope = runCatching { JSONObject(cursor.getText(0)) }.getOrNull() ?: return null
            val revision = envelope.opt("revision") as? Number ?: return null
            val index = envelope.optJSONObject("index") ?: return null
            if (!isMergeableCanonicalInstalledPluginIndex(index)) return null
            return CanonicalInstalledPluginIndexRow(envelope, revision.toLong())
        }
    }

    private fun isMergeableCanonicalInstalledPluginIndex(index: JSONObject): Boolean {
        val migrationVersion = index.opt("migrationVersion") as? Number
        return index.optInt("version", -1) == 1 &&
            index.optString("hostContractVersion").isNotBlank() &&
            index.optString("compatRegistryVersion").isNotBlank() &&
            migrationVersion?.toInt() == 1 &&
            index.optString("policyHash").isNotBlank() &&
            index.opt("generatedAtMs") is Number &&
            index.optJSONObject("installRecords") != null &&
            index.optJSONArray("plugins") != null &&
            index.optJSONArray("diagnostics") != null
    }

    private fun hasCanonicalInstalledPluginIndexRow(db: SQLiteConnection): Boolean {
        if (!db.hasTable(CONFIG_MACHINE_STATE_TABLE)) return false
        db.prepare(
            """
            SELECT 1
              FROM config_machine_state
             WHERE state_key = ?
            """.trimIndent(),
        ).use { cursor ->
            cursor.bindText(1, CANONICAL_INSTALLED_PLUGIN_INDEX_KEY)
            return cursor.step()
        }
    }

    private fun readSharedStateIndex(databaseFile: File): SharedStateIndex? {
        if (!databaseFile.isFile) return null
        OpenClawSqlite.read(databaseFile) { db ->
            val row = readCanonicalInstalledPluginIndexRow(db) ?: return null
            val index = row.envelope.optJSONObject("index") ?: return null
            return SharedStateIndex(
                revision = row.revision,
                installRecords = index.optJSONObject("installRecords") ?: return null,
                plugins = index.optJSONArray("plugins") ?: return null,
                hostContractVersion = index.optString("hostContractVersion").ifBlank { null },
                compatRegistryVersion = index.optString("compatRegistryVersion").ifBlank { null },
                generatedAtMs = (index.opt("generatedAtMs") as? Number)?.toLong(),
                refreshReason = index.optString("refreshReason").ifBlank { null },
            )
        }
    }

    private fun readManagedState(index: JSONObject?): ManagedPluginState {
        if (index == null) return ManagedPluginState()
        return ManagedPluginState(
            installPaths = managedInstallPaths(index.optJSONObject("installRecords") ?: JSONObject()),
            rootDirs = managedPluginRootDirs(index.optJSONArray("plugins") ?: JSONArray()),
        )
    }

    private fun managedInstallPaths(installRecords: JSONObject): Map<String, String> {
        return managedPluginIds.mapNotNull { pluginId ->
            val path = installRecords.optJSONObject(pluginId)
                ?.optString("installPath")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            path?.let { pluginId to it }
        }.toMap()
    }

    private fun managedPluginRootDirs(plugins: JSONArray): Map<String, String> {
        val paths = linkedMapOf<String, String>()
        for (index in 0 until plugins.length()) {
            val plugin = plugins.optJSONObject(index) ?: continue
            val pluginId = plugin.optString("pluginId").trim()
            if (pluginId !in managedPluginIds) continue
            val rootDir = plugin.optString("rootDir").trim()
            if (rootDir.isNotEmpty()) paths[pluginId] = rootDir
        }
        return paths
    }

    private fun conflictingManagedPluginIds(
        legacy: ManagedPluginState,
        shared: ManagedPluginState,
    ): List<String> {
        return managedPluginIds.filter { pluginId ->
            val legacyPath = legacy.installPaths[pluginId]
            val sharedPath = shared.installPaths[pluginId]
            val legacyRoot = legacy.rootDirs[pluginId]
            val sharedRoot = shared.rootDirs[pluginId]
            (legacyPath != null && sharedPath != null && legacyPath != sharedPath) ||
                (legacyRoot != null && sharedRoot != null && legacyRoot != sharedRoot)
        }
    }

    private fun staleManagedPluginIds(
        state: ManagedPluginState,
        template: ManagedPluginState,
    ): List<String> {
        return managedPluginIds.filter { pluginId ->
            val installPath = state.installPaths[pluginId]
            val rootDir = state.rootDirs[pluginId]
            val templateInstallPath = template.installPaths[pluginId]
            val templateRootDir = template.rootDirs[pluginId]
            isLegacyManagedNpmProjectPath(pluginId, installPath) ||
                isLegacyManagedNpmProjectPath(pluginId, rootDir) ||
                (installPath != null && templateInstallPath != null && installPath != templateInstallPath) ||
                (rootDir != null && templateRootDir != null && rootDir != templateRootDir)
        }
    }

    private fun isLegacyManagedNpmProjectPath(pluginId: String, path: String?): Boolean {
        return path?.contains("/root/.openclaw/npm/projects/openclaw-$pluginId-") == true
    }

    private fun describeIndexFile(
        file: File,
        index: JSONObject?,
        state: ManagedPluginState,
    ): JSONObject {
        return JSONObject().apply {
            put("exists", file.isFile)
            put("path", "/${file.toRelativeOpenClawPath()}")
            put("parseable", index != null)
            put("managedInstallPaths", jsonObject(state.installPaths))
            put("managedPluginRootDirs", jsonObject(state.rootDirs))
        }
    }

    private fun File.toRelativeOpenClawPath(): String {
        val normalized = path.replace(File.separatorChar, '/')
        val marker = "/root/.openclaw/"
        val index = normalized.indexOf(marker)
        return if (index >= 0) {
            normalized.substring(index + 1)
        } else {
            name
        }
    }

    private fun jsonArray(values: List<String>): JSONArray {
        return JSONArray().also { array ->
            values.forEach(array::put)
        }
    }

    private fun jsonObject(values: Map<String, String>): JSONObject {
        return JSONObject().also { obj ->
            values.forEach { (key, value) -> obj.put(key, value) }
        }
    }
}

