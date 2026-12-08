import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, render, screen, fireEvent } from '@testing-library/react';
import { ApiError, apiRequest, isGatewayReachable, onGatewayConnectivity, pingGateway } from '../api/client';
import type { ServerLatestMetrics } from '../api/types';
import { GatewayStatusBanner, RECONNECT_MS } from '../components/GatewayStatusBanner';
import { ToastProvider, useToast } from '../components/Toast';
import { ServerPoolTable } from '../components/console/ServerPoolTable';
import { PoolHealthNotice } from '../pages/WebsiteConsolePage';
import { HealthyCount } from '../pages/DashboardPage';

function jsonResponse(status: number, body: unknown = {}) {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}

async function goOnline() {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(jsonResponse(200, { status: 'UP' })));
  await pingGateway();
  vi.unstubAllGlobals();
}

afterEach(async () => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
  await goOnline(); // module-level connectivity state is shared between tests
});

function server(status: ServerLatestMetrics['status'], name = 'Server-1'): ServerLatestMetrics {
  return {
    serverId: name,
    serverName: name,
    baseUrl: 'http://127.0.0.1:9001',
    status,
    aiScore: 50,
    consecutiveFailures: 0,
    lastCheckedAt: null,
    metrics: null,
  } as unknown as ServerLatestMetrics;
}

describe('gateway connectivity tracking', () => {
  it('a network error marks the gateway unreachable and a later success marks it reachable', async () => {
    const seen: boolean[] = [];
    const off = onGatewayConnectivity((up) => seen.push(up));
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')));
    await expect(apiRequest('/api/websites')).rejects.toMatchObject({ status: 0 });
    expect(isGatewayReachable()).toBe(false);

    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(jsonResponse(200, [])));
    await apiRequest('/api/websites');
    expect(isGatewayReachable()).toBe(true);
    expect(seen).toEqual([false, true]);
    off();
  });

  it('a 502 from a proxy in front of the gateway counts as unreachable with a friendly message', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('Bad Gateway', { status: 502 })));
    const err = (await apiRequest('/api/websites').catch((e) => e)) as ApiError;
    expect(err.status).toBe(502);
    expect(err.message).toContain('temporarily unavailable');
    expect(isGatewayReachable()).toBe(false);
  });

  it('ordinary 4xx answers keep the gateway reachable', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(jsonResponse(400, { message: 'Validation failed' })));
    await expect(apiRequest('/api/websites', { method: 'POST', body: {} })).rejects.toBeInstanceOf(ApiError);
    expect(isGatewayReachable()).toBe(true);
  });
});

describe('GatewayStatusBanner', () => {
  it('appears while the gateway is down, retries, and announces the reconnect', async () => {
    vi.useFakeTimers();
    render(
      <ToastProvider>
        <GatewayStatusBanner />
      </ToastProvider>,
    );
    expect(screen.queryByText(/Can't reach backend-gateway/)).toBeNull();

    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')));
    await act(async () => {
      await apiRequest('/api/websites').catch(() => {});
    });
    expect(screen.getByRole('alert')).toHaveTextContent("Can't reach backend-gateway");
    expect(screen.getByRole('button', { name: 'Retry now' })).toBeInTheDocument();

    const health = vi.fn().mockResolvedValue(jsonResponse(200, { status: 'UP' }));
    vi.stubGlobal('fetch', health);
    await act(async () => {
      await vi.advanceTimersByTimeAsync(RECONNECT_MS);
    });
    expect(health.mock.calls[0][0]).toMatch(/\/actuator\/health$/);
    expect(screen.queryByText(/Can't reach backend-gateway/)).toBeNull();
    expect(screen.getByRole('status')).toHaveTextContent('Reconnected to backend-gateway');
  });

  it('"Retry now" probes immediately', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('offline')));
    await pingGateway();
    render(<GatewayStatusBanner />);
    const health = vi.fn().mockResolvedValue(jsonResponse(200));
    vi.stubGlobal('fetch', health);
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: 'Retry now' }));
    });
    expect(health).toHaveBeenCalledOnce();
    expect(screen.queryByRole('alert')).toBeNull();
  });
});

describe('toasts', () => {
  function Trigger() {
    const toast = useToast();
    return <button onClick={() => toast.show('warning', 'Pool is empty', 'Requests get 503.')}>go</button>;
  }

  it('shows a toast and dismisses it automatically', async () => {
    vi.useFakeTimers();
    render(
      <ToastProvider>
        <Trigger />
      </ToastProvider>,
    );
    fireEvent.click(screen.getByText('go'));
    expect(screen.getByRole('alert')).toHaveTextContent('Pool is empty');
    await act(async () => {
      await vi.advanceTimersByTimeAsync(5_000);
    });
    expect(screen.queryByText('Pool is empty')).toBeNull();
  });
});

describe('empty states', () => {
  it('an empty pool explains that visitors get 503 and how to add a server', () => {
    render(<PoolHealthNotice servers={[]} domainHost="sample-clg.local" active />);
    expect(screen.getByText('This website has no backend servers yet')).toBeInTheDocument();
    expect(screen.getByText(/503 Service Unavailable/)).toBeInTheDocument();

    render(<ServerPoolTable servers={[]} colors={new Map()} onRemove={async () => {}} domainHost="sample-clg.local" />);
    expect(screen.getByText('No backend servers in this pool')).toBeInTheDocument();
    expect(screen.getByText('http://127.0.0.1:9001')).toBeInTheDocument();
  });

  it('warns when no server is routable, and stays quiet when one is', () => {
    const { rerender } = render(
      <PoolHealthNotice servers={[server('CIRCUIT_OPEN'), server('DOWN', 'Server-2')]} domainHost="x.local" active />,
    );
    expect(screen.getByRole('alert')).toHaveTextContent('No server can take traffic right now');
    rerender(<PoolHealthNotice servers={[server('CIRCUIT_OPEN'), server('DEGRADED', 'Server-2')]} domainHost="x.local" active />);
    expect(screen.queryByRole('alert')).toBeNull();
    rerender(<PoolHealthNotice servers={[]} domainHost="x.local" active={false} />);
    expect(screen.queryByRole('status')).toBeNull();
  });

  it('the website list flags websites without servers', () => {
    render(<HealthyCount healthy={0} total={0} />);
    expect(screen.getByText(/No servers yet/)).toBeInTheDocument();
  });
});
