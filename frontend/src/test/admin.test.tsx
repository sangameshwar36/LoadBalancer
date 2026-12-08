import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { App } from '../App';
import type { AdminOverview, AdminServer, AdminWebsite, Customer } from '../api/types';
import { filterExplorer } from '../lib/admin';

afterEach(() => vi.unstubAllGlobals());

function respond(map: Record<string, { status: number; body?: unknown }>) {
  const fn = vi.fn(async (url: string, _init?: RequestInit) => {
    const path = new URL(url).pathname;
    const r = map[path] ?? { status: 404, body: { message: 'not found' } };
    return new Response(r.body === undefined ? null : JSON.stringify(r.body), { status: r.status });
  });
  vi.stubGlobal('fetch', fn);
  return fn;
}

function signIn(role: Customer['role']) {
  const c: Customer = { id: 'me', name: role === 'ADMIN' ? 'Platform Admin' : 'Sample College', email: 'x@y.z', role, createdAt: '', updatedAt: '' };
  localStorage.setItem('smartlb.token', 'jwt');
  localStorage.setItem('smartlb.customer', JSON.stringify(c));
  localStorage.setItem('smartlb.expiresAt', '2999-01-01T00:00:00Z');
}

function srv(name: string, status: AdminServer['status'], extra: Partial<AdminServer> = {}): AdminServer {
  return {
    id: `${name}-${status}`,
    serverName: name,
    baseUrl: `http://10.0.0.1:${name.length}`,
    status,
    aiScore: 72.5,
    consecutiveFailures: status === 'HEALTHY' ? 0 : 3,
    lastCheckedAt: null,
    routedRequests: 10,
    metricsSource: 'SMOOTHED',
    metrics: { cpuUsage: 37.5, memoryUsage: 61.2, responseTimeMs: 84, activeConnections: 2, errorRate: 0, recordedAt: null },
    ...extra,
  };
}

function site(id: string, customerName: string, domainHost: string, servers: AdminServer[]): AdminWebsite {
  return {
    id,
    name: id,
    domainHost,
    routingStrategy: 'AI_WEIGHTED',
    isActive: true,
    customerId: `cust-${customerName}`,
    customerName,
    customerEmail: `${customerName.toLowerCase()}@example.com`,
    serverCount: servers.length,
    healthyServerCount: servers.filter((s) => s.status === 'HEALTHY').length,
    totalRequests: 120,
    servers,
    createdAt: '',
  };
}

const sites = [
  site('w1', 'Alice', 'alice.local', [srv('Server-1', 'HEALTHY', { baseUrl: 'http://127.0.0.1:9001' }), srv('Server-2', 'CIRCUIT_OPEN')]),
  site('w2', 'Bob', 'bob-shop.local', [srv('Bob-A', 'HEALTHY')]),
  site('w3', 'Carol', 'carol.local', []),
];

const overview: AdminOverview = {
  totalCustomers: 3,
  totalAdmins: 1,
  totalWebsites: 3,
  activeWebsites: 3,
  servers: { total: 3, healthy: 2, degraded: 0, down: 0, circuitOpen: 1, unhealthy: 1 },
  traffic: { since: '2026-12-08T10:00:00Z', totalRequests: 4321, successfulResponses: 4300, failedResponses: 21, retriedRequests: 5 },
  generatedAt: '2026-12-08T10:15:00Z',
};

describe('filterExplorer', () => {
  it('keeps everything grouped by tenant with no filters', () => {
    const g = filterExplorer(sites, { query: '', customerId: '', status: 'ALL' });
    expect(g.map((x) => x.website.domainHost)).toEqual(['alice.local', 'bob-shop.local', 'carol.local']);
  });

  it('searches tenant, domain, server name and base URL', () => {
    expect(filterExplorer(sites, { query: 'BOB@example', customerId: '', status: 'ALL' }).map((x) => x.website.id)).toEqual(['w2']);
    const byUrl = filterExplorer(sites, { query: ':9001', customerId: '', status: 'ALL' });
    expect(byUrl).toHaveLength(1);
    expect(byUrl[0].servers.map((s) => s.serverName)).toEqual(['Server-1']);
  });

  it('filters by tenant and by status', () => {
    expect(filterExplorer(sites, { query: '', customerId: 'cust-Bob', status: 'ALL' }).map((x) => x.website.id)).toEqual(['w2']);
    const unhealthy = filterExplorer(sites, { query: '', customerId: '', status: 'UNHEALTHY' });
    expect(unhealthy.map((x) => x.website.id)).toEqual(['w1']);
    expect(unhealthy[0].servers.map((s) => s.status)).toEqual(['CIRCUIT_OPEN']);
  });
});

describe('admin console', () => {
  it('shows the Admin Console link to admins and renders KPIs and every tenant server', async () => {
    signIn('ADMIN');
    const fetch = respond({
      '/api/websites': { status: 200, body: [] },
      '/api/admin/overview': { status: 200, body: overview },
      '/api/admin/websites': { status: 200, body: sites },
      '/api/admin/customers': { status: 200, body: [] },
    });
    render(
      <MemoryRouter initialEntries={['/dashboard']}>
        <App />
      </MemoryRouter>,
    );
    fireEvent.click(screen.getByRole('link', { name: 'Admin Console' }));

    expect(await screen.findByRole('heading', { name: 'Admin Console' })).toBeInTheDocument();
    const kpis = await screen.findByLabelText('Platform totals');
    expect(within(kpis).getByText('Total tenants').nextSibling).toHaveTextContent('3');
    expect(within(kpis).getByText('4,321')).toBeInTheDocument();
    expect(within(kpis).getByText(/1 circuit open/)).toBeInTheDocument();

    expect(await screen.findByTestId('admin-site-alice.local')).toHaveTextContent('Alice');
    expect(screen.getByTestId('admin-site-alice.local')).toHaveTextContent('http://127.0.0.1:9001');
    expect(screen.getByTestId('admin-site-alice.local')).toHaveTextContent('Circuit open');
    expect(screen.getByTestId('admin-site-bob-shop.local')).toHaveTextContent('Bob-A');
    expect(screen.getByTestId('admin-site-carol.local')).toHaveTextContent('No backend servers');
    expect(screen.getByRole('status')).toHaveTextContent('Showing 3 servers across 3 websites');

    fireEvent.change(screen.getByLabelText('Search'), { target: { value: 'bob' } });
    expect(screen.queryByTestId('admin-site-alice.local')).toBeNull();
    expect(screen.getByTestId('admin-site-bob-shop.local')).toBeInTheDocument();

    const adminCall = fetch.mock.calls.find(([u]) => String(u).endsWith('/api/admin/websites'))!;
    expect(adminCall[1]?.headers).toMatchObject({ Authorization: 'Bearer jwt' });
  });

  it('hides the link from customers and sends /admin back to the dashboard', async () => {
    signIn('CUSTOMER');
    const fetch = respond({ '/api/websites': { status: 200, body: [] } });
    render(
      <MemoryRouter initialEntries={['/admin']}>
        <App />
      </MemoryRouter>,
    );
    expect(await screen.findByRole('heading', { name: 'My websites' })).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'Admin Console' })).toBeNull();
    expect(fetch.mock.calls.some(([u]) => String(u).includes('/api/admin/'))).toBe(false);
  });
});
