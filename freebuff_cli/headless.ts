#!/usr/bin/env bun
/**
 * AntiGem headless entrypoint for the Freebuff CLI.
 *
 * This is Freebuff's own source tree with one added, non-interactive entry:
 * it reuses the CLI's real login flow, free-mode session admission, model
 * catalog and run config, so every session/ad/limit rule the TUI obeys is
 * obeyed here too. It only replaces the OpenTUI renderer with NDJSON on
 * stdout, which a host such as AntiGem can render in its own chat surface.
 *
 * Commands:
 *   login                      Browser sign-in (prints the login URL, polls)
 *   logout                     Clear stored credentials
 *   status                     Print the stored account as JSON
 *   models                     Print the model catalog as JSON
 *   run --prompt-file <f>      Run one turn, streaming NDJSON events
 *       [--cwd <dir>] [--model <key>] [--state <file>] [--effort <e>]
 *       [--prompt <text>]
 *
 * Every stdout line is a JSON object with a `type` field. Human diagnostics
 * go to stderr so a host can parse stdout without filtering.
 */

import fs from 'fs'

import { MAX_AGENT_STEPS_DEFAULT } from '@codebuff/common/constants/agents'
import { CLI_AUTH_CODE_LIFETIME_MS } from '@codebuff/common/constants/auth'
import { randomUUID } from 'node:crypto'

import { LOGIN_WEBSITE_URL } from '../login/constants'
import { generateLoginUrl, pollLoginStatus } from '../login/login-flow'
import { setProjectRoot } from '../project-files'
import { getFreebuffModelDirectory } from '../state/freebuff-catalog-store'
import { useFreebuffModelStore } from '../state/freebuff-model-store'
import {
  getAuthTokenDetails,
  getUserCredentials,
  loadStoredAuthToken,
  logoutUser,
  saveUserCredentials,
} from '../utils/auth'
import { getCodebuffClient } from '../utils/codebuff-client'
import { getAgentIdForMode } from '../utils/freebuff-agent-selection'
import {
  freebuffModelCatalogInitialLoad,
  startFreebuffModelCatalog,
} from '../utils/freebuff-model-catalog'
import { callFreebuffSession } from '../utils/freebuff-session-api'
import { freebuffSessionMetadata } from '../utils/freebuff-session-identity'
import {
  generateFingerprintIdSync,
  getFingerprintId,
} from '../utils/fingerprint'
import { loadAgentDefinitions } from '../utils/local-agent-registry'
import { logger } from '../utils/logger'

import type { User } from '../utils/auth'
import type { PrintModeEvent } from '@codebuff/common/types/print-mode'
import type { RunState } from '@codebuff/sdk'

const VERSION = 'antigem-3'

type Json = Record<string, unknown>

function emit(payload: Json): void {
  process.stdout.write(JSON.stringify(payload) + '\n')
}

function emitError(message: string, code = 'error'): void {
  emit({ type: 'antigem_error', code, message })
}

function fail(message: string, code = 'error'): never {
  emitError(message, code)
  process.exit(1)
}

function parseArgs(argv: string[]): {
  command: string
  flags: Record<string, string>
} {
  const [command = '', ...rest] = argv
  const flags: Record<string, string> = {}
  for (let i = 0; i < rest.length; i++) {
    const arg = rest[i]!
    if (!arg.startsWith('--')) continue
    const key = arg.slice(2)
    const next = rest[i + 1]
    if (next !== undefined && !next.startsWith('--')) {
      flags[key] = next
      i++
    } else {
      flags[key] = 'true'
    }
  }
  return { command, flags }
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

function publicUser(user: User): Json {
  return {
    id: user.id ?? null,
    name: user.name || null,
    email: user.email,
  }
}

/**
 * A device fingerprint the login endpoint accepts. The enhanced (hardware)
 * fingerprint needs a full Linux host; a Termux-style Node process can fail
 * it, and the CLI's own legacy format is the documented fallback.
 */
async function resolveFingerprint(): Promise<string> {
  try {
    return await getFingerprintId()
  } catch (error) {
    process.stderr.write(
      `[antigem] hardware fingerprint unavailable, using the legacy one: ${
        error instanceof Error ? error.message : String(error)
      }\n`,
    )
  }
  return generateFingerprintIdSync()
}

async function commandLogin(): Promise<void> {
  const fingerprintId = await resolveFingerprint()
  const loginData = await generateLoginUrl(
    { logger },
    {
      baseUrl: LOGIN_WEBSITE_URL,
      fingerprintId,
      via: 'plain_command',
      cliFlowId: randomUUID(),
    },
  )

  emit({
    type: 'antigem_login_url',
    url: loginData.loginUrl,
    expiresAt: loginData.expiresAt,
  })

  const result = await pollLoginStatus(
    { sleep, logger },
    {
      baseUrl: LOGIN_WEBSITE_URL,
      fingerprintId,
      fingerprintHash: loginData.fingerprintHash,
      expiresAt: loginData.expiresAt,
      intervalMs: 3_000,
      timeoutMs: CLI_AUTH_CODE_LIFETIME_MS,
      via: 'plain_command',
    },
  )

  if (result.status !== 'success') {
    emit({ type: 'antigem_login_result', ok: false, status: result.status })
    process.exit(1)
  }

  const user = result.user as User
  saveUserCredentials(user)
  emit({ type: 'antigem_login_result', ok: true, user: publicUser(user) })
  process.exit(0)
}

async function commandLogout(): Promise<void> {
  await logoutUser()
  emit({ type: 'antigem_logout', ok: true })
  process.exit(0)
}

async function commandStatus(): Promise<void> {
  await loadStoredAuthToken()
  const user = getUserCredentials()
  const { token, source } = getAuthTokenDetails()
  emit({
    type: 'antigem_status',
    version: VERSION,
    signedIn: Boolean(token),
    tokenSource: source,
    user: user ? publicUser(user) : null,
    configDir: logger ? undefined : undefined,
  })
  process.exit(0)
}

async function loadCatalog(token: string): Promise<void> {
  startFreebuffModelCatalog(token)
  const pending = freebuffModelCatalogInitialLoad()
  if (pending) await pending
}

async function commandModels(): Promise<void> {
  await loadStoredAuthToken()
  const { token } = getAuthTokenDetails()
  if (!token) fail('Not signed in to Freebuff.', 'not_signed_in')

  await loadCatalog(token)
  const directory = getFreebuffModelDirectory()
  const rows = directory.pickerModels(null, false).map((model) => ({
    id: model.id,
    label: model.displayName ?? model.id,
  }))
  emit({
    type: 'antigem_models',
    catalog: Boolean(directory.catalog),
    recommended: directory.recommendedModelId(null),
    models: rows,
  })
  process.exit(0)
}

type RunOptions = {
  token: string
  promptFile?: string
  prompt?: string
  cwd?: string
  model?: string
  stateFile?: string
  effort?: string
}

async function commandRun(flags: Record<string, string>): Promise<void> {
  const cwd = flags.cwd || process.cwd()
  setProjectRoot(cwd)
  process.chdir(cwd)

  const prompt = flags['prompt-file']
    ? fs.readFileSync(flags['prompt-file'], 'utf8')
    : (flags.prompt ?? '')
  if (!prompt.trim()) fail('Empty prompt.', 'empty_prompt')

  await loadStoredAuthToken()
  const { token } = getAuthTokenDetails()
  if (!token) fail('Not signed in to Freebuff.', 'not_signed_in')

  await loadCatalog(token)

  const directory = getFreebuffModelDirectory()
  const requested = flags.model || directory.recommendedModelId(null)
  useFreebuffModelStore.getState().setSelectedModel(requested)
  let selection = useFreebuffModelStore.getState().selectedModel

  const abort = new AbortController()
  const onSignal = () => {
    // Stop cancels the turn, not the conversation: the free session stays held
    // for the next message (the TUI's /stop does the same).
    abort.abort()
    process.exit(130)
  }
  process.on('SIGINT', onSignal)
  process.on('SIGTERM', onSignal)

  // A free session belongs to the ACCOUNT, not to a conversation: it lives for
  // an hour even while idle, and a second admission on a different model is
  // refused with `model_locked` until that hour ends. So every turn first looks
  // at the account's live session and reuses it — the TUI does the same — and
  // only a deliberate model switch ends it before admitting the picked model.
  const saved = readStateFile(flags.state)
  const pinned = Boolean(flags.model?.trim())
  let session: Awaited<ReturnType<typeof callFreebuffSession>> | null = null

  const liveSession = async (instanceId?: string) => {
    try {
      const current = await callFreebuffSession('GET', token, {
        ...(instanceId ? { instanceId } : {}),
        signal: abort.signal,
      })
      return current.status === 'active' && current.instanceId ? current : null
    } catch {
      // Expired, superseded, or offline: fall through to a fresh admission.
      return null
    }
  }

  const endSession = async (instanceId: string): Promise<boolean> => {
    try {
      const ended = await callFreebuffSession('DELETE', token, {
        instanceId,
        signal: abort.signal,
      })
      // `none` means the row was already gone: nothing is holding the slot.
      return ended.status === 'ended' || ended.status === 'none'
    } catch {
      return false
    }
  }

  const held = saved?.session?.instanceId
  let live = (held ? await liveSession(held) : null) ?? (await liveSession())
  if (live) {
    const liveModel = live.model
    // Without a pinned model there is nothing to switch: the live hour is the
    // account's one session and is reused as it is.
    const keep =
      !pinned ||
      !liveModel ||
      liveModel === selection ||
      liveModel === saved?.session?.model
    if (keep || !(await endSession(live.instanceId!))) {
      session = live
    }
  }

  if (!session) {
    try {
      session = await callFreebuffSession('POST', token, {
        model: selection,
        signal: abort.signal,
      })
      // Something else admitted a session between the read above and this POST:
      // end it and retry the picked model once.
      if (session.status === 'model_locked') {
        const locked = session
        const current = await liveSession()
        if (current?.instanceId && (await endSession(current.instanceId))) {
          session = await callFreebuffSession('POST', token, {
            model: locked.requestedModel || selection,
            signal: abort.signal,
          })
        }
      }
      // A model that is closed right now (its daily window, a spent trial) is
      // not a failure worth ending the turn on: move to the account's fallback
      // model once, the way the TUI's picker does.
      if (
        session.status === 'model_unavailable' &&
        !session.dailyLimitReached &&
        !session.updateRequired &&
        !session.purchasesPaused
      ) {
        const fallback = directory.fallbackModelId
        if (fallback && fallback !== (session.requestedModel || selection)) {
          process.stderr.write(
            `[antigem] ${session.requestedModel || selection} is not available right now, using ${fallback}\n`,
          )
          useFreebuffModelStore.getState().setSelectedModel(fallback)
          selection = useFreebuffModelStore.getState().selectedModel
          session = await callFreebuffSession('POST', token, {
            model: selection,
            signal: abort.signal,
          })
        }
      }
    } catch (error) {
      fail(error instanceof Error ? error.message : String(error), 'session_failed')
    }
  }

  if (session.status !== 'active') {
    emit({
      type: 'antigem_session',
      status: session.status,
      message: 'message' in session ? session.message : undefined,
      model: 'model' in session ? session.model : undefined,
      requestedModel: 'requestedModel' in session ? session.requestedModel : selection,
      currentModel: 'currentModel' in session ? session.currentModel : undefined,
      availableHours: 'availableHours' in session ? session.availableHours : undefined,
    })
    process.exit(1)
  }

  // The admission may have landed on the model the account already had running.
  selection = session.model || selection
  useFreebuffModelStore.getState().setSelectedModel(selection)

  const instanceId = session.instanceId
  emit({
    type: 'antigem_ready',
    version: VERSION,
    session: {
      instanceId,
      model: session.model ?? selection,
      modelKey: selection,
      remainingMs: (session as { remainingMs?: number }).remainingMs,
    },
  })

  const client = await getCodebuffClient()
  if (!client) fail('Could not create the Freebuff client.', 'client_failed')

  const previousRun = saved?.runState ?? null
  const agent = getAgentIdForMode('LITE')
  const agentDefinitions = loadAgentDefinitions()

  const metadata: Record<string, string> = {
    ...freebuffSessionMetadata(instanceId),
  }
  if (flags.effort) metadata.freebuff_reasoning_effort = flags.effort

  let interrupted = false
  let state: RunState | null = null
  try {
    state = await client.run({
      agent,
      prompt,
      previousRun: previousRun ?? undefined,
      agentDefinitions,
      maxAgentSteps: MAX_AGENT_STEPS_DEFAULT,
      costMode: 'free',
      signal: abort.signal,
      extraCodebuffMetadata: metadata,
      handleEvent: (event: PrintModeEvent) => {
        emit({ type: 'antigem_event', event })
        if (event.type === 'error' && /interrupt|abort/i.test(event.message)) {
          interrupted = true
        }
      },
    } as Parameters<typeof client.run>[0])

    if (state && flags.state) {
      writeStateFile(flags.state, {
        runState: state,
        session: { instanceId, model: session.model ?? selection },
      })
    }
    const output = state?.output
    emit({
      type: 'antigem_done',
      ok: output?.type !== 'error',
      interrupted,
      message: output?.type === 'error' ? output.message : undefined,
    })
  } catch (error) {
    fail(error instanceof Error ? error.message : String(error), 'run_failed')
  }

  process.exit(0)
}

type StateFile = {
  runState?: RunState | null
  session?: { instanceId?: string; model?: string }
}

/** The conversation's saved state. Older files held a bare RunState. */
function readStateFile(stateFile?: string): StateFile | null {
  if (!stateFile) return null
  try {
    if (!fs.existsSync(stateFile)) return null
    const parsed = JSON.parse(fs.readFileSync(stateFile, 'utf8'))
    if (!parsed || typeof parsed !== 'object') return null
    if ('runState' in parsed || 'session' in parsed) return parsed as StateFile
    return { runState: parsed as RunState }
  } catch {
    return null
  }
}

function writeStateFile(stateFile: string, state: StateFile): void {
  try {
    fs.writeFileSync(stateFile, JSON.stringify(state), { mode: 0o600 })
  } catch {
    // Conversation continuity is best effort; the turn itself succeeded.
  }
}

async function main(): Promise<void> {
  const { command, flags } = parseArgs(process.argv.slice(2))
  switch (command) {
    case 'login':
      return commandLogin()
    case 'logout':
      return commandLogout()
    case 'status':
      return commandStatus()
    case 'models':
      return commandModels()
    case 'run':
      return commandRun(flags)
    case '--version':
    case 'version':
      emit({ type: 'antigem_version', version: VERSION })
      process.exit(0)
    default:
      fail(
        `Unknown command "${command}". Expected login, logout, status, models or run.`,
        'bad_command',
      )
  }
}

void main().catch((error: unknown) => {
  fail(error instanceof Error ? error.message : String(error), 'unhandled')
})
