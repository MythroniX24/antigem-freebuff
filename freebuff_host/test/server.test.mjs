import assert from 'node:assert/strict'
import fs from 'node:fs'
import http from 'node:http'
import os from 'node:os'
import path from 'node:path'
import { after, before, test } from 'node:test'

import { createServer } from '../src/server.mjs'
import { resolveWorkspace } from '../src/workspace.mjs'

const TOKEN = 'test-token'

/** A fake Freebuff backend: only the official endpoints the host calls. */
function startFakeBackend() {
  const server = http.createServer((req, res) => {
    const auth = req.headers.authorization ?? ''
    const json = (status, body) => {
      res.writeHead(status, { 'content-type': 'application/json' })
      res.end(JSON.stringify(body))
    }
    if (auth !== 'Bearer good-key') {
      return json(401, { error: 'bad key' })
    }
    if (req.url?.startsWith('/api/v1/me')) {
      return json(200, { id: 'u1', email: 'user@example.com' })
    }
    if (req.url?.startsWith('/api/v1/freebuff/models')) {
      return json(200, {
        refreshAt: '2026-12-04T00:00:00.000Z',
        models: [
          {
            key: 'row-1',
            handle: 'fbm1.abc',
            displayName: 'DeepSeek Flash',
            tagline: 'fast',
            multimodal: false,
            premium: false,
            badges: [{ kind: 'new', label: 'New' }],
          },
        ],
      })
    }
    if (req.url?.startsWith('/v1/models')) {
      return json(200, { data: [{ id: 'openai/gpt-x' }] })
    }
    return json(404, {})
  })
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => resolve(server))
  })
}

function readSse(body) {
  /** @type {{event: string, data: any}[]} */
  const events = []
  for (const block of body.split('\n\n')) {
    if (!block.trim()) continue
    const eventLine = block.split('\n').find((l) => l.startsWith('event: '))
    const dataLine = block.split('\n').find((l) => l.startsWith('data: '))
    if (!eventLine || !dataLine) continue
    events.push({
      event: eventLine.slice(7),
      data: JSON.parse(dataLine.slice(6)),
    })
  }
  return events
}

let backend
let workspace
let stateDir
let host
let baseUrl
/** What the runner stub was handed, so a test can check the turn's options. */
const seen = []

before(async () => {
  backend = await startFakeBackend()
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'fbhost-'))
  workspace = path.join(root, 'project')
  stateDir = path.join(root, 'state')
  fs.mkdirSync(workspace, { recursive: true })
  const skillsDir = path.join(root, 'skills')
  fs.mkdirSync(path.join(skillsDir, 'review'), { recursive: true })
  fs.writeFileSync(path.join(skillsDir, 'review', 'SKILL.md'), '# Review\n')
  const mcpFile = path.join(root, 'mcp.json')
  fs.writeFileSync(
    mcpFile,
    JSON.stringify({ mcpServers: { fs: { command: 'node', args: ['server.js'] } } }),
  )
  host = createServer({
    token: TOKEN,
    apiBase: `http://127.0.0.1:${backend.address().port}`,
    workspaceRoots: [workspace],
    stateDir,
    skillsDir,
    mcpFile,
    runner: async (req) => {
      seen.push({ costMode: req.costMode, skillsDir: req.skillsDir, mcpServers: req.mcpServers })
      req.emit({ type: 'start', messageHistoryLength: 0 })
      req.emit({ type: 'text', text: 'working' })
      if (req.prompt === 'approve me') {
        const decision = await req.approve('Run terminal command', {
          command: 'echo hi',
        })
        req.emit({ type: 'tool_result', toolName: 'run_terminal_command', decision })
      }
      if (req.prompt === 'hang') {
        await new Promise((resolve) => req.signal.addEventListener('abort', resolve))
        return { output: 'cancelled' }
      }
      return { output: `done:${req.prompt}`, echo: req.previousRun ?? null }
    },
  })
  await new Promise((resolve) => host.listen(0, '127.0.0.1', resolve))
  baseUrl = `http://127.0.0.1:${host.address().port}`
})

after(() => {
  host?.close()
  backend?.close()
})

async function post(pathname, body, { token = TOKEN } = {}) {
  return fetch(`${baseUrl}${pathname}`, {
    method: 'POST',
    headers: {
      'content-type': 'application/json',
      ...(token ? { 'x-antigem-token': token } : {}),
    },
    body: JSON.stringify(body ?? {}),
  })
}

test('health answers without a token', async () => {
  const response = await fetch(`${baseUrl}/health`)
  assert.equal(response.status, 200)
  const body = await response.json()
  assert.equal(body.ok, true)
})

test('every other route needs the bridge token', async () => {
  const response = await post('/v1/models', { apiKey: 'good-key' }, { token: '' })
  assert.equal(response.status, 401)
})

test('account verification reports the signed-in account', async () => {
  const response = await post('/v1/account/verify', { apiKey: 'good-key' })
  assert.equal(response.status, 200)
  assert.deepEqual(await response.json(), { email: 'user@example.com', id: 'u1' })
})

test('a refused key is an auth error, not a generic failure', async () => {
  const response = await post('/v1/account/verify', { apiKey: 'bad-key' })
  assert.equal(response.status, 401)
  assert.equal((await response.json()).code, 'auth_failed')
})

test('the catalog comes from the server, with handles', async () => {
  const response = await post('/v1/models', { apiKey: 'good-key' })
  assert.equal(response.status, 200)
  const body = await response.json()
  assert.equal(body.source, 'catalog')
  assert.equal(body.supportsModelSelection, true)
  assert.equal(body.models.length, 1)
  assert.equal(body.models[0].handle, 'fbm1.abc')
  assert.deepEqual(body.models[0].badges, ['New'])
})

test('a run streams structured events and keeps the session state', async () => {
  const response = await post('/v1/runs', {
    apiKey: 'good-key',
    sessionId: 'conv-1',
    prompt: 'first',
    cwd: workspace,
  })
  assert.equal(response.status, 200)
  const events = readSse(await response.text())
  assert.deepEqual(
    events.map((e) => e.event),
    ['run_started', 'agent_event', 'agent_event', 'run_state', 'run_finished'],
  )
  assert.equal(events[1].data.type, 'start')
  assert.equal(events[4].data.output, 'done:first')
  assert.ok(fs.existsSync(path.join(stateDir, 'conv-1.json')))
})

test('the next turn continues from the stored run state', async () => {
  const response = await post('/v1/runs', {
    apiKey: 'good-key',
    sessionId: 'conv-1',
    prompt: 'second',
    cwd: workspace,
  })
  const events = readSse(await response.text())
  const state = events.find((e) => e.event === 'run_state')?.data.state
  assert.deepEqual(state.echo, { output: 'done:first', echo: null })
})

test('a turn carries the chosen effort, skills folder and MCP servers', async () => {
  const response = await post('/v1/runs', {
    apiKey: 'good-key',
    sessionId: 'conv-options',
    prompt: 'options',
    cwd: workspace,
    effort: 'max',
  })
  assert.equal(response.status, 200)
  await response.text()
  const last = seen[seen.length - 1]
  assert.equal(last.costMode, 'max')
  assert.ok(last.skillsDir.endsWith('/skills'))
  assert.deepEqual(last.mcpServers, { fs: { command: 'node', args: ['server.js'] } })
})

test('an unknown effort falls back to the engine default', async () => {
  const response = await post('/v1/runs', {
    apiKey: 'good-key',
    sessionId: 'conv-options-2',
    prompt: 'options again',
    cwd: workspace,
    effort: 'turbo',
  })
  assert.equal(response.status, 200)
  await response.text()
  assert.equal(seen[seen.length - 1].costMode, undefined)
})

test('a run outside the allowed workspace is refused', async () => {
  const response = await post('/v1/runs', {
    apiKey: 'good-key',
    sessionId: 'conv-2',
    prompt: 'escape',
    cwd: path.dirname(workspace),
  })
  assert.equal(response.status, 403)
  assert.equal((await response.json()).code, 'workspace_not_allowed')
})

test('cancel aborts a running turn and says so', async () => {
  const pending = post('/v1/runs', {
    apiKey: 'good-key',
    sessionId: 'conv-3',
    prompt: 'hang',
    cwd: workspace,
  })
  await new Promise((resolve) => setTimeout(resolve, 150))
  const cancel = await post('/v1/runs/conv-3/cancel', {})
  assert.equal(cancel.status, 200)
  const events = readSse(await (await pending).text())
  const finished = events.find((e) => e.event === 'run_finished')
  assert.equal(finished.data.cancelled, true)
  await new Promise((resolve) => setTimeout(resolve, 50))
  assert.equal(fs.existsSync(path.join(stateDir, 'conv-3.json')), false)
})

test('an approval reaches the app and allows the tool when accepted', async () => {
  const pending = post('/v1/runs', {
    apiKey: 'good-key',
    sessionId: 'conv-4',
    prompt: 'approve me',
    cwd: workspace,
  })
  // Poll until the approval event is on the wire.
  let approvalId
  const reader = (await pending).body.getReader()
  let text = ''
  while (!approvalId) {
    const { value, done } = await reader.read()
    if (done) break
    text += new TextDecoder().decode(value)
    const match = text.match(/event: approval_request\ndata: (\{.*\})/)
    if (match) approvalId = JSON.parse(match[1]).id
    if (!approvalId) await new Promise((resolve) => setTimeout(resolve, 20))
  }
  assert.ok(approvalId, 'the app should receive an approval request')
  const decision = await post(`/v1/approvals/${approvalId}`, { decision: 'allow' })
  assert.equal(decision.status, 200)
  const rest = await new Response(
    new ReadableStream({
      pull(controller) {
        return reader.read().then(({ value, done }) => {
          if (done) controller.close()
          else controller.enqueue(value)
        })
      },
    }),
  ).text()
  const events = readSse(text + rest)
  const result = events.find((e) => e.data?.toolName === 'run_terminal_command')
  assert.equal(result.data.decision, 'allow')
})

test('a session can be deleted', async () => {
  const response = await fetch(`${baseUrl}/v1/sessions/conv-1`, {
    method: 'DELETE',
    headers: { 'x-antigem-token': TOKEN },
  })
  assert.equal(response.status, 200)
  assert.equal(fs.existsSync(path.join(stateDir, 'conv-1.json')), false)
})

test('workspace resolution refuses a sibling with the same prefix', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'fbws-'))
  const allowed = path.join(root, 'proj')
  const sibling = path.join(root, 'proj-evil')
  fs.mkdirSync(allowed)
  fs.mkdirSync(sibling)
  assert.throws(() => resolveWorkspace(sibling, [allowed]), /outside/)
  assert.equal(resolveWorkspace(allowed, [allowed]), fs.realpathSync(allowed))
})
