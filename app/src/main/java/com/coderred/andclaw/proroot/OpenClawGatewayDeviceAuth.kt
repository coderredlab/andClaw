package com.coderred.andclaw.proroot

/** Signs the exact outgoing Control UI connect request using a separate canonical SDK identity. */
internal fun buildOpenClawGatewayDeviceAuthScript(): String = """
import fs from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";

const dist = process.env.OPENCLAW_DIST_DIR || "/usr/local/lib/node_modules/openclaw/dist";
function fail() { throw new Error("device authentication unavailable"); }
async function exported(prefix, target) {
  const found = new Set();
  for (const name of fs.readdirSync(dist).filter(name =>
    name.startsWith(prefix) && /\.(mjs|js)$/.test(name)).sort()) {
    const modulePath = path.join(dist, name);
    const source = fs.readFileSync(modulePath, "utf8");
    const aliases = new Set();
    for (const match of source.matchAll(/export\s*\{([^}]+)\}/g)) {
      for (const entry of match[1].split(",")) {
        const parts = entry.trim().split(/\s+as\s+/);
        if (parts[0] === target) aliases.add(parts[1] || target);
      }
    }
    if (new RegExp("export\\s+(?:async\\s+)?function\\s+" + target + "\\b").test(source)) {
      aliases.add(target);
    }
    if (!aliases.size) continue;
    const loaded = await import(pathToFileURL(modulePath).href);
    for (const alias of aliases) {
      if (typeof loaded[alias] !== "function") fail();
      found.add(loaded[alias]);
    }
  }
  if (found.size !== 1) fail();
  return [...found][0];
}
const record = value => value !== null && typeof value === "object" && !Array.isArray(value);
const nonBlank = value => typeof value === "string" && value.trim().length > 0;
let close;
let result;
let failed = false;
try {
  // Resolve cleanup before any API which can acquire the shared state database.
  close = await exported("openclaw-state-db-cache-", "closeOpenClawStateDatabaseAsync");
  const request = JSON.parse(fs.readFileSync(process.argv[2], "utf8"));
  const connect = request?.connect;
  if (!record(request) || !record(connect) || !nonBlank(request.nonce) ||
      Object.hasOwn(connect, "device") || !record(connect.client) ||
      ![connect.client.id, connect.client.mode, connect.client.platform, connect.role].every(nonBlank) ||
      (connect.client.deviceFamily !== undefined && typeof connect.client.deviceFamily !== "string") ||
      !Array.isArray(connect.scopes) || !connect.scopes.every(nonBlank) ||
      (connect.auth !== undefined && !record(connect.auth)) ||
      (connect.auth?.token !== undefined && typeof connect.auth.token !== "string")) fail();
  const loadIdentity = await exported("device-identity-", "loadOrCreateDeviceIdentity");
  const payloadV3 = await exported("device-auth-", "buildDeviceAuthPayloadV3");
  const publicKey = await exported("ed25519-signature-", "publicKeyRawBase64UrlFromEd25519Pem");
  const sign = await exported("ed25519-signature-", "signEd25519Payload");
  const identity = loadIdentity({ identityKey: "andclaw-control-ui", env: process.env });
  const signedAt = Date.now();
  const payload = payloadV3({
    deviceId: identity.deviceId,
    clientId: connect.client.id,
    clientMode: connect.client.mode,
    platform: connect.client.platform,
    deviceFamily: connect.client.deviceFamily,
    role: connect.role,
    scopes: connect.scopes,
    signedAtMs: signedAt,
    token: connect.auth?.token,
    nonce: request.nonce,
  });
  result = { device: {
    id: identity.deviceId,
    publicKey: publicKey(identity.publicKeyPem),
    signature: sign(identity.privateKeyPem, payload),
    signedAt,
    nonce: request.nonce,
  } };
} catch {
  failed = true;
} finally {
  if (close) {
    try { await close(); } catch { failed = true; }
  }
}
if (failed) {
  process.stderr.write("[andClaw] Gateway device authentication failed safely.\n");
  process.exitCode = 1;
} else {
  process.stdout.write(JSON.stringify(result) + "\n");
}
""".trimIndent()
