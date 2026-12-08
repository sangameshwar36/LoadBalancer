import type { ApiErrorBody } from './types';

export const API_BASE_URL = (import.meta.env.VITE_API_BASE_URL ?? 'http://localhost:8080').replace(/\/+$/, '');

const TOKEN_KEY = 'smartlb.token';

export const tokenStore = {
  get: (): string | null => localStorage.getItem(TOKEN_KEY),
  set: (token: string) => localStorage.setItem(TOKEN_KEY, token),
  clear: () => localStorage.removeItem(TOKEN_KEY),
};

/** Error thrown for any non-2xx answer (or a network failure, status 0). */
export class ApiError extends Error {
  readonly status: number;
  readonly fieldErrors: Record<string, string>;

  constructor(status: number, message: string, fieldErrors: Record<string, string> = {}) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.fieldErrors = fieldErrors;
  }
}

// ------------------------------------------------------------------ gateway connectivity

/** Statuses a reverse proxy / load balancer in front of the gateway returns while the gateway is down. */
const GATEWAY_DOWN_STATUSES = new Set([502, 503, 504]);

type ConnectivityListener = (reachable: boolean) => void;
const connectivityListeners = new Set<ConnectivityListener>();
let gatewayReachable = true;

/** Whether the last request reached backend-gateway (false after a network error or a 502/503/504). */
export function isGatewayReachable(): boolean {
  return gatewayReachable;
}

/** Subscribe to reachable/unreachable transitions. Returns the unsubscribe function. */
export function onGatewayConnectivity(listener: ConnectivityListener): () => void {
  connectivityListeners.add(listener);
  return () => {
    connectivityListeners.delete(listener);
  };
}

function setGatewayReachable(reachable: boolean) {
  if (reachable === gatewayReachable) return;
  gatewayReachable = reachable;
  connectivityListeners.forEach((l) => l(reachable));
}

/** Lightweight public probe used by the "gateway unreachable" banner to detect recovery. */
export async function pingGateway(signal?: AbortSignal): Promise<boolean> {
  try {
    const res = await fetch(`${API_BASE_URL}/actuator/health`, { headers: { Accept: 'application/json' }, signal });
    const ok = !GATEWAY_DOWN_STATUSES.has(res.status);
    setGatewayReachable(ok);
    return ok;
  } catch (e) {
    if (e instanceof DOMException && e.name === 'AbortError') throw e;
    setGatewayReachable(false);
    return false;
  }
}

type UnauthorizedHandler = () => void;
let onUnauthorized: UnauthorizedHandler | null = null;

/** Called when an authenticated request gets 401: the session is over, so the app goes to /login. */
export function setUnauthorizedHandler(handler: UnauthorizedHandler | null) {
  onUnauthorized = handler;
}

export interface RequestOptions {
  method?: 'GET' | 'POST' | 'PUT' | 'DELETE';
  body?: unknown;
  /** false for login/register: a 401 there means bad credentials, not an expired session. */
  auth?: boolean;
  signal?: AbortSignal;
}

export async function apiRequest<T>(path: string, opts: RequestOptions = {}): Promise<T> {
  const { method = 'GET', body, auth = true, signal } = opts;
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const token = auth ? tokenStore.get() : null;
  if (token) headers.Authorization = `Bearer ${token}`;

  let res: Response;
  try {
    res = await fetch(`${API_BASE_URL}${path}`, {
      method,
      headers,
      body: body === undefined ? undefined : JSON.stringify(body),
      signal,
    });
  } catch (e) {
    if (e instanceof DOMException && e.name === 'AbortError') throw e;
    setGatewayReachable(false);
    throw new ApiError(0, `Cannot reach the gateway at ${API_BASE_URL}. Is backend-gateway running?`);
  }
  // The gateway's own API never answers 502/503/504; those come from a proxy in front of a gateway that is down.
  setGatewayReachable(!GATEWAY_DOWN_STATUSES.has(res.status));

  if (res.status === 401 && auth) {
    tokenStore.clear();
    onUnauthorized?.();
  }
  if (!res.ok) {
    let err: ApiErrorBody = {};
    try {
      err = (await res.json()) as ApiErrorBody;
    } catch {
      /* empty or non-JSON body */
    }
    const fallback = GATEWAY_DOWN_STATUSES.has(res.status)
      ? `The gateway is temporarily unavailable (HTTP ${res.status}). Retrying automatically.`
      : `Request failed (${res.status})`;
    throw new ApiError(res.status, err.message || err.error || fallback, err.fieldErrors);
  }
  if (res.status === 204) return undefined as T;
  const text = await res.text();
  return (text ? JSON.parse(text) : undefined) as T;
}
