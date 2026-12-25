/// 后端统一错误体（backend `common/ApiError`）：`{"error":"<code>","message":"..."}`。
export interface ApiErrorBody {
  error: string;
  message: string;
}

/// 调用后端失败时抛出的错误：保留 HTTP 状态码与后端错误码，供视图分支处理。
export class ApiError extends Error {
  readonly status: number;
  readonly code: string;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
  }
}

export interface JsonRequest {
  method?: 'GET' | 'POST' | 'PUT' | 'DELETE';
  body?: unknown;
  headers?: Record<string, string>;
  signal?: AbortSignal;
}

export interface BytesRequest {
  headers?: Record<string, string>;
  signal?: AbortSignal;
}

async function toApiError(response: Response): Promise<ApiError> {
  let code = 'unknown_error';
  let message = `请求失败（HTTP ${response.status}）`;
  try {
    const body = (await response.json()) as Partial<ApiErrorBody> | null;
    if (typeof body?.error === 'string') code = body.error;
    if (typeof body?.message === 'string') message = body.message;
  } catch {
    // 响应体不是 JSON（例如反向代理返回的 HTML 错误页）：保留默认文案。
  }
  return new ApiError(response.status, code, message);
}

/// 调用后端 JSON 接口；成功返回解析后的 JSON，失败抛出 {@link ApiError}。
export async function requestJson<T>(path: string, options: JsonRequest = {}): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json', ...options.headers };
  const hasBody = options.body !== undefined;
  if (hasBody && !Object.keys(headers).some((name) => name.toLowerCase() === 'content-type')) {
    headers['Content-Type'] = 'application/json';
  }
  const response = await fetch(path, {
    method: options.method ?? (hasBody ? 'POST' : 'GET'),
    headers,
    credentials: 'same-origin',
    body: hasBody ? JSON.stringify(options.body) : undefined,
    signal: options.signal,
  });
  if (!response.ok) throw await toApiError(response);
  if (response.status === 204) return undefined as T;
  const text = await response.text();
  if (text.length === 0) return undefined as T;
  return JSON.parse(text) as T;
}

/// 读取接口返回的原始字节（例如版本内容）；失败时抛出 {@link ApiError}。
export async function requestBytes(path: string, options: BytesRequest = {}): Promise<Uint8Array> {
  const response = await fetch(path, {
    method: 'GET',
    headers: { Accept: 'application/octet-stream', ...options.headers },
    credentials: 'same-origin',
    signal: options.signal,
  });
  if (!response.ok) throw await toApiError(response);
  return new Uint8Array(await response.arrayBuffer());
}
