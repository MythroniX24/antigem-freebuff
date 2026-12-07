/**
 * The CLI path: browser sign-in and turns with no API key.
 *
 * A tiny fake `headless.js` stands in for the built Freebuff CLI so the host's
 * wiring (spawn, NDJSON, SSE) is tested without a real account or network.
 */
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { after, before, test } from 'node:test'

import { createServer } from '../src/server.mjs'

const TOKEN = 'test-token'

const FAKE_CLI = `#!/usr/bin/env node
const args = process.argv.slice(2)
const command = args[0]
const json = (value) => process.stdout.write(JSON.stringify(value) + '\\n')
if (command === 'status') {
  json({ type: 'antigem_status', signedIn: true, user: { name: 'Dev', email: 'dev@example.com' } })
} else if (command === 'models') {
  json({ type: 'antigem_models', catalog: true, recommended: 'row-1', models: [{ id: 'row-1', label: 'DeepSeek Flash' }] })
} else if (command === 'login') {
  json({ type: 'antigem_login_url', url: 'https://freebuff.com/login?auth_code=abc' })
  setTimeout(() => {
    json({ type: 'antigem_login_result', ok: true, user: { email: 'dev@example.com' } })
    process.exit(0)
  }, 150)
} else if (command === 'logout') {
  json({ type: 'antigem_logout', ok: true })
} else if (command === 'doctor') {
  const at = args.indexOf('--cwd')
  json({
    type: 'antigem_doctor',
    version: 'antigem-4',
    projectRoot: at >= 0 ? args[at + 1] : null,
    projectRootShared: at >= 0,
    signedIn: true,
    catalog: { models: 3, recommended: 'row-1' },
    session: { status: 'none' },
  })
} else if (command === 'run' && args.includes('session-locked')) {
  json({ type: 'antigem_session', status: 'model_locked', currentModel: 'deepseek/deepseek-v4-flash', requestedModel: 'z-ai/glm-5.3-flash' })
} else if (command === 'run') {
  json({ type: 'antigem_ready', session: { instanceId: 'inst-1', modelKey: 'row-1' } })
  json({ type: 'antigem_event', event: { type: 'text', text: 'hello from the CLI' } })
  json({ type: 'antigem_done', ok: true })
} else {
  json({ type: 'antigem_error', code: 'bad_command', message: 'unknown command' })
}
`

let root
let workspace
let host
let baseUrl

before(async () => {
  root = fs.mkdtempSync(path.join(os.tmpdir(), 'fbcli-'))
  const cliDir = path.join(root, 'cli')
  fs.mkdirSync(cliDir, { recursive: true })
  fs.writeFileSync(path.join(cliDir, 'headless.js'), FAKE_CLI)
  workspace = path.join(root, 'project')
  fs.mkdirSync(workspace, { recursive: true })
  host = createServer({
    token: TOKEN,
    apiBase: 'http://127.0.0.1:1',
    workspaceRoots: [workspace],
    stateDir: path.join(root, 'sessions'),
    cliDir,
  })
  await new Promise((resolve) => host.listen(0, '127.0.0.1', resolve))
  baseUrl = `http://127.0.0.1:${host.address().port}`
})

after(() => host?.close())

function auth(extra = {}) {
  return { 'x-antigem-token': TOKEN, ...extra }
}

test('the debug console can ask the CLI for its own probe', async () => {
  const response = await fetch(
    `${baseUrl}/v1/debug/doctor?cwd=${encodeURIComponent(workspace)}`,
    { headers: auth() },
  )
  assert.equal(response.status, 200)
  const body = await response.json()
  assert.equal(body.type, 'antigem_doctor')
  assert.equal(body.version, 'antigem-4')
  // The CLI was asked about the same folder the app would run in, and it
  // reports that its engine shares the root (the bug the console exists for).
  assert.equal(body.projectRoot, workspace)
  assert.equal(body.projectRootShared, true)
  assert.equal(body.workspace, workspace)
})

test('the debug console can read the host activity log', async () => {
  await fetch(`${baseUrl}/v1/debug/env`, { headers: auth() })
  const response = await fetch(`${baseUrl}/v1/debug/log?limit=50`, { headers: auth() })
  assert.equal(response.status, 200)
  const body = await response.json()
  assert.ok(Array.isArray(body.entries))
  assert.ok(body.entries.some((entry) => entry.tag === 'http' && entry.message.includes('/v1/debug/env')))
  assert.ok(body.entries.some((entry) => entry.tag === 'cli' && entry.message.startsWith('doctor')))
  assert.ok(body.entries.every((entry) => typeof entry.at === 'string'))
})

test('auth status reports the CLI account', async () => {
  const response = await fetch(`${baseUrl}/v1/auth/status`, { headers: auth() })
  assert.equal(response.status, 200)
  const body = await response.json()
  assert.equal(body.installed, true)
  assert.equal(body.signedIn, true)
  assert.equal(body.user.email, 'dev@example.com')
})

test('sign-in returns the browser URL Freebuff issued', async () => {
  const started = await fetch(`${baseUrl}/v1/auth/login`, {
    method: 'POST',
    headers: auth({ 'content-type': 'application/json' }),
    body: '{}',
  })
  assert.equal(started.status, 200)
  const body = await started.json()
  assert.match(body.url, /^https:\/\/freebuff\.com\/login\?auth_code=/)

  await new Promise((resolve) => setTimeout(resolve, 300))
  const status = await (await fetch(`${baseUrl}/v1/auth/login/status`, { headers: auth() })).json()
  assert.equal(status.running, false)
  assert.equal(status.signedIn, true)
})

test('the model catalog needs no API key', async () => {
  const response = await fetch(`${baseUrl}/v1/models`, {
    method: 'POST',
    headers: auth({ 'content-type': 'application/json' }),
    body: '{}',
  })
  assert.equal(response.status, 200)
  const body = await response.json()
  assert.equal(body.source, 'catalog')
  assert.equal(body.supportsModelSelection, true)
  assert.deepEqual(body.models, [{ id: 'row-1', handle: 'row-1', displayName: 'DeepSeek Flash' }])
})

test('a turn with no key runs on the CLI and streams its events', async () => {
  const response = await fetch(`${baseUrl}/v1/runs`, {
    method: 'POST',
    headers: auth({ 'content-type': 'application/json' }),
    body: JSON.stringify({ sessionId: 'chat-1', prompt: 'hi', cwd: workspace }),
  })
  assert.equal(response.status, 200)
  const text = await response.text()
  assert.match(text, /event: run_started/)
  assert.match(text, /"type":"text","text":"hello from the CLI"/)
  assert.match(text, /event: run_finished/)
  assert.match(text, /"cancelled":false/)
})

test('a model-locked admission names the session and the next step', async () => {
  const response = await fetch(`${baseUrl}/v1/runs`, {
    method: 'POST',
    headers: auth({ 'content-type': 'application/json' }),
    body: JSON.stringify({ sessionId: 'chat-locked', prompt: 'session-locked', cwd: workspace }),
  })
  assert.equal(response.status, 200)
  const text = await response.text()
  assert.match(text, /event: run_error/)
  assert.match(text, /already in a session on deepseek\/deepseek-v4-flash/)
  assert.match(text, /switch to z-ai\/glm-5.3-flash/)
  assert.doesNotMatch(text, /could not start a session \(model_locked\)/)
})

test('signing out clears the CLI account', async () => {
  const response = await fetch(`${baseUrl}/v1/auth/logout`, {
    method: 'POST',
    headers: auth({ 'content-type': 'application/json' }),
    body: '{}',
  })
  assert.equal(response.status, 200)
  assert.deepEqual(await response.json(), { signedIn: false })
})

test('a run without the CLI installed says how to install it', async () => {
  const bare = createServer({
    token: TOKEN,
    apiBase: 'http://127.0.0.1:1',
    workspaceRoots: [workspace],
    stateDir: path.join(root, 'sessions2'),
    cliDir: path.join(root, 'missing'),
  })
  await new Promise((resolve) => bare.listen(0, '127.0.0.1', resolve))
  const url = `http://127.0.0.1:${bare.address().port}`
  try {
    const status = await (await fetch(`${url}/v1/auth/status`, { headers: auth() })).json()
    assert.equal(status.installed, false)
    const response = await fetch(`${url}/v1/runs`, {
      method: 'POST',
      headers: auth({ 'content-type': 'application/json' }),
      body: JSON.stringify({ sessionId: 'chat-2', prompt: 'hi', cwd: workspace }),
    })
    assert.equal(response.status, 200)
    const text = await response.text()
    assert.match(text, /event: run_error/)
    assert.match(text, /Install it in Settings/)
  } finally {
    bare.close()
  }
})
