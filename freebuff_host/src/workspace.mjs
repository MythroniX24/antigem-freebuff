/**
 * Workspace confinement.
 *
 * The Freebuff agent runs with the working directory AntiGem hands it. Before
 * any run starts, that directory is resolved (symlinks included) and must sit
 * inside one of the workspace roots the bridge started the host with. This is
 * the host-side half of AntiGem's permission model: the bridge passes the
 * project roots, and nothing outside them is ever the agent's cwd.
 *
 * Tool-level confinement (a tool that tries to read `../..` by absolute path)
 * is NOT enforced here: the published @codebuff/sdk does not expose a tool
 * permission hook yet. See docs/freebuff-integration/LIMITATIONS.md in the
 * AntiGem repository.
 */
import fs from 'node:fs'
import path from 'node:path'

import { WorkspaceError } from './errors.mjs'

/**
 * @param {string} candidate
 * @param {string[]} roots absolute, existing directories
 * @returns {string} the resolved directory
 */
export function resolveWorkspace(candidate, roots) {
  if (typeof candidate !== 'string' || candidate.trim() === '') {
    throw new WorkspaceError('A project directory is required.')
  }
  const resolvedRoots = roots.map((root) => realpathIfPossible(root))
  let resolved
  try {
    resolved = fs.realpathSync(path.resolve(candidate))
  } catch {
    throw new WorkspaceError('That project directory does not exist.')
  }
  let stat
  try {
    stat = fs.statSync(resolved)
  } catch {
    throw new WorkspaceError('That project directory does not exist.')
  }
  if (!stat.isDirectory()) {
    throw new WorkspaceError('That project directory is not a folder.')
  }
  const allowed = resolvedRoots.some(
    (root) => resolved === root || resolved.startsWith(root + path.sep),
  )
  if (!allowed) {
    throw new WorkspaceError(
      'That folder is outside the project folders AntiGem allowed.',
    )
  }
  return resolved
}

/** @param {string} p */
function realpathIfPossible(p) {
  try {
    return fs.realpathSync(path.resolve(p))
  } catch {
    return path.resolve(p)
  }
}

/**
 * True when `target` stays inside `root` (both already resolved).
 * Exported for tests of the boundary rule.
 * @param {string} root
 * @param {string} target
 */
export function isInside(root, target) {
  return target === root || target.startsWith(root + path.sep)
}
