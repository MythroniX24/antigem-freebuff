/**
 * Interactive approval requests from the agent runtime.
 *
 * AntiGem owns the approval UI. The host raises a request, streams it to the
 * app as an `approval_request` event, and waits for the app to answer on
 * POST /v1/approvals/{id}. Nothing is allowed by default: a request that is not
 * answered in time, or whose connection goes away, is denied.
 */

/** How long an approval may stay pending before it is denied. */
export const APPROVAL_TIMEOUT_MS = 5 * 60_000

let counter = 0

export class Approvals {
  constructor() {
    /** @type {Map<string, {resolve: (decision: 'allow'|'deny') => void, timer: NodeJS.Timeout}>} */
    this.pending = new Map()
  }

  /**
   * Ask the app. Resolves 'allow' or 'deny'; never rejects, never hangs.
   * @param {string} title
   * @param {object} detail
   * @returns {Promise<'allow'|'deny'>}
   */
  request(title, detail) {
    const id = `ap${++counter}-${Date.now().toString(36)}`
    return new Promise((resolve) => {
      const timer = setTimeout(() => this.settle(id, 'deny'), APPROVAL_TIMEOUT_MS)
      timer.unref?.()
      this.pending.set(id, { resolve, timer })
      this.onRequest?.(id, title, detail)
    })
  }

  /**
   * @param {string} id
   * @param {'allow'|'deny'} decision
   * @returns {boolean} whether a request was waiting under that id
   */
  settle(id, decision) {
    const entry = this.pending.get(id)
    if (!entry) return false
    clearTimeout(entry.timer)
    this.pending.delete(id)
    entry.resolve(decision)
    return true
  }

  /** Deny everything still waiting (run cancelled or host stopping). */
  denyAll() {
    for (const id of [...this.pending.keys()]) this.settle(id, 'deny')
  }

  /** @param {(id: string, title: string, detail: object) => void} fn */
  setRequestHandler(fn) {
    this.onRequest = fn
  }
}
