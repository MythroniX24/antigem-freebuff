/**
 * The Freebuff model catalog, read from the backend at request time.
 *
 * There is NO compiled-in model list here on purpose. Two sources are tried,
 * both official endpoints used by Freebuff's own clients:
 *
 *  1. `GET {base}/api/v1/freebuff/models` — the server-driven catalog that the
 *     Freebuff CLI and Desktop render (docs/freebuff-model-catalog.md in the
 *     Freebuff repository). Rows carry a per-account, expiring `handle` that is
 *     what actually selects a model on the wire.
 *  2. `GET {base}/v1/models` — the OpenAI-compatible listing of the developer
 *     API at https://freebuff.com/api/v1/paid.
 *
 * The answer records which source produced it so the UI can tell the user what
 * they are looking at. When neither answers, the caller gets an error; the UI
 * then shows "no models" rather than inventing a list.
 */
import { AuthError, HostError } from './errors.mjs'

/** Header the Freebuff CLI sends so the server answers in catalog mode. */
const CATALOG_PROTOCOL_HEADER = 'x-freebuff-catalog-protocol'
const CATALOG_PROTOCOL_VERSION = '1'
const CATALOG_PATH = '/api/v1/freebuff/models'
const DEFAULT_TIMEOUT_MS = 15_000

/**
 * @typedef {object} CatalogModel
 * @property {string} id stable key to persist (the row's `key`, or a plain id)
 * @property {string} handle what to send when running (handle, or plain id)
 * @property {string} displayName
 * @property {string} tagline
 * @property {boolean} multimodal
 * @property {boolean} premium
 * @property {string[]} badges human-readable pills
 * @property {string} [availability]
 */

/**
 * @param {string} baseUrl
 * @param {string} apiKey
 * @param {{fetchImpl?: typeof fetch, timeoutMs?: number}} [opts]
 * @returns {Promise<{source: 'catalog'|'openai', models: CatalogModel[], refreshAt: string|null}>}
 */
export async function fetchCatalog(baseUrl, apiKey, opts = {}) {
  const fetchImpl = opts.fetchImpl ?? fetch
  const timeoutMs = opts.timeoutMs ?? DEFAULT_TIMEOUT_MS
  const errors = []
  for (const source of /** @type {const} */ (['catalog', 'openai'])) {
    try {
      const models =
        source === 'catalog'
          ? await fetchFreebuffCatalog(baseUrl, apiKey, fetchImpl, timeoutMs)
          : await fetchOpenAiModels(baseUrl, apiKey, fetchImpl, timeoutMs)
      if (models.length > 0) {
        return { source, models, refreshAt: null }
      }
      errors.push(`${source}: empty catalog`)
    } catch (error) {
      if (error instanceof AuthError) throw error
      errors.push(`${source}: ${error instanceof Error ? error.message : String(error)}`)
    }
  }
  throw new HostError(
    `Freebuff did not return a model list (${errors.join('; ')}).`,
    502,
    'catalog_unavailable',
  )
}

async function fetchFreebuffCatalog(baseUrl, apiKey, fetchImpl, timeoutMs) {
  const response = await request(fetchImpl, `${baseUrl}${CATALOG_PATH}`, apiKey, {
    [CATALOG_PROTOCOL_HEADER]: CATALOG_PROTOCOL_VERSION,
  }, timeoutMs)
  if (response.status === 401 || response.status === 403) {
    throw new AuthError()
  }
  if (!response.ok) {
    throw new Error(`HTTP ${response.status}`)
  }
  const body = await response.json()
  const rows = Array.isArray(body?.models) ? body.models : []
  const models = rows.map(normalizeCatalogRow).filter(Boolean)
  models.refreshAt = typeof body?.refreshAt === 'string' ? body.refreshAt : null
  return models
}

async function fetchOpenAiModels(baseUrl, apiKey, fetchImpl, timeoutMs) {
  const response = await request(fetchImpl, `${baseUrl}/v1/models`, apiKey, {}, timeoutMs)
  if (response.status === 401 || response.status === 403) {
    throw new AuthError()
  }
  if (!response.ok) {
    throw new Error(`HTTP ${response.status}`)
  }
  const body = await response.json()
  const rows = Array.isArray(body?.data) ? body.data : []
  return rows
    .filter((row) => typeof row?.id === 'string' && row.id.length > 0)
    .map((row) => ({
      id: row.id,
      handle: row.id,
      displayName: typeof row?.name === 'string' && row.name ? row.name : row.id,
      tagline: '',
      multimodal: false,
      premium: false,
      badges: [],
    }))
}

/**
 * One server catalog row. `key` is what a client persists; `handle` is what it
 * sends. See common/src/types/freebuff-model-catalog.ts in the Freebuff repo.
 * @param {any} row
 * @returns {CatalogModel|null}
 */
function normalizeCatalogRow(row) {
  if (!row || typeof row !== 'object') return null
  const handle = typeof row.handle === 'string' ? row.handle : null
  const key = typeof row.key === 'string' ? row.key : handle
  if (!key || !handle) return null
  return {
    id: key,
    handle,
    displayName:
      typeof row.displayName === 'string' && row.displayName
        ? row.displayName
        : key,
    tagline: typeof row.tagline === 'string' ? row.tagline : '',
    multimodal: row.multimodal === true,
    premium: row.premium === true,
    badges: Array.isArray(row.badges)
      ? row.badges
          .map((badge) => (typeof badge?.label === 'string' ? badge.label : null))
          .filter(Boolean)
      : [],
    availability: typeof row.availability === 'string' ? row.availability : undefined,
  }
}

async function request(fetchImpl, url, apiKey, extraHeaders, timeoutMs) {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), timeoutMs)
  try {
    return await fetchImpl(url, {
      method: 'GET',
      headers: {
        authorization: `Bearer ${apiKey}`,
        accept: 'application/json',
        ...extraHeaders,
      },
      signal: controller.signal,
    })
  } finally {
    clearTimeout(timer)
  }
}

/**
 * Verify an API key by asking the backend who it belongs to. `/api/v1/me`
 * answers the Freebuff CLI's own sign-in; the developer API answers `/v1/me`
 * or models. Both are tried, and only a definite 401/403 means "bad key".
 *
 * @param {string} baseUrl
 * @param {string} apiKey
 * @param {{fetchImpl?: typeof fetch}} [opts]
 * @returns {Promise<{email: string|null, id: string|null}>}
 */
export async function verifyAccount(baseUrl, apiKey, opts = {}) {
  const fetchImpl = opts.fetchImpl ?? fetch
  if (typeof apiKey !== 'string' || apiKey.trim() === '') {
    throw new AuthError('Paste the API key from your Freebuff account.', 'missing_key')
  }
  const headers = { authorization: `Bearer ${apiKey}`, accept: 'application/json' }
  const attempts = [
    { url: `${baseUrl}/api/v1/me?fields=id,email`, parse: 'user' },
    { url: `${baseUrl}/v1/me`, parse: 'user' },
    { url: `${baseUrl}/v1/models`, parse: 'models' },
  ]
  let sawNetworkFailure = false
  for (const attempt of attempts) {
    try {
      const response = await fetchImpl(attempt.url, { headers })
      if (response.status === 401 || response.status === 403) {
        throw new AuthError()
      }
      if (!response.ok) continue
      if (attempt.parse === 'models') {
        return { email: null, id: null }
      }
      const body = await response.json().catch(() => null)
      const user = body?.user ?? body
      const email = typeof user?.email === 'string' ? user.email : null
      const id = typeof user?.id === 'string' ? user.id : null
      return { email, id }
    } catch (error) {
      if (error instanceof AuthError) throw error
      sawNetworkFailure = true
    }
  }
  throw new HostError(
    sawNetworkFailure
      ? 'Could not reach Freebuff. Check the connection and try again.'
      : 'Freebuff did not accept this API key.',
    502,
    'account_unreachable',
  )
}
