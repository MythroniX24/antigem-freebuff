#!/usr/bin/env node
/**
 * Entry point the AntiGem Go bridge starts.
 *
 *   node src/index.mjs --port 8765 --token <random> \
 *     --workspace /data/.../projects --workspace /storage/emulated/0/...
 *
 * It binds to 127.0.0.1 only: the bridge is the app's single door, and it is
 * the bridge's job to authenticate the app. The token below is the bridge's
 * half of that.
 */
import fs from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'

import { createServer, HOST_VERSION } from './server.mjs'

const DEFAULT_API_BASE = 'https://freebuff.com'

function parseArgs(argv) {
  /** @type {{port: number, token: string, workspaces: string[], stateDir: string, skillsDir: string, mcpFile: string, apiBase: string, agent: string}} */
  const out = {
    port: 8765,
    token: '',
    workspaces: [],
    stateDir: path.join(os.homedir(), '.antigem_freebuff', 'sessions'),
    // the folder the app writes skills into (each one <name>/SKILL.md)
    skillsDir: path.join(os.homedir(), '.antigem_freebuff', 'skills'),
    // the MCP servers the app lets the user edit, in Claude Code's format
    mcpFile: path.join(os.homedir(), '.antigem_freebuff', 'mcp.json'),
    // the installed Freebuff CLI (its headless.js), which performs the real
    // browser sign-in and the free-mode session itself
    cliDir: path.join(os.homedir(), '.antigem_freebuff', 'cli'),
    cliNode: process.env.FREEBUFF_NODE ?? '',
    apiBase: process.env.FREEBUFF_API_BASE ?? DEFAULT_API_BASE,
    agent: process.env.FREEBUFF_AGENT ?? 'codebuff/base@0.0.16',
  }
  for (let i = 2; i < argv.length; i++) {
    const arg = argv[i]
    const next = () => {
      const value = argv[++i]
      if (value === undefined) throw new Error(`${arg} needs a value`)
      return value
    }
    switch (arg) {
      case '--port':
        out.port = Number(next())
        break
      case '--token':
        out.token = next()
        break
      case '--workspace':
        out.workspaces.push(path.resolve(next()))
        break
      case '--state-dir':
        out.stateDir = path.resolve(next())
        break
      case '--skills-dir':
        out.skillsDir = path.resolve(next())
        break
      case '--mcp-file':
        out.mcpFile = path.resolve(next())
        break
      case '--cli-dir':
        out.cliDir = path.resolve(next())
        break
      case '--cli-node':
        out.cliNode = next()
        break
      case '--api-base':
        out.apiBase = next()
        break
      case '--agent':
        out.agent = next()
        break
      case '--version':
        console.log(HOST_VERSION)
        process.exit(0)
        break
      default:
        throw new Error(`Unknown flag: ${arg}`)
    }
  }
  if (!out.token) throw new Error('--token is required')
  if (out.workspaces.length === 0) out.workspaces.push(process.cwd())
  return out
}

let args
try {
  args = parseArgs(process.argv)
} catch (error) {
  console.error(`antigem-freebuff-host: ${error instanceof Error ? error.message : error}`)
  console.error(
    'usage: node src/index.mjs --port <port> --token <token> [--workspace <dir>]... [--state-dir <dir>] [--skills-dir <dir>] [--mcp-file <file>] [--api-base <url>] [--agent <id>]',
  )
  process.exit(2)
}

// The skills folder is the SDK's skills directory: it may be empty, but it has to exist.
await fs.mkdir(args.skillsDir, { recursive: true }).catch(() => {})

const server = createServer({
  token: args.token,
  apiBase: args.apiBase.replace(/\/+$/, ''),
  workspaceRoots: args.workspaces,
  stateDir: args.stateDir,
  skillsDir: args.skillsDir,
  mcpFile: args.mcpFile,
  cliDir: args.cliDir,
  cliNode: args.cliNode,
  defaultAgent: args.agent,
})

server.listen(args.port, '127.0.0.1', () => {
  // The bridge reads this line to learn the bound port (port 0 = any free port).
  console.log(`freebuff-host ready on 127.0.0.1:${server.address().port}`)
})

for (const signal of /** @type {const} */ (['SIGTERM', 'SIGINT'])) {
  process.on(signal, () => {
    server.close(() => process.exit(0))
    setTimeout(() => process.exit(0), 3000).unref()
  })
}
