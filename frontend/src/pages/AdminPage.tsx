import { useMemo, useState } from 'react';
import { ApiError } from '../api/client';
import { api } from '../api/endpoints';
import type { AdminOverview } from '../api/types';
import { usePolling } from '../hooks/usePolling';
import { filterExplorer, type StatusFilter } from '../lib/admin';
import { fmtInt, fmtMs, fmtPercent, fmtTime, strategyLabel } from '../lib/format';
import { ActiveBadge, Button, Card, ErrorBanner, ScoreBar, Spinner, StatTile, StatusBadge } from '../components/ui';

const STATUS_OPTIONS: { value: StatusFilter; label: string }[] = [
  { value: 'ALL', label: 'All statuses' },
  { value: 'HEALTHY', label: 'Healthy' },
  { value: 'UNHEALTHY', label: 'Unhealthy (any)' },
  { value: 'DEGRADED', label: 'Degraded' },
  { value: 'DOWN', label: 'Down' },
  { value: 'CIRCUIT_OPEN', label: 'Circuit open' },
];

const COLUMNS = 8;

/** Platform admin console: KPIs across every tenant and an explorer of every backend server. */
export function AdminPage() {
  const overview = usePolling((signal) => api.adminOverview(signal), 10_000, []);
  const websites = usePolling((signal) => api.adminWebsites(signal), 10_000, []);
  const customers = usePolling((signal) => api.adminCustomers(signal), 30_000, []);

  const [query, setQuery] = useState('');
  const [customerId, setCustomerId] = useState('');
  const [status, setStatus] = useState<StatusFilter>('ALL');

  const groups = useMemo(() => filterExplorer(websites.data ?? [], { query, customerId, status }), [websites.data, query, customerId, status]);
  const shownServers = groups.reduce((n, g) => n + g.servers.length, 0);
  const filtered = query !== '' || customerId !== '' || status !== 'ALL';

  const loadError = [overview.error, websites.error].find((e) => e && !(e instanceof ApiError && e.status === 0));

  return (
    <div className="space-y-6">
      <div className="flex flex-wrap items-end justify-between gap-4">
        <div>
          <h1 className="text-2xl font-semibold text-slate-900">Admin Console</h1>
          <p className="mt-1 text-sm text-slate-500">Platform-wide view of every tenant, website and backend server.</p>
        </div>
        {overview.data && <p className="text-xs text-slate-500">Updated {fmtTime(overview.data.generatedAt)} · refreshes every 10 s</p>}
      </div>

      {loadError && <ErrorBanner message={loadError instanceof ApiError && loadError.status === 403 ? 'This account is not a platform admin.' : loadError.message} />}

      <KpiCards data={overview.data} loading={overview.loading} />

      <Card title="All tenants & backend servers">
        <div className="mb-4 flex flex-wrap items-end gap-3">
          <div className="min-w-56 flex-1">
            <label htmlFor="admin-search" className="block text-xs font-medium text-slate-600">
              Search
            </label>
            <input
              id="admin-search"
              type="search"
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              placeholder="Tenant, email, domain, server or URL"
              className="mt-1 block w-full rounded-md border-0 px-3 py-2 text-sm text-slate-900 shadow-xs ring-1 ring-inset ring-slate-300 placeholder:text-slate-400 focus:ring-2 focus:ring-inset focus:ring-blue-600"
            />
          </div>
          <div>
            <label htmlFor="admin-tenant" className="block text-xs font-medium text-slate-600">
              Tenant
            </label>
            <select
              id="admin-tenant"
              value={customerId}
              onChange={(e) => setCustomerId(e.target.value)}
              className="mt-1 block rounded-md border-0 py-2 pl-3 pr-8 text-sm text-slate-900 ring-1 ring-inset ring-slate-300 focus:ring-2 focus:ring-blue-600"
            >
              <option value="">All tenants</option>
              {(customers.data ?? []).map((c) => (
                <option key={c.id} value={c.id}>
                  {c.name} ({c.email}){c.role === 'ADMIN' ? ' · admin' : ''}
                </option>
              ))}
            </select>
          </div>
          <div>
            <label htmlFor="admin-status" className="block text-xs font-medium text-slate-600">
              Status
            </label>
            <select
              id="admin-status"
              value={status}
              onChange={(e) => setStatus(e.target.value as StatusFilter)}
              className="mt-1 block rounded-md border-0 py-2 pl-3 pr-8 text-sm text-slate-900 ring-1 ring-inset ring-slate-300 focus:ring-2 focus:ring-blue-600"
            >
              {STATUS_OPTIONS.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </div>
          {filtered && (
            <Button
              variant="ghost"
              onClick={() => {
                setQuery('');
                setCustomerId('');
                setStatus('ALL');
              }}
            >
              Clear filters
            </Button>
          )}
        </div>

        {websites.loading && !websites.data ? (
          <div className="flex items-center gap-2 py-8 text-sm text-slate-500">
            <Spinner /> Loading every tenant's websites…
          </div>
        ) : websites.error && !websites.data ? (
          <div className="py-10 text-center">
            <p className="text-sm font-medium text-slate-800">Couldn't load the platform view</p>
            <Button variant="secondary" className="mt-4" onClick={() => void websites.refresh()}>
              Try again
            </Button>
          </div>
        ) : groups.length === 0 ? (
          <p className="py-10 text-center text-sm text-slate-600">
            {filtered ? 'No servers match these filters.' : 'No tenant has registered a website yet.'}
          </p>
        ) : (
          <>
            <p className="mb-3 text-xs text-slate-500" role="status">
              Showing {shownServers} {shownServers === 1 ? 'server' : 'servers'} across {groups.length} {groups.length === 1 ? 'website' : 'websites'}
            </p>
            <div className="-mx-5 -mb-5 overflow-x-auto">
              <table className="min-w-full text-sm">
                <thead className="bg-slate-50 text-left text-xs font-medium uppercase tracking-wide text-slate-500">
                  <tr>
                    <th className="px-4 py-3">Server</th>
                    <th className="px-4 py-3">Status</th>
                    <th className="px-4 py-3">AI score</th>
                    <th className="px-4 py-3 text-right">CPU</th>
                    <th className="px-4 py-3 text-right">Memory</th>
                    <th className="px-4 py-3 text-right">Response</th>
                    <th className="px-4 py-3 text-right" title="Consecutive failures">
                      Failures
                    </th>
                    <th className="px-4 py-3 text-right" title="Forward attempts since the gateway started">
                      Routed
                    </th>
                  </tr>
                </thead>
                {groups.map(({ website: w, servers }) => (
                  <tbody key={w.id} className="border-t border-slate-200" data-testid={`admin-site-${w.domainHost}`}>
                    <tr className="bg-slate-50/70">
                      <td colSpan={COLUMNS} className="px-4 py-2.5">
                        <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
                          <span className="rounded-full bg-violet-50 px-2 py-0.5 text-xs font-medium text-violet-800 ring-1 ring-inset ring-violet-200" title={w.customerEmail}>
                            {w.customerName}
                          </span>
                          <span className="text-xs text-slate-500">{w.customerEmail}</span>
                          <span aria-hidden="true" className="text-slate-300">
                            /
                          </span>
                          <span className="font-mono text-xs font-medium text-slate-800">{w.domainHost}</span>
                          <span className="text-xs text-slate-500">{w.name}</span>
                          <span className="text-xs text-slate-500">· {strategyLabel(w.routingStrategy)}</span>
                          <ActiveBadge active={w.isActive} />
                          <span className="ml-auto text-xs tabular-nums text-slate-500">
                            {w.healthyServerCount}/{w.serverCount} healthy · {fmtInt(w.totalRequests)} requests
                          </span>
                        </div>
                      </td>
                    </tr>
                    {servers.length === 0 ? (
                      <tr>
                        <td colSpan={COLUMNS} className="px-4 py-3 text-xs text-slate-500">
                          No backend servers in this pool.
                        </td>
                      </tr>
                    ) : (
                      servers.map((s) => {
                        const m = s.metrics;
                        const unavailable = s.status === 'DOWN' || s.status === 'CIRCUIT_OPEN';
                        return (
                          <tr key={s.id} className={`border-t border-slate-100 ${unavailable ? 'bg-red-50/40' : 'hover:bg-slate-50'}`}>
                            <td className="px-4 py-3">
                              <div className="font-medium text-slate-900">{s.serverName}</div>
                              <div className="font-mono text-xs text-slate-500">{s.baseUrl}</div>
                            </td>
                            <td className="px-4 py-3">
                              <StatusBadge status={s.status} />
                              <div className="mt-1 text-[0.7rem] text-slate-400">{s.lastCheckedAt ? `checked ${fmtTime(s.lastCheckedAt)}` : 'not checked yet'}</div>
                            </td>
                            <td className="px-4 py-3">
                              <ScoreBar score={s.aiScore} />
                            </td>
                            <td className="px-4 py-3 text-right tabular-nums">{fmtPercent(m?.cpuUsage)}</td>
                            <td className="px-4 py-3 text-right tabular-nums">{fmtPercent(m?.memoryUsage)}</td>
                            <td className="px-4 py-3 text-right tabular-nums">{fmtMs(m?.responseTimeMs)}</td>
                            <td className={`px-4 py-3 text-right tabular-nums ${s.consecutiveFailures > 0 ? 'font-semibold text-red-700' : 'text-slate-700'}`}>
                              {fmtInt(s.consecutiveFailures)}
                            </td>
                            <td className="px-4 py-3 text-right tabular-nums text-slate-700">{fmtInt(s.routedRequests)}</td>
                          </tr>
                        );
                      })
                    )}
                  </tbody>
                ))}
              </table>
            </div>
          </>
        )}
      </Card>
    </div>
  );
}

function KpiCards({ data, loading }: { data: AdminOverview | null; loading: boolean }) {
  if (!data) {
    return (
      <div className="flex items-center gap-2 py-6 text-sm text-slate-500">
        {loading && <Spinner />} {loading ? 'Loading platform totals…' : 'Platform totals unavailable.'}
      </div>
    );
  }
  const s = data.servers;
  const t = data.traffic;
  return (
    <div className="grid grid-cols-2 gap-3 md:grid-cols-3 lg:grid-cols-5" aria-label="Platform totals">
      <StatTile label="Total tenants" value={fmtInt(data.totalCustomers)} sub={`${fmtInt(data.totalAdmins)} admin ${data.totalAdmins === 1 ? 'account' : 'accounts'}`} />
      <StatTile label="Total websites" value={fmtInt(data.totalWebsites)} sub={`${fmtInt(data.activeWebsites)} active`} />
      <StatTile label="Total servers" value={fmtInt(s.total)} />
      <StatTile
        label="Healthy / unhealthy"
        value={
          <span>
            <span className="text-green-700">{fmtInt(s.healthy)}</span>
            <span className="text-slate-400"> / </span>
            <span className={s.unhealthy > 0 ? 'text-red-700' : 'text-slate-900'}>{fmtInt(s.unhealthy)}</span>
          </span>
        }
        sub={`${fmtInt(s.degraded)} degraded · ${fmtInt(s.down)} down · ${fmtInt(s.circuitOpen)} circuit open`}
      />
      <StatTile
        label="Total routed traffic"
        value={fmtInt(t.totalRequests)}
        sub={t.since ? `since ${fmtTime(t.since)} · ${fmtInt(t.failedResponses)} failed` : 'no requests since gateway start'}
      />
    </div>
  );
}
