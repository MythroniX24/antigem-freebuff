/**
 * The real runtime: the official `@codebuff/sdk` (Apache-2.0), which is the
 * Freebuff/Codebuff agent engine — multi-agent orchestration, file tools,
 * terminal, codebase search and streaming events.
 *
 * The host does not reimplement any of that. It only:
 *  - constructs a client per call with the key the app handed it,
 *  - forwards every structured event unchanged,
 *  - turns the SDK's run() promise into a continueable session,
 *  - gates terminal commands behind AntiGem's approval handshake.
 */
import { spawn } from 'node:child_process'

import { RequestError } from './errors.mjs'

/**
 * @typedef {object} RunRequest
 * @property {string} apiKey
 * @property {string} cwd
 * @property {string} prompt
 * @property {string} agent
 * @property {string} [model] Freebuff catalog handle; omit for the agent's own model
 * @property {string} [skillsDir] folder of <name>/SKILL.md the agent may load
 * @property {string} [costMode] lite | normal | max (the engine's effort)
 * @property {Record<string, any>|null} [mcpServers] MCP servers from the user's mcp.json
 * @property {object|null} [previousRun]
 * @property {AbortSignal} signal
 * @property {(event: object) => void} emit
 * @property {(title: string, detail: object) => Promise<'allow'|'deny'>} approve
 */

/**
 * Runs one turn on the SDK and returns its RunState.
 * @param {RunRequest} req
 * @returns {Promise<object>}
 */
export async function runWithSdk(req) {
  const sdk = await import('@codebuff/sdk')
  const { CodebuffClient } = sdk
  if (typeof CodebuffClient !== 'function') {
    throw new RequestError('The Freebuff runtime is not available in this install.')
  }

  /** @type {Record<string, any>} */
  const clientOptions = {
    apiKey: req.apiKey,
    cwd: req.cwd,
    maxAgentSteps: 60,
    handleEvent: (event) => req.emit(event),
    // The published SDK has no terminal-command broker yet, so a terminal
    // command is surfaced to AntiGem for approval and only then run by the
    // host's own shell. File tools stay inside `cwd`; see LIMITATIONS.md.
    overrideTools: {
      run_terminal_command: async (input) => {
        const command = typeof input?.command === 'string' ? input.command : ''
        const decision = await req.approve('Run terminal command', {
          command,
          cwd: req.cwd,
          tool: 'run_terminal_command',
        })
        if (decision !== 'allow') {
          return [{ type: 'json', value: { error: 'The user denied this command.' } }]
        }
        return runCommand(command, req.cwd, req.signal)
      },
    },
  }

  const client = new CodebuffClient(clientOptions)

  /** @type {any} */
  const runOptions = {
    agent: agentFor(req),
    prompt: req.prompt,
    signal: req.signal,
  }
  if (req.previousRun) runOptions.previousRun = req.previousRun
  // The host's skills folder is the SDK's own skills directory: every skill in
  // it is listed to the agent and can be loaded by name. Nothing is bundled
  // here, so an empty folder simply means no skills.
  if (req.skillsDir) runOptions.skillsDir = req.skillsDir
  // lite | normal | max: how much the engine spends on a turn (the SDK's
  // own cost mode). Unset keeps the engine's default.
  if (req.costMode) runOptions.costMode = req.costMode

  return await client.run(runOptions)
}

/**
 * The agent a turn runs: the default agent as-is, or a small definition that
 * pins the chosen catalog model and/or the MCP servers the user configured.
 * The SDK resolves models and MCP servers from the agent definition, so this is
 * how a catalog handle and an `mcp.json` reach the wire. The engine (tool loop,
 * subagents, approvals) is unchanged.
 * @param {RunRequest} req
 */
function agentFor(req) {
  const mcpServers =
    req.mcpServers && Object.keys(req.mcpServers).length > 0 ? req.mcpServers : null
  if (!req.model && !mcpServers) return req.agent
  /** @type {Record<string, any>} */
  const definition = { id: 'antigem-freebuff', displayName: 'Freebuff' }
  if (req.model) definition.model = req.model
  if (mcpServers) definition.mcpServers = mcpServers
  return definition
}

/**
 * Runs one shell command for the agent, streaming nothing (the tool result is
 * the whole output). Output is capped like the SDK's own runner.
 * @param {string} command
 * @param {string} cwd
 * @param {AbortSignal} signal
 */
function runCommand(command, cwd, signal) {
  return new Promise((resolve) => {
    if (!command.trim()) {
      resolve([{ type: 'json', value: { error: 'Empty command.' } }])
      return
    }
    const child = spawn('bash', ['-lc', command], {
      cwd,
      stdio: ['ignore', 'pipe', 'pipe'],
      detached: false,
    })
    let stdout = ''
    let stderr = ''
    const cap = 50_000
    child.stdout.on('data', (d) => {
      if (stdout.length < cap) stdout += d.toString()
    })
    child.stderr.on('data', (d) => {
      if (stderr.length < cap) stderr += d.toString()
    })
    const onAbort = () => child.kill('SIGTERM')
    signal.addEventListener('abort', onAbort, { once: true })
    child.on('close', (code) => {
      signal.removeEventListener('abort', onAbort)
      resolve([
        {
          type: 'json',
          value: {
            command,
            exitCode: code,
            stdout,
            stderr,
            truncated: stdout.length >= cap || stderr.length >= cap,
          },
        },
      ])
    })
    child.on('error', (error) => {
      signal.removeEventListener('abort', onAbort)
      resolve([{ type: 'json', value: { error: String(error.message ?? error) } }])
    })
  })
}
