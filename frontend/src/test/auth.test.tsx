import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { App } from '../App';

function respond(map: Record<string, { status: number; body?: unknown }>) {
  const fn = vi.fn(async (url: string, _init?: RequestInit) => {
    const path = new URL(url).pathname;
    const r = map[path] ?? { status: 404, body: { message: 'not found' } };
    return new Response(r.body === undefined ? null : JSON.stringify(r.body), { status: r.status });
  });
  vi.stubGlobal('fetch', fn);
  return fn;
}

afterEach(() => vi.unstubAllGlobals());

const customer = { id: 'c1', name: 'Sample College', email: 'admin@sample-clg.local', role: 'CUSTOMER', createdAt: '', updatedAt: '' };

describe('auth flow', () => {
  it('redirects to /login without a token', () => {
    respond({});
    render(
      <MemoryRouter initialEntries={['/dashboard']}>
        <App />
      </MemoryRouter>,
    );
    expect(screen.getByRole('heading', { name: 'Sign in to SmartLB-AI' })).toBeInTheDocument();
  });

  it('logs in, stores the JWT and lists websites', async () => {
    const fetch = respond({
      '/api/auth/login': {
        status: 200,
        body: { accessToken: 'jwt-1', tokenType: 'Bearer', expiresIn: 86400, expiresAt: '2999-01-01T00:00:00Z', customer },
      },
      '/api/websites': {
        status: 200,
        body: [
          { id: 'w1', name: 'sample_clg', domainHost: 'sample-clg.local', routingStrategy: 'AI_WEIGHTED', isActive: true, serverCount: 3, healthyServerCount: 2, createdAt: '', updatedAt: '' },
        ],
      },
    });
    render(
      <MemoryRouter initialEntries={['/login']}>
        <App />
      </MemoryRouter>,
    );
    fireEvent.change(screen.getByLabelText('Email'), { target: { value: 'admin@sample-clg.local' } });
    fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'ChangeMe123!' } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));

    expect(await screen.findByText('sample_clg')).toBeInTheDocument();
    expect(screen.getByText('sample-clg.local')).toBeInTheDocument();
    expect(screen.getByText('2 / 3')).toBeInTheDocument();
    expect(localStorage.getItem('smartlb.token')).toBe('jwt-1');
    const listCall = fetch.mock.calls.find(([u]) => String(u).endsWith('/api/websites'))!;
    expect(listCall[1]?.headers).toMatchObject({ Authorization: 'Bearer jwt-1' });
  });

  it('returns to /login when the API answers 401', async () => {
    localStorage.setItem('smartlb.token', 'revoked');
    localStorage.setItem('smartlb.customer', JSON.stringify(customer));
    respond({ '/api/websites': { status: 401, body: { message: 'Authentication required' } } });
    render(
      <MemoryRouter initialEntries={['/dashboard']}>
        <App />
      </MemoryRouter>,
    );
    await waitFor(() => expect(screen.getByRole('heading', { name: 'Sign in to SmartLB-AI' })).toBeInTheDocument());
    expect(screen.getByText(/session has expired/)).toBeInTheDocument();
    expect(localStorage.getItem('smartlb.token')).toBeNull();
  });
});
