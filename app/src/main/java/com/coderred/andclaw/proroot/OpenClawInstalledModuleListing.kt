package com.coderred.andclaw.proroot

/** Embedded in short-lived Node helpers, never persisted across SDK installations. */
internal const val OPENCLAW_INSTALLED_MODULE_LISTING = """
let distIdentity, distModules;
function installedModules(directory) {
  const current = fs.statSync(directory, { bigint: true });
  if (distIdentity && (current.dev !== distIdentity.dev || current.ino !== distIdentity.ino ||
      current.mtimeNs !== distIdentity.mtimeNs || current.ctimeNs !== distIdentity.ctimeNs)) fail();
  if (!distModules) {
    distIdentity = current;
    distModules = fs.readdirSync(directory).filter(name => /\.(mjs|js)$/.test(name));
  }
  return distModules;
}
"""
