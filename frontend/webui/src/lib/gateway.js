export const gatewayConfig = {
  live: import.meta.env.VITE_SLOTSYNC_LIVE === 'true',
  clientId: import.meta.env.VITE_SLOTSYNC_CLIENT_ID || '98pu3bef66ace51l.webui.slotsync.bcw2.top',
  redirectUri: import.meta.env.VITE_SLOTSYNC_REDIRECT_URI || 'http://127.0.0.1:5173/oauth/callback',
  origin: window.location.origin
};

export class GatewayError extends Error {
  constructor(message, status, code) {
    super(message);
    this.name = 'GatewayError';
    this.status = status;
    this.code = code;
  }
}

export async function cp(path, options = {}) {
  const headers = new Headers(options.headers || {});
  if (options.body !== undefined && !headers.has('Content-Type')) headers.set('Content-Type', 'application/json');
  const response = await fetch(`/cp/v1${path}`, {
    ...options,
    headers,
    credentials: 'include',
    body: options.body === undefined || typeof options.body === 'string' ? options.body : JSON.stringify(options.body)
  });
  if (!response.ok) {
    let error = {};
    try { error = await response.json(); } catch {}
    throw new GatewayError(error.message || `服务请求失败（${response.status}）`, response.status, error.error);
  }
  if (response.status === 204) return null;
  const text = await response.text();
  return text ? JSON.parse(text) : null;
}

export async function getAll(path, key) {
  const first = await cp(path);
  const total = Number(first?.total ?? 0);
  if (!total) return [];
  const separator = path.includes('?') ? '&' : '?';
  const all = await cp(`${path}${separator}start=0&end=${total}`);
  return all?.[key] || [];
}
