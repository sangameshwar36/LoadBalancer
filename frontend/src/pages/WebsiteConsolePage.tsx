import { useCallback, useMemo, useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { ApiError } from '../api/client';
import { api } from '../api/endpoints';
import type { CreateServerRequest, PollCycleResult, RoutingStrategy, ServerLatestMetrics, UpdateWebsiteRequest } from '../api/types';
import { usePolling } from '../hooks/usePolling';
import { seriesColorMap } from '../lib/colors';
import { fmtTime, strategyLabel } from '../lib/format';
import { ActiveBadge, Button, Card, ErrorBanner, Spinner, Toggle } from '../components/ui';
import { ServerPoolTable } from '../components/console/ServerPoolTable';
import { AddServerForm } from '../components/console/AddServerForm';
import { TrafficPanel } from '../components/console/TrafficPanel';
import { HistoryCharts } from '../components/console/HistoryCharts';

const REFRESH_MS = 5_000;
const HISTORY_LIMIT = 30;

export function WebsiteConsolePage() {
  const { websiteId = '' } = useParams();

  const site = usePolling((signal) => api.getWebsite(websiteId, signal), 0, [websiteId]);
  const latest = usePolling((signal) => api.latestMetrics(websiteId, signal), REFRESH_MS, [websiteId]);
  const traffic = usePolling((signal) => api.traffic(websiteId, signal), REFRESH_MS, [websiteId]);
  const history = usePolling((signal) => api.metricHistory(websiteId, HISTORY_LIMIT, signal), REFRESH_MS, [websiteId]);

  const [saving, setSaving] = useState<'strategy' | 'active' | null>(null);
  const [polling, setPolling] = useState(false);
  const [lastCycle, setLastCycle] = useState<PollCycleResult | null>(null);
  const [error, setError] = useState<string | null>(null);

  const servers = useMemo(() => latest.data?.servers ?? [], [latest.data]);
  const colors = useMemo(() => seriesColorMap(servers), [servers]);

  const refreshAll = useCallback(async () => {
    await Promise.all([latest.refresh(), traffic.refresh(), history.refresh(), site.refresh()]);
  }, [latest, traffic, history, site]);

  async function update(req: UpdateWebsiteRequest, which: 'strategy' | 'active') {
    setSaving(which);
    setError(null);
    try {
      site.setData(await api.updateWebsite(websiteId, req));
      void latest.refresh();
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setSaving(null);
    }
  }

  async function pollNow() {
    setPolling(true);
    setError(null);
    try {
      const res = await api.pollNow(websiteId);
      latest.setData(res.latest);
      setLastCycle(res.cycle);
      void Promise.all([traffic.refresh(), history.refresh(), site.refresh()]);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setPolling(false);
    }
  }

  async function addServer(req: CreateServerRequest) {
    await api.addServer(websiteId, req);
    await refreshAll();
  }

  async function removeServer(s: ServerLatestMetrics) {
    setError(null);
    try {
      await api.removeServer(websiteId, s.serverId);
      await refreshAll();
    } catch (e) {
      setError((e as Error).message);
    }
  }

  if (site.error instanceof ApiError && site.error.status === 404) {
    return (
      <div className="py-16 text-center">
        <h1 className="text-lg font-semibold text-slate-900">Website not found</h1>
        <p className="mt-1 text-sm text-slate-500">It may have been deleted, or it belongs to another account.</p>
        <Link to="/dashboard" className="mt-4 inline-block text-sm font-medium text-blue-600 hover:text-blue-700">
          ← Back to my websites
        </Link>
      </div>
    );
  }

  const w = site.data;
  if (!w) {
    return site.error ? (
      <ErrorBanner message={site.error.message} />
    ) : (
      <div className="flex items-center gap-2 py-16 text-sm text-slate-500">
        <Spinner /> Loading website…
      </div>
    );
  }

  const nextName = `Server-${(w.serverCount ?? servers.length) + 1}`;

  return (
    <div className="space-y-6">
      <div>
        <Link to="/dashboard" className="text-sm text-slate-500 hover:text-slate-800">
          ← My websites
        </Link>
        <div className="mt-2 flex flex-wrap items-start justify-between gap-4">
          <div>
            <div className="flex items-center gap-3">
              <h1 className="text-2xl font-semibold text-slate-900">{w.name}</h1>
              <ActiveBadge active={w.isActive} />
            </div>
            <p className="mt-1 font-mono text-sm text-slate-500">{w.domainHost}</p>
          </div>

          <div className="flex flex-wrap items-center gap-4">
            <StrategySwitch value={w.routingStrategy} disabled={saving !== null} onChange={(routingStrategy) => update({ routingStrategy }, 'strategy')} />
            <label className="flex items-center gap-2 text-sm text-slate-700">
              <Toggle label="Website active" checked={w.isActive} disabled={saving !== null} onChange={(isActive) => update({ isActive }, 'active')} />
              {w.isActive ? 'Active' : 'Paused'}
            </label>
            <Button onClick={pollNow} busy={polling}>
              {polling ? 'Polling…' : 'Poll & rescore now'}
            </Button>
          </div>
        </div>
        {lastCycle && (
          <p className="mt-3 text-xs text-slate-500" role="status">
            Polled {lastCycle.serversPolled} server(s) at {fmtTime(lastCycle.startedAt)} in {lastCycle.durationMs} ms: {lastCycle.healthy} healthy,{' '}
            {lastCycle.degraded} degraded, {lastCycle.unavailable} unavailable
            {lastCycle.scoringSource && ` · scored by ${lastCycle.modelVersion ?? lastCycle.scoringSource}`}.
          </p>
        )}
      </div>

      {error && <ErrorBanner message={error} onDismiss={() => setError(null)} />}
      {!w.isActive && (
        <div className="rounded-md bg-yellow-50 px-4 py-3 text-sm text-yellow-800 ring-1 ring-yellow-200">
          This website is paused: requests for <span className="font-mono">{w.domainHost}</span> get 404 and the scheduled poller skips it. “Poll &amp; rescore now” still works.
        </div>
      )}

      <Card
        title="Server pool"
        actions={
          <span className="flex items-center gap-1.5 text-xs text-slate-500">
            <span className="relative flex h-2 w-2" aria-hidden="true">
              <span className="absolute inline-flex h-full w-full animate-ping rounded-full bg-green-400 opacity-60" />
              <span className="relative inline-flex h-2 w-2 rounded-full bg-green-500" />
            </span>
            Live · refreshes every 5 s
            {latest.error && <span className="text-red-600"> · {latest.error.message}</span>}
          </span>
        }
      >
        {latest.data ? (
          <ServerPoolTable servers={servers} colors={colors} onRemove={removeServer} />
        ) : (
          <div className="flex items-center gap-2 py-6 text-sm text-slate-500">
            <Spinner /> Loading servers…
          </div>
        )}
      </Card>

      <Card title="Add backend server">
        <AddServerForm onAdd={addServer} suggestedName={nextName} />
      </Card>

      <div className="grid gap-6 xl:grid-cols-5">
        <Card title="Traffic distribution" className="xl:col-span-2">
          {traffic.data ? <TrafficPanel traffic={traffic.data} colors={colors} /> : <Loading error={traffic.error} />}
        </Card>
        <Card title={`Latency & AI score history (last ${HISTORY_LIMIT} samples per server)`} className="xl:col-span-3">
          {history.data ? <HistoryCharts history={history.data} colors={colors} /> : <Loading error={history.error} />}
        </Card>
      </div>
    </div>
  );
}

function Loading({ error }: { error: Error | null }) {
  return error ? (
    <ErrorBanner message={error.message} />
  ) : (
    <div className="flex items-center gap-2 py-6 text-sm text-slate-500">
      <Spinner /> Loading…
    </div>
  );
}

function StrategySwitch({ value, onChange, disabled }: { value: RoutingStrategy; onChange: (v: RoutingStrategy) => void; disabled?: boolean }) {
  return (
    <div role="radiogroup" aria-label="Routing strategy" className="inline-flex rounded-md bg-slate-100 p-0.5 ring-1 ring-slate-200">
      {(['AI_WEIGHTED', 'ROUND_ROBIN'] as const).map((s) => (
        <button
          key={s}
          role="radio"
          aria-checked={value === s}
          disabled={disabled}
          onClick={() => value !== s && onChange(s)}
          className={`rounded px-3 py-1.5 text-sm font-medium transition-colors disabled:cursor-not-allowed ${
            value === s ? 'bg-white text-slate-900 shadow-xs ring-1 ring-slate-200' : 'text-slate-600 hover:text-slate-900'
          }`}
        >
          {strategyLabel(s)}
        </button>
      ))}
    </div>
  );
}
