/**
 * Drives the installed Freebuff CLI.
 *
 * The CLI in `cliDir` is Freebuff's own Apache-2.0 source built with one added
 * headless entry (`headless.js`): it performs the real browser sign-in, opens
 * the free-mode session with Freebuff, and prints the engine's events as NDJSON
 * on stdout. The host does not re-implement any of that — it spawns the CLI,
 * forwards every event, and keeps the login process alive while the user signs
 * in in their browser.
 *
 * Commands the host uses:
 *   login   prints {type:"antigem_login_url",url} then polls until the browser
 *           login completes and prints {type:"antigem_login_result",ok,user}
 *   logout  clears the CLI's stored credentials
 *   status  {signedIn,user}
 *   models  the account's model catalog
 *   run     one turn as NDJSON events
 */
import { spawn } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'

import { HostError, RequestError } from './errors.mjs'

/** How long a login process may wait for the browser before it is dropped. */
const LOGIN_TIMEOUT_MS = 10 * 60 * 1000

/** A prompt is never written to the debug log in full: its first line is enough. */
function promptPreview(prompt) {
  const text = String(prompt ?? '').replace(/\s+/g, ' ').trim()
  return text.length > 120 ? `${text.slice(0, 120)}…` : text
}

/**
 * What a refused admission means for the person reading it.
 *
 * Freebuff hands back a status code rather than prose for most refusals, and
 * "could not start a session (model_locked)" reads like a bug. Every status the
 * session route can answer with gets the next step spelled out; the server's
 * own message wins when it sent one.
 *
 * @param {any} line the CLI's `antigem_session` line
 */
function sessionFailureMessage(line) {
  if (line.message) return line.message
  const requested = line.requestedModel || 'the chosen model'
  switch (line.status) {
    case 'model_locked':
      return (
        `Freebuff is already in a session on ${line.currentModel || 'another model'}, ` +
        `and the switch to ${requested} did not go through. A free session lasts an hour: ` +
        'wait for it to end, or end it in Freebuff, then try again.'
      )
    case 'model_unavailable':
      return (
        `${requested} is not available right now` +
        (line.availableHours ? `: ${line.availableHours}` : '') +
        '. Pick another model in Settings → Freebuff.'
      )
    case 'rate_limited':
      return (
        'This account has used its free Freebuff sessions for now. ' +
        'Try again after the free window resets, or pick another model.'
      )
    case 'spend_limited':
      return 'The Freebucks balance for this account is spent for now. Try again later, or pick another model.'
    case 'ip_capped':
      return 'Too many Freebuff accounts on this network hold a session. Wait for one to end, then try again.'
    case 'country_blocked':
      return 'Freebuff free mode is not available from this network’s country. Try another network or a direct connection.'
    case 'banned':
      return 'This Freebuff account is blocked from starting sessions.'
    case 'premium_slot_taken':
    case 'purchase_in_use':
    case 'purchase_capacity':
      return 'This Freebuff session is already in use elsewhere. End it there (or wait for the hour to end), then try again.'
    case 'superseded':
      return 'Another Freebuff client took over this session. Send the message again to start a new one.'
    default:
      return `Freebuff could not start a session (${line.status}).`
  }
}

/**
 * @param {object} options
 * @param {string} options.dir folder holding the CLI's headless.js
 * @param {string} [options.node] node binary (default: this process's node)
 * @param {string} [options.stateDir] where per-session run states live
 * @param {(tag: string, message: string) => void} [options.record] debug-log sink
 */
export function createCli(options) {
  const dir = options.dir ?? ''
  const node = options.node || process.execPath
  const stateDir = options.stateDir ?? ''
  const entry = dir ? path.join(dir, 'headless.js') : ''
  const record = typeof options.record === 'function' ? options.record : () => {}

  /** @type {{child: import('node:child_process').ChildProcess, state: any}|null} */
  let login = null

  function available() {
    return Boolean(entry) && fs.existsSync(entry)
  }

  function requireCli() {
    if (!available()) {
      throw new RequestError(
        'The Freebuff CLI is not installed on this phone yet. Install it in Settings → Freebuff, then sign in.'
      )
    }
  }

  /**
   * Spawns the CLI and reads its NDJSON stdout line by line.
   * @param {string[]} args
   * @param {{cwd?: string, onLine: (line: any) => void}} handlers
   */
  function spawnCli(args, handlers) {
    requireCli()
    const cwd = handlers.cwd || process.cwd()
    const child = spawn(node, [entry, ...args], {
      cwd,
      stdio: ['ignore', 'pipe', 'pipe'],
      env: { ...process.env, FREEBUFF_MODE: 'true' },
    })
    record('cli', `${args[0]} (pid ${child.pid ?? '?'}) in ${cwd}`)
    let buffered = ''
    let stderr = ''
    child.stdout.setEncoding('utf8')
    child.stdout.on('data', (chunk) => {
      buffered += chunk
      let index
      while ((index = buffered.indexOf('\n')) >= 0) {
        const line = buffered.slice(0, index).trim()
        buffered = buffered.slice(index + 1)
        if (!line) continue
        let parsed
        try {
          parsed = JSON.parse(line)
        } catch {
          record('cli.stdout', `not JSON: ${line.slice(0, 300)}`)
          continue
        }
        record('cli.stdout', String(parsed?.type ?? 'line'))
        try {
          handlers.onLine(parsed)
        } catch {
          // A consumer must not be able to kill the CLI's reader.
        }
      }
    })
    child.stderr.setEncoding('utf8')
    child.stderr.on('data', (chunk) => {
      stderr = (stderr + chunk).slice(-4000)
      for (const line of String(chunk).split('\n')) {
        if (line.trim()) record('cli.stderr', line.trim().slice(0, 2000))
      }
    })
    child.on('error', (error) => record('cli.error', error instanceof Error ? error.stack || error.message : String(error)))
    child.on('close', (code, signal) => {
      record('cli.exit', `${args[0]} exited with ${code ?? 'null'}${signal ? ` (${signal})` : ''}`)
    })
    return { child, stderr: () => stderr }
  }

  /**
   * The CLI's own environment probe for the app's debug console.
   * @param {string} [cwd]
   */
  async function doctor(cwd) {
    const args = ['doctor']
    if (cwd) args.push('--cwd', cwd)
    const result = await collect(args)
    return result?.type === 'antigem_doctor' ? result : { type: 'antigem_doctor', error: 'The CLI did not answer the probe.' }
  }

  /**
   * Runs a short command to completion and returns its last JSON line.
   * @param {string[]} args
   * @returns {Promise<any>}
   */
  function collect(args) {
    return new Promise((resolve, reject) => {
      /** @type {any} */
      let last = null
      /** @type {any} */
      let failure = null
      let proc
      try {
        proc = spawnCli(args, {
          onLine: (line) => {
            if (line.type === 'antigem_error') {
              if (line.detail) record('cli.failure', String(line.detail).slice(0, 2000))
              failure = new HostError(line.message || 'The Freebuff CLI failed.', 400, line.code || 'cli_error')
            } else {
              last = line
            }
          },
        })
      } catch (error) {
        reject(error)
        return
      }
      proc.child.on('error', (error) => reject(error))
      proc.child.on('close', (code) => {
        if (failure) return reject(failure)
        if (last) return resolve(last)
        reject(
          new HostError(
            proc.stderr().trim() || `The Freebuff CLI exited with code ${code}.`,
            502,
            'cli_failed'
          )
        )
      })
    })
  }

  /** The stored account, as the CLI reports it. */
  async function status() {
    if (!available()) {
      return { installed: false, signedIn: false, user: null }
    }
    try {
      const result = await collect(['status'])
      return {
        installed: true,
        signedIn: Boolean(result.signedIn),
        user: result.user ?? null,
        version: result.version ?? null,
      }
    } catch (error) {
      return {
        installed: true,
        signedIn: false,
        user: null,
        error: error instanceof Error ? error.message : String(error),
      }
    }
  }

  /**
   * Starts the browser sign-in. Resolves with the URL as soon as Freebuff
   * issues one; the CLI keeps polling in the background.
   */
  function startLogin() {
    if (login && login.state.running) {
      return { url: login.state.url, expiresAt: login.state.expiresAt, running: true }
    }
    requireCli()
    /** @type {any} */
    const state = {
      running: true,
      url: null,
      expiresAt: null,
      user: null,
      error: null,
      startedAt: Date.now(),
    }
    return new Promise((resolve, reject) => {
      const proc = spawnCli(['login'], {
        onLine: (line) => {
          if (line.type === 'antigem_login_url') {
            state.url = line.url
            state.expiresAt = line.expiresAt ?? null
            resolve({ url: state.url, expiresAt: state.expiresAt, running: true })
          } else if (line.type === 'antigem_login_result') {
            state.running = false
            if (line.ok) state.user = line.user ?? null
            else state.error = 'The sign-in did not finish. Try again.'
          } else if (line.type === 'antigem_error') {
            state.running = false
            state.error = line.message || 'The sign-in failed.'
            if (!state.url) reject(new HostError(state.error, 502, line.code || 'login_failed'))
          }
        },
      })
      login = { child: proc.child, state }
      proc.child.on('error', (error) => {
        state.running = false
        state.error = error.message
        if (!state.url) reject(error)
      })
      proc.child.on('close', (code) => {
        state.running = false
        if (!state.url && !state.error) {
          const message = proc.stderr().trim() || `The Freebuff CLI exited with code ${code}.`
          state.error = message
          reject(new HostError(message, 502, 'login_failed'))
        }
        if (!state.user && !state.error && code !== 0) {
          state.error = 'The sign-in did not finish. Try again.'
        }
      })
      const timer = setTimeout(() => {
        if (state.running) {
          state.error = 'The sign-in timed out. Try again.'
          state.running = false
          proc.child.kill('SIGTERM')
        }
      }, LOGIN_TIMEOUT_MS)
      timer.unref?.()
    })
  }

  function loginStatus() {
    if (!login) return { running: false, signedIn: false, user: null }
    return {
      running: login.state.running,
      url: login.state.url,
      signedIn: Boolean(login.state.user),
      user: login.state.user,
      error: login.state.error,
    }
  }

  async function logout() {
    if (login?.state.running) {
      login.child.kill('SIGTERM')
      login = null
    }
    await collect(['logout'])
    return { signedIn: false }
  }

  /** The account's models, in the catalog's own order. */
  async function models() {
    const result = await collect(['models'])
    if (result.type !== 'antigem_models') return { source: 'catalog', models: [] }
    return {
      source: 'catalog',
      catalog: Boolean(result.catalog),
      recommended: result.recommended ?? null,
      models: (result.models ?? []).map((model) => ({
        id: model.id,
        handle: model.id,
        displayName: model.label || model.id,
      })),
    }
  }

  /** Where a conversation's CLI run state is kept, so the next turn resumes it. */
  function stateFileFor(sessionId) {
    if (!stateDir) return ''
    const cliStateDir = path.join(stateDir, 'cli')
    fs.mkdirSync(cliStateDir, { recursive: true })
    return path.join(cliStateDir, `${sessionId.replace(/[^A-Za-z0-9._-]/g, '_')}.json`)
  }

  /**
   * One turn. Emits each engine event unchanged; resolves with the run's output
   * summary once the CLI reports it is done.
   * @param {{
   *   sessionId: string, cwd: string, prompt: string, model?: string,
   *   effort?: string, signal: AbortSignal, emit: (event: object) => void
   * }} req
   */
  function run(req) {
    requireCli()
    const stateFile = stateFileFor(req.sessionId)
    const args = ['run', '--cwd', req.cwd, '--prompt', req.prompt]
    if (req.model) args.push('--model', req.model)
    if (req.effort) args.push('--effort', req.effort)
    if (stateFile) args.push('--state', stateFile)
    record(
      'run.start',
      JSON.stringify({
        sessionId: req.sessionId,
        cwd: req.cwd,
        model: req.model ?? null,
        effort: req.effort ?? null,
        resumed: Boolean(stateFile),
        prompt: promptPreview(req.prompt),
      }),
    )

    return new Promise((resolve, reject) => {
      /** @type {any} */
      let done = null
      /** @type {any} */
      let failure = null
      let proc
      try {
        proc = spawnCli(args, {
          cwd: req.cwd,
          onLine: (line) => {
            switch (line.type) {
              case 'antigem_event':
                if (line.event && typeof line.event === 'object') req.emit(line.event)
                break
              case 'antigem_ready':
                // The session's model is already announced by run_started; the
                // debug console still wants the root the CLI selected.
                record(
                  'run.ready',
                  JSON.stringify({ model: line.session?.model ?? null, projectRoot: line.projectRoot ?? null }),
                )
                break
              case 'antigem_session':
                record('run.session', JSON.stringify(line).slice(0, 1000))
                failure = new HostError(
                  sessionFailureMessage(line),
                  429,
                  line.status === 'rate_limited' ? 'rate_limited' : 'session_unavailable'
                )
                break
              case 'antigem_done':
                done = line
                break
              case 'antigem_error':
                if (line.detail) record('run.failure', String(line.detail).slice(0, 3000))
                failure = new HostError(line.message || 'The Freebuff turn failed.', 502, line.code || 'run_failed')
                break
              default:
                break
            }
          },
        })
      } catch (error) {
        reject(error)
        return
      }

      const onAbort = () => proc.child.kill('SIGTERM')
      req.signal.addEventListener('abort', onAbort, { once: true })
      proc.child.on('error', (error) => {
        req.signal.removeEventListener('abort', onAbort)
        reject(error)
      })
      proc.child.on('close', (code) => {
        req.signal.removeEventListener('abort', onAbort)
        if (req.signal.aborted) {
          resolve(null)
          return
        }
        if (failure) return reject(failure)
        if (!done) {
          return reject(
            new HostError(
              proc.stderr().trim() || `The Freebuff CLI exited with code ${code}.`,
              502,
              'run_failed'
            )
          )
        }
        resolve({
          output: done.ok === false ? { type: 'error', message: done.message || 'The turn failed.' } : null,
        })
      })
    })
  }

  /** Forgets a conversation's stored run state. */
  function deleteSession(sessionId) {
    const file = stateFileFor(sessionId)
    if (!file) return
    try {
      fs.unlinkSync(file)
    } catch {
      // Already gone.
    }
  }

  return { available, status, startLogin, loginStatus, logout, models, doctor, run, stateFileFor, deleteSession }
}
