/**
 * Errors the host turns into HTTP answers. Every message here is safe to show
 * to the user: no upstream body, token or stack trace is copied into it.
 */

export class HostError extends Error {
  /**
   * @param {string} message
   * @param {number} status
   * @param {string} code
   */
  constructor(message, status, code) {
    super(message)
    this.name = 'HostError'
    this.status = status
    this.code = code
  }
}

/** The caller's API key is missing, malformed or refused by the backend. */
export class AuthError extends HostError {
  constructor(message = 'Freebuff rejected this API key.', code = 'auth_failed') {
    super(message, 401, code)
    this.name = 'AuthError'
  }
}

/** A model the backend (or the caller) named is not in the catalog. */
export class ModelUnavailableError extends HostError {
  /** @param {string} message */
  constructor(message) {
    super(message, 404, 'model_unavailable')
    this.name = 'ModelUnavailableError'
  }
}

/** The requested working directory is outside the allowed workspace roots. */
export class WorkspaceError extends HostError {
  /** @param {string} message */
  constructor(message) {
    super(message, 403, 'workspace_not_allowed')
    this.name = 'WorkspaceError'
  }
}

/** Bad request body or missing field. */
export class RequestError extends HostError {
  /** @param {string} message */
  constructor(message) {
    super(message, 400, 'bad_request')
    this.name = 'RequestError'
  }
}
