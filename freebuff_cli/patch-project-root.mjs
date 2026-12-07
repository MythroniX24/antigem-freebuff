#!/usr/bin/env bun
/**
 * Makes Freebuff's project root survive the bundle containing it twice.
 *
 * The headless entry imports `cli/src/project-files.ts` by relative path, and a
 * second copy of the same file is pulled in through the workspace's package
 * path (`@codebuff/cli`). Bun bundles them as two independent modules with two
 * `projectRoot` variables: the entry sets one, while the logger, the SDK client
 * and the trace writer read the other and throw `Project root not set` before a
 * turn ever starts.
 *
 * This patch keeps the module's own variable but also mirrors the root on
 * `globalThis`, so either copy publishes it and either copy can read it. It is
 * applied to the pinned upstream source at build time (freebuff_cli/build.sh)
 * and fails loudly if the upstream text no longer matches, so a new snapshot
 * cannot silently ship the old two-copies bug.
 *
 * Usage: bun patch-project-root.mjs <path/to/cli/src/project-files.ts>
 */
import fs from 'node:fs'

const file = process.argv[2]
if (!file) {
  console.error('usage: patch-project-root.mjs <project-files.ts>')
  process.exit(2)
}

const source = fs.readFileSync(file, 'utf8')
const PATCHED = '// antigem: shared across duplicated module instances'
let patched = source

function replaceOnce(before, after, label) {
  const count = patched.split(before).length - 1
  if (count !== 1) {
    console.error(
      `patch-project-root: expected exactly one match for ${label}, found ${count}. ` +
        'The pinned Freebuff source changed; update freebuff_cli/patch-project-root.mjs.',
    )
    process.exit(1)
  }
  patched = patched.replace(before, after)
}

replaceOnce(
  `export function setProjectRoot(dir: string) {
  projectRoot = dir`,
  `export function setProjectRoot(dir: string) {
  projectRoot = dir
  ;(globalThis as any).__antigemProjectRoot = dir`,
  'setProjectRoot',
)

replaceOnce(
  `export function getProjectRoot() {
  if (!projectRoot) {
    throw new Error('Project root not set')
  }`,
  `export function getProjectRoot() {
  ${PATCHED}
  if (!projectRoot) projectRoot = (globalThis as any).__antigemProjectRoot
  if (!projectRoot) {
    throw new Error('Project root not set')
  }`,
  'getProjectRoot',
)

replaceOnce(
  `export function tryGetProjectRoot() {
  return projectRoot
}`,
  `export function tryGetProjectRoot() {
  ${PATCHED}
  return projectRoot ?? (globalThis as any).__antigemProjectRoot
}`,
  'tryGetProjectRoot',
)

if (patched === source) {
  console.error('patch-project-root: nothing changed')
  process.exit(1)
}

fs.writeFileSync(file, patched)
console.log(`Patched the project root in ${file}`)
