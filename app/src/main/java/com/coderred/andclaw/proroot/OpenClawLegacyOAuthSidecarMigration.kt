package com.coderred.andclaw.proroot

/** Recover retained OAuth material before the current Doctor rejects retired sidecar names. */
internal fun buildOpenClawLegacyOAuthSidecarMigrationScript(): String = """
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import crypto from "node:crypto";
import { isDeepStrictEqual } from "node:util";
import { pathToFileURL } from "node:url";

// Imported output may contain credentials. Only bounded allowlisted diagnostics and counts escape.
const report = process.stdout.write.bind(process.stdout);
const reportError = process.stderr.write.bind(process.stderr);
const suppressOutput = function(_chunk, encoding, callback) {
  const done = typeof encoding === "function" ? encoding : callback;
  if (typeof done === "function") queueMicrotask(done);
  return true;
};
process.stdout.write = suppressOutput;
process.stderr.write = suppressOutput;
const DIST_DIR = process.env.OPENCLAW_DIST_DIR?.trim() || "/usr/local/lib/node_modules/openclaw/dist";
const ID_PATTERN = /^[a-f0-9]{32}$/;
const FILE_PATTERN = /^[a-f0-9]{32}\.json$/;
const ARCHIVE_PATTERN = /^([a-f0-9]{32})-([a-f0-9]{64})\.json$/;
const isRecord = (value) => value !== null && typeof value === "object" && !Array.isArray(value);
const nonBlank = (value) => typeof value === "string" && value.trim() ? value.trim() : undefined;
const digest = (bytes) => crypto.createHash("sha256").update(bytes).digest("hex");
const clone = (value) => structuredClone(value);
const lockOptions = { retries: { retries: 0 }, stale: 30000, staleRecovery: "fail-closed" };
let phase = "module-discovery";
const failureCodes = new Set([
  "ERR_SQLITE_ERROR", "SQLITE_BUSY", "SQLITE_LOCKED", "SQLITE_READONLY", "SQLITE_IOERR",
  "SQLITE_FULL", "SQLITE_CANTOPEN", "SQLITE_CORRUPT", "SQLITE_NOTADB", "SQLITE_AUTH",
  "EACCES", "EPERM", "EROFS", "ENOSPC", "EDQUOT", "EIO", "EBUSY", "EEXIST", "ENOENT",
  "EMFILE", "ENFILE", "ETIMEDOUT", "ESTALE", "ENOTDIR", "EISDIR", "EBADF", "ELOOP", "EINVAL", "ENOTSUP", "EOPNOTSUPP"
]);
const observationCodes = new Set([...failureCodes].filter((code) => /^E[A-Z]+$/.test(code)));
function failureDetails(error) {
  try {
    const pending = [error], seen = new Set(), codes = new Set(), sqliteCodes = new Set();
    for (let index = 0; index < pending.length && index < 8; index++) {
      const current = pending[index];
      if (!isRecord(current) || seen.has(current)) continue;
      seen.add(current);
      const code = current.code, errcode = current.errcode;
      if (failureCodes.has(code)) codes.add(code);
      if (Number.isSafeInteger(errcode) && errcode >= 0 && errcode <= 2147483647) sqliteCodes.add(errcode);
      const cause = current.cause, errors = current.errors;
      if (isRecord(cause) && pending.length < 8) pending.push(cause);
      if (Array.isArray(errors)) {
        for (let nested = 0; nested < errors.length && nested < 8 && pending.length < 8; nested++) {
          if (isRecord(errors[nested])) pending.push(errors[nested]);
        }
      }
    }
    return (codes.size ? " code=" + [...codes].join(",") : "") +
      (sqliteCodes.size ? " sqliteErrcode=" + [...sqliteCodes].join(",") : "");
  } catch {
    return "";
  }
}

function diagnosticIdentityWord(value) {
  return typeof value === "bigint" && value >= -9223372036854775808n && value <= 18446744073709551615n ?
    String(BigInt.asUintN(64, value)) : undefined;
}

// Current path facts only: these are not a diagnosis of the SDK's earlier rejection.
function observeSharedAdmissionPath(stateDir, filePath, role, identities = false, privateFrom) {
  const unavailable = (code = "unavailable") => ({ role, kind: "unavailable", code });
  try {
    const root = path.resolve(stateDir), target = path.resolve(filePath);
    if (!inside(root, target)) return { role, kind: "outside-state", code: "none" };
    const components = target.split(path.sep).filter(Boolean);
    if (components.length > 64) return unavailable();
    let current = path.parse(target).root, canonicalRoot = current === root ? fs.realpathSync(root) : undefined;
    for (let index = 0; index < components.length; index++) {
      current = path.join(current, components[index]);
      let stat;
      try { stat = fs.lstatSync(current, { bigint: true }); }
      catch (error) {
        const code = observationCodes.has(error?.code) ? error.code : "unavailable";
        return error?.code === "ENOENT" ? { role, kind: "missing", code: "ENOENT" } : unavailable(code);
      }
      const final = index === components.length - 1;
      if (privateFrom && inside(privateFrom, current) &&
          (typeof process.getuid !== "function" || stat.uid !== BigInt(process.getuid()) || (stat.mode & 18n) !== 0n)) {
        return unavailable();
      }
      if (stat.isSymbolicLink()) return { role, kind: final ? "symlink" : "symlink-parent", code: "none" };
      if (!final && !stat.isDirectory()) return unavailable("ENOTDIR");
      if (current === root) canonicalRoot = fs.realpathSync(current);
      if (canonicalRoot && inside(root, current) && !inside(canonicalRoot, fs.realpathSync(current))) {
        return { role, kind: "outside-state", code: "none" };
      }
      if (final) {
        if (!canonicalRoot) return unavailable();
        if (!stat.isFile() && !(identities && stat.isDirectory())) return { role, kind: "nonregular", code: "none" };
        if (typeof stat.nlink !== "bigint" || stat.nlink < 0n || stat.nlink > 18446744073709551615n) return unavailable();
        let dev, ino;
        if (identities) {
          dev = diagnosticIdentityWord(stat.dev); ino = diagnosticIdentityWord(stat.ino);
          if (dev === undefined || ino === undefined) return unavailable();
        }
        return { role, kind: stat.isDirectory() ? "directory" : "regular",
          ...(identities ? { dev, ino } : {}), nlink: String(stat.nlink), code: "none" };
      }
    }
    return unavailable();
  } catch (error) {
    return unavailable(observationCodes.has(error?.code) ? error.code : "unavailable");
  }
}
function reportSharedAdmissionFailure(error, callbackEntered, doctorLock, stateDir, databasePath, protectedPaths) {
  const fallback = { v: 1, phase: "shared-schema-backup-admission", evidence: "post-failure-current-paths",
    admission: "unknown", coverage: "unavailable", paths: [{ role: "unknown", kind: "unavailable", code: "unavailable" }] };
  try {
    const admission = callbackEntered ? "authority" :
      error instanceof doctorLock.DoctorSqliteMaintenanceLockUnavailableError ? "state-lock" : "before-callback";
    const roles = new Map([[databasePath, "database"], [databasePath + "-wal", "wal"],
      [databasePath + "-shm", "shm"], [databasePath + "-journal", "journal"]]);
    const observations = [], seen = new Set();
    let partial = !Array.isArray(protectedPaths) || protectedPaths.length > 4;
    for (const candidate of Array.isArray(protectedPaths) ? protectedPaths.slice(0, 4) : []) {
      const role = typeof candidate === "string" ? roles.get(candidate) : undefined;
      if (!role || seen.has(role)) {
        partial = true;
        observations.push({ role: "unknown", kind: "unavailable", code: "unavailable" });
        continue;
      }
      seen.add(role);
      const observation = observeSharedAdmissionPath(stateDir, candidate, role);
      if (observation.kind === "unavailable") partial = true;
      observations.push(observation);
    }
    const diagnostic = { ...fallback, admission, coverage: observations.length ? partial ? "partial" : "complete" : "unavailable",
      paths: observations.length ? observations : fallback.paths };
    const row = "[andClaw] Shared schema admission diagnostics: " + JSON.stringify(diagnostic) + "\n";
    report(Buffer.byteLength(row, "utf8") <= 4096 ? row :
      "[andClaw] Shared schema admission diagnostics: " + JSON.stringify(fallback) + "\n");
  } catch {
    try { report("[andClaw] Shared schema admission diagnostics: " + JSON.stringify(fallback) + "\n"); } catch {}
  }
}

// These rows describe the original error and current identities, never an earlier unlink's cause.
const lockErrorKinds = new Set(["Error", "TypeError", "RangeError", "AggregateError", "SuppressedError",
  "DoctorSqliteMaintenanceLockUnavailableError", "GatewayLockError", "GatewayLockNamespaceError",
  "GatewayStateOwnerContentionError", "StateDatabaseAccessError", "StateDatabaseMaintenanceScopeError",
  "StateDatabaseAdmissionPendingError", "StateDatabaseOfflineMaintenanceError", "SqliteSnapshotCleanupError", "FsSafeError",
  "SqliteSchemaVersionError", "SqliteSchemaMismatchError", "StartupMaintenanceRequiredError"]);
const lockFailureCodes = new Set([...failureCodes, "file_lock_timeout", "file_lock_stale", "already-exists",
  "path-mismatch", "not-file", "not-directory", "not-found", "read-failed", "permission-unverified",
  "helper-failed", "helper-unavailable", "unsupported-platform", "insecure-permissions", "timeout"]);
const lockSiteScopes = ["doctor-sqlite-maintenance-lock", "gateway-lock", "gateway-state-owner-record",
  "gateway-state-owner", "gateway-owner-lease", "sqlite-snapshot-source", "sqlite-snapshot-staging",
  "sqlite-readonly-worker-session",
  "sqlite-readonly-location-cleanup", "sqlite-snapshot-capacity-error", "sqlite-lifecycle-errors", "openclaw-state-read-worker",
  "openclaw-state-worker-context", "openclaw-state-db-readonly", "state-lease-process-owner",
  "openclaw-state-db-schema-version", "openclaw-state-db-fast-path", "node-sqlite",
  "doctor-migration-backup", "sqlite-snapshot-file", "sqlite-snapshot",
  "sqlite-integrity-worker", "sqlite-integrity", "directory-durability"];
const fsSafeSiteScopes = ["file-lock-sync", "file-lock-sync-root-acquire", "file-lock-sync-root-held",
  "file-lock-sync-acquisition", "file-lock-sync-stale-admission", "file-lock-sync-admission",
  "sidecar-lock-reclaim", "suppressed-error", "publish-file-failure", "publish-file",
  "publish-copy-stage", "publish-rename-fallback"];
function safeDiagnosticProperty(value, key, status) {
  try { return value[key]; } catch { status.unavailable = true; return undefined; }
}
function lockFailureGraph(error) {
  const status = { unavailable: false, truncated: false, cycle: false }, nodes = [], values = [], seen = new Set();
  const pending = [{ value: error, parent: null, edge: "root" }];
  const distRoot = path.resolve(DIST_DIR) + path.sep;
  const packageRoot = path.resolve(DIST_DIR, "../node_modules/@openclaw/fs-safe/dist") + path.sep;
  const roots = [[pathToFileURL(distRoot).href, false], [distRoot, false],
    [pathToFileURL(packageRoot).href, true], [packageRoot, true]];
  for (let index = 0; index < pending.length && nodes.length < 8; index++) {
    const { value, parent, edge } = pending[index];
    if (!isRecord(value)) { status.unavailable = true; continue; }
    if (seen.has(value)) { status.cycle = true; continue; }
    seen.add(value);
    const get = (key) => safeDiagnosticProperty(value, key, status);
    const name = get("name"), code = get("code"), errcode = get("errcode");
    const node = { id: nodes.length, parent, edge, kind: lockErrorKinds.has(name) ? name : "unknown" };
    if (node.kind === "unknown") status.unavailable = true;
    if (lockFailureCodes.has(code)) node.code = code;
    else if (code !== undefined) status.unavailable = true;
    if (Number.isSafeInteger(errcode) && errcode >= 0 && errcode <= 2147483647) node.sqliteErrcode = errcode;
    else if (errcode !== undefined) status.unavailable = true;
    const stack = get("stack");
    if (typeof stack === "string") {
      // Emit only an allowlisted site in this SDK or its exact fs-safe package.
      if (stack.length > 16384) status.truncated = true;
      for (const frame of stack.slice(0, 16384).split("\n").slice(1, 33)) {
        const match = frame.match(/(?:\(|\s)((?:file:\/\/|\/)[^()\n]+):([0-9]{1,7}):([0-9]{1,7})\)?$/);
        if (!match) continue;
        const root = roots.find(([candidate]) => match[1].startsWith(candidate));
        if (!root) continue;
        const relative = match[1].slice(root[0].length);
        const scope = root[1] ?
          fsSafeSiteScopes.find((candidate) => relative === candidate + ".js") :
          lockSiteScopes.find((candidate) => new RegExp("^" + candidate + "-[A-Za-z0-9_-]+\\.(?:mjs|js)$").test(relative));
        const line = Number(match[2]), column = Number(match[3]);
        if (scope && line > 0 && column > 0) {
          node.site = { scope: root[1] ? "fs-safe-" + scope : scope, line, column }; break;
        }
      }
    }
    // The read-only worker transports its snapshot failure as a plain Error.
    // Classify only the SDK envelope; never copy worker text or its stderr tail.
    if (node.site?.scope === "sqlite-readonly-worker-session") {
      const message = get("message");
      const prefix = "SQLite read-only worker failed while creating its private snapshot: ";
      if (typeof message === "string" && message.startsWith(prefix)) {
        node.snapshot = message === prefix + "staging directory pathname changed" ?
          "staging-path-mismatch" : "create-failed";
      }
    }
    nodes.push(node);
    values.push(value);
    const enqueue = (nested, relation) => {
      if (nested === undefined) return;
      if (!isRecord(nested)) { status.unavailable = true; return; }
      if (seen.has(nested)) { status.cycle = true; return; }
      if (pending.length >= 8) { status.truncated = true; return; }
      pending.push({ value: nested, parent: node.id, edge: relation });
    };
    enqueue(get("cause"), "cause");
    enqueue(get("error"), "error");
    enqueue(get("suppressed"), "suppressed");
    const errors = get("errors");
    if (Array.isArray(errors)) {
      const length = safeDiagnosticProperty(errors, "length", status);
      if (length > 8) status.truncated = true;
      for (let nested = 0; nested < Math.min(length, 8); nested++) {
        enqueue(safeDiagnosticProperty(errors, nested, status), "aggregate");
      }
    } else if (errors !== undefined) status.unavailable = true;
  }
  return { status, nodes, values };
}
function reportLockCause(graph) {
  const diagnostic = { v: 1, pid: process.pid, phase, coverage: "complete", nodes: graph.nodes,
    ...Object.fromEntries(Object.entries(graph.status).filter(([, value]) => value)) };
  const prefix = "[andClaw] OAuth lock cause diagnostics: ";
  const updateCoverage = () => {
    diagnostic.coverage = !diagnostic.nodes.length ? "unavailable" :
      diagnostic.unavailable || diagnostic.truncated || diagnostic.cycle ? "partial" : "complete";
  };
  updateCoverage();
  while (Buffer.byteLength(prefix + JSON.stringify(diagnostic) + "\n", "utf8") > 1700 && diagnostic.nodes.length) {
    diagnostic.nodes.pop();
    diagnostic.truncated = true;
    updateCoverage();
  }
  report(prefix + JSON.stringify(diagnostic) + "\n");
}
function reportLockTargets(graph, env, databasePath, gatewayPaths, stateOwnerPaths, snapshotLifetime, userPaths, preparedLocation) {
  const files = [], seen = new Set(), candidates = [], scopes = new Set();
  let partial = false, truncated = false, scanned = 0;
  const add = (root, target, role, privateFrom) => {
    if (typeof target !== "string" || !path.isAbsolute(target) || seen.has(target)) return;
    seen.add(target);
    if (candidates.length >= 24) { truncated = true; return; }
    candidates.push({ root, target, role, privateFrom });
  };
  // Candidate layouts only, checked against the official staging allocator in dependency contracts.
  // Never invoke its secure-temp resolver: resolving an unavailable root can create/repair it.
  try {
    const platformCache = process.platform === "darwin" ? "Library/Caches" :
      process.platform === "win32" ? "AppData/Local" : ".cache";
    const appData = process.platform === "win32" ? env.LOCALAPPDATA?.trim() : undefined;
    const cache = [env.XDG_CACHE_HOME?.trim(), appData].find((root) => root && path.isAbsolute(root)) ??
      path.join(userPaths.resolveRequiredOsHomeDir(env), platformCache);
    const update = env.OPENCLAW_UPDATE_IN_PROGRESS === "1" ? env.TMPDIR?.trim() : undefined;
    const bases = [update && path.isAbsolute(update) ? update : cache, cache, os.tmpdir()];
    const uid = typeof process.getuid === "function" ? process.getuid() : undefined;
    for (const base of bases) {
      scopes.add(path.join(base, "openclaw"));
      scopes.add(path.join(base, uid === undefined ? "openclaw" : "openclaw-" + uid));
    }
    scopes.add(path.resolve(os.tmpdir()));
  } catch { partial = true; }
  const recognizedSnapshot = (target) => {
    if (typeof target !== "string" || !path.isAbsolute(target)) return;
    const root = [...scopes].find((scope) => inside(scope, target));
    if (!root) return;
    const relative = path.relative(root, target).split(path.sep);
    if (relative.length > 8) { partial = true; return; }
    const index = relative.findIndex((name) => snapshotLifetime.isSqliteSnapshotStagingName(name));
    if (index < 0) return;
    const directory = path.join(root, ...relative.slice(0, index + 1));
    add(root, directory, "sqlite-snapshot-dir", directory);
    add(root, target, target === directory ? "sqlite-snapshot-dir" : "sqlite-snapshot-file", directory);
  };
  let locks = [];
  try {
    const paths = gatewayPaths.resolveGatewayLockPaths(env);
    const owner = stateOwnerPaths.resolveGatewayStateOwnerPath(databasePath);
    scopes.add(path.dirname(paths.stateLockPath));
    scopes.add(path.dirname(paths.configLockPath));
    locks = [["state-owner-lock", owner], ["state-projection-lock", paths.stateLockPath], ["config-lock", paths.configLockPath]]
      .flatMap(([role, target]) => [[role, target], [role + "-reclaim", target + ".reclaim"]]);
  } catch { partial = true; }
  // Recognized error-associated candidates precede the bounded directory census.
  for (const value of graph.values) {
    const status = { unavailable: false };
    for (const key of ["path", "dest", "lockPath"]) {
      const target = safeDiagnosticProperty(value, key, status);
      const known = locks.find(([, candidate]) => candidate === target);
      if (known) add(path.parse(target).root, target, known[0]);
      recognizedSnapshot(target);
    }
    if (status.unavailable) partial = true;
  }
  for (const [role, target] of locks) add(path.parse(target).root, target, role);
  recognizedSnapshot(preparedLocation);
  const scan = (directory, root = directory, privateFrom, depth = 0) => {
    const observed = observeSharedAdmissionPath(root, directory, "sqlite-snapshot-dir", true, privateFrom);
    if (observed.kind === "missing") return;
    if (observed.kind !== "directory") { partial = true; return; }
    let handle;
    try {
      handle = fs.opendirSync(directory, { bufferSize: 1 });
      while (scanned < 64) {
        const entry = handle.readSync();
        if (!entry) return;
        scanned++;
        const target = path.join(directory, entry.name);
        if (!privateFrom && snapshotLifetime.isSqliteSnapshotStagingName(entry.name)) {
          add(root, target, "sqlite-snapshot-dir", target);
          scan(target, root, target, 1);
        } else if (privateFrom) {
          add(root, target, entry.isDirectory() ? "sqlite-snapshot-dir" : "sqlite-snapshot-file", privateFrom);
          if (entry.isDirectory()) {
            if (depth < 3) scan(target, root, privateFrom, depth + 1);
            else truncated = true;
          }
        }
      }
      truncated = true;
    } catch { partial = true; }
    finally { try { handle?.closeSync(); } catch { partial = true; } }
  };
  for (const scope of scopes) scan(scope);
  for (const { root, target, role, privateFrom } of candidates) {
    const fact = observeSharedAdmissionPath(root, target, role, true, privateFrom);
    if (["unavailable", "outside-state", "symlink-parent", "symlink", "nonregular"].includes(fact.kind)) partial = true;
    files.push(fact);
  }
  const coverage = !files.length ? "unavailable" : partial || truncated ? "partial" : "complete";
  // Bounded candidate roots are not an authoritative selected staging root or an absence proof.
  const parts = Math.max(1, Math.ceil(files.length / 6));
  for (let part = 1; part <= parts; part++) {
    const row = { v: 1, pid: process.pid, phase, evidence: "post-failure-current-paths", coverage, snapshotCoverage: "partial",
      ...(truncated ? { truncated: true } : {}), part, parts, files: files.slice((part - 1) * 6, part * 6) };
    report("[andClaw] OAuth lock target diagnostics: " + JSON.stringify(row) + "\n");
  }
}
function reportLockFailure(error, env, databasePath, gatewayPaths, stateOwnerPaths, snapshotLifetime, userPaths, preparedLocation) {
  // Diagnostics cannot replace the original exception, even with hostile getters or unavailable paths.
  try {
    const graph = lockFailureGraph(error);
    try { reportLockCause(graph); } catch {}
    try { reportLockTargets(graph, env, databasePath, gatewayPaths, stateOwnerPaths, snapshotLifetime, userPaths, preparedLocation); }
    catch {
      report("[andClaw] OAuth lock target diagnostics: " + JSON.stringify({ v: 1, pid: process.pid, phase,
        evidence: "post-failure-current-paths", coverage: "unavailable", snapshotCoverage: "unavailable",
        part: 1, parts: 1, files: [] }) + "\n");
    }
  } catch {
    try { report("[andClaw] OAuth lock cause diagnostics: " + JSON.stringify({
      v: 1, pid: process.pid, phase, coverage: "unavailable", nodes: [], unavailable: true }) + "\n"); } catch {}
  }
}

function fail() { throw new Error("legacy OAuth recovery unavailable"); }
function sameIdentity(left, right) {
  return left.dev === right.dev && left.ino === right.ino;
}
function inspectPath(filePath) {
  try {
    const entry = fs.lstatSync(filePath, { bigint: true });
    const target = entry.isSymbolicLink() ? fs.statSync(filePath, { bigint: true }) : entry;
    if (!target.isFile()) fail();
    return { canonical: fs.realpathSync(filePath), stat: target };
  } catch (error) {
    if (error?.code !== "ENOENT") throw error;
    // A dangling link or unavailable ancestor is not an absent source.
    let current = filePath;
    while (true) {
      try {
        const entry = fs.lstatSync(current);
        if (current === filePath || !fs.statSync(current).isDirectory()) fail();
        if (entry.isSymbolicLink()) fs.realpathSync(current);
        return null;
      } catch (missing) {
        if (missing?.code !== "ENOENT") throw missing;
      }
      const parent = path.dirname(current);
      if (parent === current) fail();
      current = parent;
    }
  }
}
function snapshotFile(filePath, allowSymlink = true) {
  const before = inspectPath(filePath);
  if (!before) return null;
  if (!allowSymlink && fs.lstatSync(filePath).isSymbolicLink()) fail();
  const fd = fs.openSync(filePath, fs.constants.O_RDONLY | (allowSymlink ? 0 : fs.constants.O_NOFOLLOW));
  try {
    const opened = fs.fstatSync(fd, { bigint: true });
    if (!opened.isFile() || !sameIdentity(before.stat, opened)) fail();
    const bytes = fs.readFileSync(fd);
    const after = inspectPath(filePath);
    const finished = fs.fstatSync(fd, { bigint: true });
    if (!after || before.canonical !== after.canonical || !sameIdentity(opened, after.stat) ||
        !sameIdentity(opened, finished) || opened.size !== finished.size || opened.mtimeNs !== finished.mtimeNs ||
        opened.ctimeNs !== finished.ctimeNs || BigInt(bytes.length) !== finished.size) fail();
    return { path: filePath, canonical: before.canonical, stat: finished, bytes, sha256: digest(bytes) };
  } finally { fs.closeSync(fd); }
}
function assertSnapshot(snapshot) {
  const current = snapshotFile(snapshot.path, false);
  if (!current || current.canonical !== snapshot.canonical || !sameIdentity(current.stat, snapshot.stat) ||
      current.sha256 !== snapshot.sha256) fail();
}
function syncDirectory(directory) {
  const fd = fs.openSync(directory, fs.constants.O_RDONLY | fs.constants.O_DIRECTORY);
  try { fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
}
function writeExclusive(filePath, bytes) {
  const fd = fs.openSync(filePath, fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_NOFOLLOW, 0o600);
  try {
    fs.fchmodSync(fd, 0o600);
    let offset = 0;
    while (offset < bytes.length) {
      const written = fs.writeSync(fd, bytes, offset, bytes.length - offset);
      if (written <= 0) fail();
      offset += written;
    }
    fs.fsyncSync(fd);
  } finally { fs.closeSync(fd); }
  syncDirectory(path.dirname(filePath));
}

// Preservation includes every historical sidecar, not only those Doctor still considers referenced.
function listSidecarPaths(directory) {
  let entries;
  try {
    entries = fs.readdirSync(directory);
  } catch (error) {
    if (error?.code !== "ENOENT") throw error;
    let ancestor = directory;
    while (true) {
      try { fs.lstatSync(ancestor); break; } catch (missing) {
        if (missing?.code !== "ENOENT") throw missing;
        const parent = path.dirname(ancestor);
        if (parent === ancestor) throw error;
        ancestor = parent;
      }
    }
    if (ancestor === directory || !fs.statSync(ancestor).isDirectory()) throw error;
    return [];
  }
  return entries.filter((name) => FILE_PATTERN.test(name))
    .map((name) => path.join(directory, name)).sort();
}
function listArchivedSidecarPaths(directory) {
  let entry;
  try { entry = fs.lstatSync(directory); } catch (error) {
    if (error?.code === "ENOENT" && !inspectPath(path.join(directory, ".andclaw-census"))) return [];
    throw error;
  }
  if (!entry.isDirectory() || entry.isSymbolicLink() || (entry.mode & 0o7777) !== 0o700 ||
      entry.uid !== process.getuid()) fail();
  return fs.readdirSync(directory).filter((name) => ARCHIVE_PATTERN.test(name))
    .map((name) => path.join(directory, name)).sort();
}

$OPENCLAW_INSTALLED_MODULE_LISTING

// Follow source-level named/alias exports, accepting identical reexports but never two implementations.
async function loadExports(prefix, names, accepts = (value) => typeof value === "function") {
  const found = new Map();
  const prefixes = Array.isArray(prefix) ? prefix : [prefix];
  const files = installedModules(DIST_DIR).filter((name) => prefixes.some((candidate) => name.startsWith(candidate))).sort();
  for (const name of files) {
    const modulePath = path.join(DIST_DIR, name);
    const source = fs.readFileSync(modulePath, "utf8");
    const aliases = new Map();
    for (const match of source.matchAll(/export\s*\{([^}]+)\}/g)) {
      for (const entry of match[1].split(",")) {
        const parts = entry.trim().split(/\s+as\s+/);
        if (names.includes(parts[0])) aliases.set(parts[0], parts[1] || parts[0]);
      }
    }
    for (const target of names) {
      if (new RegExp("export\\s+(?:async\\s+)?function\\s+" + target + "\\b").test(source)) aliases.set(target, target);
    }
    if (aliases.size === 0) continue;
    const loaded = await import(pathToFileURL(modulePath).href);
    for (const [target, alias] of aliases) {
      const candidate = loaded[alias];
      if (!accepts(candidate) || found.has(target) && found.get(target) !== candidate) fail();
      found.set(target, candidate);
    }
  }
  if (names.some((name) => !found.has(name))) fail();
  return Object.fromEntries(found);
}

function loadSnapshotLifetimeExports() {
  return loadExports(["sqlite-snapshot-capacity-error-", "sqlite-readonly-location-cleanup-", "sqlite-snapshot-retirement-"],
    ["withPreparedSqliteSnapshot", "isSqliteSnapshotStagingName"]);
}

function normalizeMaterial(raw) {
  if (!isRecord(raw)) return null;
  const material = {};
  for (const field of ["access", "refresh", "idToken"]) {
    const value = nonBlank(raw[field]);
    if (value) material[field] = value;
  }
  return Object.keys(material).length ? material : null;
}
function usable(profile) {
  return isRecord(profile) && profile.type === "oauth" && Boolean(nonBlank(profile.provider)) &&
    Boolean(nonBlank(profile.access)) && Boolean(nonBlank(profile.refresh)) &&
    typeof profile.expires === "number" && Number.isFinite(profile.expires) && profile.expires > 0;
}
function knownRef(ref) {
  return isRecord(ref) && ref.source === "openclaw-credentials" && ref.provider === "openai-codex" &&
    typeof ref.id === "string" && ID_PATTERN.test(ref.id);
}
function inside(root, candidate) {
  const relative = path.relative(root, path.resolve(candidate));
  return relative === "" || relative !== ".." && !relative.startsWith(".." + path.sep) && !path.isAbsolute(relative);
}
function readSeeds(env, stateDir, cfg) {
  const seeds = [];
  const add = (value) => { const seed = nonBlank(value); if (seed && !seeds.includes(seed)) seeds.push(seed); };
  add(env.OPENCLAW_AUTH_PROFILE_SECRET_KEY);
  add(cfg.env?.vars?.OPENCLAW_AUTH_PROFILE_SECRET_KEY);
  add(cfg.env?.OPENCLAW_AUTH_PROFILE_SECRET_KEY);
  const home = nonBlank(env.HOME) || os.homedir();
  const root = nonBlank(env.XDG_CONFIG_HOME);
  const candidates = [root ? path.join(root, "openclaw", "auth-profile-secret-key") : null,
    path.join(home, ".config", "openclaw", "auth-profile-secret-key"),
    path.join(home, ".openclaw-auth-profile-secrets", "auth-profile-secret-key")].filter(Boolean);
  const stateCanonical = fs.existsSync(stateDir) ? fs.realpathSync(stateDir) : path.resolve(stateDir);
  for (const candidate of new Set(candidates)) {
    if (inside(stateDir, candidate)) continue;
    try {
      const canonical = fs.realpathSync(candidate);
      if (inside(stateCanonical, canonical) || !fs.statSync(canonical).isFile()) continue;
      add(fs.readFileSync(canonical, "utf8"));
    } catch { /* An unavailable historical key is an unrecovered credential, not lost data. */ }
  }
  return seeds;
}
function decodeSidecar(sidecar, seeds) {
  let raw;
  try { raw = JSON.parse(sidecar.bytes.toString("utf8")); } catch { return null; }
  if (!isRecord(raw) || raw.version !== 1 || !nonBlank(raw.profileId) || raw.provider !== "openai-codex") return null;
  let material, authenticated = false, accountClaims = [];
  const encrypted = raw.encrypted;
  // As in 9.7, a recognized encrypted envelope takes precedence over plaintext fields.
  if (isRecord(encrypted) && encrypted.algorithm === "aes-256-gcm" &&
      [encrypted.iv, encrypted.tag, encrypted.ciphertext].every((value) => typeof value === "string")) {
    for (const seed of seeds) {
      try {
        const key = crypto.createHash("sha256").update("openclaw:auth-profile-oauth:" + seed).digest();
        const decipher = crypto.createDecipheriv("aes-256-gcm", key, Buffer.from(encrypted.iv, "base64url"));
        decipher.setAAD(Buffer.from(sidecar.id + "\0" + raw.profileId + "\0" + raw.provider, "utf8"));
        decipher.setAuthTag(Buffer.from(encrypted.tag, "base64url"));
        const plaintext = Buffer.concat([decipher.update(Buffer.from(encrypted.ciphertext, "base64url")), decipher.final()]);
        const decoded = JSON.parse(plaintext.toString("utf8"));
        material = normalizeMaterial(decoded);
        if (material) {
          authenticated = true;
          const claims = [nonBlank(decoded.accountId)];
          for (const token of [material.idToken, material.access]) {
            try {
              const parts = token?.split(".");
              if (parts?.length !== 3) continue;
              const payload = JSON.parse(Buffer.from(parts[1], "base64url").toString("utf8"));
              claims.push(nonBlank(payload?.["https://api.openai.com/auth"]?.chatgpt_account_id));
            } catch { /* An opaque token supplies no account claim. Never invent one. */ }
          }
          accountClaims = [...new Set(claims.filter(Boolean))];
          break;
        }
      } catch { /* AES authentication must succeed; never substitute or guess token material. */ }
    }
  } else material = normalizeMaterial(raw);
  return material ? { profileId: raw.profileId, provider: raw.provider, material, authenticated, accountClaims } : null;
}
function walkReferences(raw, visit) {
  if (!raw || typeof raw !== "object") return;
  if (isRecord(raw) && Object.hasOwn(raw, "oauthRef")) visit(raw);
  for (const value of Object.values(raw)) walkReferences(value, visit);
}
function profileEntries(source) {
  if (source.kind === "store" || source.kind === "auth-profiles" || isRecord(source.raw?.profiles)) {
    return isRecord(source.raw?.profiles) ? Object.entries(source.raw.profiles) : [];
  }
  if (source.kind === "legacy-auth" || source.kind === "legacy-oauth") {
    return Object.entries(source.raw).map(([provider, profile]) => [provider.trim() + ":default", profile, provider]);
  }
  return [];
}
// Match AuthProfileStore's named-profile sanitizer and allocator. A historical collision
// cannot establish its old insertion order from the current store, so it is not a witness.
function canonicalNamedProfileBinding(profiles, originalId, currentId) {
  if (!isRecord(profiles) || !originalId.startsWith("openai-codex:")) return false;
  const suffix = originalId.substring("openai-codex:".length);
  if (["default", "codex", "api-key"].includes(suffix)) return false;
  const sanitized = suffix.toLowerCase().split("")
    .map(character => /[\p{L}\p{Nd}_-]/u.test(character) ? character : "-").join("").replace(/^-+|-+$/g, "") || "account";
  const preferred = "openai:" + sanitized;
  const occupied = { ...profiles };
  delete occupied[currentId];
  let allocated = preferred;
  for (let suffix = 2; Object.hasOwn(occupied, allocated); suffix++) allocated = preferred + "-" + suffix;
  return allocated === preferred && currentId === allocated;
}
function matchesCanonicalBinding(source, profileId, effective, ref, decoded, sidecars) {
  if (!decoded.authenticated || effective.provider !== "openai" || decoded.provider !== ref.provider ||
      !canonicalNamedProfileBinding(source.raw?.profiles, decoded.profileId, profileId)) return false;
  const account = nonBlank(effective.accountId);
  if (decoded.accountClaims.length > 1 || account && decoded.accountClaims.some(claim => claim !== account)) return false;
  // The authenticated ref must identify exactly one current profile, never an alias roster.
  const matches = profileEntries(source).filter(([, profile]) =>
    isRecord(profile?.oauthRef) && profile.oauthRef.source === ref.source &&
      profile.oauthRef.provider === ref.provider && profile.oauthRef.id === ref.id);
  if (matches.length !== 1) return false;
  // Distinct retained originals which canonicalize to the same name are ambiguous.
  for (const candidate of sidecars.values()) {
    if (candidate.id !== ref.id && candidate.decoded?.authenticated &&
        canonicalNamedProfileBinding(source.raw?.profiles, candidate.decoded.profileId, profileId)) return false;
  }
  return true;
}

function planSource(source, sidecars, parseLegacyCredentialEntry) {
  const updated = clone(source.raw);
  const target = { ...source, raw: updated };
  const handled = new Set();
  let hydrated = 0;
  let unresolved = 0;
  for (const [profileId, profile, fallbackProvider] of profileEntries(target)) {
    if (!isRecord(profile) || !Object.hasOwn(profile, "oauthRef")) continue;
    handled.add(profile);
    const ref = profile.oauthRef;
    const sidecar = knownRef(ref) ? sidecars.get(ref.id) : undefined;
    if (sidecar) sidecar.referenced = true;
    const effective = fallbackProvider === undefined ? profile : parseLegacyCredentialEntry(profile, fallbackProvider);
    if (!knownRef(ref) || effective?.type !== "oauth") { unresolved++; continue; }
    // A usable inline credential is authoritative even when its historical file is undecodable.
    if (usable(effective)) { delete profile.oauthRef; continue; }
    const decoded = sidecar?.decoded;
    if (!decoded || decoded.provider !== ref.provider ||
        !(decoded.profileId === profileId && effective.provider === ref.provider ||
          matchesCanonicalBinding(source, profileId, effective, ref, decoded, sidecars))) { unresolved++; continue; }
    const hydratedProfile = { ...effective, ...decoded.material };
    if (!usable(hydratedProfile)) { unresolved++; continue; }
    Object.assign(profile, decoded.material);
    delete profile.oauthRef;
    hydrated++;
  }
  walkReferences(updated, (profile) => {
    const ref = profile.oauthRef;
    if (isRecord(ref) && typeof ref.id === "string" && sidecars.has(ref.id)) sidecars.get(ref.id).referenced = true;
    if (!handled.has(profile)) unresolved++;
  });
  return { updated, changed: !isDeepStrictEqual(source.raw, updated), hydrated, unresolved };
}

try {
  const dotenv = await loadExports("dotenv-", ["loadDotEnv"]);
  phase = "dotenv-loading";
  dotenv.loadDotEnv({ env: process.env, quiet: true });
  phase = "module-discovery";
  const configApi = await loadExports("io.read-helpers-", ["normalizeConfigIoDeps", "resolveConfigPathForDeps",
    "readConfigFileIfPresent", "parseConfigJson5", "resolveConfigIncludesForRead", "resolveConfigForRead"]);
  const paths = await loadExports("paths-", ["resolveOAuthDir"]);
  const statePaths = await loadExports("state-dir-", ["resolveStateDir"]);
  const inheritance = await loadExports("legacy-inherited-auth-dir-", ["resolveLegacyInheritedAuthAgentDir"]);
  const deletions = await loadExports("agent-deletion-journal.read-", ["readAgentDatabaseDeletionSnapshot"]);
  const retained = await loadExports("agent-deletion-discovery-", ["createRetainedAgentDatabaseMatcherFromSnapshot"]);
  const stateDatabasePaths = await loadExports("openclaw-state-db.paths-", ["resolveOpenClawStateSqlitePath"]);
  const sqliteFilePaths = await loadExports("sqlite-files-", ["resolveSqliteDatabaseFilePaths"]);
  const { resolveSharedMainAuthAgentDir } = await loadExports("shared-main-dir-", ["resolveSharedMainAuthAgentDir"]);
  // 2026.12.10 moved the async ownership reader to sqlite; path resolution stays in path-resolve.
  const shared = await loadExports(["path-resolve-", "sqlite-"],
    ["resolveSharedAuthStorePath", "reloadSharedAuthStoreOwnership"]);
  const roster = await loadExports("agent-roster-", ["listAgentIds", "listAgentEntries", "readAgentRosterProperty"]);
  const agentIds = await loadExports("agent-id-", ["normalizeAgentId"]);
  const agents = await loadExports("agent-scope-config-", ["resolveAgentDir"]);
  const userPaths = await loadExports("home-dir-", ["resolveUserPath", "resolveRequiredOsHomeDir"]);
  const locks = await loadExports("file-lock-", ["withFileLock"]);
  const json = await loadExports("json-file-", ["writeJsonTarget"]);
  const readPool = await loadExports("sqlite-read-pool-", ["closeAuthProfileReadPool"]);
  const databaseFiles = await loadExports("stale-auth-order-store-", ["inspectAuthDatabaseFiles"]);
  const legacyCredentials = await loadExports(["legacy-source-diagnostic-", "runtime-snapshots-"], ["parseLegacyCredentialEntry"]);
  const nodeSqlite = await loadExports("node-sqlite-", ["openNodeSqliteDatabase"]);
  const schemaRead = await loadExports("openclaw-agent-db-schema-read-", ["assertSupportedAgentSchemaVersion"]);
  const schemaContract = await loadExports("openclaw-schema-versions-", ["OPENCLAW_AGENT_SCHEMA_VERSION"],
    (value) => Number.isSafeInteger(value) && value > 0);
  const agentMaintenance = await loadExports("openclaw-agent-db-maintenance-", ["assertOpenClawAgentDatabaseOwner",
    "migrateOpenClawAgentDatabaseForMaintenance"]);
  const maintenanceLease = await loadExports("openclaw-agent-db-maintenance-lease-", ["withAgentDatabaseMaintenanceLease"]);
  const doctorLock = await loadExports("doctor-sqlite-maintenance-lock-",
    ["withDoctorSqliteMaintenanceLock", "DoctorSqliteMaintenanceLockUnavailableError"]);
  const migrationBackup = await loadExports("doctor-migration-backup-", ["backupDoctorMigrationDatabases", "backupDoctorSqliteDatabases"]);
  const { needsOpenClawStateDatabaseSchemaRepair } = await loadExports(
    ["openclaw-state-db-fast-path-", "openclaw-state-db-existing-schema-", "openclaw-state-db-transaction-"],
    ["needsOpenClawStateDatabaseSchemaRepair"]);
  const { assertOpenClawStateDatabaseOwner } = await loadExports(
    "openclaw-state-db-maintenance-", ["assertOpenClawStateDatabaseOwner"]);
  const stateVersion = await loadExports("openclaw-state-db-schema-version-", ["assertSupportedStateSchemaVersion"]);
  const snapshotSource = await loadExports("sqlite-snapshot-source-", ["prepareSqliteReadOnlyLocation"]);
  const snapshotLifetime = await loadSnapshotLifetimeExports();
  const gatewayPaths = await loadExports("gateway-lock-", ["resolveGatewayLockPaths"]);
  const stateOwnerPaths = await loadExports("gateway-state-owner-", ["resolveGatewayStateOwnerPath"]);
  installedModules(DIST_DIR); // Recheck after the last asynchronous import and before touching state.

  phase = "config-inspection";
  const env = { ...process.env };
  const deps = configApi.normalizeConfigIoDeps({ env, observe: false });
  const configPath = configApi.resolveConfigPathForDeps(deps);
  const configSnapshot = snapshotFile(configPath);
  const configRaw = configApi.readConfigFileIfPresent(deps, configPath);
  if (configSnapshot === null && configRaw !== undefined || configSnapshot && configRaw !== configSnapshot.bytes.toString("utf8")) fail();
  const parsed = configRaw === undefined ? { ok: true, parsed: {} } : configApi.parseConfigJson5(configRaw, deps.json5);
  if (!parsed.ok || !isRecord(parsed.parsed)) fail();
  const includePaths = new Set();
  const includes = configApi.resolveConfigIncludesForRead(parsed.parsed, configPath, deps, {}, {}, includePaths);
  const resolved = configApi.resolveConfigForRead(includes, env);
  if (!isRecord(resolved.resolvedConfigRaw)) fail();
  const cfg = resolved.resolvedConfigRaw;
  const configFiles = [configSnapshot, ...[...includePaths].map((file) => snapshotFile(file))].filter(Boolean);
  if (includePaths.size && configFiles.length !== includePaths.size + (configSnapshot ? 1 : 0)) fail();
  Object.assign(process.env, env);
  const stateDir = statePaths.resolveStateDir(env);
  // Even a credential transaction with no SQL in its callback can advance shared state on open.
  // Run outside the sidecar predicate: normal Doctor/plugin startup can open the same old owner.
  const sharedDatabasePath = stateDatabasePaths.resolveOpenClawStateSqlitePath(env);
  if (inspectPath(sharedDatabasePath)) {
    phase = "shared-schema-backup-admission";
    let callbackEntered = false, sharedPreparedLocation;
    const protectedPaths = sqliteFilePaths.resolveSqliteDatabaseFilePaths(sharedDatabasePath);
    try {
    await doctorLock.withDoctorSqliteMaintenanceLock({
      env,
      operation: "original shared schema preservation",
      protectedPaths,
      run: async (authority) => {
        callbackEntered = true;
        authority.assertCurrent();
        phase = "shared-schema-snapshot-preparation";
        // Inspect a verified private image, not a live read-only handle that may touch WAL/SHM.
        const prepared = await snapshotSource.prepareSqliteReadOnlyLocation(sharedDatabasePath, {
          preserveSourceArtifacts: true,
        });
        sharedPreparedLocation = prepared.location;
        const needsRepair = await snapshotLifetime.withPreparedSqliteSnapshot(prepared, async (location) => {
          phase = "shared-schema-inspection";
          const database = nodeSqlite.openNodeSqliteDatabase(location, { readOnly: true });
          try {
            const version = stateVersion.assertSupportedStateSchemaVersion(database, sharedDatabasePath);
            const owner = assertOpenClawStateDatabaseOwner(database, { pathname: sharedDatabasePath });
            if (!Number.isSafeInteger(version) || version <= 0 || owner.schema_version !== version) fail();
          } finally { database.close(); }
          const repairNeeded = await needsOpenClawStateDatabaseSchemaRepair(location);
          if (typeof repairNeeded !== "boolean") fail();
          phase = "shared-schema-inspection-cleanup";
          return repairNeeded;
        });
        authority.assertCurrent();
        if (!needsRepair) return;
        phase = "shared-schema-backup";
        // The real stopped-writer authority remains current through exclusive, fsynced publication.
        // Never use the optional rehearsal exclusion or already-verified snapshot shortcut here.
        const backups = await migrationBackup.backupDoctorSqliteDatabases({
          env,
          pendingDatabasePaths: [sharedDatabasePath],
          databasePaths: [],
          authority,
          requireSnapshots: true,
        });
        phase = "shared-schema-backup-verification";
        authority.assertCurrent();
        if (backups.warnings.length) {
          report("[andClaw] Verified original shared database backup retained; cleanup registration unavailable.\n");
        }
        phase = "shared-schema-backup-release";
      },
    });
    } catch (error) {
      reportLockFailure(error, env, sharedDatabasePath, gatewayPaths, stateOwnerPaths, snapshotLifetime, userPaths, sharedPreparedLocation);
      if (phase === "shared-schema-backup-admission") {
        reportSharedAdmissionFailure(error, callbackEntered, doctorLock, stateDir, sharedDatabasePath, protectedPaths);
      }
      throw error;
    }
  }
  const sidecarDir = path.join(paths.resolveOAuthDir(env, stateDir), "auth-profiles");
  const initialPaths = listSidecarPaths(sidecarDir);
  const retiredDirectory = path.join(sidecarDir, ".andclaw-retired");
  const initialArchives = listArchivedSidecarPaths(retiredDirectory);
  let counts = { archived: 0, hydrated: 0, preserved: 0, unrecovered: 0 };

  function assertConfig() {
    if (!configSnapshot && inspectPath(configPath)) fail();
    for (const snapshot of configFiles) {
      const current = snapshotFile(snapshot.path);
      if (!current || snapshot.canonical !== current.canonical || !sameIdentity(snapshot.stat, current.stat) ||
          snapshot.sha256 !== current.sha256) fail();
    }
  }
  function inspectAgentSchema(filePath, agentId) {
    const database = nodeSqlite.openNodeSqliteDatabase(filePath, { readOnly: true });
    try {
      const metadata = agentMaintenance.assertOpenClawAgentDatabaseOwner(database, { agentId, pathname: filePath });
      const version = schemaRead.assertSupportedAgentSchemaVersion(database, filePath);
      if (metadata.schemaVersion !== version) fail();
      return { agentId: metadata.agentId, version };
    } finally { database.close(); }
  }
  function directoryIdentity(directory) {
    try { return fs.realpathSync(directory); } catch (error) {
      if (error?.code !== "ENOENT") throw error;
      // Check ancestors before treating an unprovisioned configured directory as empty.
      inspectPath(path.join(directory, "openclaw-agent.sqlite"));
      return path.resolve(directory);
    }
  }
  async function census(sqlite) {
    phase = "source-census";
    // Missing optional credential variables are not a reason to block a healthy or recoverable startup.
    // Unresolved variables that select credential owners/directories, however, make the census ambiguous.
    for (const warning of resolved.envWarnings) {
      const configField = warning.configPath || "";
      if (configField.startsWith("agents.") &&
          (configField.endsWith(".agentDir") || configField.endsWith(".id") || configField.endsWith(".authInheritance.agentId"))) fail();
      for (const key of ["HOME", "OPENCLAW_HOME", "OPENCLAW_STATE_DIR", "OPENCLAW_AGENT_DIR", "PI_CODING_AGENT_DIR", "OPENCLAW_OAUTH_DIR"]) {
        if ((configField === "env." + key || configField === "env.vars." + key) &&
            typeof env[key] === "string" && env[key].includes("$" + "{")) fail();
      }
    }
    assertConfig();
    readPool.closeAuthProfileReadPool();
    // 10.10 publishes shared-owner facts from an admitted worker read before sync path consumers.
    const ownership = await shared.reloadSharedAuthStoreOwnership(env);
    assertConfig();
    const configuredOwners = new Map();
    const authoredRoster = roster.readAgentRosterProperty(cfg);
    if (authoredRoster && (authoredRoster.kind === "entries" ? !isRecord(authoredRoster.value) : !Array.isArray(authoredRoster.value))) fail();
    if (authoredRoster) {
      const entries = authoredRoster.kind === "entries" ? Object.values(authoredRoster.value) : authoredRoster.value;
      if (entries.some((entry) => !isRecord(entry))) fail();
      const ids = new Set();
      for (const entry of roster.listAgentEntries(cfg)) {
        if (!nonBlank(entry.id) || entry.agentDir !== undefined && typeof entry.agentDir !== "string") fail();
        const id = agentIds.normalizeAgentId(entry.id);
        if (ids.has(id)) fail();
        ids.add(id);
      }
    }
    const configured = roster.listAgentIds(cfg).map((id) => ({ agentId: id, path: agents.resolveAgentDir(cfg, id, env) }));
    const deletionSnapshot = deletions.readAgentDatabaseDeletionSnapshot(env);
    if (!deletionSnapshot) {
      // No shared database means no persisted deletion journal, not permission to omit credential sources.
      const family = sqliteFilePaths.resolveSqliteDatabaseFilePaths(stateDatabasePaths.resolveOpenClawStateSqlitePath(env));
      if (family.some((file) => inspectPath(file) !== null)) fail();
    } else if (!deletionSnapshot.retainedDeletions ||
        deletionSnapshot.retainedDeletions.status === "unavailable") fail();
    const classify = deletionSnapshot
      ? retained.createRetainedAgentDatabaseMatcherFromSnapshot(env, () => configured, deletionSnapshot, { kind: "agent-directory" })
      : () => undefined;
    const isRetained = (directory) => {
      const classification = classify(directory);
      if (classification === "unavailable") fail();
      return classification !== undefined;
    };
    for (const target of configured) {
      if (isRetained(target.path)) continue;
      const physical = directoryIdentity(target.path);
      if (configuredOwners.has(physical) && configuredOwners.get(physical) !== target.agentId) fail();
      configuredOwners.set(physical, target.agentId);
    }
    const candidateMap = new Map();
    const addCandidate = (agentDir) => {
      const resolvedDir = agentDir ? userPaths.resolveUserPath(agentDir, env) : undefined;
      const directory = resolvedDir || resolveSharedMainAuthAgentDir(env);
      if (isRetained(directory)) return;
      const authPath = path.join(directory, "auth-profiles.json");
      const key = path.resolve(authPath);
      if (!candidateMap.has(key) || agentDir === undefined) candidateMap.set(key, { agentDir: resolvedDir, authPath });
    };
    addCandidate(undefined);
    addCandidate(inheritance.resolveLegacyInheritedAuthAgentDir(cfg, env));
    const ambient = nonBlank(env.OPENCLAW_AGENT_DIR) || nonBlank(env.PI_CODING_AGENT_DIR);
    if (ambient) addCandidate(ambient);
    for (const target of configured) addCandidate(target.path);
    const root = path.join(stateDir, "agents");
    let entries;
    try { entries = fs.readdirSync(root, { withFileTypes: true }); } catch (error) {
      if (error?.code !== "ENOENT") throw error;
      // Distinguish an unprovisioned root from a dangling or inaccessible source directory.
      inspectPath(path.join(root, ".andclaw-census"));
      entries = [];
    }
    for (const entry of entries) {
      if (!entry.isDirectory() && !entry.isSymbolicLink()) continue;
      const directory = path.join(root, entry.name, "agent");
      if (isRetained(directory)) continue;
      try { if (!fs.statSync(directory).isDirectory()) fail(); } catch (error) {
        if (error?.code !== "ENOENT") throw error;
        try { fs.lstatSync(directory); fail(); } catch (missing) {
          if (missing?.code !== "ENOENT") throw missing;
        }
        if (!fs.statSync(path.dirname(directory)).isDirectory()) fail();
        continue;
      }
      addCandidate(directory);
    }
    const candidates = [...candidateMap.values()];
    const targets = new Map();
    const addDatabase = (databasePath, agentDir) => {
      const file = inspectPath(databasePath);
      const key = file?.canonical || path.resolve(databasePath);
      if (!targets.has(key)) targets.set(key, { path: databasePath, agentDir, identity: file });
    };
    addDatabase(shared.resolveSharedAuthStorePath(env), undefined);
    for (const directory of candidates.map((candidate) => candidate.agentDir).filter(Boolean)) {
      if (databaseFiles.inspectAuthDatabaseFiles(directory) === "unreadable") fail();
      addDatabase(sqlite.resolveAuthProfileDatabasePath(directory), directory);
    }
    const sources = [];
    for (const [key, target] of targets) {
      const ownerDir = target.agentDir || (ownership.location === "legacy-main" ? resolveSharedMainAuthAgentDir(env) : undefined);
      phase = "database-owner";
      let schema = null;
      if (ownerDir && target.identity) {
        const expected = configuredOwners.get(directoryIdentity(ownerDir)) || sqlite.resolveAuthProfileDatabaseOwnerId(ownerDir);
        sqlite.assertAuthProfileStoreAgentOwner(ownerDir, expected);
        schema = inspectAgentSchema(target.path, expected);
      }
      phase = "database-inspection";
      const store = target.agentDir ? sqlite.inspectPersistedAuthProfileStoreRaw(target.agentDir) : sqlite.inspectPersistedSharedAuthProfileStoreRaw(env);
      const rotation = target.agentDir ? sqlite.inspectPersistedAuthProfileStateRaw(target.agentDir) : sqlite.inspectPersistedSharedAuthProfileStateRaw(env);
      if (store.status === "unreadable" || rotation.status === "unreadable" ||
          store.status === "readable" && (!isRecord(store.raw) || !isRecord(store.raw.profiles)) ||
          rotation.status === "readable" && !isRecord(rotation.raw)) fail();
      if (!target.identity && (store.status !== "missing" || store.reason !== "database" || rotation.status !== "missing" || rotation.reason !== "database")) fail();
      sources.push({ key: "db:" + key, kind: "store", ...target, schema, store, rotation, raw: store.status === "readable" ? store.raw : null });
    }
    const files = new Map();
    for (const candidate of candidates) {
      for (const legacy of sqlite.resolveLegacyAuthProfileSourceCandidates({ agentDir: candidate.agentDir, env })) {
        phase = "legacy-json-inspection";
        const snapshot = snapshotFile(legacy.path);
        const key = snapshot?.canonical || path.resolve(legacy.path);
        if (files.has(key)) continue;
        const raw = snapshot ? JSON.parse(snapshot.bytes.toString("utf8")) : null;
        if (snapshot && (!isRecord(raw) || legacy.kind === "auth-profiles" && !isRecord(raw.profiles))) fail();
        files.set(key, { key: "json:" + key, kind: legacy.kind, path: legacy.path, snapshot, raw });
      }
    }
    sources.push(...files.values());
    return { ownership, sources, candidates: candidates.map((candidate) => path.resolve(candidate.authPath)).sort() };
  }
  function assertCensus(expected, actual) {
    if (!isDeepStrictEqual(expected.ownership, actual.ownership) || !isDeepStrictEqual(expected.candidates, actual.candidates) ||
        expected.sources.length !== actual.sources.length) fail();
    const byKey = new Map(actual.sources.map((source) => [source.key, source]));
    for (const source of expected.sources) {
      const next = byKey.get(source.key);
      if (!next || !isDeepStrictEqual(source.raw, next.raw)) fail();
      if (source.key.startsWith("db:")) {
        if (!isDeepStrictEqual(source.schema, next.schema) || !isDeepStrictEqual(source.store, next.store) || !isDeepStrictEqual(source.rotation, next.rotation) ||
            Boolean(source.identity) !== Boolean(next.identity) || source.identity &&
            (!sameIdentity(source.identity.stat, next.identity.stat) || source.identity.canonical !== next.identity.canonical)) fail();
      } else if (Boolean(source.snapshot) !== Boolean(next.snapshot) || source.snapshot &&
          (source.snapshot.sha256 !== next.snapshot.sha256 || !sameIdentity(source.snapshot.stat, next.snapshot.stat))) fail();
    }
  }
  async function withSourceLocks(pathsToLock, operation, index = 0) {
    if (index === pathsToLock.length) return operation();
    return locks.withFileLock(pathsToLock[index], lockOptions, () => withSourceLocks(pathsToLock, operation, index + 1));
  }
  function ensureArchiveDirectory() {
    const directory = path.join(sidecarDir, ".andclaw-retired");
    try { fs.mkdirSync(directory, { mode: 0o700 }); syncDirectory(sidecarDir); } catch (error) {
      if (error?.code !== "EEXIST") throw error;
    }
    const entry = fs.lstatSync(directory);
    if (!entry.isDirectory() || entry.isSymbolicLink() || (entry.mode & 0o7777) !== 0o700) fail();
    return directory;
  }
  function verifyArchive(filePath, sidecar) {
    const archived = snapshotFile(filePath, false);
    if (!archived || archived.sha256 !== sidecar.sha256 || !archived.bytes.equals(sidecar.bytes) ||
        (archived.stat.mode & 0o7777n) !== 0o600n) fail();
    const fd = fs.openSync(filePath, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW);
    try {
      if (!sameIdentity(fs.fstatSync(fd, { bigint: true }), archived.stat)) fail();
      fs.fsyncSync(fd);
    } finally { fs.closeSync(fd); }
    return archived;
  }
  function publishArchive(sidecar, directory) {
    if (inspectPath(sidecar.archivePath)) return verifyArchive(sidecar.archivePath, sidecar);
    // Publish an already-synced complete file exclusively; a crash cannot leave a partial final archive.
    const temporary = path.join(directory, ".andclaw-pending-" + crypto.randomUUID());
    try {
      writeExclusive(temporary, sidecar.bytes);
      fs.linkSync(temporary, sidecar.archivePath);
      syncDirectory(directory);
    } catch (error) {
      if (error?.code !== "EEXIST") throw error;
      verifyArchive(sidecar.archivePath, sidecar);
    } finally {
      try { fs.unlinkSync(temporary); syncDirectory(directory); } catch (error) {
        if (error?.code !== "ENOENT") throw error;
      }
    }
    return verifyArchive(sidecar.archivePath, sidecar);
  }

  const settingsId = "openai:codex";
  const mainAuthPath = path.join(resolveSharedMainAuthAgentDir(env), "auth-profiles.json");
  const mainAuthSnapshot = snapshotFile(mainAuthPath);
  let oldSettingsProfile;
  if (mainAuthSnapshot) {
    let mirror;
    try { mirror = JSON.parse(mainAuthSnapshot.bytes.toString("utf8")); } catch (error) {
      if (!(error instanceof SyntaxError)) throw error; // Doctor owns malformed legacy JSON.
    }
    const profile = mirror?.profiles?.[settingsId];
    if (profile?.type === "oauth" && profile.provider === "openai" && isDeepStrictEqual(Object.keys(profile),
        ["type", "provider", "access", "refresh", "expires", "accountId"])) oldSettingsProfile = profile;
  }
  const hasSidecars = initialPaths.length > 0 || initialArchives.length > 0;
  if (hasSidecars || oldSettingsProfile) {
    // Since 2026.12.15 the legacy source reader lives in shared-store-bootstrap,
    // while the credential transaction still comes from sqlite.
    phase = "module-discovery";
    const sqlite = await loadExports(["sqlite-", "shared-store-bootstrap-"], [
      "resolveLegacyAuthProfileSourceCandidates", "resolveAuthProfileDatabasePath",
      "resolveAuthProfileDatabaseOwnerId", "assertAuthProfileStoreAgentOwner", "inspectPersistedAuthProfileStoreRaw",
      "inspectPersistedAuthProfileStateRaw", "inspectPersistedSharedAuthProfileStoreRaw", "inspectPersistedSharedAuthProfileStateRaw",
      "runAuthProfileWriteTransaction", "writePersistedAuthProfileStoreRaw"]);
    installedModules(DIST_DIR);
    phase = "migration-lock";
    const migrate = async () => {
      if (!isDeepStrictEqual(initialPaths, listSidecarPaths(sidecarDir)) ||
          !isDeepStrictEqual(initialArchives, listArchivedSidecarPaths(retiredDirectory))) fail();
      const baseline = await census(sqlite);
      const sidecars = new Map();
      const seeds = hasSidecars ? readSeeds(env, stateDir, cfg) : [];
      for (const filePath of [...initialPaths, ...initialArchives]) {
        const archived = ARCHIVE_PATTERN.exec(path.basename(filePath));
        const isRetired = path.dirname(filePath) === retiredDirectory;
        if (isRetired ? !archived : !FILE_PATTERN.test(path.basename(filePath))) fail();
        const snapshot = snapshotFile(filePath, false);
        if (!snapshot || isRetired && (snapshot.sha256 !== archived[2] ||
            (snapshot.stat.mode & 0o7777n) !== 0o600n || snapshot.stat.uid !== BigInt(process.getuid()))) fail();
        const id = isRetired ? archived[1] : path.basename(filePath, ".json");
        const previous = sidecars.get(id);
        if (previous) {
          if (previous.sha256 !== snapshot.sha256) {
            previous.ambiguous = true;
            previous.decoded = null;
          }
          continue;
        }
        const sidecar = { ...snapshot, id, isRetired, referenced: false };
        sidecar.decoded = decodeSidecar(sidecar, seeds);
        sidecars.set(id, sidecar);
      }
      const planned = hasSidecars ? baseline.sources.filter((source) => source.raw !== null).map((source) => ({
        source, ...planSource(source, sidecars, legacyCredentials.parseLegacyCredentialEntry)
      })) : [];
      // Doctor hashes its typed projection but verifies the raw SQLite entry. Never rewrite its
      // source or receipt: only reorder the matching, app-authored profile in the actual owner.
      const matchingMirror = oldSettingsProfile && baseline.sources.some((source) => source.kind === "auth-profiles" &&
        source.path === mainAuthPath && source.snapshot?.sha256 === mainAuthSnapshot.sha256);
      const settingsOwner = matchingMirror && baseline.sources.find((source) => source.kind === "store" && !source.agentDir);
      const persisted = settingsOwner?.raw?.profiles?.[settingsId];
      if (persisted && JSON.stringify(persisted) === JSON.stringify(oldSettingsProfile)) {
        const projected = legacyCredentials.parseLegacyCredentialEntry(persisted);
        if (isDeepStrictEqual(projected, persisted) && !isDeepStrictEqual(Object.keys(projected), Object.keys(persisted))) {
          let item = planned.find(({ source }) => source === settingsOwner);
          if (!item) {
            item = { source: settingsOwner, updated: clone(settingsOwner.raw), hydrated: 0, unresolved: 0 };
            planned.push(item);
          }
          item.updated.profiles[settingsId] = projected;
          item.changed = true;
          item.reordered = true;
        }
      }
      // Config and rotation state can reference retained material, but are not credential writers.
      for (const raw of [cfg, ...baseline.sources.map((source) => source.rotation?.raw).filter(Boolean)]) {
        walkReferences(raw, (profile) => {
          const ref = profile.oauthRef;
          if (isRecord(ref) && sidecars.has(ref.id)) sidecars.get(ref.id).referenced = true;
          counts.unrecovered++;
        });
      }
      // Completed retirements need not invalidate normal startup maintenance on every launch.
      if (!initialPaths.length && planned.every((item) => !item.changed)) {
        counts.unrecovered += planned.reduce((total, item) => total + item.unresolved, 0);
        return;
      }
      const sourceLocks = [...new Set(baseline.sources.filter((source) => source.snapshot).map((source) => source.snapshot.canonical))].sort();
      phase = "source-locks";
      await withSourceLocks(sourceLocks, async () => {
        assertCensus(baseline, await census(sqlite));
        for (const sidecar of sidecars.values()) assertSnapshot(sidecar);
        // The existing app cache must not skip Doctor after retirement or an interrupted retry.
        phase = "maintenance-cache";
        const maintenanceMarker = nonBlank(env.ANDCLAW_STARTUP_MAINTENANCE_MARKER) ||
          path.join(stateDir, ".andclaw-startup-maintenance");
        try {
          fs.unlinkSync(maintenanceMarker);
          syncDirectory(path.dirname(maintenanceMarker));
        } catch (error) { if (error?.code !== "ENOENT") throw error; }
        phase = "archive-publication";
        const archiveDirectory = sidecars.size ? ensureArchiveDirectory() : null;
        // Archive every original before publishing any credential change. Never overwrite an archive.
        for (const sidecar of sidecars.values()) {
          sidecar.archivePath = sidecar.isRetired ? sidecar.path :
            path.join(archiveDirectory, sidecar.id + "-" + sidecar.sha256 + ".json");
          if (sidecar.isRetired) verifyArchive(sidecar.archivePath, sidecar);
          else publishArchive(sidecar, archiveDirectory);
        }
        if (archiveDirectory) syncDirectory(archiveDirectory);
        const publish = async (assertCurrent) => {
        assertCurrent?.();
        for (const item of planned) {
          const { source, updated, changed } = item;
          counts.hydrated += item.hydrated;
          counts.unrecovered += item.unresolved;
          if (!changed) continue;
          assertCurrent?.();
          assertConfig();
          for (const sidecar of sidecars.values()) assertSnapshot(sidecar);
          if (source.key.startsWith("db:")) {
            phase = "database-write";
            sqlite.runAuthProfileWriteTransaction(source.agentDir, (database, owner) => {
              const current = sqlite.inspectPersistedAuthProfileStoreRaw(source.agentDir, database);
              const rotation = sqlite.inspectPersistedAuthProfileStateRaw(source.agentDir, database);
              if (!isDeepStrictEqual(current, source.store) || !isDeepStrictEqual(rotation, source.rotation) ||
                  !source.identity || fs.realpathSync(owner.databasePath) !== source.identity.canonical ||
                  !sameIdentity(fs.statSync(owner.databasePath, { bigint: true }), source.identity.stat)) fail();
              if (item.reordered && JSON.stringify(current.raw) !== JSON.stringify(source.raw)) fail();
              sqlite.writePersistedAuthProfileStoreRaw(updated, source.agentDir, database);
              const verified = sqlite.inspectPersistedAuthProfileStoreRaw(source.agentDir, database);
              if (verified.status !== "readable" || !isDeepStrictEqual(verified.raw, updated) ||
                  !isDeepStrictEqual(sqlite.inspectPersistedAuthProfileStateRaw(source.agentDir, database), source.rotation)) fail();
              if (item.reordered && JSON.stringify(verified.raw.profiles[settingsId]) !== JSON.stringify(updated.profiles[settingsId])) fail();
            }, { env });
            source.store = { status: "readable", raw: updated };
          } else {
            const current = snapshotFile(source.path);
            if (!current || current.sha256 !== source.snapshot.sha256 || !sameIdentity(current.stat, source.snapshot.stat)) fail();
            phase = "legacy-json-write";
            json.writeJsonTarget(source.path, updated);
            const fd = fs.openSync(source.path, fs.constants.O_RDONLY);
            try { fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
            syncDirectory(path.dirname(source.snapshot.canonical));
            source.snapshot = snapshotFile(source.path);
            if (!source.snapshot || !isDeepStrictEqual(JSON.parse(source.snapshot.bytes.toString("utf8")), updated)) fail();
          }
          source.raw = updated;
        }
        assertCensus(baseline, await census(sqlite));
        assertCurrent?.();
        if (!isDeepStrictEqual(initialPaths, listSidecarPaths(sidecarDir))) fail();
        for (const sidecar of sidecars.values()) {
          assertSnapshot(sidecar);
          verifyArchive(sidecar.archivePath, sidecar);
        }
        phase = "source-retirement";
        const retired = [];
        try {
          for (const sidecar of sidecars.values()) {
            if (sidecar.isRetired) continue;
            assertCurrent?.();
            assertSnapshot(sidecar);
            verifyArchive(sidecar.archivePath, sidecar);
            fs.unlinkSync(sidecar.path);
            retired.push(sidecar);
            syncDirectory(sidecarDir);
            assertCurrent?.();
          }
          if (listSidecarPaths(sidecarDir).length) fail();
        } catch (error) {
          // A cleanup failure must not discard the historical source. Never overwrite a concurrent writer.
          for (const sidecar of retired) {
            try { if (!inspectPath(sidecar.path)) writeExclusive(sidecar.path, sidecar.bytes); } catch { /* The private durable copy remains. */ }
          }
          throw error;
        }
        const newlyRetired = [...sidecars.values()].filter((sidecar) => !sidecar.isRetired);
        counts.archived = newlyRetired.length;
        counts.preserved = newlyRetired.filter((sidecar) => !sidecar.referenced || !sidecar.decoded).length;
        };
        const changedDatabases = planned.filter((item) => item.changed && item.source.key.startsWith("db:"));
        if (changedDatabases.length === 0) {
          await publish();
        } else {
          phase = "schema-maintenance-admission";
          try {
          await doctorLock.withDoctorSqliteMaintenanceLock({
            env,
            operation: "legacy OAuth credential schema preparation",
            run: async (authority) => {
              const olderAgents = changedDatabases.filter((item) =>
                item.source.schema && item.source.schema.version < schemaContract.OPENCLAW_AGENT_SCHEMA_VERSION);
              const prepareSchemas = async (maintenance) => {
                authority.assertCurrent();
                assertCensus(baseline, await census(sqlite));
                for (const { source } of olderAgents) {
                  phase = "agent-schema-maintenance";
                  maintenance.assertOwned();
                  authority.assertCurrent();
                  for (const sidecar of sidecars.values()) assertSnapshot(sidecar);
                  const identity = inspectPath(source.path);
                  if (!identity || !sameIdentity(identity.stat, source.identity.stat) ||
                      identity.canonical !== source.identity.canonical) fail();
                  readPool.closeAuthProfileReadPool();
                  await agentMaintenance.migrateOpenClawAgentDatabaseForMaintenance({
                    agentId: source.schema.agentId,
                    pathname: source.path,
                  }, maintenance);
                  maintenance.assertOwned();
                  authority.assertCurrent();
                  source.schema = inspectAgentSchema(source.path, source.schema.agentId);
                  if (source.schema.version !== schemaContract.OPENCLAW_AGENT_SCHEMA_VERSION) fail();
                  // Legitimate schema maintenance may change session/storage structures, never auth material.
                  assertCensus(baseline, await census(sqlite));
                }
                authority.assertCurrent();
              };
              if (olderAgents.length) {
                // Canonical schema migration can intentionally reinterpret historical observations.
                // Keep the verified original database generation before any targeted schema mutation.
                authority.assertCurrent();
                assertCensus(baseline, await census(sqlite));
                phase = "agent-schema-backup";
                const backups = await migrationBackup.backupDoctorMigrationDatabases({
                  env,
                  pendingDatabasePaths: olderAgents.map(({ source }) => source.path),
                  databasePaths: baseline.sources.filter((source) => source.key.startsWith("db:") && source.identity)
                    .map((source) => source.path),
                });
                authority.assertCurrent();
                assertCensus(baseline, await census(sqlite));
                if (backups.warnings.length) {
                  report("[andClaw] Verified original database backups retained; cleanup registration unavailable.\n");
                }
                readPool.closeAuthProfileReadPool();
                await maintenanceLease.withAgentDatabaseMaintenanceLease({ env }, prepareSchemas);
              }
              // Runtime auth connections must open only after the inner schema authority has ended.
              // The outer stopped-writer lock stays held across revalidation, commit, and retirement.
              authority.assertCurrent();
              assertCensus(baseline, await census(sqlite));
              const commit = () => publish(() => authority.assertCurrent());
              if (changedDatabases.some(({ source }) => source.path === sharedDatabasePath)) {
                // A shared auth writer can cross the client-credential cutover on its first
                // open. Give it the same live, verified backup owner as standalone Doctor.
                const { runWithDoctorMigrationBackup } = await loadExports(
                  ["update-doctor-migration-attribution-", "update-doctor-result-"], ["runWithDoctorMigrationBackup"]);
                const { captureFreshDoctorMigrationTables } = await loadExports(
                  "doctor-migration-backup-", ["captureFreshDoctorMigrationTables"]);
                await runWithDoctorMigrationBackup(captureFreshDoctorMigrationTables, commit);
              } else {
                await commit();
              }
              authority.assertCurrent();
            },
          });
          } catch (error) {
            // Final admission/lease-release failures must retain the old source too, without clobbering new data.
            for (const sidecar of sidecars.values()) {
              if (sidecar.isRetired) continue;
              try { if (!inspectPath(sidecar.path)) writeExclusive(sidecar.path, sidecar.bytes); } catch { /* Durable private data remains. */ }
            }
            throw error;
          }
        }
      });
    };
    if (hasSidecars) {
      await locks.withFileLock(path.join(sidecarDir, ".andclaw-oauth-sidecar-migration"), lockOptions, migrate);
    } else {
      await migrate(); // This repair uses the source file locks and Doctor's stopped-writer lock.
    }
  }
  readPool.closeAuthProfileReadPool();
  report("[andClaw] Legacy OAuth sidecar recovery completed: archived=" + counts.archived +
    " hydrated=" + counts.hydrated + " preserved=" + counts.preserved + " unrecovered=" + counts.unrecovered + ".\n");
  if (counts.unrecovered || counts.preserved) {
    report("[andClaw] Preserved historical OAuth data may remain unavailable; use app Settings to reauthenticate if required.\n");
  }
} catch (error) {
  reportError("[andClaw] Legacy OAuth sidecar recovery failed safely; original or privately archived data retained. phase=" +
    phase + failureDetails(error) + ".\n");
  process.exitCode = 1;
}
""".trimIndent()
