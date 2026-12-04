/**
 * Session store: one run's continueable state per AntiGem conversation.
 *
 * The Freebuff SDK continues a conversation by handing the previous run's
 * `RunState` back to `run()`. AntiGem keeps the user-visible transcript itself
 * (its own chat database), so the host only has to keep this opaque state,
 * keyed by the conversation id the app sends.
 *
 * Files are written owner-only under the host's state directory. They contain
 * agent state, never the API key: the key is supplied per request by the app.
 */
import fs from 'node:fs'
import path from 'node:path'

export class SessionStore {
  /** @param {string} dir */
  constructor(dir) {
    this.dir = dir
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
  }

  /** @param {string} sessionId */
  pathFor(sessionId) {
    return path.join(this.dir, `${safeName(sessionId)}.json`)
  }

  /**
   * @param {string} sessionId
   * @returns {Promise<object|null>} the stored RunState, or null
   */
  async load(sessionId) {
    try {
      const raw = await fs.promises.readFile(this.pathFor(sessionId), 'utf8')
      const parsed = JSON.parse(raw)
      return parsed && typeof parsed === 'object' ? parsed : null
    } catch (error) {
      if (/** @type {NodeJS.ErrnoException} */ (error).code === 'ENOENT') {
        return null
      }
      return null
    }
  }

  /**
   * @param {string} sessionId
   * @param {object} state
   */
  async save(sessionId, state) {
    const target = this.pathFor(sessionId)
    const tmp = `${target}.${process.pid}.tmp`
    await fs.promises.writeFile(tmp, JSON.stringify(state), { mode: 0o600 })
    await fs.promises.rename(tmp, target)
  }

  /** @param {string} sessionId */
  async delete(sessionId) {
    try {
      await fs.promises.unlink(this.pathFor(sessionId))
    } catch (error) {
      if (/** @type {NodeJS.ErrnoException} */ (error).code !== 'ENOENT') throw error
    }
  }

  /** @returns {Promise<string[]>} */
  async list() {
    const entries = await fs.promises.readdir(this.dir).catch(() => [])
    return entries.filter((name) => name.endsWith('.json')).map((name) => name.slice(0, -5))
  }
}

/** Keeps a caller-supplied id from escaping the state directory. */
function safeName(id) {
  return String(id).replace(/[^A-Za-z0-9_-]/g, '_').slice(0, 120) || 'session'
}
