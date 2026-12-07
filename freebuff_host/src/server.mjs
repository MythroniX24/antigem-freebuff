/**
 * The runtime host's HTTP surface. Plain JSON plus Server-Sent Events, no
 * terminal text anywhere: the Go bridge reverse-proxies these routes to the
 * app, which renders the structured events itself.
 *
 * Routes (all require `x-antigem-token` except /health):
 *   GET  /health
 *   GET  /v1/auth/status          -> {installed,signedIn,user} (the Freebuff CLI)
 *   POST /v1/auth/login           -> {url} browser sign-in for the CLI
 *   GET  /v1/auth/login/status    -> {running,signedIn,user,error}
 *   POST /v1/auth/logout
 *   POST /v1/account/verify       {apiKey} -> {email,id} (optional BYOK key)
 *   POST /v1/models               {apiKey?} -> {source,models,refreshAt}
 *   POST /v1/runs                 {sessionId,prompt,model,cwd,effort} -> SSE
 *   POST /v1/runs/:id/cancel
 *   POST /v1/approvals/:id        {decision:"allow"|"deny"}
 *   GET  /v1/sessions
 *   DELETE /v1/sessions/:id
 *   GET  /v1/debug/env            the host's own environment (debug console)
 *   GET  /v1/debug/log?limit=     recent CLI spawns, stderr, refusals, failures
 *   GET  /v1/debug/doctor?cwd=    the installed CLI's own project-root/session probe
 *
 * A run and the model catalog do not need an API key: when none is supplied
 * the host drives the installed Freebuff CLI, which signs in through the
 * browser and opens the free session itself. A supplied key keeps the
 * previous key-based path (the published SDK) available.
 */
import http from 'node:http'
import { timingSafeEqual } from 'node:crypto'

import { fetchCatalog, verifyAccount } from './catalog.mjs'
import { createCli } from './cli.mjs'
import { AuthError, HostError, RequestError } from './errors.mjs'
import { Approvals } from './approvals.mjs'
import { SessionStore } from './sessions.mjs'
import { resolveWorkspace } from './workspace.mjs'

export const HOST_VERSION = '0.1.0'

/** The effort levels the app may ask for (the SDK's cost modes). */
export const EFFORTS = ['lite', 'normal', 'max']

/**
 * @param {object} options
 * @param {string} options.token required `x-antigem-token`
 * @param {string} options.apiBase Freebuff backend base URL
 * @param {string[]} options.workspaceRoots absolute project roots the agent may run in
 * @param {string} options.stateDir where session RunStates live
 * @param {string} [options.skillsDir] folder of <name>/SKILL.md the agent may load
 * @param {string} [options.mcpFile] the user's mcp.json (same shape as Claude Code's)
 * @param {string} [options.defaultAgent]
 * @param {string} [options.cliDir] the installed Freebuff CLI (headless.js lives here)
 * @param {string} [options.cliNode] node binary for the CLI (default: this process's)
 * @param {(req: any) => Promise<object>} [options.runner] test seam: the key-based SDK runner by default
 * @param {(req: any) => Promise<object>} [options.cliRunner] test seam: the CLI runner
 * @param {number} [options.maxBodyBytes]
 */
export function createServer(options) {
  const {
    token,
    apiBase,
    workspaceRoots,
    stateDir,
    skillsDir = '',
    mcpFile = '',
    defaultAgent = 'codebuff/base@0.0.16',
    cliDir = '',
    cliNode = '',
    maxBodyBytes = 4 * 1024 * 1024,
  } = options
  if (!token) throw new Error('A host token is required')

  /**
   * The activity log the app's debug console reads: every CLI spawn, every
   * stderr line, every session refusal and every failed run with its stack.
   * Bounded, in memory only, and never persisted.
   */
  const debugEntries = []
  function record(tag, message) {
    debugEntries.push({
      at: new Date().toISOString(),
      tag,
      message: String(message ?? '').slice(0, 4000),
    })
    if (debugEntries.length > 600) debugEntries.splice(0, debugEntries.length - 600)
  }

  const cli = createCli({ dir: cliDir, node: cliNode || process.execPath, stateDir, record })
  const sessions = new SessionStore(stateDir)
  const approvals = new Approvals()
  /** @type {Map<string, {controller: AbortController, approvals: Approvals}>} */
  const activeRuns = new Map()
  /** @type {(() => Promise<object>)|null} */
  let pendingRunner = options.runner ?? null

  const server = http.createServer((req, res) => {
    handle(req, res).catch((error) => {
      if (res.headersSent) {
        res.end()
        return
      }
      sendError(res, error)
    })
  })

  /** @param {http.IncomingMessage} req @param {http.ServerResponse} res */
  async function handle(req, res) {
    const url = new URL(req.url ?? '/', 'http://127.0.0.1')
    const route = url.pathname
    if (route !== '/health' && !route.startsWith('/v1/debug/log')) {
      record('http', `${req.method} ${route}`)
    }

    if (route === '/health' && req.method === 'GET') {
      return sendJson(res, 200, {
        ok: true,
        version: HOST_VERSION,
        runs: activeRuns.size,
      })
    }

    if (!authorized(req, token)) {
      return sendJson(res, 401, { error: 'Unauthorized.', code: 'unauthorized' })
    }

    // ---- debug console: environment, activity log, and the CLI's own probe ----

    if (route === '/v1/debug/env' && req.method === 'GET') {
      return sendJson(res, 200, {
        hostVersion: HOST_VERSION,
        node: process.version,
        platform: `${process.platform}/${process.arch}`,
        cwd: process.cwd(),
        stateDir,
        workspaceRoots,
        cliDir,
        cliInstalled: cli.available(),
        cliNode: cliNode || process.execPath,
        env: {
          FREEBUFF_CONFIG_DIR: process.env.FREEBUFF_CONFIG_DIR ?? null,
          FREEBUFF_MODE: process.env.FREEBUFF_MODE ?? null,
          HOME: process.env.HOME ?? null,
        },
      })
    }

    if (route === '/v1/debug/log' && req.method === 'GET') {
      const limit = Number(url.searchParams.get('limit')) || 300
      return sendJson(res, 200, { entries: debugEntries.slice(-limit) })
    }

    if (route === '/v1/debug/doctor' && req.method === 'GET') {
      const wanted = url.searchParams.get('cwd') || workspaceRoots[0] || ''
      let cwd = ''
      try {
        cwd = resolveWorkspace(wanted, workspaceRoots)
      } catch (error) {
        record('debug.doctor', `workspace rejected: ${error instanceof Error ? error.message : error}`)
      }
      record('debug.doctor', `probe in ${cwd || '(no workspace)'}`)
      try {
        return sendJson(res, 200, { ...(await cli.doctor(cwd || undefined)), workspace: cwd || null })
      } catch (error) {
        return sendJson(res, 200, {
          type: 'antigem_doctor',
          workspace: cwd || null,
          error: error instanceof Error ? error.message : String(error),
        })
      }
    }

    if (route === '/v1/auth/status' && req.method === 'GET') {
      return sendJson(res, 200, { ...(await cli.status()), cliInstalled: cli.available() })
    }

    if (route === '/v1/auth/login' && req.method === 'POST') {
      return sendJson(res, 200, await cli.startLogin())
    }

    if (route === '/v1/auth/login/status' && req.method === 'GET') {
      return sendJson(res, 200, cli.loginStatus())
    }

    if (route === '/v1/auth/logout' && req.method === 'POST') {
      return sendJson(res, 200, await cli.logout())
    }

    if (route === '/v1/account/verify' && req.method === 'POST') {
      const body = await readJson(req, maxBodyBytes)
      const account = await verifyAccount(apiBase, requireKey(body))
      return sendJson(res, 200, account)
    }

    if (route === '/v1/models' && req.method === 'POST') {
      const body = await readJson(req, maxBodyBytes)
      if (!hasKey(body)) {
        // No API key: the signed-in Freebuff CLI's own model catalog.
        const list = await cli.models()
        return sendJson(res, 200, { ...list, supportsModelSelection: true })
      }
      const catalog = await fetchCatalog(apiBase, requireKey(body))
      return sendJson(res, 200, {
        ...catalog,
        // Handles are accepted on a run only when the backend speaks the
        // catalog protocol (a plain OpenAI-compatible list has no handles).
        supportsModelSelection: catalog.source === 'catalog',
      })
    }

    if (route === '/v1/runs' && req.method === 'POST') {
      const body = await readJson(req, maxBodyBytes)
      return streamRun(req, res, body)
    }

    const cancelMatch = route.match(/^\/v1\/runs\/([^/]+)\/cancel$/)
    if (cancelMatch && req.method === 'POST') {
      const run = activeRuns.get(cancelMatch[1])
      if (!run) return sendJson(res, 404, { error: 'No such run.', code: 'no_run' })
      run.approvals.denyAll()
      run.controller.abort()
      return sendJson(res, 200, { cancelled: true })
    }

    const approvalMatch = route.match(/^\/v1\/approvals\/([^/]+)$/)
    if (approvalMatch && req.method === 'POST') {
      const body = await readJson(req, maxBodyBytes)
      const decision = body?.decision === 'allow' ? 'allow' : 'deny'
      for (const run of activeRuns.values()) {
        if (run.approvals.settle(approvalMatch[1], decision)) {
          return sendJson(res, 200, { decision })
        }
      }
      return sendJson(res, 404, { error: 'No such approval.', code: 'no_approval' })
    }

    if (route === '/v1/sessions' && req.method === 'GET') {
      return sendJson(res, 200, { sessions: await sessions.list() })
    }

    const sessionMatch = route.match(/^\/v1\/sessions\/([^/]+)$/)
    if (sessionMatch && req.method === 'DELETE') {
      const id = decodeURIComponent(sessionMatch[1])
      await sessions.delete(id)
      // The CLI keeps its own run state per conversation: drop it too.
      await cli.deleteSession(id)
      return sendJson(res, 200, { deleted: true })
    }

    return sendJson(res, 404, { error: 'Not found.', code: 'not_found' })
  }

  /**
   * @param {http.IncomingMessage} req
   * @param {http.ServerResponse} res
   * @param {any} body
   */
  async function streamRun(req, res, body) {
    const cliTurn = !hasKey(body)
    const apiKey = cliTurn ? '' : requireKey(body)
    const sessionId = typeof body?.sessionId === 'string' ? body.sessionId : ''
    if (!sessionId) throw new RequestError('A sessionId is required.')
    const prompt = typeof body?.prompt === 'string' ? body.prompt.trim() : ''
    if (!prompt) throw new RequestError('A prompt is required.')
    if (activeRuns.has(sessionId)) {
      throw new RequestError('This conversation already has a run in progress.')
    }
    // No folder named: the bridge's default project folder. Still confined.
    const cwd = resolveWorkspace(body?.cwd || workspaceRoots[0], workspaceRoots)
    const model = typeof body?.model === 'string' && body.model ? body.model : undefined
    const agent = typeof body?.agent === 'string' && body.agent ? body.agent : defaultAgent

    // lite | normal | max: the engine's own cost mode for this turn.
    const effort = typeof body?.effort === 'string' ? body.effort : ''
    const costMode = EFFORTS.includes(effort) ? effort : undefined
    // A broken mcp.json must fail the turn, not the server: the user can fix
    // the file and send again.
    const mcpServers = await loadMcpServers(mcpFile)

    const previousRun = await sessions.load(sessionId)
    const controller = new AbortController()
    const runApprovals = new Approvals()
    runApprovals.setRequestHandler((id, title, detail) => {
      writeEvent(res, 'approval_request', { id, title, detail })
    })
    activeRuns.set(sessionId, { controller, approvals: runApprovals })

    res.writeHead(200, {
      'content-type': 'text/event-stream; charset=utf-8',
      'cache-control': 'no-store',
      connection: 'keep-alive',
      'x-accel-buffering': 'no',
    })
    record(
      'run.request',
      JSON.stringify({ sessionId, cwd, model: model ?? null, effort: costMode ?? null, cliTurn }),
    )
    writeEvent(res, 'run_started', { sessionId, agent, model: model ?? null, cwd })

    if (cliTurn) {
      // The installed Freebuff CLI owns the turn: its own browser session, its
      // own model catalog and its own free-mode admission.
      try {
        const cliRunner = options.cliRunner ?? ((runRequest) => cli.run(runRequest))
        const result = await cliRunner({
          sessionId,
          cwd,
          prompt,
          model,
          effort: costMode,
          signal: controller.signal,
          emit: (event) => writeEvent(res, 'agent_event', event),
        })
        writeEvent(res, 'run_finished', {
          cancelled: controller.signal.aborted,
          output: result?.output?.message ?? null,
        })
      } catch (error) {
        if (controller.signal.aborted) {
          writeEvent(res, 'run_finished', { cancelled: true, output: null })
        } else {
          record(
            'run.error',
            error instanceof Error ? `${error.message}\n${error.stack ?? ''}` : String(error),
          )
          writeEvent(res, 'run_error', {
            message: error instanceof Error ? error.message : String(error),
            code: error instanceof HostError ? error.code : 'run_failed',
            detail: error instanceof Error ? error.stack ?? null : null,
          })
        }
      } finally {
        runApprovals.denyAll()
        activeRuns.delete(sessionId)
        res.end()
      }
      return
    }

    /** @type {any} */
    let finalState = null
    try {
      const runner = options.runner ?? ((/** @type {any} */ r) => runWithSdkLazy(r))
      finalState = await runner({
        apiKey,
        cwd,
        prompt,
        agent,
        model,
        effort,
        costMode,
        skillsDir,
        mcpServers,
        previousRun,
        signal: controller.signal,
        emit: (event) => writeEvent(res, 'agent_event', event),
        approve: async (title, detail) => {
          const decision = await runApprovals.request(title, detail)
          writeEvent(res, 'approval_result', { title, decision })
          return decision
        },
      })
      // A cancelled turn keeps the previous state: the half-finished run must
      // not become the conversation's history.
      if (!controller.signal.aborted && finalState && typeof finalState === 'object') {
        await sessions.save(sessionId, finalState)
        writeEvent(res, 'run_state', { state: finalState })
      }
      writeEvent(res, 'run_finished', {
        cancelled: controller.signal.aborted,
        output: summarizeOutput(finalState),
      })
    } catch (error) {
      if (controller.signal.aborted) {
        writeEvent(res, 'run_finished', { cancelled: true, output: null })
      } else {
        writeEvent(res, 'run_error', {
          message: error instanceof Error ? error.message : String(error),
          code: error instanceof HostError ? error.code : 'run_failed',
        })
      }
    } finally {
      runApprovals.denyAll()
      activeRuns.delete(sessionId)
      res.end()
    }
  }

  server.on('close', () => {
    for (const run of activeRuns.values()) {
      run.approvals.denyAll()
      run.controller.abort()
    }
  })

  return server
}

/**
 * The user's MCP servers, from the standard `{"mcpServers": {…}}` file. No
 * file means no MCP servers; a malformed one is an error the turn reports.
 * @param {string} mcpFile
 */
async function loadMcpServers(mcpFile) {
  if (!mcpFile) return null
  let raw
  try {
    raw = await (await import('node:fs/promises')).readFile(mcpFile, 'utf8')
  } catch (error) {
    if (error && error.code === 'ENOENT') return null
    throw new RequestError(`Cannot read ${mcpFile}: ${error instanceof Error ? error.message : error}`)
  }
  if (!raw.trim()) return null
  let parsed
  try {
    parsed = JSON.parse(raw)
  } catch {
    throw new RequestError(`${mcpFile} is not valid JSON.`)
  }
  const servers = parsed?.mcpServers
  if (!servers || typeof servers !== 'object') return null
  return Object.keys(servers).length > 0 ? servers : null
}

/** The SDK is loaded lazily so `--help` and the tests need no native setup. */
async function runWithSdkLazy(req) {
  const { runWithSdk } = await import('./runner.mjs')
  return runWithSdk(req)
}

function summarizeOutput(state) {
  const output = state?.output
  if (typeof output === 'string') return output
  if (output && typeof output === 'object') {
    if (typeof output.message === 'string') return output.message
    if (typeof output.text === 'string') return output.text
  }
  return null
}

/** @param {http.ServerResponse} res */
function writeEvent(res, event, data) {
  res.write(`event: ${event}\ndata: ${JSON.stringify(data ?? null)}\n\n`)
}

function sendJson(res, status, payload) {
  const body = JSON.stringify(payload)
  res.writeHead(status, {
    'content-type': 'application/json; charset=utf-8',
    'cache-control': 'no-store',
    'content-length': Buffer.byteLength(body),
  })
  res.end(body)
}

function sendError(res, error) {
  if (error instanceof HostError) {
    sendJson(res, error.status, { error: error.message, code: error.code })
    return
  }
  if (error instanceof AuthError) {
    sendJson(res, error.status, { error: error.message, code: error.code })
    return
  }
  const message = error instanceof Error ? error.message : String(error)
  sendJson(res, 500, { error: message, code: 'internal' })
}

function authorized(req, token) {
  const given = req.headers['x-antigem-token']
  if (typeof given !== 'string') return false
  const a = Buffer.from(given)
  const b = Buffer.from(token)
  return a.length === b.length && timingSafeEqual(a, b)
}

/** @param {any} body */
function hasKey(body) {
  const key = body?.apiKey ?? body?.api_key
  return typeof key === 'string' && key.trim() !== ''
}

/** @param {any} body */
function requireKey(body) {
  const key = body?.apiKey ?? body?.api_key
  if (typeof key !== 'string' || key.trim() === '') {
    throw new AuthError('Paste the API key from your Freebuff account.', 'missing_key')
  }
  return key.trim()
}

/** @param {http.IncomingMessage} req */
function readJson(req, limit) {
  return new Promise((resolve, reject) => {
    /** @type {Buffer[]} */
    const chunks = []
    let size = 0
    req.on('data', (chunk) => {
      size += chunk.length
      if (size > limit) {
        reject(new RequestError('Request body too large.'))
        req.destroy()
        return
      }
      chunks.push(chunk)
    })
    req.on('end', () => {
      const raw = Buffer.concat(chunks).toString('utf8')
      if (!raw.trim()) return resolve({})
      try {
        resolve(JSON.parse(raw))
      } catch {
        reject(new RequestError('Malformed JSON body.'))
      }
    })
    req.on('error', reject)
  })
}
