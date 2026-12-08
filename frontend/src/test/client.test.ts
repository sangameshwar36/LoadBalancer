import { afterEach, describe, expect, it, vi } from 'vitest';
import { API_BASE_URL, ApiError, apiRequest, setUnauthorizedHandler, tokenStore } from '../api/client';

function mockFetch(status: number, body?: unknown) {
  const fn = vi.fn().mockResolvedValue(
    new Response(body === undefined ? null : JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } }),
  );
  vi.stubGlobal('fetch', fn);
  return fn;
}

afterEach(() => {
  vi.unstubAllGlobals();
  setUnauthorizedHandler(null);
});

describe('apiRequest', () => {
  it('targets the gateway on 8080 and attaches the bearer token', async () => {
    tokenStore.set('abc.def');
    const fetch = mockFetch(200, [{ id: '1' }]);
    await expect(apiRequest('/api/websites')).resolves.toEqual([{ id: '1' }]);
    expect(API_BASE_URL).toBe('http://localhost:8080');
    const [url, init] = fetch.mock.calls[0];
    expect(url).toBe('http://localhost:8080/api/websites');
    expect(init.headers.Authorization).toBe('Bearer abc.def');
  });

  it('does not send the token for login/register', async () => {
    tokenStore.set('stale');
    const fetch = mockFetch(200, {});
    await apiRequest('/api/auth/login', { method: 'POST', body: { email: 'a', password: 'b' }, auth: false });
    expect(fetch.mock.calls[0][1].headers.Authorization).toBeUndefined();
    expect(fetch.mock.calls[0][1].body).toBe('{"email":"a","password":"b"}');
  });

  it('clears the token and calls the 401 handler on an authenticated 401', async () => {
    tokenStore.set('expired');
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    mockFetch(401, { status: 401, message: 'Authentication required' });
    await expect(apiRequest('/api/websites')).rejects.toMatchObject({ status: 401 });
    expect(handler).toHaveBeenCalledOnce();
    expect(tokenStore.get()).toBeNull();
  });

  it('a 401 from login is just bad credentials', async () => {
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    mockFetch(401, { message: 'Invalid email or password' });
    await expect(apiRequest('/api/auth/login', { method: 'POST', body: {}, auth: false })).rejects.toBeInstanceOf(ApiError);
    expect(handler).not.toHaveBeenCalled();
  });

  it('maps the CONTRACTS §3 error body, including field errors', async () => {
    mockFetch(400, { status: 400, message: 'Validation failed', fieldErrors: { baseUrl: 'must not be blank' } });
    const err = (await apiRequest('/api/websites/x/servers', { method: 'POST', body: {} }).catch((e) => e)) as ApiError;
    expect(err.message).toBe('Validation failed');
    expect(err.fieldErrors).toEqual({ baseUrl: 'must not be blank' });
  });

  it('returns undefined for 204', async () => {
    mockFetch(204);
    await expect(apiRequest('/api/websites/x', { method: 'DELETE' })).resolves.toBeUndefined();
  });

  it('reports an unreachable gateway as status 0', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')));
    await expect(apiRequest('/api/websites')).rejects.toMatchObject({ status: 0 });
  });
});
