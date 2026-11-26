'use strict';

// OpenClaw #189979 (74d1342d): use Codex's existing auth planner instead of
// treating every explicit Codex runtime as a native login. No account, model,
// authorization, or database writes are performed by this loader itself.
if (!require('node:worker_threads').isMainThread || !process.argv.includes('doctor')) return;
const { createHash } = require('node:crypto');
const { realpathSync } = require('node:fs');
const { registerHooks } = require('node:module');
const path = require('node:path');
const { fileURLToPath, pathToFileURL } = require('node:url');

const dist = realpathSync(process.env.OPENCLAW_DIST_DIR ?? '/usr/local/lib/node_modules/openclaw/dist');
const version = require(path.join(dist, '..', 'package.json')).version;
let moduleName;
let originalHash;
switch (version) {
  case '2026.11.5':
    moduleName = 'inference-binding-migration-D0Qm5o0Z.mjs';
    originalHash = '5b108b2d62b2aac86d1f31fd2df2e5b010f001c905c6746f3ea115c6345b1683';
    break;
  case '2026.11.6':
    moduleName = 'inference-binding-migration-CxEkSs64.mjs';
    originalHash = '145af101936888283e7e2e734f70cac126ed4296dd78d32db723fee2bef521cf';
    break;
  case '2026.11.9':
    moduleName = 'inference-binding-migration-CJjJspv0.mjs';
    originalHash = 'ece80c877fe0f84a5df7c41694e413a45e55d17271af660e2e87414ee89e3742';
    break;
  default:
    throw new Error(`[andClaw] Unsupported OpenClaw ${version} for Doctor account recovery.`);
}
const target = path.join(dist, moduleName);
if (realpathSync(target) !== target) throw new Error('[andClaw] Unexpected Doctor account migration module alias.');
const targetUrl = pathToFileURL(target).href;

const hook = registerHooks({
  load(url, context, nextLoad) {
    if (url !== targetUrl) {
      if (url.startsWith('file:') && fileURLToPath(url) === target) {
        throw new Error('[andClaw] Unexpected Doctor account migration module URL.');
      }
      return nextLoad(url, context);
    }
    hook.deregister();
    const result = nextLoad(url, context);
    const fail = () => { throw new Error(`[andClaw] Unsupported OpenClaw ${version} Doctor account migration module.`); };
    if (result.format !== 'module' || result.source == null) fail();
    const bytes = Buffer.from(result.source);
    if (createHash('sha256').update(bytes).digest('hex') !== originalHash) fail();
    let source = bytes.toString('utf8');
    const replace = (before, after) => {
      const first = source.indexOf(before);
      if (first < 0 || source.indexOf(before, first + before.length) >= 0) fail();
      source = source.replace(before, after);
    };
    replace('y !== "openclaw" && y !== "auto"', 'y !== "openclaw" && y !== "auto" && y !== "codex"');
    replace('const b = await loadAuthProfileStoreWithoutExternalProfilesAsync',
      'const andClawRuntimeAuth = y === "codex" ? { harnessId: y, harnessRuntime: y, harnessAuthBootstrap: "harness" } : {};\n' +
      '\t\t\t\tconst b = await loadAuthProfileStoreWithoutExternalProfilesAsync');
    const planner = 'prepareAgentRuntimeAuth({';
    const withRuntime = source.split(planner);
    if (withRuntime.length !== 4) fail();
    source = withRuntime.join(planner + ' ...andClawRuntimeAuth,');
    replace('if (!T) {\n\t\t\t\t\tconst e = resolveProviderEntryApiKeyProfileReference',
      'if (y === "codex" && O?.kind !== "profile") continue;\n' +
      '\t\t\t\tif (!T) {\n\t\t\t\t\tconst e = resolveProviderEntryApiKeyProfileReference');
    replace('const k = T ? [T] : resolveAuthProfileOrderWithMetadata({\n\t\t\t\t\tcfg: v,\n\t\t\t\t\tstore: b,\n\t\t\t\t\tprovider: _.provider,',
      'const k = T ? [T] : resolveAuthProfileOrderWithMetadata({\n\t\t\t\t\tcfg: v,\n\t\t\t\t\tstore: b,\n\t\t\t\t\tprovider: D.plan.harnessAuthProvider ?? _.provider,');
    replace('authRequirement: M.authRequirement,', 'authRequirement: M.authRequirement,\n\t\t\t\t\t\t...y === "codex" ? { runtime: y } : {},');
    process.stderr.write('[andClaw] Doctor Codex account recovery loaded.\n');
    return { ...result, source };
  },
});
