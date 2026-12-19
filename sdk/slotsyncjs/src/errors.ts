export interface SlotSyncErrorOptions {
  code?: string;
  status?: number;
  cause?: unknown;
}

/** Base class for every error raised by the SDK. */
export class SlotSyncError extends Error {
  readonly code: string | undefined;
  readonly status: number | undefined;

  constructor(message: string, options: SlotSyncErrorOptions = {}) {
    super(message, options.cause === undefined ? undefined : { cause: options.cause });
    this.name = new.target.name;
    this.code = options.code;
    this.status = options.status;
  }
}

/** 403 insufficient_scope: the token is valid but does not grant this cid's scope. */
export class ScopeDeniedError extends SlotSyncError {
  constructor(
    message = 'The access token does not grant the required scope for this cid.',
    options: SlotSyncErrorOptions = {},
  ) {
    super(message, { code: 'insufficient_scope', status: 403, ...options });
  }
}

/** 404 cid_not_found: the cid was deleted; the user must authorize again. */
export class CidDeletedError extends SlotSyncError {
  constructor(
    message = 'The client namespace (cid) no longer exists. Re-authorize to recreate it.',
    options: SlotSyncErrorOptions = {},
  ) {
    super(message, { code: 'cid_not_found', status: 404, ...options });
  }
}

/** 429 rate_limited. retryAfter is in seconds (0 when the header is absent). */
export class RateLimitedError extends SlotSyncError {
  readonly retryAfter: number;

  constructor(
    retryAfter: number,
    message = 'Rate limited by SlotSync.',
    options: SlotSyncErrorOptions = {},
  ) {
    super(message, { code: 'rate_limited', status: 429, ...options });
    this.retryAfter = retryAfter;
  }
}

/** Fetch failed before a response was received (offline, DNS, TLS, CORS, ...). */
export class NetworkError extends SlotSyncError {
  constructor(message = 'Network request failed.', options: SlotSyncErrorOptions = {}) {
    super(message, { code: 'network_error', ...options });
  }
}

/**
 * Throw this from a conditional callback to stop without writing or deleting.
 *
 * It is a control-flow signal, not an SDK failure: `putConditional` /
 * `deleteConditional` resolve normally when they catch it.
 */
export class ConvergedError extends Error {
  constructor(message = 'Conditional callback converged; nothing was written.') {
    super(message);
    this.name = new.target.name;
  }
}
