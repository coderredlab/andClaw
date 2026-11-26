package com.coderred.andclaw.proroot

internal const val OPENCLAW_STARTUP_DOCTOR_PROFILE_APPLIED_LINE =
    "[andClaw] Startup Doctor profile applied."

/** Startup-only load transform; the installed vendor files and manual Doctor remain untouched. */
internal fun buildOpenClawStartupDoctorProfileScript(): String = """
    'use strict';
    // NODE_OPTIONS is inherited by unrelated helpers and worker threads too.
    if (!require('node:worker_threads').isMainThread || !process.argv.includes('doctor')) return;
    const { registerHooks } = require('node:module');
    const { readdirSync, realpathSync, readFileSync } = require('node:fs');
    const path = require('node:path');
    const { pathToFileURL, fileURLToPath } = require('node:url');
    const fail = reason => { throw new Error('[andClaw] Startup Doctor profile contract: ' + reason); };
    const configuredDist = process.env.OPENCLAW_DIST_DIR ?? '/usr/local/lib/node_modules/openclaw/dist';
    if (!path.isAbsolute(configuredDist)) fail('dist must be absolute');
    const dist = realpathSync(configuredDist);
    const names = readdirSync(dist);
    const candidates = names.filter(name => /^doctor-health-contributions-[A-Za-z0-9_-]+\.mjs${'$'}/.test(name));
    if (candidates.length !== 1) fail('expected exactly one contribution module');
    const targetPath = path.join(dist, candidates[0]);
    if (realpathSync(targetPath) !== targetPath) fail('contribution module must not be an alias');
    const targetURL = pathToFileURL(targetPath).href;
    // The compact dist joins adjacent declarations with `}` and quotes its lazy import with backticks.
    const opener = /(?:^|(?<=\}))async function runDoctorHealthContributionList\(([A-Za-z_]\w*), ?([A-Za-z_]\w*)\) ?\{/gm;
    const selector = /(?:^|(?<=\}))async function selectPostActivationInspections\([A-Za-z_]\w*\) ?\{/gm;
    const lateImports = ['"', '`'].map(quote => 'await import(' + quote + './' + candidates[0] + quote + ')');
    const activationKey = 'andclaw.startup-doctor-profile.activate';
    const activationSymbol = Symbol.for(activationKey);
    function hasOne(source, text) {
      const first = source.indexOf(text);
      return first !== -1 && source.indexOf(text, first + text.length) === -1;
    }
    let flowURL;
    let flowPath;
    let lateImport;
    for (const name of names) {
      if (!/^doctor-health-[A-Za-z0-9_-]{8}\.mjs${'$'}/.test(name)) continue;
      const candidate = path.join(dist, name);
      const source = readFileSync(candidate, 'utf8');
      if (!source.includes(candidates[0])) continue;
      const matches = lateImports.filter(text => source.includes(text));
      if (flowURL || matches.length !== 1 || !hasOne(source, matches[0]) || realpathSync(candidate) !== candidate) {
        fail('ambiguous Doctor flow');
      }
      flowPath = candidate;
      lateImport = matches[0];
      flowURL = pathToFileURL(candidate).href;
    }
    const injection = parameter => `
      const andClawContributions = ${'$'}{parameter};
      if (!Array.isArray(andClawContributions)) throw new Error('[andClaw] Startup Doctor profile contract: invalid contributions');
      const andClawEntries = new Set(andClawContributions);
      const andClawIds = new Set();
      if (andClawEntries.size !== andClawContributions.length) throw new Error('[andClaw] Startup Doctor profile contract: duplicate contributions');
      for (const entry of andClawContributions) {
        if (!entry || typeof entry !== 'object' || typeof entry.id !== 'string' || !entry.id ||
            andClawIds.has(entry.id) || typeof entry.run !== 'function' ||
            (entry.required !== undefined && typeof entry.required !== 'boolean') ||
            !Array.isArray(entry.healthChecks) || !Array.isArray(entry.healthCheckIds) ||
            (entry.updateWork !== undefined && (!entry.updateWork || typeof entry.updateWork !== 'object' ||
              !['startup', 'inspection', 'standalone', 'finalize'].includes(entry.updateWork.kind) ||
              (entry.updateWork.repairs !== undefined && typeof entry.updateWork.repairs !== 'boolean')))) {
          throw new Error('[andClaw] Startup Doctor profile contract: invalid contribution classification');
        }
        andClawIds.add(entry.id);
      }
      const andClawSelections = await selectPostActivationInspections(andClawContributions);
      if (!Array.isArray(andClawSelections)) throw new Error('[andClaw] Startup Doctor profile contract: invalid selector result');
      const andClawOptional = new Set();
      for (const selection of andClawSelections) {
        const entry = selection?.contribution;
        if (!selection || !andClawEntries.has(entry) || andClawOptional.has(entry) || entry.required ||
            entry.updateWork?.kind !== 'inspection' || entry.updateWork.repairs ||
            !Array.isArray(selection.checks) || selection.checks.length === 0 ||
            !selection.checks.every(check => check && typeof check === 'object' &&
              typeof check.id === 'string' && check.id.length > 0 &&
              check.updateReadiness === undefined && check.repair === undefined)) {
          throw new Error('[andClaw] Startup Doctor profile contract: unsafe selector result');
        }
        andClawOptional.add(entry);
      }
      ${'$'}{parameter} = andClawContributions.filter(entry => entry.required ||
        (!andClawOptional.has(entry) && entry.updateWork?.kind !== 'standalone'));
      if (!andClawStartupDoctorProfileApplied) {
        andClawStartupDoctorProfileApplied = true;
        process.stderr.write('$OPENCLAW_STARTUP_DOCTOR_PROFILE_APPLIED_LINE\\n');
      }
    `;
    let loaded = false;
    let activeHook;
    function stopHook() {
      activeHook.deregister();
      activeHook = undefined;
    }
    function moduleSource(result) {
      if (result.format !== 'module' || result.source == null) fail('expected module source');
      return typeof result.source === 'string' ? result.source : Buffer.from(result.source).toString('utf8');
    }
    function loadContribution(url, context, nextLoad) {
      if (url !== targetURL) {
        if (url.startsWith('file:') && fileURLToPath(url) === targetPath) fail('aliased contribution URL');
        return nextLoad(url, context);
      }
      if (loaded) fail('contribution module loaded more than once');
      const result = nextLoad(url, context);
      const source = moduleSource(result);
      const openers = [...source.matchAll(opener)];
      if (openers.length !== 1 || [...source.matchAll(selector)].length !== 1 ||
          source.includes('andClawStartupDoctorProfileApplied')) fail('unsupported contribution source');
      loaded = true;
      stopHook();
      return { ...result, source: 'let andClawStartupDoctorProfileApplied = false;\n' +
        source.replace(openers[0][0], header => header + injection(openers[0][2])) };
    }
    if (globalThis[activationSymbol] !== undefined) fail('duplicate profile activation');
    globalThis[activationSymbol] = () => {
      if (loaded) return;
      if (activeHook) fail('unexpected profile activation order');
      activeHook = registerHooks({ load: loadContribution });
    };
    activeHook = registerHooks({
      load(url, context, nextLoad) {
        if (url !== flowURL) {
          if (flowPath && url.startsWith('file:') && fileURLToPath(url) === flowPath) fail('aliased Doctor flow URL');
          return loadContribution(url, context, nextLoad);
        }
        const result = nextLoad(url, context);
        const source = moduleSource(result);
        if (!hasOne(source, lateImport) || source.includes(activationKey)) fail('unsupported Doctor flow source');
        stopHook();
        // No global loader remains active during config/schema work or after contribution import.
        return { ...result, source: source.replace(lateImport,
          '(globalThis[Symbol.for("' + activationKey + '")](), ' + lateImport + ')') };
      }
    });
""".trimIndent()
