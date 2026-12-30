import {
  CidDeletedError,
  NetworkError,
  RateLimitedError,
  ScopeDeniedError,
  SlotSyncError,
} from './errors.js';
import type {
  IntegrityMetadata,
  Policy,
  ShareAudit,
  ShareInput,
  SharedCid,
  SlotListResponse,
} from './types.js';
import { parseVersionToken, type VersionRef, versionToken } from './version.js';

export interface HttpClientOptions {
  baseUrl: string;
  cid: string;
  owner?: string;
  getAccessToken: () => Promise<string | null>;
  refreshAccessToken: () => Promise<boolean>;
  /** Injected-token mode: never refresh; report 401 to the host app. */
  isInjected?: boolean;
  onScopeDenied?: (error: ScopeDeniedError) => void;
  onCidDeleted?: (error: CidDeletedError) => void | Promise<void>;
  onInjectedAuthRejected?: (error: SlotSyncError) => void;
  /** Non-browser UA product token (#33); browsers leave this unset. */
  userAgent?: string;
}

interface RequestOptions {
  /** Return null for 404 slot_not_found instead of throwing. */
  allowSlotNotFound?: boolean;
  /** Return the 304 response instead of throwing. */
  allowNotModified?: boolean;
}

/** Preconditions attached to a PUT / DELETE (issue #68). Absent = blind write. */
export interface WriteConditions {
  ifMatch?: string;
  ifNoneMatch?: string;
}

function writeConditionHeaders(conditions?: WriteConditions): Record<string, string> {
  const headers: Record<string, string> = {};
  if (conditions?.ifMatch) headers['If-Match'] = conditions.ifMatch;
  if (conditions?.ifNoneMatch) headers['If-None-Match'] = conditions.ifNoneMatch;
  return headers;
}

/** Outcome of a single-slot read: value, not-modified, or absent. */
export type SlotRead =
  | { notModified: true }
  | { notModified: false; value: Uint8Array; version: VersionRef; sha256?: string; actor?: string }
  | null;

/** Delta read outcome (issue #18): `304`, a `zstd-patch`, or a `full` body. */
export interface PatchResponse {
  notModified: boolean;
  encoding?: string;
  valueVersion?: VersionRef;
  body?: Uint8Array;
}

/** The current base checkpoint (issue #18). */
export interface CheckpointResponse {
  version: VersionRef;
  body: Uint8Array;
}

interface ErrorBody {
  error?: unknown;
  message?: unknown;
}

function encodeSegment(value: string): string {
  return encodeURIComponent(value);
}

function parseRetryAfter(value: string | null): number {
  if (!value) return 0;
  const seconds = Number(value);
  if (Number.isFinite(seconds) && seconds >= 0) return seconds;
  const date = Date.parse(value);
  if (!Number.isNaN(date)) return Math.max(0, (date - Date.now()) / 1000);
  return 0;
}

async function parseErrorResponse(response: Response): Promise<SlotSyncError> {
  let code: string | undefined;
  let message: string | undefined;

  try {
    const body = (await response.json()) as ErrorBody;
    if (typeof body.error === 'string') code = body.error;
    if (typeof body.message === 'string') message = body.message;
  } catch {
    // Not every proxy/error page returns the unified JSON body.
  }

  const text = message ?? response.statusText ?? 'SlotSync request failed';

  if (response.status === 403) {
    return new ScopeDeniedError(text, { code: code ?? 'insufficient_scope' });
  }
  if (response.status === 404 && code === 'cid_not_found') {
    return new CidDeletedError(text);
  }
  if (response.status === 429) {
    return new RateLimitedError(parseRetryAfter(response.headers.get('Retry-After')), text);
  }
  return new SlotSyncError(text, { code, status: response.status });
}

export class HttpClient {
  private readonly options: HttpClientOptions;

  constructor(options: HttpClientOptions) {
    this.options = options;
  }

  async getSlot(sid: string, etag?: string): Promise<SlotRead> {
    const headers: Record<string, string> = {};
    if (etag) headers['If-None-Match'] = etag;
    const response = await this.request(
      `/dp/v1/clients/${encodeSegment(this.options.cid)}/slots/${encodeSegment(sid)}`,
      { method: 'GET', headers },
      { allowSlotNotFound: true, allowNotModified: true },
    );
    if (!response) return null;
    if (response.status === 304) return { notModified: true };

    return {
      notModified: false,
      value: new Uint8Array(await response.arrayBuffer()),
      version: parseVersionToken(response.headers.get('ETag')),
      sha256: response.headers.get('X-Slot-SHA256') ?? undefined,
      actor: response.headers.get('X-Actor') ?? undefined,
    };
  }

  async putSlot(sid: string, value: Uint8Array, conditions?: WriteConditions): Promise<VersionRef> {
    // Copy into a plain ArrayBuffer: TS 5.9's DOM BodyInit no longer accepts
    // Uint8Array<ArrayBufferLike> directly.
    const payload = new ArrayBuffer(value.byteLength);
    new Uint8Array(payload).set(value);

    const response = await this.request(
      `/dp/v1/clients/${encodeSegment(this.options.cid)}/slots/${encodeSegment(sid)}`,
      {
        method: 'PUT',
        headers: { 'Content-Type': 'application/octet-stream', ...writeConditionHeaders(conditions) },
        body: payload,
      },
    );

    if (!response) throw new SlotSyncError('Unexpected empty response from PUT.', { code: 'invalid_response' });

    const body = (await response.json().catch(() => null)) as {
      version?: unknown;
      incarnation?: unknown;
    } | null;
    const version = body?.version;
    const incarnation = body?.incarnation;
    if (typeof version !== 'number' || !Number.isInteger(version)) {
      throw new SlotSyncError('PUT response is missing a numeric version.', { code: 'invalid_response' });
    }
    return {
      version,
      incarnation: typeof incarnation === 'number' && Number.isInteger(incarnation) ? incarnation : 0,
    };
  }

  async deleteSlot(sid: string, conditions?: WriteConditions): Promise<void> {
    await this.request(
      `/dp/v1/clients/${encodeSegment(this.options.cid)}/slots/${encodeSegment(sid)}`,
      { method: 'DELETE', headers: writeConditionHeaders(conditions) },
      // Deleting an already-deleted slot is a successful convergence.
      { allowSlotNotFound: true },
    );
  }

  async listSlots(range?: { start: number; end: number }): Promise<SlotListResponse> {
    let path = `/dp/v1/clients/${encodeSegment(this.options.cid)}/slots`;
    if (range) {
      const query = new URLSearchParams({ start: String(range.start), end: String(range.end) });
      path += `?${query.toString()}`;
    }

    const response = await this.request(path, { method: 'GET' });
    if (!response) throw new SlotSyncError('Unexpected empty list response.', { code: 'invalid_response' });
    return (await response.json()) as SlotListResponse;
  }

  async getPolicy(): Promise<Policy> {
    const response = await this.request(
      `/dp/v1/clients/${encodeSegment(this.options.cid)}/policy`,
      { method: 'GET' },
    );
    if (!response) throw new SlotSyncError('Unexpected empty policy response.', { code: 'invalid_response' });
    return (await response.json()) as Policy;
  }

  /** Open the metadata change stream (SSE). The caller owns the body reader. */
  async openChangeStream(): Promise<Response> {
    const response = await this.request(
      `/dp/v1/clients/${encodeSegment(this.options.cid)}/events`,
      { method: 'GET', headers: { Accept: 'text/event-stream' } },
    );
    if (!response) throw new SlotSyncError('Unexpected empty stream response.', { code: 'invalid_response' });
    return response;
  }

  /** Delta read (issue #18). The caller applies a `zstd-patch` to its checkpoint. */
  async patchSlot(sid: string, base: VersionRef, current: VersionRef): Promise<PatchResponse> {
    const path =
      `/dp/v1/clients/${encodeSegment(this.options.cid)}/slots/${encodeSegment(sid)}/patch`
      + `?base=${encodeURIComponent(versionToken(base))}&current=${encodeURIComponent(versionToken(current))}`;
    const response = await this.request(path, { method: 'GET' }, { allowNotModified: true });
    if (!response) throw new SlotSyncError('Unexpected empty patch response.', { code: 'invalid_response' });
    if (response.status === 304) return { notModified: true };
    return {
      notModified: false,
      encoding: response.headers.get('X-Encoding') ?? 'full',
      valueVersion: parseVersionToken(response.headers.get('X-Value-Version')),
      body: new Uint8Array(await response.arrayBuffer()),
    };
  }

  /** Current base checkpoint (issue #18); null when the slot has none yet. */
  async checkpointSlot(sid: string): Promise<CheckpointResponse | null> {
    const response = await this.request(
      `/dp/v1/clients/${encodeSegment(this.options.cid)}/slots/${encodeSegment(sid)}/checkpoint`,
      { method: 'GET' },
    );
    if (!response) throw new SlotSyncError('Unexpected empty checkpoint response.', { code: 'invalid_response' });
    if (response.status === 204) return null;
    return {
      version: parseVersionToken(response.headers.get('X-Version')),
      body: new Uint8Array(await response.arrayBuffer()),
    };
  }

  async getIntegrity(sid: string, version?: number): Promise<IntegrityMetadata> {
    const suffix = version === undefined ? '' : `?version=${encodeURIComponent(String(version))}`;
    const response = await this.request(
      `/dp/v1/clients/${encodeSegment(this.options.cid)}/slots/${encodeSegment(sid)}/integrity${suffix}`,
      { method: 'GET' },
    );
    if (!response) throw new SlotSyncError('Unexpected empty integrity response.', { code: 'invalid_response' });
    return (await response.json()) as IntegrityMetadata;
  }

  async sharedWithMe(): Promise<SharedCid[]> {
    const response = await this.request('/dp/v1/shared', { method: 'GET' });
    if (!response) throw new SlotSyncError('Unexpected empty sharing response.', { code: 'invalid_response' });
    return (await response.json()) as SharedCid[];
  }

  async listShares(): Promise<SharedCid[]> {
    const response = await this.request(
      `/dp/v1/clients/${encodeSegment(this.options.cid)}/shares`, { method: 'GET' });
    if (!response) throw new SlotSyncError('Unexpected empty sharing response.', { code: 'invalid_response' });
    return (await response.json()) as SharedCid[];
  }

  async grantShare(input: ShareInput): Promise<SharedCid> {
    const response = await this.request(
      `/dp/v1/clients/${encodeSegment(this.options.cid)}/shares`,
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          email: input.email,
          client_id: input.clientId ?? '',
          sid_prefix: input.sidPrefix ?? '',
          read: input.read ?? false,
          write: input.write ?? false,
          delete: input.delete ?? false,
        }),
      },
    );
    if (!response) throw new SlotSyncError('Unexpected empty grant response.', { code: 'invalid_response' });
    return (await response.json()) as SharedCid;
  }

  async revokeShare(shareId: string): Promise<void> {
    await this.request(
      `/dp/v1/clients/${encodeSegment(this.options.cid)}/shares/${encodeSegment(shareId)}`,
      { method: 'DELETE' },
    );
  }

  async shareAudit(): Promise<ShareAudit[]> {
    const response = await this.request(
      `/dp/v1/clients/${encodeSegment(this.options.cid)}/shares/audit`, { method: 'GET' });
    if (!response) throw new SlotSyncError('Unexpected empty audit response.', { code: 'invalid_response' });
    return (await response.json()) as ShareAudit[];
  }

  private async request(
    path: string,
    init: RequestInit,
    options: RequestOptions = {},
  ): Promise<Response | null> {
    return this.execute(path, init, options, true);
  }

  private async execute(
    path: string,
    init: RequestInit,
    options: RequestOptions,
    retryOn401: boolean,
  ): Promise<Response | null> {
    const token = await this.options.getAccessToken();
    if (!token) {
      throw new SlotSyncError('Not authenticated. Call auth.login() first.', {
        code: 'not_authenticated',
        status: 401,
      });
    }

    const headers = new Headers(init.headers);
    headers.set('Authorization', `Bearer ${token}`);
    if (this.options.owner) headers.set('X-SlotSync-Owner', this.options.owner);
    if (this.options.userAgent) headers.set('User-Agent', this.options.userAgent);

    let response: Response;
    try {
      response = await fetch(this.options.baseUrl + path, {
        ...init,
        headers,
        cache: 'no-store',
      });
    } catch (cause) {
      throw new NetworkError('Network request failed.', { cause });
    }

    if (response.status === 401) {
      if (this.options.isInjected) {
        const error = await parseErrorResponse(response);
        this.options.onInjectedAuthRejected?.(error);
        throw error;
      }

      if (retryOn401 && (await this.options.refreshAccessToken())) {
        return this.execute(path, init, options, false);
      }

      throw await parseErrorResponse(response);
    }

    if (response.ok) return response;
    if (response.status === 304 && options.allowNotModified) return response;

    const error = await parseErrorResponse(response);
    if (error instanceof ScopeDeniedError) {
      this.options.onScopeDenied?.(error);
    } else if (error instanceof CidDeletedError) {
      await this.options.onCidDeleted?.(error);
    } else if (
      response.status === 404 &&
      error.code === 'slot_not_found' &&
      options.allowSlotNotFound
    ) {
      return null;
    }

    throw error;
  }
}
